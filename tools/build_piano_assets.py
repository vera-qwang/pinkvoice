#!/usr/bin/env python3
"""把 Meta Piano 采样包转成两端能用的钢琴音资源。

## 这个脚本干什么

音源包（`meta-open-sound-meta-piano-ogg.zip`）里有 88 个键 × 4 个力度层，
但那是给采样器（SFZ）用的**原始素材**：48 kHz 单声道 Opus-in-Ogg，
每个音 7~15 秒。

直接打进 App 有三个问题：

1. **iOS 不认 Opus-in-Ogg**。AVAudioPlayer 只吃 AAC / ALAC / MP3 / PCM，
   所以 iOS 那边必须转成 AAC（`.m4a`）。
2. **Android 的 SoundPool 也不认 Opus**。它内置的解码器只有
   Ogg Vorbis / PCM / WAV / MP3 / AAC / FLAC —— Opus-in-Ogg 得走
   MediaCodec（API 29+），而 SoundPool 用不了那条路。
3. **每个音 7~15 秒太长**。当参考音用，0.6 秒足够；
   而且 88 键 × 4 层全打进去，包体直接涨 40 MB。
   尾音在 -22 dB 以下就裁掉（之前 -45 → -30 → -25 dB 的尾巴仍长，会把
   「播放完全部才能继续监听」拖到 4 秒）。

所以这里做三件事：**选键 → 修剪归一化 → 转码**。

## 产物

| 位置 | 格式 | 用途 |
|---|---|---|
| `apps/android/src/main/res/raw/piano_*.ogg` | Ogg Vorbis，32 kHz 单声道 | SoundPool（低延迟） |
| `apps/ios/PinkVoice/Resources/Piano/piano_*.m4a` | AAC 64 kbps，32 kHz 单声道 | AVAudioPlayer |

同一个键在两端是**同一个音高、同一份素材**，只是容器不同。

## 音频处理链

```
原始 48 kHz Opus
  → 抽取到 32 kHz（多相 FIR，不是线性插值 —— 线性插值会把
    24 kHz 以上的内容混叠到可听频段）
  → 掐头（保留起音）、掐尾（-22 dB 以下算静音）
  → 限长 0.6 s + 150 ms 淡出
  → 线性归一化到 -1 dBFS（不做 tanh 软限幅 —— 那会把音色弄得发脏）
  → 5 ms 淡入（去掉解码器可能带来的咔哒）
```

## 依赖

```bash
python3 -m venv .venv-piano
.venv-piano/bin/pip install soundfile numpy scipy
```

`afconvert` 是 macOS 自带的（用来编 AAC），非 macOS 上跑不了本脚本。

## 用法

```bash
# 从 zip 里直接读（默认路径就是它）
python3 tools/build_piano_assets.py

# 指定别的源（已经解压的目录也行）
python3 tools/build_piano_assets.py --source ~/Downloads/meta-open-sound-meta-piano-ogg.zip
python3 tools/build_piano_assets.py --source /tmp/metapiano/meta-piano

# 换力度层（1=pp 最轻，4=ff 最响）
python3 tools/build_piano_assets.py --velocity 3
```

生成物**是要提交进仓库的**（CI 不跑这个脚本，也没法跑 ——
它需要源 zip）。所以改完素材要重跑本脚本并把产物一起提交。
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import numpy as np
import soundfile as sf
from scipy.ndimage import uniform_filter1d
from scipy.signal import resample_poly

REPO_ROOT = Path(__file__).resolve().parent.parent

# ---- 音域 ----------------------------------------------------------------
#
# E1–C6（MIDI 28–84）—— **覆盖频率轴能显示的每一个音**。
#
# ## 为什么下限是 E1 而不是 C2
#
# 频率轴最低能滑到 40 Hz（`FrequencyRange.MIN_HZ`），
# 也就是 E1（41.2 Hz）—— 曲线上会标出它的音名。
# 标了名字却点不响，是最糟的一种不一致：
# 用户看到「E1」在那儿，点一下什么也没发生。
#
# 所以音域按「轴能显示的范围」定，而不是按「人声能唱的范围」定。
# 多出来的 5 个键（E1–B1）一共不到 200 KB。
#
# ## 为什么上限是 C6
#
# 轴最高到 1000 Hz = B5（MIDI 83）。C6（1046 Hz）其实够不着，
# 但留一个键在边上，万一以后把轴的上限调高，资源已经在那儿了。

MIN_MIDI = 28  # E1
MAX_MIDI = 84  # C6

# 全部半音都要打包：用户要点升号（F#3…），曲线上也得画出它们的音名。
# E1–C6 一共 57 个键，每个约 40 KB。
#
# `--notes natural` 还留着（只打自然音 34 个），但默认是 all。
NATURAL_PITCH_CLASSES = {0, 2, 4, 5, 7, 9, 11}

# ---- 处理参数 ------------------------------------------------------------

TARGET_RATE = 32000  # 输出采样率（Hz）
MAX_SECONDS = 0.6  # 每个音的最长长度（1 s 时 F3 / F#3 用户仍嫌长）
SILENCE_FLOOR_DB = -22.0  # 低于峰值这么多 dB 算静音（掐尾用；-25 时用户仍嫌长）
ATTACK_FLOOR_DB = -50.0  # 起音判定用（比掐尾更宽松，避免吃掉弱起音）
PEAK_DBFS = -1.0  # 线性归一化的峰值（比原来的 -3 高 2 dB，波形不变形）
FADE_IN_MS = 5.0  # 淡入（去咔哒）
FADE_OUT_MS = 150.0  # 淡出（截断处不留硬边）
LEAD_IN_MS = 20.0  # 起音前保留的余量（别把 attack 削掉）

# Vorbis 质量：0.4 对 32 kHz 单声道钢琴大约 40 kbps，
# 4 秒一个键 ≈ 20 KB，57 个键 ≈ 1.2 MB。
VORBIS_QUALITY = 0.4

# AAC 码率：64 kbps 单声道。钢琴的泛音在 AAC 里会糊一点，
# 但 4 秒 64 kbps 足够听清音高 —— 这是「参考音」不是「音乐」。
AAC_BITRATE = 64000

# 力度层：1=pp / 2=mp / 3=mf / 4=ff。
# 各层之间差约 20 dB —— 归一化之后响度一致，选哪层只影响音色亮度。
DEFAULT_VELOCITY = 3

# 采样包里的音名（升号用 s，和包里的文件名一致）。
PACK_NAMES = ["C", "Cs", "D", "Ds", "E", "F", "Fs", "G", "Gs", "A", "As", "B"]

# 资源文件名用的键名（小写，Android 的 res/raw 只认 a-z0-9_）。
ASSET_NAMES = ["c", "cs", "d", "ds", "e", "f", "fs", "g", "gs", "a", "as", "b"]


def midi_to_pack_name(midi: int) -> str:
    """MIDI 号 → 采样包里的音名（如 61 → "Cs4"）。"""
    return f"{PACK_NAMES[midi % 12]}{midi // 12 - 1}"


def midi_to_asset_key(midi: int) -> str:
    """MIDI 号 → 资源文件名的键名（如 61 → "cs4"）。"""
    return f"{ASSET_NAMES[midi % 12]}{midi // 12 - 1}"


def midi_to_note(midi: int) -> str:
    """MIDI 号 → 音名（如 61 → "C#4"）。"""
    names = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]
    return f"{names[midi % 12]}{midi // 12 - 1}"


def source_dir(source: Path) -> Path:
    """把 zip 或目录统一成一个「里面有 ogg/ 的目录」。"""
    if source.is_dir():
        return source
    if not source.is_file():
        raise SystemExit(f"找不到音源：{source}")
    if source.suffix.lower() != ".zip":
        raise SystemExit(f"只认 zip 或目录：{source}")
    tmp = Path(tempfile.mkdtemp(prefix="meta-piano-"))
    print(f"[解压] {source} → {tmp}")
    with zipfile.ZipFile(source) as zf:
        zf.extractall(tmp)
    # 包里套一层 meta-piano/
    inner = tmp / "meta-piano"
    return inner if inner.is_dir() else tmp


def envelope_db(x: np.ndarray, rate: int, block_ms: float = 10.0) -> np.ndarray:
    """短时 RMS 包络（dB）。"""
    block = max(1, int(rate * block_ms / 1000.0))
    n = len(x) // block
    if n == 0:
        return np.array([0.0])
    trimmed = x[: n * block].reshape(n, block)
    rms = np.sqrt(np.mean(trimmed * trimmed, axis=1) + 1e-20)
    return 20.0 * np.log10(rms)


def process(x: np.ndarray, rate: int) -> tuple[np.ndarray, dict]:
    """修剪 + 归一化 + 淡入淡出。返回 (样本, 统计)。"""
    peak = float(np.max(np.abs(x))) if len(x) else 0.0
    if peak <= 0:
        raise SystemExit("采样是空的")

    env = envelope_db(x, rate)
    peak_db = 20.0 * np.log10(peak)
    rel = env - peak_db  # 相对峰值的 dB

    # 掐头：第一个超过 ATTACK_FLOOR_DB 的块，往前留一点余量。
    loud = np.nonzero(rel > ATTACK_FLOOR_DB)[0]
    if len(loud) == 0:
        loud = np.array([0])
    start = max(0, int(loud[0] * len(x) / len(env)) - int(rate * LEAD_IN_MS / 1000.0))

    # 掐尾：最后一个超过 SILENCE_FLOOR_DB 的块。
    #
    # 先做 200 ms 的平滑：钢琴尾音落到阈值附近后会在噪声里来回抖动，
    # 只看单个 10 ms 块的话，4 秒后的一个偶发高点会把整段尾巴留住。
    smoothed = uniform_filter1d(rel, size=20, mode="nearest")
    tail = np.nonzero(smoothed > SILENCE_FLOOR_DB)[0]
    end = int(tail[-1] * len(x) / len(env)) if len(tail) else len(x)

    # 限长。
    max_len = int(rate * MAX_SECONDS)
    end = min(end, start + max_len)
    seg = x[start:end].copy()
    if len(seg) == 0:
        raise SystemExit("修剪之后没有内容")

    # 峰值归一化到 PEAK_DBFS。
    seg = seg * (10.0 ** (PEAK_DBFS / 20.0)) / peak

    # 淡入：掐头那一下可能有咔哒。
    fade_in = min(int(rate * FADE_IN_MS / 1000.0), len(seg) // 2)
    if fade_in > 0:
        seg[:fade_in] *= np.linspace(0.0, 1.0, fade_in, dtype=np.float32)

    # 淡出：截断处不能留硬边（钢琴尾音被切掉会「啪」一声）。
    fade_out = min(int(rate * FADE_OUT_MS / 1000.0), len(seg) // 2)
    if fade_out > 0:
        seg[-fade_out:] *= np.linspace(1.0, 0.0, fade_out, dtype=np.float32)

    stats = {
        "source_seconds": round(len(x) / rate, 3),
        "out_seconds": round(len(seg) / rate, 3),
        "source_peak_dbfs": round(peak_db, 2),
        "gain_db": round(PEAK_DBFS - peak_db, 2),
    }
    return seg.astype(np.float32), stats


def resample(x: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    """多相 FIR 重采样。

    不用线性插值：它会把 24 kHz 以上的内容镜像到可听频段，
    钢琴起音那一下的瞬态正好在那一段。
    """
    if src_rate == dst_rate:
        return x
    g = np.gcd(src_rate, dst_rate)
    return resample_poly(x, dst_rate // g, src_rate // g).astype(np.float32)


def encode_ogg(x: np.ndarray, rate: int, out_path: Path) -> int:
    """写 Ogg Vorbis（Android SoundPool 吃这个）。"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    sf.write(
        str(out_path),
        x,
        rate,
        format="OGG",
        subtype="VORBIS",
        # Ogg Vorbis 的质量档（0~1）。soundfile 把它映射到 libsndfile 的
        # VBR 编码质量，不是「压缩率百分比」。
        compression_level=VORBIS_QUALITY,
    )
    return out_path.stat().st_size


def encode_m4a(x: np.ndarray, rate: int, out_path: Path) -> int:
    """写 AAC / .m4a（AVAudioPlayer 吃这个）。

    libsndfile 不编 AAC，所以借 macOS 自带的 `afconvert`：
    先落一个临时 WAV，再转 AAC。
    """
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="piano-") as tmp:
        wav = Path(tmp) / "note.wav"
        sf.write(str(wav), x, rate, subtype="PCM_16")
        cmd = [
            "afconvert",
            "-f", "m4af",
            "-d", "aac",
            "-b", str(AAC_BITRATE),
            "-q", "127",
            str(wav),
            str(out_path),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True)
        if proc.returncode != 0:
            raise SystemExit(f"afconvert 失败：{proc.stderr.strip()}")
    return out_path.stat().st_size


def write_android_map(rows: list[dict]) -> Path:
    """生成 Android 侧的「键名 → R.raw id」映射表。

    ## 为什么不运行时按名字找资源

    `resources.getIdentifier("piano_c4", "raw", ...)` 是能用的，
    但它有两个问题：

    - **R8 资源压缩**：release 开了 minify 的话，
      没被静态引用到的资源会被删掉，`getIdentifier` 就找不到了。
    - 慢，而且拼错名字要等到运行时才发现。

    所以这里生成一份**静态映射** —— 少一个资源，编译就报错。
    """
    lines = [
        "package com.vera.pinkvoice.audio",
        "",
        "import com.vera.pinkvoice.R",
        "",
        "/**",
        " * 钢琴采样的资源表 —— **自动生成，不要手改**。",
        " *",
        " * 由 `tools/build_piano_assets.py` 生成。",
        " * 重新生成音频资源时顺手重跑那个脚本，本文件会一起被覆盖。",
        " *",
        " * ## 为什么要有这张表",
        " *",
        " * 资源名（`piano_c4`）和键名（`c4`）对不上是常态，",
        " * 而 `R.raw.piano_c4` 是**编译期**的常量 ——",
        " * 少一个资源，编译就报错，不会等到运行时才发现「点了没声音」。",
        " *",
        " * （运行时用 `getIdentifier` 按名字找也行，但 R8 资源压缩会把它删掉。）",
        " */",
        "internal object PianoRaws {",
        "",
        "    /** 一个键的资源：资源 id + 采样时长（毫秒）。 */",
        "    data class Entry(val rawId: Int, val durationMs: Int)",
        "",
        "    /** 键名 → 资源。键名的规则见共享核心的 `PianoNotes.assetKey`。 */",
        "    private val byKey: Map<String, Entry> = mapOf(",
    ]
    for row in rows:
        # 多给 100 ms 的余量：容器（Ogg 的预跳过 / AAC 的编码延迟）
        # 会让实际播放比 PCM 长一点点。
        duration_ms = int(round(row["seconds"] * 1000)) + 100
        lines.append(
            f'        "{row["key"]}" to Entry(R.raw.piano_{row["key"]}, {duration_ms}),'
        )
    lines += [
        "    )",
        "",
        "    /** 查一个键的资源；没有采样时返回 null。 */",
        "    fun entry(key: String): Entry? = byKey[key]",
        "",
        "    /** 查一个键的资源 id；没有采样时返回 null。 */",
        "    fun rawId(key: String): Int? = byKey[key]?.rawId",
        "",
        "    /** 查一个键的时长（毫秒）；没有采样时返回 null。 */",
        "    fun durationMs(key: String): Int? = byKey[key]?.durationMs",
        "}",
        "",
    ]
    path = (
        REPO_ROOT
        / "apps/android/src/main/java/com/vera/pinkvoice/audio/PianoRaws.kt"
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines), encoding="utf-8")
    return path


def main() -> int:
    parser = argparse.ArgumentParser(description="生成钢琴音资源")
    parser.add_argument(
        "--source",
        type=Path,
        default=Path.home() / "Downloads" / "meta-open-sound-meta-piano-ogg.zip",
        help="音源 zip 或解压后的目录",
    )
    parser.add_argument(
        "--velocity",
        type=int,
        default=DEFAULT_VELOCITY,
        choices=[1, 2, 3, 4],
        help="力度层（1=pp 最轻，4=ff 最响）",
    )
    parser.add_argument(
        "--notes",
        choices=["natural", "all"],
        default="all",
        help="打包哪些键：all=全部半音（默认），natural=只打自然音",
    )
    parser.add_argument(
        "--android-dir",
        type=Path,
        default=REPO_ROOT / "apps/android/src/main/res/raw",
        help="Android 资源输出目录",
    )
    parser.add_argument(
        "--ios-dir",
        type=Path,
        default=REPO_ROOT / "apps/ios/PinkVoice/Resources/Piano",
        help="iOS 资源输出目录",
    )
    args = parser.parse_args()

    src_root = source_dir(args.source)
    ogg_dir = src_root / "ogg"
    if not ogg_dir.is_dir():
        raise SystemExit(f"音源里没有 ogg/ 目录：{ogg_dir}")

    if shutil.which("afconvert") is None:
        raise SystemExit("找不到 afconvert —— 编 AAC 需要它（macOS 自带）")

    # 先清掉上一轮的产物 —— 换了音域后旧文件会留在目录里，
    # 白占包体，而且 R.raw 里还留着没人引用的常量。
    for directory, pattern in (
        (args.android_dir, "piano_*.ogg"),
        (args.ios_dir, "piano_*.m4a"),
    ):
        if directory.is_dir():
            for stale in directory.glob(pattern):
                stale.unlink()
                print(f"[清理] {stale.name}")

    rows = []
    total_ogg = 0
    total_m4a = 0

    if args.notes == "natural":
        midis = [
            m for m in range(MIN_MIDI, MAX_MIDI + 1)
            if m % 12 in NATURAL_PITCH_CLASSES
        ]
    else:
        midis = list(range(MIN_MIDI, MAX_MIDI + 1))

    for midi in midis:
        pack = midi_to_pack_name(midi)
        key = midi_to_asset_key(midi)
        src_file = ogg_dir / f"INSPiano_Vel{args.velocity:02d}_{pack}_01.ogg"
        if not src_file.is_file():
            raise SystemExit(f"缺少采样：{src_file}")

        raw, rate = sf.read(str(src_file), dtype="float32")
        if raw.ndim > 1:
            raw = raw.mean(axis=1)  # 包里是单声道；万一不是，取平均
        processed, stats = process(raw, rate)
        out_audio = resample(processed, rate, TARGET_RATE)

        ogg_path = args.android_dir / f"piano_{key}.ogg"
        m4a_path = args.ios_dir / f"piano_{key}.m4a"
        ogg_size = encode_ogg(out_audio, TARGET_RATE, ogg_path)
        m4a_size = encode_m4a(out_audio, TARGET_RATE, m4a_path)
        total_ogg += ogg_size
        total_m4a += m4a_size

        rows.append(
            {
                "midi": midi,
                "note": midi_to_note(midi),
                "key": key,
                "android": str(ogg_path.relative_to(REPO_ROOT)),
                "ios": str(m4a_path.relative_to(REPO_ROOT)),
                "seconds": stats["out_seconds"],
                "source_seconds": stats["source_seconds"],
                "gain_db": stats["gain_db"],
                "ogg_bytes": ogg_size,
                "m4a_bytes": m4a_size,
            }
        )
        print(
            f"  {midi_to_note(midi):>4} ({key:>3})  "
            f"{stats['source_seconds']:>6.2f}s → {stats['out_seconds']:>5.2f}s  "
            f"增益 {stats['gain_db']:>6.1f} dB  "
            f"ogg {ogg_size / 1024:>6.1f} KB  m4a {m4a_size / 1024:>6.1f} KB"
        )

    manifest = {
        "source": str(args.source),
        "velocity": args.velocity,
        "sample_rate": TARGET_RATE,
        "max_seconds": MAX_SECONDS,
        "peak_dbfs": PEAK_DBFS,
        "midi_range": [MIN_MIDI, MAX_MIDI],
        "notes": rows,
    }
    manifest_path = args.ios_dir.parent / "piano_manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    map_path = write_android_map(rows)

    print()
    print(f"共 {len(rows)} 个键")
    print(f"  Android Ogg Vorbis：{total_ogg / 1024 / 1024:.2f} MB")
    print(f"  iOS AAC/m4a：       {total_m4a / 1024 / 1024:.2f} MB")
    print(f"  清单：{manifest_path.relative_to(REPO_ROOT)}")
    print(f"  资源表：{map_path.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
