#!/usr/bin/env bash
#
# 从**实体 iPhone**上抓 App Store 截图。
#
# ## 为什么不用模拟器
#
# App Store 的截图必须展示**真实运行**的 App（Guideline 2.3.3）。
# 模拟器截图有两个问题：界面和真机不一致（还有模拟器边框），
# 而且**麦克风没有真实输入** —— 曲线永远是平的，截图就没有说服力。
#
# 本机 iPhone 15 Pro Max 的原生分辨率是 **1290 × 2796**（6.7"），
# 正好是 App Store Connect 接受的尺寸之一。
#
# ## 用法
#
#     # 连着手机，把 App 打开到想拍的那一屏，然后：
#     ./scripts/capture-asc-screenshots.sh            # 连续拍，按 Ctrl-C 停
#     ./scripts/capture-asc-screenshots.sh --count 5  # 连拍 5 张
#     ./scripts/capture-asc-screenshots.sh --interval 3
#
# 拍完的照片在 `apps/ios/build/screenshots/device-YYYYMMDD-HHMMSS-NN.png`。
#
# ## 建议的拍法（和 docs/review/screen-recording-script.md 一致）
#
# 1. 主界面（开始监听 + 哼出音高，曲线在动）
# 2. 插上耳机后的返听（顶部芯片显示耳机名）
# 3. 设置面板（主题 / 返听音量 / 频率范围 / 回放窗口）
# 4. 回放中（按钮变成「■ 停止」，曲线跟着回放走）
#
# 每张之间留几秒，操作完再拍 —— 脚本会按 --interval 定时拍，
# 你只要在两次拍之间切换界面就行。

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$REPO_ROOT/apps/ios/build/screenshots"
UDID=""
COUNT=0
INTERVAL=4

die() { echo "错误：$*" >&2; exit 1; }
note() { echo "▸ $*"; }

while [ $# -gt 0 ]; do
    case "$1" in
        --udid) UDID="${2:?--udid 需要一个值}"; shift 2 ;;
        --count) COUNT="${2:?--count 需要一个值}"; shift 2 ;;
        --interval) INTERVAL="${2:?--interval 需要一个值}"; shift 2 ;;
        -h|--help) sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//; $d'; exit 0 ;;
        *) die "不认识的参数：$1（--help 看用法）" ;;
    esac
done

command -v xcrun >/dev/null || die "找不到 xcrun"

# ---- 找手机 ----
if [ -z "$UDID" ]; then
    UDID="$(xcrun devicectl list devices --json-output - 2>/dev/null | python3 -c '
import json,sys
d=json.load(sys.stdin)
for dev in d.get("result",{}).get("devices",[]):
    hw=dev.get("properties",{}).get("hardware",{})
    if hw.get("reality")=="physical":
        print(hw.get("udid")); break
')"
fi
[ -n "$UDID" ] || die "没找到实体设备 —— 用 --udid 指定，或先用数据线连上手机并点「信任此电脑」"

mkdir -p "$OUT_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
note "设备 $UDID → $OUT_DIR（device-${STAMP}-NN.png）"
note "每 $INTERVAL 秒拍一张；把 App 切到要拍的那一屏再等下一次"

i=1
trap 'echo; note "拍到 $((i-1)) 张"; exit 0' INT TERM
while [ "$COUNT" -eq 0 ] || [ "$i" -le "$COUNT" ]; do
    FILE="$OUT_DIR/device-${STAMP}-$(printf '%02d' "$i").png"
    if xcrun devicectl device capture screenshot --device "$UDID" --destination "$FILE" >/dev/null 2>&1; then
        note "第 $((i)) 张 → $(basename "$FILE")"
    else
        die "截图失败（手机锁屏了？屏幕会拍成全黑）"
    fi
    i=$((i+1))
    [ "$COUNT" -ne 0 ] && [ "$i" -gt "$COUNT" ] && break
    sleep "$INTERVAL"
done
