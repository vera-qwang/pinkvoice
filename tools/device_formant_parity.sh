#!/usr/bin/env bash
# 真机端到端对照：App 的显示值 vs 参照工具对同一段音频的分析。
#
# 用法：tools/device_formant_parity.sh [秒数]
#
# 步骤：
#   1. 启动 App → 进 F1/F2 页 → 开始监听
#   2. 录 N 秒（期间用户说话）
#   3. dump 出 App 的**分析域（11 kHz）**音频
#   4. 用参照工具分析**同一段**音频
#   5. 按墙钟时间对齐，逐帧比较
#
# 前提：手机开着「无线调试」，且已用 adb connect 连上。
set -euo pipefail

SECS="${1:-25}"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUT:-/tmp/pv_parity}"
mkdir -p "$OUT"

# ---- 找设备 ----
SERIAL="$($ADB devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
if [ -z "$SERIAL" ]; then
    echo "找不到设备。先跑：adb devices" >&2
    exit 1
fi
echo "设备: $SERIAL"

# ---- 启动 ----
$ADB -s "$SERIAL" shell am force-stop com.vera.pinkvoice
$ADB -s "$SERIAL" logcat -c
$ADB -s "$SERIAL" shell am start -n com.vera.pinkvoice/.MainActivity >/dev/null
sleep 6
$ADB -s "$SERIAL" shell input tap 1064 2936   # F1/F2 标签
sleep 2
$ADB -s "$SERIAL" shell input tap 751 2695    # 开始监听
sleep 2

# ---- 录制 ----
$ADB -s "$SERIAL" logcat -v time > "$OUT/app.log" 2>&1 &
LOGPID=$!
echo "录 $SECS 秒 —— 请对着手机说话（手机离嘴 15–20 cm，连续发元音拖长）"
sleep "$SECS"
$ADB -s "$SERIAL" shell am broadcast -a com.vera.pinkvoice.DUMP_AUDIO >/dev/null
sleep 3
kill $LOGPID 2>/dev/null || true

DUMP="$($ADB -s "$SERIAL" logcat -d -s PinkVoiceDiag:* 2>&1 \
        | grep -oE 'DUMP [^ ]+' | tail -1 | cut -d' ' -f2 || true)"
if [ -z "$DUMP" ]; then
    echo "没有拿到 dump" >&2
    echo "（App 是不是崩了？）" >&2
    $ADB -s "$SERIAL" logcat -d 2>&1 | grep -A 12 "FATAL EXCEPTION" | tail -14 >&2 || true
    exit 1
fi

# dump 落在**应用私有目录**（/data/data/<包名>/files/diagnostics）——
# 外部存储在 Android 10 及以下别的 App 拿存储权限就能读，
# 麦克风音频不能放在那里。
#
# 私有目录 `adb pull` 拉不了（没有 root），
# debug 包可以用 `run-as` 以 App 的身份读出来。
PKG="com.vera.pinkvoice"
pull_internal() {
    # $1 = 设备上的绝对路径，$2 = 本地目标路径
    $ADB -s "$SERIAL" exec-out run-as "$PKG" cat "$1" > "$2"
}
pull_internal "$DUMP" "$OUT/app.wav"
if [ ! -s "$OUT/app.wav" ]; then
    echo "拉不到 dump 文件（路径 $DUMP）" >&2
    echo "（debug 包才允许 run-as；release 包没有这个广播）" >&2
    exit 1
fi
echo "音频: $OUT/app.wav"

# 原始逐帧读数（带样本位置）
FRAMES="$OUT/frames.csv"
DUMP_CSV="${DUMP%.wav}-frames.csv"
pull_internal "$DUMP_CSV" "$FRAMES"
if [ ! -s "$FRAMES" ]; then
    echo "没有原始帧 CSV" >&2
    exit 1
fi
echo "原始帧: $FRAMES"

# ---- 参照工具 ----
#
# 分析的是 App 的**分析域**信号（11 kHz）——
# 共振峰分析跑在这一层，给参照工具同一段样本才能比出算法本身的差。
#
# 参数和 App 对齐：
#   0       时间步长（0 = 不降采样）
#   5       共振峰个数（→ LPC 阶数 10，和 App 一致）
#   5500    最高频率（11 kHz 的奈奎斯特频率）
#   0.025   窗长 —— **这是半窗长**，实际是 50 ms（和 App 的 50 ms 高斯窗一致）
#   50      预加重（Hz）
PRAAT="${PRAAT:-/Applications/Praat.app/Contents/MacOS/Praat}"
cat > "$OUT/analyze.praat" <<PRAAT
Read from file: "$OUT/app.wav"
To Formant (burg): 0, 5, 5500, 0.025, 50
Rename: "f"
writeFileLine: "$OUT/praat.txt", "T F1 F2 F3"
t = 0
while t < 30.0
    f1 = Get value at time: 1, t, "Hertz", "linear"
    f2 = Get value at time: 2, t, "Hertz", "linear"
    f3 = Get value at time: 3, t, "Hertz", "linear"
    if f1 = undefined
        f1 = 0
    endif
    if f2 = undefined
        f2 = 0
    endif
    if f3 = undefined
        f3 = 0
    endif
    appendFileLine: "$OUT/praat.txt", fixed\$(t,6), " ", fixed\$(f1,2), " ", fixed\$(f2,2), " ", fixed\$(f3,2)
    t = t + 0.005
endwhile
PRAAT
"$PRAAT" --hide-picture --no-pref-files --run "$OUT/analyze.praat" >/dev/null 2>&1
echo "参照工具输出: $OUT/praat.txt"

# ---- 对照 ----
/usr/bin/python3 "$HERE/tools/compare_device_parity.py" \
    "$FRAMES" "$OUT/praat.txt" "$OUT/app.wav"
