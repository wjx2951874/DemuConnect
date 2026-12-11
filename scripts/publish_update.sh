#!/usr/bin/env bash
# 发布 DemuConnect 在线更新：把 APK 与 latest.json 传到 R2（bucket handemu-app-releases）
# 用法：CLOUDFLARE_API_TOKEN=xxx ./scripts/publish_update.sh <apk> <versionCode> <versionName> "<更新说明>"
set -euo pipefail
APK="${1:?apk path}"; VC="${2:?versionCode}"; VN="${3:?versionName}"; NOTES="${4:-}"
ACC="${CLOUDFLARE_ACCOUNT_ID:-f7ef343bb134c6856c799e81d43ca14d}"
BUCKET="handemu-app-releases"
: "${CLOUDFLARE_API_TOKEN:?need CLOUDFLARE_API_TOKEN}"

NAME="DemuConnect-${VN}.apk"
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
SIZE=$(stat -c%s "$APK")
URL="https://dl.handemu.com/connect/${NAME}"
FB="https://pub-0d14ad5292154fe3b7beebfdf38d72f4.r2.dev/connect/${NAME}"

echo "upload apk: $NAME ($SIZE bytes)"
curl -sS --fail-with-body -X PUT \
  -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" \
  -H 'Content-Type: application/vnd.android.package-archive' \
  --data-binary @"$APK" \
  "https://api.cloudflare.com/client/v4/accounts/$ACC/r2/buckets/$BUCKET/objects/connect/${NAME}" >/dev/null

JSON=$(cat <<EOF
{
  "versionCode": ${VC},
  "versionName": "${VN}",
  "url": "${URL}",
  "fallbackUrl": "${FB}",
  "size": ${SIZE},
  "sha256": "${SHA}",
  "notes": "${NOTES}",
  "force": false,
  "updatedAt": "$(date -Iseconds)"
}
EOF
)
echo "upload latest.json"
printf '%s' "$JSON" | curl -sS --fail-with-body -X PUT \
  -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" \
  -H 'Content-Type: application/json' \
  --data-binary @- \
  "https://api.cloudflare.com/client/v4/accounts/$ACC/r2/buckets/$BUCKET/objects/connect/latest.json" >/dev/null

echo "done: $URL"
