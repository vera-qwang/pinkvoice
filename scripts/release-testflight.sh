#!/usr/bin/env bash
#
# 本地发布到 TestFlight：生成工程 → 归档 → 导出 → 上传。
#
# ## 用法
#
# 最简单的一条命令（**不需要 API 密钥**，用 Xcode 的登录态上传）：
#
#     ./scripts/release-testflight.sh
#
# 想指定团队，或者要用 altool 传（CI 才需要那种）：
#
#     ./scripts/release-testflight.sh --team XXXXXXXXXX \
#         --api-key-id ABC1234567 \
#         --api-issuer 69a6de70-xxxx-xxxx-xxxx-xxxxxxxxxxxx \
#         --api-key-file ~/Downloads/AuthKey_ABC1234567.p8
#
# ## 为什么要有这个脚本
#
# 仓库里已经有 GitHub Actions 那条路（.github/workflows/ios.yml 的
# testflight job）。但那条路要 9 个 GitHub Secrets，而且**仓库是公开的**
# —— 签名材料放在公开仓库的 Secrets 里，总归不如留在本机安心。
#
# 这个脚本是本机那条路：所有私钥只在这台机器上，不进任何服务器。
#
# ## 需要准备什么
#
# 1. **Xcode 里登录你的 Apple ID**（唯一真正必须的一步）
#    Xcode → Settings → Accounts → ＋ → Apple ID。
#
#    登录之后，Xcode 会自己把缺的东西补齐：
#    - 「Apple Distribution」证书
#    - com.vera.pinkvoice 的 App Store 描述文件
#    - 上传用的 App Store Connect 会话
#
#    脚本带了 `-allowProvisioningUpdates`，所以不用手动去门户建这些。
#
# 2. **App Store Connect 里要有这个 App 的记录**
#    否则上传会被拒：`No suitable application record found`。
#
# 3. **App Store Connect API 密钥**（可选）
#    只有想用 altool 传（--api-key-id）才需要。
#    App Store Connect → 用户和访问 → 集成 → App Store Connect API →
#    创建密钥（角色选「App Manager」或「Developer」）→ 下载 AuthKey_XXXX.p8
#    **.p8 只下这一次**，页面关掉就再也拿不到了。
#
# 4. **开发者团队 ID**（10 位，可选）
#    Developer 门户 → Membership → Team ID。
#    只登录了一个账号的话可以不给，Xcode 会自己选。
#
# ## build 号
#
# build 号按**版本轨道**走：同一个 marketing version 里递增，
# 换了 marketing version 就从 1 重新开始（Apple 的规则）。
# 所以「每次上传的 build 号必须比上次大」只在**同一条轨道内**成立 ——
# 1.1.0 build 1 可以接着 1.0.1 build 2 传。
#
# 轨道记在 apps/ios/build/.build-track（这个目录在 .gitignore 里，
# 不会进仓库）。想手动指定就加 `--build N`。
#
# ## 只导出不传
#
#     ./scripts/release-testflight.sh --skip-upload
#
# 产出 apps/ios/build/ipa/PinkVoice.ipa，
# 可以用 Transporter.app 或 Xcode Organizer 传。

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IOS_DIR="$REPO_ROOT/apps/ios"
PROJECT_YML="$IOS_DIR/project.yml"
BUILD_DIR="$IOS_DIR/build"

VERSION=""
BUILD_NUMBER=""
TEAM=""
API_KEY_ID=""
API_ISSUER=""
API_KEY_FILE=""
SKIP_UPLOAD=0
BUMP_ONLY=0
REGEN=1

die() {
    echo "错误：$*" >&2
    exit 1
}

# xcbeautify 把 xcodebuild 的天书日志变成人话。
# 没装也不该拦住发布 —— 那就直接看原始输出。
pretty() {
    if command -v xcbeautify >/dev/null 2>&1; then
        xcbeautify
    else
        cat
    fi
}

note() {
    echo
    echo "▸ $*"
}

usage() {
    sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//; $d'
    exit "${1:-0}"
}

# ---------------------------------------------------------------- 参数
while [ $# -gt 0 ]; do
    case "$1" in
        --version)
            VERSION="$2"; shift 2 ;;
        --build)
            BUILD_NUMBER="$2"; shift 2 ;;
        --team)
            TEAM="$2"; shift 2 ;;
        --api-key-id)
            API_KEY_ID="$2"; shift 2 ;;
        --api-issuer)
            API_ISSUER="$2"; shift 2 ;;
        --api-key-file)
            API_KEY_FILE="$2"; shift 2 ;;
        --skip-upload)
            SKIP_UPLOAD=1; shift ;;
        --bump-only)
            BUMP_ONLY=1; shift ;;
        --no-regen)
            REGEN=0; shift ;;
        -h|--help)
            usage 0 ;;
        *)
            echo "未知参数：$1" >&2
            usage 1 ;;
    esac
done

# ---------------------------------------------------------------- 前置检查
[ "$(uname)" = "Darwin" ] || die "这个脚本只能在 macOS 上跑"

command -v xcodebuild >/dev/null || die "没装 Xcode（xcodebuild 找不到）"
command -v xcodegen   >/dev/null || die "没装 XcodeGen（brew install xcodegen）"
command -v plutil    >/dev/null || die "plutil 找不到，macOS 自带的，不该缺"

DEVELOPER_DIR_PATH="$(xcode-select -p)"
[ -d "$DEVELOPER_DIR_PATH" ] || die "xcode-select 没指向有效的 Xcode（xcode-select -p = ${DEVELOPER_DIR_PATH}）"

note "Xcode：$(xcodebuild -version | head -1)（${DEVELOPER_DIR_PATH}）"

# 把 project.yml 里的 CURRENT_PROJECT_VERSION 改成给定值。
#
# 为什么要改文件而不是记在别处：Xcode 界面里归档时用的就是这个值，
# 脚本和界面必须看到同一个 build 号。
bump_build_number() {
    local new="$1"
    # macOS 自带的 sed 要 `-i ''`（空参数），而且只认 POSIX 的
    # [[:space:]] —— 不认 GNU 的 \s。用 \s 会**静默地什么都不改**，
    # 看起来成功了，其实 build 号没动。
    sed -i '' -E "s|^([[:space:]]*)CURRENT_PROJECT_VERSION:[[:space:]]*.*$|\1CURRENT_PROJECT_VERSION: \"$new\"|" \
        "$PROJECT_YML"
}

# ---- build 号按「版本轨道」走 ----------------------------------------
#
# Apple 的规则：CFBundleVersion 在**同一个 CFBundleShortVersionString 内**
# 必须递增；换了 marketing version 就可以从 1 重新开始
# （但同一个号在同一轨道里传两次会被拒收）。
#
# 所以「下一个 build 号」取决于当前这个号属于哪条轨道：
# - 同一条轨道 → +1
# - 换了 marketing version → 1
#
# 轨道记在 apps/ios/build/.build-track（gitignore 里的状态文件），
# 内容是「当前 build 号对应的 marketing version」。
# 状态文件丢了也不慌：回退成 project.yml 里的版本，
# 于是下一个号 = 当前号 + 1 —— 宁可跳号，也不能撞号。
TRACK_FILE="$BUILD_DIR/.build-track"

current_track() {
    if [ -f "$TRACK_FILE" ]; then
        cat "$TRACK_FILE"
    else
        grep -E '^\s*MARKETING_VERSION:' "$PROJECT_YML" \
            | head -1 | sed -E 's/.*"([^"]*)".*/\1/'
    fi
}

remember_track() {
    mkdir -p "$BUILD_DIR"
    printf '%s' "$1" > "$TRACK_FILE"
}

# 下一个 build 号（同轨道 +1，换轨道 → 1）。
next_build_number() {
    local marketing="$1"
    if [ "$(current_track)" != "$marketing" ]; then
        echo 1
    else
        echo $((BUILD_NUMBER + 1))
    fi
}

# ---------------------------------------------------------------- 版本号
if [ -z "$VERSION" ]; then
    # 从 project.yml 里读 MARKETING_VERSION —— 它是工程定义的唯一真相。
    VERSION="$(grep -E '^\s*MARKETING_VERSION:' "$PROJECT_YML" \
        | head -1 | sed -E 's/.*"([^"]*)".*/\1/')"
fi
[ -n "$VERSION" ] || die "读不出版本号，手动用 --version 指定"

if [ -z "$BUILD_NUMBER" ]; then
    # build 号的唯一真相是 project.yml 的 CURRENT_PROJECT_VERSION ——
    # Xcode 界面里归档用的也是它。两条路（脚本 / Xcode 界面）必须用同一个数，
    # 否则第二次上传会因为「build 号没变」被 App Store Connect 拒收。
    BUILD_NUMBER="$(grep -E '^\s*CURRENT_PROJECT_VERSION:' "$PROJECT_YML" \
        | head -1 | sed -E 's/.*"([^"]*)".*/\1/')"
fi
[[ "$BUILD_NUMBER" =~ ^[0-9]+$ ]] || die "build 号必须是数字：$BUILD_NUMBER"

# 传 --bump-only 就只把 build 号 +1 —— 给「在 Xcode 界面里归档」那条路用：
# 先 bump，再在 Xcode 里 Product → Archive。
if [ "$BUMP_ONLY" = "1" ]; then
    NEXT_BUILD="$(next_build_number "$VERSION")"
    bump_build_number "$NEXT_BUILD"
    remember_track "$VERSION"
    # 注意 ${...} 的花括号：$NEXT_BUILD 后面紧跟全角括号时，
    # bash 会把多字节字符算进变量名（然后报 unbound variable）。
    note "build 号已改成 ${NEXT_BUILD}（project.yml 的 CURRENT_PROJECT_VERSION）"
    exit 0
fi

# ---------------------------------------------------------------- 团队 ID
#
# 可以不传 —— 机器上只登录了一个 Apple ID 时，Xcode 的自动签名会自己
# 选那个团队（相当于在 Xcode 界面里选 Team）。
#
# 传了更保险：多账号、或者想确认用的就是哪个团队时，显式指定。
if [ -z "$TEAM" ]; then
    TEAM="$(grep -E '^\s*DEVELOPMENT_TEAM:' "$PROJECT_YML" \
        | head -1 | sed -E 's/.*"([^"]*)".*/\1/')"
fi
if [ -z "$TEAM" ]; then
    TEAM="${DEVELOPMENT_TEAM:-}"
fi
if [ -n "$TEAM" ]; then
    note "开发者团队：$TEAM"
    # 数组而不是 `${TEAM:+...}` —— 后者会在展开时把引号变成字面量。
    TEAM_ARGS=("DEVELOPMENT_TEAM=$TEAM")
else
    note "没指定团队，交给 Xcode 自动签名选（机器上只登录了一个账号才行）"
    # bash 3.2（macOS 自带）在 `set -u` 下展开空数组会报 unbound variable，
    # 所以用 `${arr[@]+"${arr[@]}"}` 这个写法：空的时候什么都不展开。
    TEAM_ARGS=()
fi

# ---------------------------------------------------------------- 生成工程
if [ "$REGEN" = "1" ]; then
    note "生成 Xcode 工程（xcodegen）"
    (cd "$IOS_DIR" && xcodegen generate)
fi

mkdir -p "$BUILD_DIR"

# ---------------------------------------------------------------- 归档
note "归档：$VERSION ($BUILD_NUMBER) → team $TEAM"
note "（这一步会把 Kotlin/Native 的 framework 也编出来，要几分钟）"

ARCHIVE_PATH="$BUILD_DIR/PinkVoice.xcarchive"
rm -rf "$ARCHIVE_PATH"

# DerivedData 放仓库里，不放 ~/Library/Developer/Xcode/DerivedData。
# 两个原因：家目录有时候不可写（容器、CI），而且这个 App 的构建产物
# （Kotlin framework 尤其大）留在仓库里好清理 —— apps/ios/build/ 在
# .gitignore 里。
#
# ---- 归档**不签名**（CODE_SIGNING_ALLOWED=NO）----
#
# 这是 Xcode 15 之后的关键变化，也是「上架为什么要先归档」的老办法
# 在 CLI 上跑不通的原因：
#
# 自动签名 + `xcodebuild archive` → Xcode 判定这是**开发**用途 →
# 去建**开发用**描述文件 → 那玩意儿必须绑设备 → 你没注册设备就报：
#
#   error: Your team has no devices from which to generate a
#          provisioning profile.
#
# 手动把 CODE_SIGN_IDENTITY 改成 Apple Distribution 也不行，会撞上：
#
#   error: ... is automatically signed for development, but a conflicting
#          code signing identity Apple Distribution has been manually specified.
#
# 正解（CI 的标准做法）：**归档不签名，签名放到导出那一步做**。
# 导出时 method = app-store-connect + signingStyle = automatic，
# Xcode 才会去建 **App Store 描述文件** —— 那类**不含设备列表**，
# 所以上架本来就不需要注册设备。
#
# 顺带的好处：归档阶段一个证书都不动，不会「每跑一次 CI 就多建一张
# 证书」，把账号的证书额度耗光（那会报 "maximum number of certificates"）。
xcodebuild archive \
    -project "$IOS_DIR/PinkVoice.xcodeproj" \
    -scheme PinkVoice \
    -configuration Release \
    -destination 'generic/platform=iOS' \
    -archivePath "$ARCHIVE_PATH" \
    -derivedDataPath "$BUILD_DIR/DerivedData" \
    MARKETING_VERSION="$VERSION" \
    CURRENT_PROJECT_VERSION="$BUILD_NUMBER" \
    ${TEAM_ARGS[@]+"${TEAM_ARGS[@]}"} \
    CODE_SIGNING_ALLOWED=NO \
    | pretty || {
        echo >&2
        echo "归档失败。最常见的原因：" >&2
        echo "  1. 代码编译不过（看上面第一条 error）" >&2
        echo "  2. Gradle 那步挂了（Kotlin 共享核心编不出来）" >&2
        exit 1
    }

# ---------------------------------------------------------------- 导出
#
# 两条路：
#
# A. **Xcode 直接上传**（默认）—— 导出选项里 destination = upload，
#    Xcode 用登录的 Apple ID 把构建传到 App Store Connect。
#    **不需要 API 密钥**，也不需要 altool。
#
# B. **导出 ipa 再用 altool 传** —— 给 --api-key-id 的时候走这条。
#    好处是能手动控制 build 号，也能在 CI 里跑（CI 没有登录态）。
EXPORT_DIR="$BUILD_DIR/ipa"
rm -rf "$EXPORT_DIR"
mkdir -p "$EXPORT_DIR"

# 导出的选项用仓库里那份（method = app-store-connect）。
# 如果这台机器有多个团队，得指明用哪个 —— 那就在临时副本里加 teamID。
EXPORT_PLIST="$EXPORT_DIR/ExportOptions.plist"
cp "$IOS_DIR/ExportOptions.plist" "$EXPORT_PLIST"
if [ -n "$TEAM" ] && ! /usr/libexec/PlistBuddy -c "Print :teamID" "$EXPORT_PLIST" >/dev/null 2>&1; then
    /usr/libexec/PlistBuddy -c "Add :teamID string $TEAM" "$EXPORT_PLIST" >/dev/null
fi

if [ "$SKIP_UPLOAD" = "1" ] || [ -n "$API_KEY_ID" ]; then
    if [ -n "$API_KEY_ID" ]; then
        note "导出 ipa（之后用 altool 上传）"
    else
        note "导出 ipa（--skip-upload，不上传）"
    fi

    xcodebuild -exportArchive \
        -archivePath "$ARCHIVE_PATH" \
        -exportOptionsPlist "$EXPORT_PLIST" \
        -exportPath "$EXPORT_DIR" \
        -allowProvisioningUpdates \
        | pretty || {
            echo >&2
            echo "导出失败。多半是签名材料的问题：" >&2
            echo "  · 「No Team Found in Archive」→ 团队 ID 没传进去" >&2
            echo "  · 「No signing certificate」→ 没有 Distribution 证书" >&2
            echo "  · 打开 apps/ios/PinkVoice.xcodeproj → Signing & Capabilities，" >&2
            echo "    勾「Automatically manage signing」并选 Team，Xcode 会自动补齐" >&2
            exit 1
        }

    IPA="$(find "$EXPORT_DIR" -maxdepth 1 -name '*.ipa' | head -1)"
    [ -n "$IPA" ] || die "导出目录里没有 ipa：$EXPORT_DIR"

    note "产出：${IPA#$REPO_ROOT/}"
    echo "  版本 ${VERSION}，build $BUILD_NUMBER"

    # build 号 +1，写回 project.yml —— 下次上传才不会撞号。
    # 刚传上去的那个号已经被占用了 —— 下一个只能是 +1。
    # （「换版本就从 1 重开」只适用于 --bump-only：那时尚未上传。）
    bump_build_number $((BUILD_NUMBER + 1))
    remember_track "$VERSION"
else
    note "导出并上传到 App Store Connect（用 Xcode 的登录态，不需要 API 密钥）"

    # destination = upload：Xcode 传完直接走 App Store Connect，
    # 不在本地留 ipa。
    /usr/libexec/PlistBuddy -c "Add :destination string upload" "$EXPORT_PLIST" >/dev/null

    xcodebuild -exportArchive \
        -archivePath "$ARCHIVE_PATH" \
        -exportOptionsPlist "$EXPORT_PLIST" \
        -allowProvisioningUpdates \
        | pretty || {
            echo >&2
            echo "上传失败。按可能性排：" >&2
            echo "  1. 账号在 App Store Connect 里没有权限角色" >&2
            echo "     （要 App Manager / Developer / Account Holder，个人账号默认有）" >&2
            echo "  2. App Store Connect 里还没建 com.vera.pinkvoice 这个 App 记录" >&2
            echo "  3. 构建的版本号比 App Store Connect 上已有的低" >&2
            echo "     （App 的版本是 0.2.2，构建也必须是 0.2.2 或更高）" >&2
            exit 1
        }

    # build 号 +1，写回 project.yml —— 下次上传才不会撞号。
    # 刚传上去的那个号已经被占用了 —— 下一个只能是 +1。
    # （「换版本就从 1 重开」只适用于 --bump-only：那时尚未上传。）
    bump_build_number $((BUILD_NUMBER + 1))
    remember_track "$VERSION"

    note "上传完成。接下来："
    echo "  1. 打开 App Store Connect → 我的 App → PinkVoice → TestFlight"
    echo "     构建处理要几分钟（有时候更久）"
    echo "  2. 看有没有「Missing Compliance」—— Info.plist 里已经写了"
    echo "     ITSAppUsesNonExemptEncryption = false，正常不会出现"
    echo "  3. 手机上装 TestFlight App，接受邀请，就能看到 PinkVoice"
    exit 0
fi

# ---------------------------------------------------------------- 上传
if [ "$SKIP_UPLOAD" = "1" ]; then
    note "跳过上传（--skip-upload）"
    note "手动上传二选一："
    echo "  · Xcode Organizer：打开 Xcode → Window → Organizer → 选归档 → Distribute App"
    echo "  · Transporter.app：拖 ipa 进去，用你的 Apple ID 登录"
    exit 0
fi

[ -n "$API_KEY_ID" ]   || die "要上传就得有 API 密钥的 Key ID（--api-key-id）"
[ -n "$API_ISSUER" ]   || die "要上传就得有 Issuer ID（--api-issuer）"

if [ -n "$API_KEY_FILE" ]; then
    [ -f "$API_KEY_FILE" ] || die "找不到密钥文件：$API_KEY_FILE"
    # altool 会在这些地方找 AuthKey_<KEYID>.p8（xcrun altool --help 里列的）。
    # ~/.private_keys 是官方文档给的那个位置。
    KEY_DIR="$HOME/.private_keys"
    mkdir -p "$KEY_DIR"
    cp "$API_KEY_FILE" "$KEY_DIR/AuthKey_$API_KEY_ID.p8"
    chmod 600 "$KEY_DIR/AuthKey_$API_KEY_ID.p8"
fi

note "上传到 App Store Connect"
xcrun altool --upload-app \
    -f "$IPA" \
    -t ios \
    --apiKey "$API_KEY_ID" \
    --apiIssuer "$API_ISSUER" \
    --verbose || {
        echo >&2
        echo "上传失败。常见原因：" >&2
        echo "  · 密钥文件不在 altool 找得到的地方" >&2
        echo "    （用 --api-key-file 指定；或者放到 ~/.private_keys/AuthKey_$API_KEY_ID.p8）" >&2
        echo "  · Key ID / Issuer ID 对不上" >&2
        echo "  · build 号比上次小 —— 同一个 build 号传第二次会被拒收" >&2
        exit 1
    }

# 刚传上去的那个号已经被占用了 —— 下一个只能是 +1。
# （「换版本就从 1 重开」只适用于 --bump-only：那时尚未上传。）
bump_build_number $((BUILD_NUMBER + 1))
remember_track "$VERSION"

note "上传完成。接下来："
echo "  1. 打开 App Store Connect → 我的 App → PinkVoice → TestFlight"
echo "     构建处理要几分钟（有时候更久）"
echo "  2. 还没加测试员的话：App Store Connect → 用户和访问 → 内部测试员"
echo "     加自己（需要 App Manager 或 Developer 角色）"
echo "  3. 手机上装 TestFlight App，接受邀请，就能看到 PinkVoice"
echo "  4. 内部测试不需要审核就能用；外部分发才要过 Beta App Review"
