#!/usr/bin/env python3
"""分析诊断导出里的频谱：每个时间窗里 60–600 Hz 的最强分量。

用法：
    python3 tools/analyze_dump_spectrum.py dump1.wav [dump2.wav ...]
"""
import math
import struct
import sys
import wave


def read_wav(path):
    w = wave.open(path)
    assert w.getnchannels() == 1, "只处理单声道"
    rate = w.getframerate()
    data = w.readframes(w.getnframes())
    n = len(data) // 2
    raw = struct.unpack("<%dh" % n, data)
    return rate, [v / 32768.0 for v in raw]


def goertzel(samples, rate, freq):
    """单频点的幅度（Goertzel 算法）。"""
    k = 2 * math.cos(2 * math.pi * freq / rate)
    s0 = s1 = s2 = 0.0
    for x in samples:
        s0 = x + k * s1 - s2
        s2 = s1
        s1 = s0
    return math.sqrt(s1 * s1 + s2 * s2 - k * s1 * s2) / len(samples)


def rms(samples):
    return math.sqrt(sum(x * x for x in samples) / len(samples)) if samples else 0.0


def db(x):
    return 20 * math.log10(x) if x > 1e-12 else -999.0


def analyze(path, lo=60.0, hi=600.0, step=1.0, win_ms=120):
    rate, samples = read_wav(path)
    win = int(rate * win_ms / 1000)
    # 关心的候选频率：60..600 Hz，每 1 Hz 一个
    freqs = [f for f in range(int(lo), int(hi) + 1)]
    print(f"=== {path}  {rate} Hz  {len(samples)/rate:.2f}s ===")
    for start in range(0, max(1, len(samples) - win), win):
        chunk = samples[start:start + win]
        r = rms(chunk)
        if r < 0.0008:
            continue
        mags = [(goertzel(chunk, rate, f), f) for f in freqs]
        mags.sort(reverse=True)
        # 取前 4 个峰，且彼此间隔至少 3 Hz
        peaks = []
        for m, f in mags:
            if all(abs(f - p[1]) >= 3 for p in peaks):
                peaks.append((m, f))
            if len(peaks) >= 4:
                break
        t = start / rate
        desc = "  ".join(f"{f:.0f}Hz({db(m)-db(peaks[0][0]):+.1f}dB)" for m, f in peaks)
        print(f"  {t:5.2f}s rms={db(r):6.1f}dB  {desc}")


if __name__ == "__main__":
    for p in sys.argv[1:]:
        analyze(p)
        print()
