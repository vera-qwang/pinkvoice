#!/usr/bin/env bash
# 在**真机**上跑端到端场景，并把产物拉回本地。
#
#   ./scripts/e2e-device.sh                 # 跑全部场景
#   ./scripts/e2e-device.sh B3 C5           # 只跑指定的场景
#
# 产物：/tmp/e2e/<场景>/{events.jsonl, *.png}
#
# 判定：`python3 tools/e2e_verify.py /tmp/e2e`
#
# ⚠️ macOS 自带的 bash 是 3.2 —— **没有关联数组**，
# 所以场景时长用 case 语句查。
set -uo pipefail

UDID="${PVD_UDID:-00008130-000A45493640001C}"
BUNDLE="com.vera.pinkvoice"
APP="apps/ios/build/derived-device/Build/Products/Debug-iphoneos/PinkVoice.app"
OUT="${PVD_E2E_OUT:-/tmp/e2e}"

if [ $# -gt 0 ]; then
  SCENARIOS="$@"
else
  SCENARIOS="A1 A3 A5 B1 B3 B4 B5 C1 C2 C5 C6"
fi

# 每个场景大概要跑多久（秒）—— 用来算超时。
duration_of() {
  case "$1" in
    A1) echo 12 ;; A3) echo 8 ;; A5) echo 20 ;;
    B1|B3) echo 10 ;; B4|B5) echo 12 ;;
    C1|C2) echo 20 ;; C5) echo 35 ;; C6) echo 15 ;;
    *) echo 20 ;;
  esac
}

echo "== 装到真机 =="
xcrun devicectl device install app --device "$UDID" "$APP" 2>&1 | grep -E "installed|Error" | head -2

for s in $SCENARIOS; do
  echo ""
  echo "== 场景 $s =="
  timeout "${PVD_TIMEOUT:-120}" xcrun devicectl device process launch --device "$UDID" --console \
    --terminate-existing "$BUNDLE" -- -PVE2E scenario="$s" 2>&1 \
    | grep -E "PVE2E" | tail -3
  sleep 1
  rm -rf "$OUT/$s"
  mkdir -p "$OUT/$s"
  xcrun devicectl device copy from --device "$UDID" \
    --domain-type appDataContainer --domain-identifier "$BUNDLE" \
    --source Documents/e2e --destination "$OUT/$s" >/dev/null 2>&1
  # 设备上的 e2e 目录里放的是**这次**场景的产物。
  if [ -d "$OUT/$s/e2e" ]; then
    mv "$OUT/$s/e2e/"* "$OUT/$s/" 2>/dev/null
    rmdir "$OUT/$s/e2e" 2>/dev/null
  fi
  ls "$OUT/$s" 2>/dev/null | tr '\n' ' '; echo
done

echo ""
echo "== 判定 =="
python3 tools/e2e_verify.py "$OUT"
