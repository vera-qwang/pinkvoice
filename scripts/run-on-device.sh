#!/usr/bin/env bash
#
# 把 PinkVoice 装到**实体 iPhone** 上并带日志启动。
#
# ## 用法
#
#     ./scripts/run-on-device.sh              # 自动找到那台手机：构建 → 安装 → 启动
#     ./scripts/run-on-device.sh --udid 00008110-000...
#     ./scripts/run-on-device.sh --build-only # 只编，不装
#     ./scripts/run-on-device.sh --no-launch  # 装完不启动
#     ./scripts/run-on-device.sh --screenshot build/shot.png   # 顺手截个图
#     ./scripts/run-on-device.sh --console                     # 启动并接管日志（Ctrl-C 结束）
#
# ## 手机要先「被 Mac 认识」
#
# 1. 用**数据线**连上 Mac（充电线不认），手机上点「信任此电脑」；
# 2. 打开「设置 → 隐私与安全性 → 开发者模式」（iOS 16+ 必须开），
#    开启后按提示重启手机；
# 3. 确认：
#
#        xcrun devicectl list devices
#
#    看到你的手机，且 Reality 一列是 `physical`（不是 `simulated`）就行。
#
# 想无线调试：手机和 Mac 连同一个 Wi-Fi，手机上开
# 「设置 → 开发者 → 无线调试」，然后
#
#        xcrun devicectl manage pair --device <udid>
#
# ## 签名（实测结论，2026-12-13）
#
# 工程里 `DEVELOPMENT_TEAM` 是付费团队 BVCK897FW3（见 apps/ios/project.yml）。
#
# **自动签名不依赖 Xcode 的 Apple ID 登录态** ——
# 只要本机已经有这两样，`xcodebuild -allowProvisioningUpdates` 就能签完：
#
#   1. 带设备列表的开发描述文件
#      （~/Library/Developer/Xcode/UserData/Provisioning Profiles/）
#   2. 与之配对的开发证书（钥匙串里，带私钥）
#
# 实测：Xcode 的账号列表**为空**（`No Accounts` 那个报错还在）时，
# 只要上面两样在，构建和安装照样成功 ——
# 它只是去本地找这两个东西，不需要联网问 Apple 要账号。
#
# 所以**第一次**怎么把这两样弄出来：在 Xcode 里对真机跑一次 ⌘R
# （Xcode 会注册设备、生成描述文件、签证书，这一下需要登录 Apple ID）。
# 之后命令行就永久可用了。
#
# ⚠️ 如果报 `No Accounts` 且本机也没有开发描述文件 ——
# 那就是从没在 Xcode 里跑过真机。先按上面那步做一次。
#
# ## 跟模拟器版本的区别
#
# 模拟器跑的是 `Debug-iphonesimulator`（arm64/x64），真机跑的是
# `Debug-iphoneos`（arm64）—— **Kotlin 共享核心要重新编一遍**
# （`embedAndSignAppleFrameworkForXcode` 按 SDK 名选产物）。
# 这一步脚本已经包在 Xcode 的构建阶段里了，不用管。

# ## 签名：两种模式
#
# **automatic**（默认，账号正常时用）：`-allowProvisioningUpdates`，
# Xcode 自动注册设备 + 生成描述文件 + 选证书。需要 Xcode 里有可用的
# Apple ID 登录态。
#
# **manual**（账号坏了也能用）：本机已经有
#   - 开发证书（钥匙串里的 `Apple Development`）
#   - 带设备列表的开发描述文件
#   　　　　（`~/Library/Developer/Xcode/UserData/Provisioning Profiles/`）
# 时，直接指定用哪张证书、哪个描述文件签名，**完全不碰 Xcode 账号**。
# 脚本会自动从描述文件里读出证书指纹，去钥匙串里配对。
#
# 签名走 xcodebuild 的自动签名（不依赖 Xcode 账号，见下面「签名」一节）。

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IOS_DIR="$REPO_ROOT/apps/ios"
PROJECT="$IOS_DIR/PinkVoice.xcodeproj"
DERIVED="$IOS_DIR/build/derived-device"
SCHEME="PinkVoice"
BUNDLE_ID="com.vera.pinkvoice"
CONFIG="Debug"
APP_IDENTIFIER="BVCK897FW3.com.vera.pinkvoice"

UDID=""
DEVICE_NAME=""
TEAM=""
DO_BUILD=1
DO_INSTALL=1
DO_LAUNCH=1
DO_SCREENSHOT=0
WAIT_CONSOLE=0
SCREENSHOT_PATH="$REPO_ROOT/build/device-screenshot.png"
CLEAN=0
REGEN=0

die() {
    echo "错误：$*" >&2
    exit 1
}

note() {
    echo
    echo "▸ $*"
}

usage() {
    sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//; $d'
    exit "${1:-0}"
}

pretty() {
    if command -v xcbeautify >/dev/null 2>&1; then
        xcbeautify
    else
        cat
    fi
}

# ---------------------------------------------------------------- 参数
while [ $# -gt 0 ]; do
    case "$1" in
        --udid) UDID="${2:?--udid 需要一个值}"; shift 2 ;;
        --name) DEVICE_NAME="${2:?--name 需要一个值}"; shift 2 ;;
        --team) TEAM="${2:?--team 需要一个值}"; shift 2 ;;
        --build-only) DO_INSTALL=0; DO_LAUNCH=0; shift ;;
        --no-launch) DO_LAUNCH=0; shift ;;
        --console) WAIT_CONSOLE=1; shift ;;
        --screenshot)
            DO_SCREENSHOT=1
            if [ $# -ge 2 ] && [ "${2#-}" = "$2" ]; then
                SCREENSHOT_PATH="$2"; shift 2
            else
                shift
            fi
            ;;
        --clean) CLEAN=1; shift ;;
        --regen) REGEN=1; shift ;;
        -h|--help) usage 0 ;;
        *) die "不认识的参数：$1（--help 看用法）" ;;
    esac
done

command -v xcodebuild >/dev/null 2>&1 || die "没装 Xcode（xcodebuild 找不到）"

# ---------------------------------------------------------------- 找手机
#
# devicectl 的 JSON 里 `properties.hardware.reality` 是 `simulated` 就是模拟器，
# `physical` 才是真机。`properties.hardware.udid` 就是真机的 UDID。
#
list_devices() {
    xcrun devicectl list devices --json-output - 2>/dev/null | python3 -c '
import json, sys
try:
    data = json.load(sys.stdin)
except Exception:
    sys.exit(0)
for d in data.get("result", {}).get("devices", []):
    p = d.get("properties", {})
    hw = p.get("hardware", {})
    st = p.get("state", {})
    conn = p.get("connection", {})
    print("\t".join([
        hw.get("udid", ""),
        st.get("name", ""),
        hw.get("reality", ""),
        conn.get("state", ""),
        conn.get("pairingState", ""),
        p.get("software", {}).get("osVersionNumber", {}).get("stringValue", ""),
    ]))
'
}

note "查找已连接的设备"
DEVICES="$(list_devices || true)"

if [ -z "$DEVICES" ]; then
    echo "Mac 上没有认识任何设备。" >&2
    echo "  - 插数据线，手机上点「信任此电脑」" >&2
    echo "  - 打开「设置 → 隐私与安全性 → 开发者模式」" >&2
    echo "  - 确认 xcrun devicectl list devices 能看到它" >&2
    exit 1
fi

# 选设备：--udid > --name > 只有一台就用它
if [ -n "$UDID" ]; then
    if ! printf '%s\n' "$DEVICES" | awk -F'\t' -v u="$UDID" '$1==u {found=1} END {exit !found}'; then
        echo "错误：找不到 UDID 为 $UDID 的设备。已知设备：" >&2
        printf '%s\n' "$DEVICES" >&2
        exit 1
    fi
elif [ -n "$DEVICE_NAME" ]; then
    MATCH="$(printf '%s\n' "$DEVICES" | awk -F'\t' -v n="$DEVICE_NAME" '$2==n {print $1; exit}')"
    [ -n "$MATCH" ] || die "找不到名字为 $DEVICE_NAME 的设备。"
    UDID="$MATCH"
else
    PHYSICAL="$(printf '%s\n' "$DEVICES" | awk -F'\t' '$3=="physical" {print $1}')"
    COUNT="$(printf '%s\n' "$PHYSICAL" | grep -c . || true)"
    if [ "$COUNT" -eq 0 ]; then
        die "没找到实体设备（只有模拟器）。把 iPhone 用数据线连上并点「信任此电脑」。"
    elif [ "$COUNT" -gt 1 ]; then
        die "连着好几台设备，用 --udid 指定一台："
        printf '%s\n' "$DEVICES" | awk -F'\t' '$3=="physical"' >&2
    else
        UDID="$PHYSICAL"
    fi
fi

DEVICE_LINE="$(printf '%s\n' "$DEVICES" | awk -F'\t' -v u="$UDID" '$1==u {print; exit}')"
DEVICE_NAME_FOUND="$(printf '%s' "$DEVICE_LINE" | cut -f2)"
OS_VERSION="$(printf '%s' "$DEVICE_LINE" | cut -f6)"
CONN_STATE="$(printf '%s' "$DEVICE_LINE" | cut -f4)"
PAIR_STATE="$(printf '%s' "$DEVICE_LINE" | cut -f5)"

echo "设备：${DEVICE_NAME_FOUND}（${OS_VERSION}，UDID ${UDID}）"
echo "      连接状态 $CONN_STATE / 配对状态 $PAIR_STATE"

# ---------------------------------------------------------------- 工程
if [ "$REGEN" -eq 1 ] || [ ! -d "$PROJECT" ]; then
    command -v xcodegen >/dev/null 2>&1 || die "没装 XcodeGen（brew install xcodegen）"
    note "生成 Xcode 工程（xcodegen generate）"
    (cd "$IOS_DIR" && xcodegen generate)
fi

if [ "$CLEAN" -eq 1 ]; then
    note "清理上次的产物"
    rm -rf "$DERIVED"
fi

# ---------------------------------------------------------------- 签名
#
# 实测（2026-12-13）：**自动签名不依赖 Xcode 的 Apple ID 登录态** ——
# 只要本机已经有
#   - 带设备列表的开发描述文件
#     （~/Library/Developer/Xcode/UserData/Provisioning Profiles/）
#   - 与之配对的开发证书（钥匙串里，带私钥）
# xcodebuild 就能直接签完 —— 因为它只是去本地找这两个东西，
# 不需要联网问 Apple 要账号。
#
# 所以正常流程是「Xcode GUI 里对真机跑一次 ⌘R」生成这两个材料，
# 之后命令行随便跑。
#
# 注意：那份描述文件在 Xcode 里是「Xcode managed」，
# 不能用 CODE_SIGN_STYLE=Manual 指定 —— Xcode 会拒绝
# （"is Xcode managed, but signing settings require a manually managed profile"）。
#
SIGN_ARGS=("-allowProvisioningUpdates")
if [ -n "$TEAM" ]; then
    SIGN_ARGS+=("DEVELOPMENT_TEAM=$TEAM")
fi

# ---------------------------------------------------------------- 构建
if [ "$DO_BUILD" -eq 1 ]; then
    note "构建 $CONFIG 真机包（arm64）"
    (
        cd "$IOS_DIR"
        xcodebuild build \
            -project "$PROJECT" \
            -scheme "$SCHEME" \
            -configuration "$CONFIG" \
            -destination "id=$UDID" \
            -derivedDataPath "$DERIVED" \
            "${SIGN_ARGS[@]}" \
            | pretty
    ) || die "构建失败（上面是 xcodebuild 的输出）"
fi

APP_PATH="$DERIVED/Build/Products/$CONFIG-iphoneos/PinkVoice.app"
[ -d "$APP_PATH" ] || die "找不到构建产物：$APP_PATH"

# ---------------------------------------------------------------- 安装
if [ "$DO_INSTALL" -eq 1 ]; then
    note "安装到手机"
    xcrun devicectl device install app --device "$UDID" "$APP_PATH" \
        || die "安装失败。常见原因：手机没解锁 / 没开开发者模式 / 描述文件没包含这台设备。"
fi

# ---------------------------------------------------------------- 启动
if [ "$DO_LAUNCH" -eq 1 ]; then
    if [ "$WAIT_CONSOLE" -eq 1 ]; then
        note "启动 App 并接管控制台（Ctrl-C 会同时结束 App）"
        echo "  首次启动手机上会弹「麦克风」权限 —— 选「好」，不授权就没法分析。"
        # --console 会**一直等 App 退出**才返回 —— 这是它的设计，不是卡死。
        xcrun devicectl device process launch \
            --device "$UDID" \
            --console \
            --terminate-existing \
            "$BUNDLE_ID"
    else
        note "启动 App"
        xcrun devicectl device process launch \
            --device "$UDID" \
            --terminate-existing \
            "$BUNDLE_ID"
        echo "  日志：./scripts/run-on-device.sh --console   （Ctrl-C 结束）"
        echo "  或在 Xcode 里 Debug → Attach to Process by PID or Name → PinkVoice"
    fi
fi

# ---------------------------------------------------------------- 截图
if [ "$DO_SCREENSHOT" -eq 1 ]; then
    note "截图 → $SCREENSHOT_PATH"
    mkdir -p "$(dirname "$SCREENSHOT_PATH")"
    xcrun devicectl device capture screenshot \
        --device "$UDID" \
        --destination "$SCREENSHOT_PATH"
fi
