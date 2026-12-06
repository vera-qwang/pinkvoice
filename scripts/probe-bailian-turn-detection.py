#!/usr/bin/env python3
"""探测百炼实时语音端点接受哪些 `turn_detection` 配置。

为什么需要这个工具：不同端点（live / realtime）对 `session.turn_detection`
的严格程度差别很大 —— 实测 live 端点只认 `{"type":"duplex"}`，
`server_vad` 和 `smart_turn_v2` 都会被拒（`invalid_value`）。
只靠翻文档猜不出来，只能逐档试。

用法：

    export BAILIAN_API_KEY='sk-...'          # 从环境变量读，不进命令行历史
    export BAILIAN_WORKSPACE_ID='llm-xxxx'   # 业务空间 ID
    python3 scripts/probe-bailian-turn-detection.py

可选环境变量：

    BAILIAN_REGION=cn-beijing                # 默认华北2（北京）
    BAILIAN_ENTRY_MODEL=qwen-audio-3.1-live  # 默认 live

**Key 只从环境变量读**：不要把它写在命令行上（会进 shell 历史和进程列表）。
这个脚本只做「握手 + 发一条 session.update + 看回执」，不会上传任何音频。
"""

import base64
import json
import os
import socket
import ssl
import struct
import sys
import time

REGION = os.environ.get("BAILIAN_REGION", "cn-beijing")
ENTRY_MODEL = os.environ.get("BAILIAN_ENTRY_MODEL", "qwen-audio-3.1-live")

# 要试的 turn_detection 配置，按「最想要 → 保底」排。
VARIANTS = [
    ("smart_turn_v2", {"type": "smart_turn_v2"}),
    ("smart_turn", {"type": "smart_turn"}),
    ("server_vad 全参数", {
        "type": "server_vad",
        "threshold": 0.5,
        "prefix_padding_ms": 300,
        "silence_duration_ms": 1200,
    }),
    ("server_vad 只带静音时长", {"type": "server_vad", "silence_duration_ms": 1200}),
    ("server_vad 只有 type", {"type": "server_vad"}),
    ("duplex", {"type": "duplex"}),
]


def read_exactly(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("连接被关闭")
        buf += chunk
    return buf


def read_frame(sock):
    b1, b2 = read_exactly(sock, 2)
    opcode = b1 & 0x0F
    masked = b2 & 0x80
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack(">H", read_exactly(sock, 2))[0]
    elif length == 127:
        length = struct.unpack(">Q", read_exactly(sock, 8))[0]
    mask = read_exactly(sock, 4) if masked else None
    payload = read_exactly(sock, length)
    if mask:
        payload = bytes(c ^ mask[i % 4] for i, c in enumerate(payload))
    return opcode, payload


def send_frame(sock, text):
    data = text.encode()
    header = bytearray([0x81])
    mask = os.urandom(4)
    n = len(data)
    if n < 126:
        header.append(0x80 | n)
    elif n < 65536:
        header.append(0x80 | 126)
        header += struct.pack(">H", n)
    else:
        header.append(0x80 | 127)
        header += struct.pack(">Q", n)
    header += mask
    sock.sendall(bytes(header) + bytes(c ^ mask[i % 4] for i, c in enumerate(data)))


def probe(host, port, path, api_key, turn_detection):
    """连一次，发一条 session.update，返回服务端的第一条有意义的回应。"""
    ctx = ssl.create_default_context()
    raw = socket.create_connection((host, port), timeout=15)
    sock = ctx.wrap_socket(raw, server_hostname=host)

    key = base64.b64encode(os.urandom(16)).decode()
    sock.sendall(
        (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            f"Authorization: Bearer {api_key}\r\n"
            "\r\n"
        ).encode()
    )

    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(4096)
        if not chunk:
            raise EOFError("握手时连接被关闭")
        buf += chunk
    head, _, leftover = buf.partition(b"\r\n\r\n")
    status = head.split(b"\r\n")[0].decode()
    if "101" not in status:
        sock.close()
        return f"握手失败：{status}"

    session = {
        "modalities": ["text", "audio"],
        "instructions": "测试用。",
        "input_audio_format": "pcm",
        "output_audio_format": "pcm",
    }
    if turn_detection is not None:
        session["turn_detection"] = turn_detection
    # live 端点必须指明前台模型和任务模式。
    if "/live" in path:
        session["model"] = "qwen-audio-4.0-realtime-preview"
        session["delegation"] = {"type": "client"}

    send_frame(sock, json.dumps({
        "type": "session.update",
        "event_id": "evt_probe",
        "session": session,
    }))

    deadline = time.time() + 12
    result = "（超时，没等到回应）"
    pending = leftover
    while time.time() < deadline:
        try:
            if pending:
                text = pending.decode(errors="replace")
                pending = b""
            else:
                opcode, payload = read_frame(sock)
                if opcode != 1:
                    continue
                text = payload.decode(errors="replace")
        except (socket.timeout, EOFError):
            break
        try:
            msg = json.loads(text)
        except Exception:
            continue
        kind = msg.get("type")
        if kind == "error":
            err = msg.get("error", {})
            result = f"✗ code={err.get('code')}  {err.get('message')}"
            break
        if kind == "session.updated":
            got = msg.get("session", {}).get("turn_detection")
            result = f"✓ 生效：{json.dumps(got, ensure_ascii=False)}"
            break
    sock.close()
    return result


def main():
    api_key = os.environ.get("BAILIAN_API_KEY")
    workspace = os.environ.get("BAILIAN_WORKSPACE_ID")
    if not api_key or not workspace:
        print("请先设置环境变量：")
        print("  export BAILIAN_API_KEY='sk-...'")
        print("  export BAILIAN_WORKSPACE_ID='llm-xxxx'")
        return 2

    host = f"{workspace}.{REGION}.maas.aliyuncs.com"
    path = "/api-ws/v1/live" if "live" in ENTRY_MODEL else "/api-ws/v1/realtime"
    path += f"?model={ENTRY_MODEL}"

    print(f"端点：wss://{host}{path}\n")
    for label, td in VARIANTS:
        try:
            print(f"{label:24s} -> {probe(host, 443, path, api_key, td)}")
        except Exception as exc:
            print(f"{label:24s} -> 异常 {type(exc).__name__}: {exc}")
        time.sleep(0.4)
    return 0


if __name__ == "__main__":
    sys.exit(main())
