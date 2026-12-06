#!/usr/bin/env bash
#
# 校验两个 flavor 的权限/包名/label/minSdk。
#
# 这是主版「没有 INTERNET 权限」这个承诺的**自动化门禁**：
# CI 和 release 都会跑它，防止哪天有人把网络权限加错地方。
#
# 用法：
#   ./scripts/verify-apk-permissions.sh [APK ...]
# 不传参数时检查默认的 debug 产物路径。

set -euo pipefail

find_aapt() {
  local sdk
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk"; do
    [ -n "$sdk" ] || continue
    [ -d "$sdk/build-tools" ] || continue
    local f
    f="$(ls -1 "$sdk"/build-tools/*/aapt 2>/dev/null | sort -V | tail -1)"
    if [ -n "$f" ] && [ -x "$f" ]; then
      echo "$f"
      return 0
    fi
  done
  return 1
}

AAPT="$(find_aapt || true)"
if [ -z "$AAPT" ]; then
  echo "找不到 aapt，先装 Android SDK build-tools" >&2
  exit 1
fi
echo "aapt: $AAPT"

if [ "$#" -gt 0 ]; then
  APKS=("$@")
else
  APKS=(
    "apps/android/build/outputs/apk/offline/debug/android-offline-debug.apk"
    "apps/android/build/outputs/apk/ai/debug/android-ai-debug.apk"
  )
fi

fail=0

for apk in "${APKS[@]}"; do
  if [ ! -f "$apk" ]; then
    echo "::error::APK 不存在：$apk" >&2
    fail=1
    continue
  fi

  echo
  echo "==> $apk"
  BADGING="$("$AAPT" dump badging "$apk")"
  PERMS="$("$AAPT" dump permissions "$apk")"
  PKG="$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1)"
  SDK="$(printf '%s\n' "$BADGING" | sed -n "s/^sdkVersion:'\([^']*\)'.*/\1/p" | head -1)"
  LABEL="$(printf '%s\n' "$BADGING" | sed -n "s/^application-label:'\([^']*\)'.*/\1/p" | head -1)"
  HAS_INTERNET=0
  if printf '%s\n' "$PERMS" | grep -q "android.permission.INTERNET"; then
    HAS_INTERNET=1
  fi

  echo "  package : $PKG"
  echo "  label   : $LABEL"
  echo "  minSdk  : $SDK"
  echo "  INTERNET: $HAS_INTERNET"

  case "$PKG" in
    com.vera.pinkvoice)
      if [ "$HAS_INTERNET" -ne 0 ]; then
        echo "::error::主版 com.vera.pinkvoice 不应该有 INTERNET 权限" >&2
        fail=1
      fi
      if [ "$SDK" != "26" ]; then
        echo "::error::主版 minSdk 应为 26，实际 $SDK" >&2
        fail=1
      fi
      if [ "$LABEL" != "PinkVoice" ]; then
        echo "::error::主版 label 应为 PinkVoice，实际 $LABEL" >&2
        fail=1
      fi
      ;;
    com.vera.pinkvoice.ai)
      if [ "$HAS_INTERNET" -ne 1 ]; then
        echo "::error::AI 版应该有 INTERNET 权限" >&2
        fail=1
      fi
      if [ "$SDK" != "26" ]; then
        echo "::error::AI 版 minSdk 应为 26，实际 $SDK" >&2
        fail=1
      fi
      if [ "$LABEL" != "PinkVoice AI" ]; then
        echo "::error::AI 版 label 应为 PinkVoice AI，实际 $LABEL" >&2
        fail=1
      fi
      ;;
    *)
      echo "::error::未知包名：$PKG（期望 com.vera.pinkvoice 或 com.vera.pinkvoice.ai）" >&2
      fail=1
      ;;
  esac
done

echo
if [ "$fail" -ne 0 ]; then
  echo "::error::APK 权限/元数据校验失败" >&2
  exit 1
fi
echo "OK：主版无 INTERNET；AI 版有 INTERNET、minSdk 26。"
