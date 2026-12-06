#!/usr/bin/env bash
#
# 把 iOS 签名材料整理成 GitHub Secrets 需要的格式。
#
# ## 用法
#
#     ./scripts/setup-ios-secrets.sh <证书.p12> <描述文件.mobileprovision> <AuthKey.p8>
#
# 输出三段 base64，贴到 GitHub 仓库的 Settings → Secrets and variables → Actions：
#
# | Secret | 内容 |
# |---|---|
# | `IOS_CERTIFICATE_P12_BASE64` | 证书（.p12）的 base64 |
# | `IOS_PROVISIONING_PROFILE_BASE64` | 描述文件的 base64 |
# | `APP_STORE_CONNECT_API_KEY` | App Store Connect API 密钥（.p8）的**原文** |
#
# ## 为什么脚本只输出、不上传
#
# 证书是**私钥**。任何能读到它的人都能签你的 App。
#
# 所以：
# - 脚本**不**把文件传去任何地方；
# - 输出的是 base64 文本，粘到 GitHub Secrets（加密存储）；
# - 原始文件由你自己保管。
#
# 「App Store Connect API 密钥」为什么是原文而不是 base64：
# Apple 的 `.p8` 本身就是纯文本（不是二进制），CI 里直接写成文件用。

set -euo pipefail

if [ $# -lt 3 ]; then
    echo "用法：$0 <证书.p12> <描述文件.mobileprovision> <AuthKey.p8>" >&2
    echo >&2
    echo "这三个文件都从 Apple Developer 门户拿：" >&2
    echo "  - 证书：钥匙串里导出的 .p12（私钥 + 证书）" >&2
    echo "  - 描述文件：Developer 门户 → Profiles 里下载的 .mobileprovision" >&2
    echo "  - API 密钥：App Store Connect → 用户和访问 → 集成 → App Store Connect API" >&2
    exit 1
fi

CERT="$1"
PROFILE="$2"
API_KEY="$3"

for f in "$CERT" "$PROFILE" "$API_KEY"; do
    if [ ! -f "$f" ]; then
        echo "找不到文件：$f" >&2
        exit 1
    fi
done

echo "== IOS_CERTIFICATE_P12_BASE64 =="
base64 < "$CERT" | tr -d '\n'
echo
echo

echo "== IOS_PROVISIONING_PROFILE_BASE64 =="
base64 < "$PROFILE" | tr -d '\n'
echo
echo

echo "== APP_STORE_CONNECT_API_KEY（原文，直接粘） =="
cat "$API_KEY"
echo
echo

cat <<'EOF'
接下来还要在 GitHub Secrets 里配这几个（不是文件，是「值」）：

  IOS_DEVELOPMENT_TEAM       10 位团队 ID（Developer 门户 → Membership）
  IOS_CODE_SIGN_IDENTITY     证书名，例如 "Apple Distribution: 你的名字 (TEAMID)"
  IOS_CERTIFICATE_PASSWORD   .p12 的导出密码（导出时设的）
  IOS_KEYCHAIN_PASSWORD      CI 临时钥匙串的密码（随便起，CI 里用完即弃）

EOF

echo "提醒："
echo "  - 原始文件请自己保管好，别提交进仓库；"
echo "  - 已经贴上去的 base64 建议**只保留在 Secrets 里**，不要贴到 issue 或聊天里；"
echo "  - 描述文件是有有效期的（一般一年），到期要重新下载并更新 Secret。"
