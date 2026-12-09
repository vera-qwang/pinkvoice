#!/usr/bin/env bash
# 持续抓取诊断导出（每 2.5 秒一次），配合钢琴实测用。
# 用法：bash tools/capture_dumps.sh <包名> <输出目录> <轮数>
set -u
PKG="${1:-com.vera.pinkvoice.ai}"
OUT="${2:-/tmp/dumps}"
N="${3:-12}"
ADB="$HOME/Library/Android/sdk/platform-tools/adb"
ACTION="$PKG.DUMP_AUDIO"
mkdir -p "$OUT"
for i in $(seq 1 "$N"); do
    "$ADB" logcat -c 2>/dev/null
    "$ADB" shell am broadcast -a "$ACTION" >/dev/null 2>&1
    sleep 2
    LINE=$("$ADB" logcat -d 2>/dev/null | grep -o "DUMP /data.*\.wav" | tail -1)
    if [ -n "$LINE" ]; then
        PATH_IN="${LINE#DUMP }"
        "$ADB" exec-out run-as "$PKG" cat "$PATH_IN" > "$OUT/dump_$i.wav" 2>/dev/null
        echo "[$i] $PATH_IN -> $OUT/dump_$i.wav ($(stat -f%z "$OUT/dump_$i.wav" 2>/dev/null) bytes)"
    else
        echo "[$i] 没有拿到 dump"
    fi
    sleep 0.5
done
