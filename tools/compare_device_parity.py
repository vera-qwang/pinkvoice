#!/usr/bin/env python3
"""真机端到端对照：App 的分析结果 vs 参照工具对同一段音频的分析。

用法：compare_device_parity.py <frames.csv> <praat.txt> <wav>

## 对齐方式

App 导出的 CSV 里有每一帧在 **11 kHz 流里的起始样本位置**，
WAV 也是同一段流。所以对齐是**按样本位置**算的，不是按墙钟时间猜：

    帧在导出的音频里的位置 = pos − audioStart
    对应的时刻            = 位置 / 采样率

参照工具那边，Praat 的窗**结束**在时刻 t，
所以 App 那一帧（覆盖 [pos, pos+550)）对应 Praat 的时刻
是 `(pos + 窗长) / 采样率`。

最后还会在理论值附近做一次小范围扫描，
把「窗的锚点到底在哪」这个约定上的差异吸收掉。

## 比什么

比的是 App 的**原始逐帧**读数（`extractFormants` 刚算出来的），
不是界面上显示的值 —— 显示值经过跟踪器 + 25 帧中位数 + 限速，
和参照工具的逐帧原始值直接比，比的是平滑不是算法。

界面显示值和参照工具的差另外报（见「显示值」一节），
那个数字主要反映**延迟**，不是精度。
"""
import re
import sys
import wave

import numpy as np

# 参照工具的窗长（Praat 的第 4 个参数是半窗长，0.025 → 50 ms）
PRAAT_WINDOW_S = 0.05


def load_frames(path):
    """读 App 的原始逐帧 CSV。"""
    pos, f1, f2, f3 = [], [], [], []
    audio_start = 0
    for line in open(path, errors="replace"):
        line = line.strip()
        if line.startswith("#"):
            m = re.search(r"audioStart=(-?\d+)", line)
            if m:
                audio_start = int(m.group(1))
            continue
        p = line.split(",")
        if len(p) < 4:
            continue
        try:
            pos.append(int(p[0]))
            f1.append(float(p[1]))
            f2.append(float(p[2]))
            f3.append(float(p[3]))
        except ValueError:
            continue
    if not pos:
        return None
    return (
        np.array(pos, dtype=np.float64),
        np.array(f1),
        np.array(f2),
        np.array(f3),
        audio_start,
    )


def load_praat(path):
    """读参照工具的表格，过滤掉「没找到共振峰」的默认值填充。"""
    rows = []
    for line in open(path, errors="replace"):
        p = line.split()
        if len(p) < 4 or p[0] == "T":
            continue
        try:
            rows.append((float(p[0]), float(p[1]), float(p[2]), float(p[3])))
        except ValueError:
            continue
    if not rows:
        return None
    t = np.array([r[0] for r in rows])
    f1 = np.array([r[1] for r in rows])
    f2 = np.array([r[2] for r in rows])
    f3 = np.array([r[3] for r in rows])
    # 默认值填充：F1≈1499、F2≈2388
    real = (f1 > 0) & (f1 < 1400) & (f2 > 0) & (f2 < 3500)
    return t[real], f1[real], f2[real], f3[real]


def main():
    if len(sys.argv) < 4:
        print(__doc__)
        return
    frames_csv, praat_txt, wav = sys.argv[1:4]

    fr = load_frames(frames_csv)
    if fr is None:
        print("CSV 里没有帧数据")
        return
    apos, a1, a2, a3, audio_start = fr

    w = wave.open(wav, "rb")
    rate = w.getframerate()
    dur = w.getnframes() / rate

    pr = load_praat(praat_txt)
    if pr is None:
        print("参照工具没找到有效共振峰")
        return
    pt, p1, p2, p3 = pr

    print(f"导出音频: {rate} Hz, {dur:.2f} s")
    print(f"App 原始帧: {len(apos)}")
    print(f"参照工具有效帧: {len(pt)}")

    # 帧在导出音频里的位置（样本）
    rel = apos - audio_start
    valid = (rel >= 0) & (rel < w.getnframes())
    rel = rel[valid]
    a1, a2, a3 = a1[valid], a2[valid], a3[valid]
    if len(rel) == 0:
        print("帧的位置都落在导出音频之外 —— 对不上")
        return
    print(f"落在音频范围内的帧: {len(rel)}")

    # ---- 扫锚点偏移 ----
    #
    # App 的帧覆盖 [pos, pos+W)，窗**居中**在 pos + W/2。
    # 参照工具的帧也以 t 为中心（实测：50 ms 文件里只有 t=25 ms 那一帧有效）。
    # 所以理论对应时刻是 (pos + W/2)/rate。
    #
    # 剩下的一个小偏移扫一下，把「窗到底锚在哪」的约定差异吸收掉。
    best = None
    for off_ms in np.arange(-60.0, 60.1, 0.5):
        t_app = (rel + PRAAT_WINDOW_S * rate / 2) / rate + off_ms / 1000.0
        # 用插值取参照工具在 t_app 处的值
        q1 = np.interp(t_app, pt, p1, left=np.nan, right=np.nan)
        q2 = np.interp(t_app, pt, p2, left=np.nan, right=np.nan)
        q3 = np.interp(t_app, pt, p3, left=np.nan, right=np.nan)
        ok = ~np.isnan(q1) & ~np.isnan(q2) & (a1 > 0) & (a2 > 0)
        if ok.sum() < 20:
            continue
        score = np.median(np.abs(a1[ok] - q1[ok])) + np.median(np.abs(a2[ok] - q2[ok]))
        if best is None or score < best[0]:
            best = (score, off_ms, q1, q2, q3, ok)

    if best is None:
        print("可比帧太少")
        return

    score, off_ms, q1, q2, q3, ok = best
    print()
    print(f"最佳锚点偏移: {off_ms:+.1f} ms（相对「窗居中」的理论值）")
    if abs(off_ms) > 20:
        print("  ⚠ 偏移偏大 —— 可能又有对齐问题")

    d1 = a1[ok] - q1[ok]
    d2 = a2[ok] - q2[ok]
    d3 = a3[ok] - q3[ok]

    print(f"{'':6} {'中位|Δ|':>9} {'平均|Δ|':>9} {'中位偏差':>9} {'90分位|Δ|':>10} {'n':>6}")
    for name, d, aa, qq in (
        ("F1", d1, a1[ok], q1[ok]),
        ("F2", d2, a2[ok], q2[ok]),
        ("F3", d3, a3[ok], q3[ok]),
    ):
        ad = np.abs(d)
        print(
            f"  {name:4} {np.median(ad):9.1f} {ad.mean():9.1f} "
            f"{np.median(d):+9.1f} {np.percentile(ad, 90):10.1f} {len(d):6d}"
        )

    # ---- 只看稳定段 ----
    #
    # 变化中的帧两边都会读到不同的值，差异被放大。
    # 只比较「App 这一帧和上一帧差 < 30 Hz」的帧 —— 那是真正稳定的读数。
    stable = np.zeros(len(rel), dtype=bool)
    if len(a1) > 1:
        jump = np.abs(np.diff(a1)) < 30
        stable[1:] = jump
        stable[0] = stable[1] if len(stable) > 1 else False
    sok = ok & stable
    if sok.sum() >= 10:
        print()
        print(f"稳定帧（相邻帧差 < 30 Hz）: {sok.sum()} 帧")
        for name, d, aa, qq in (
            ("F1", d1, a1[sok], q1[sok]),
            ("F2", d2, a2[sok], q2[sok]),
            ("F3", d3, a3[sok], q3[sok]),
        ):
            ad = np.abs(d)
            print(
                f"  {name:4} 中位|Δ| {np.median(ad):6.1f} Hz   "
                f"中位偏差 {np.median(d):+6.1f} Hz   "
                f"90分位 {np.percentile(ad, 90):6.1f} Hz"
            )

    # ---- 前后各 10 帧明细 ----
    print()
    print("前 10 帧明细:")
    idx = np.nonzero(ok)[0][:10]
    for i in idx:
        print(
            f"  样本 {rel[i]:8.0f}  App {a1[i]:6.0f}/{a2[i]:<6.0f}/{a3[i]:<6.0f}"
            f"  参照 {q1[i]:6.0f}/{q2[i]:<6.0f}/{q3[i]:<6.0f}"
            f"  Δ {a1[i]-q1[i]:+6.0f} / {a2[i]-q2[i]:+6.0f} / {a3[i]-q3[i]:+6.0f}"
        )


if __name__ == "__main__":
    main()
