#!/usr/bin/env python3
"""解析钢琴实测日志：把检测到的基频和预期值对一遍。

用法：
    adb logcat -v time -s VoiceEngine | grep "pitch raw" > /tmp/piano-log.txt
    python3 tools/parse_piano_log.py /tmp/piano-log.txt
"""
import re
import sys
import math

# 88 键钢琴上几个关键音的频率（A4 = 440 Hz 基准）
NOTES = {
    "C2": 65.41, "D2": 73.42, "E2": 82.41, "F2": 87.31, "G2": 98.00,
    "A2": 110.00, "B2": 123.47, "C3": 130.81, "D3": 146.83, "E3": 164.81,
    "F3": 174.61, "G3": 196.00, "A3": 220.00, "B3": 246.94, "C4": 261.63,
    "D4": 293.66, "E4": 329.63, "A4": 440.00,
}

LINE = re.compile(r"(\d\d:\d\d:\d\d\.\d+).*?pitch raw=([\d.]+) stable=([\d.]+) clarity=([\d.]+) rms=([\d.]+)")


def main(path):
    rows = []
    for line in open(path, encoding="utf-8", errors="replace"):
        m = LINE.search(line)
        if not m:
            continue
        t, raw, stable, clarity, rms = m.groups()
        raw, stable, clarity = float(raw), float(stable), float(clarity)
        if raw <= 0 or clarity < 0.5:
            continue
        rows.append((t, raw, stable, clarity))

    if not rows:
        print("没有检出任何音高")
        return

    # 按"音高变化"分段：连续稳定在同一音高算一段
    segments = []
    for t, raw, stable, clarity in rows:
        if segments and abs(raw - segments[-1][-1][1]) < 2.0:
            segments[-1].append((t, raw, stable, clarity))
        else:
            segments.append([(t, raw, stable, clarity)])

    print(f"检出 {len(rows)} 帧，分成 {len(segments)} 段：\n")
    for seg in segments:
        if len(seg) < 3:
            continue
        vals = sorted(v for _, v, _, _ in seg)
        median = vals[len(vals) // 2]
        # 找最接近的琴音
        name, target = min(NOTES.items(), key=lambda kv: abs(1200 * math.log2(median / kv[1])))
        cents = 1200 * math.log2(median / target)
        flag = "✓" if abs(cents) < 30 else ("✗ 偏差大" if abs(cents) < 100 else "✗ 完全不对")
        print(
            f"  {seg[0][0]}–{seg[-1][0]}  {len(seg):3d}帧  "
            f"中位 {median:7.2f} Hz  最接近 {name}({target} Hz)  偏差 {cents:+7.1f} cent  {flag}"
        )


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "/tmp/piano-log.txt")
