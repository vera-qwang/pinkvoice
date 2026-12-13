#!/usr/bin/env bash
#
# 把 iOS 签名材料整理成 GitHub Secrets 需要的格式。
#
# ## 用法
#
#     ./scripts/setup-ios-secrets.sh <证书.p12> <描述文件.mobileprovision> <AuthKey_XXXX.p8>
#
# 输出几段文本，贴到 GitHub 仓库的
# Settings → Secrets and variables → Actions → New repository secret。
#
# ## 要配的 Secrets（一共 7 个）
#
# | Secret | 内容 | 从哪来 |
# |---|---|---|
# | `IOS_CERTIFICATE_P12_BASE64` | 证书的 base64 | 脚本输出 |
# | `IOS_PROVISIONING_PROFILE_BASE64` | 描述文件的 base64 | 脚本输出 |
# | `IOS_CERTIFICATE_PASSWORD` | .p12 的导出密码 | 你导出时设的 |
# | `IOS_KEYCHAIN_PASSWORD` | CI 临时钥匙串的密码 | 随便起一个 |
# | `IOS_DEVELOPMENT_TEAM` | 10 位团队 ID | Developer 门户 → Membership |
# | `IOS_CODE_SIGN_IDENTITY` | 证书名 | 例如 `Apple Distribution: 你的名字 (TEAMID)` |
# | `IOS_PROVISIONING_PROFILE_NAME` | 描述文件的**名字** | 门户 → Profiles 里那条的名字 |
# | `APP_STORE_CONNECT_API_KEY_ID` | API 密钥的 **Key ID** | App Store Connect |
# | `APP_STORE_CONNECT_API_ISSUER_ID` | API 密钥的 **Issuer ID** | App Store Connect |
# | `APP_STORE_CONNECT_API_KEY` | .p8 的**原文**（不是 base64） | 脚本输出 |
#
# ## 描述文件必须是「App Store」类型，而且名字要对
#
# CI 里没有 Xcode 的登录态，**没法自动建描述文件**，只能手动准备：
#
# - 类型要选 **App Store**（不是 Development —— 开发类型必须绑设备）
# - 名字要和 `IOS_PROVISIONING_PROFILE_NAME` 一模一样。
#   门户里起名叫 `PinkVoice` 就填 `PinkVoice`。
#   名字对不上的话导出那步会报「No signing profile」之类的错。
#
# ## 为什么脚本只输出、不上传
#
# 证书是**私钥**。任何能读到它的人都能签你的 App。
#
# 所以：
# - 脚本**不**把文件传去任何地方；
# - 输出的是 base64 文本，你自己粘到 GitHub Secrets（加密存储）；
# - 原始文件由你自己保管，别提交进仓库（`.gitignore` 已经挡了 `*.p12` /
#   `*.mobileprovision` / `AuthKey*.p8`）。
#
# ## 为什么 .p8 是原文而不是 base64
#
# Apple 的 `.p8` 本身就是纯文本（明文 PEM），CI 里直接写成文件用。
#
# ## 关于 `--apiKey` 的一个坑
#
# `xcrun altool --help` 写得很清楚：`--apiKey` 收的是 **Key ID**，
# 不是文件路径。给了路径它会去找 `./private_keys/AuthKey_<路径>.p8`，
# 报一个看不懂的错。所以 CI 里是把 .p8 写到
# `~/private_keys/AuthKey_<KEYID>.p8`，然后 `--apiKey <KEYID>`。

set -euo pipefail

if [ $# -lt 3 ]; then
    echo "用法：$0 <证书.p12> <描述文件.mobileprovision> <AuthKey_XXXX.p8>" >&2
    echo >&2
    echo "三个文件都从 Apple Developer 门户 / App Store Connect 拿：" >&2
    echo "  - 证书：钥匙串里导出的 .p12（私钥 + 证书），类型要 Distribution" >&2
    echo "  - 描述文件：Developer 门户 → Profiles，类型要 App Store" >&2
    echo "  - API 密钥：App Store Connect → 用户和访问 → 集成 → App Store Connect API" >&2
    exit 1
fi

CERT="$1"
PROFILE="$2"
API_KEY_FILE="$3"

for f in "$CERT" "$PROFILE" "$API_KEY_FILE"; do
    if [ ! -f "$f" ]; then
        echo "找不到文件：$f" >&2
        exit 1
    fi
done

echo "════════ IOS_CERTIFICATE_P12_BASE64 ════════"
base64 < "$CERT" | tr -d '\n'
echo
echo

echo "════════ IOS_PROVISIONING_PROFILE_BASE64 ════════"
base64 < "$PROFILE" | tr -d '\n'
echo
echo

echo "════════ APP_STORE_CONNECT_API_KEY（.p8 原文，直接粘）════════"
cat "$API_KEY_FILE"
echo
echo

# 从文件名里猜 Key ID：Apple 下载的 .p8 叫 AuthKey_XXXXXXXXXX.p8
KEY_ID=$(basename "$API_KEY_FILE" | sed -n 's/^AuthKey_\([A-Z0-9]*\)\.p8$/\1/p')
if [ -n "$KEY_ID" ]; then
    echo "════════ APP_STORE_CONNECT_API_KEY_ID（从文件名猜的，核对一下）════════"
    echo "$KEY_ID"
    echo
fi

cat <<'EOF'
════════ 还需要你手动填的三个 ════════

  IOS_DEVELOPMENT_TEAM        10 位团队 ID
                              Developer 门户 → Membership → Team ID
  IOS_CODE_SIGN_IDENTITY      证书名，例如
                              "Apple Distribution: 你的名字 (TEAMID)"
                              在「钥匙串访问」里点开那张证书就能看到
  IOS_PROVISIONING_PROFILE_NAME
                              描述文件的名字，门户 → Profiles 里那条叫什么
                              就填什么（CI 里没法自动建，名字必须对得上）
  IOS_CERTIFICATE_PASSWORD    .p12 的导出密码（导出时你自己设的）
  IOS_KEYCHAIN_PASSWORD       CI 临时钥匙串的密码，随便起一个
  APP_STORE_CONNECT_API_ISSUER_ID
                              App Store Connect → 用户和访问 → 集成 →
                              App Store Connect API 页面顶部的 Issuer ID

════════ 提醒 ════════

  · 原始文件自己保管，别提交进仓库；
  · 描述文件一般一年过期，到期要重新下载并更新 Secret；
  · 描述文件类型必须是 **App Store**；
  · **每次上传 build 号必须递增**（CFBundleVersion），
    否则 App Store Connect 会拒收 —— 见 docs/app-store.md
EOF
