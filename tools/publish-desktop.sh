#!/usr/bin/env bash
# 把桌面安装包发到国内分发节点，让客户端能在线更新。
#
# 用法：
#   tools/publish-desktop.sh <安装包.exe> [版本号] [构建号] [更新说明]
#
# 例：
#   tools/publish-desktop.sh releases/DemuConnect-Setup-128.exe 0.2.1 128 "修了跨网断线重连"
#
# 做了什么：算大小与 SHA-256 → 传到 /opt/demu-dist/desktop/ → 写 latest.json →
# 只保留最近 2 个安装包（省磁盘，也别让人翻到过期版本）。
set -euo pipefail

EXE="${1:?用法: publish-desktop.sh <安装包.exe> [版本号] [构建号] [说明]}"
VER="${2:-$(grep -oP 'version = "\K[0-9a-zA-Z.\-]+' "$(dirname "$0")/../desktop-cmp/build.gradle.kts" | head -1)}"
BUILD="${3:-$(date +%Y%m%d%H)}"
NOTES="${4:-}"
HOST="root@122.51.16.195"
KEY="${DEMU_DEPLOY_KEY:-$HOME/.ssh/demu_deploy}"
DIR="/opt/demu-dist/desktop"
PUBLIC="http://122.51.16.195:21190/desktop"

[ -f "$EXE" ] || { echo "找不到安装包：$EXE"; exit 1; }
SIZE=$(stat -c%s "$EXE" 2>/dev/null || stat -f%z "$EXE")
SHA=$(sha256sum "$EXE" 2>/dev/null | cut -d' ' -f1 || shasum -a 256 "$EXE" | cut -d' ' -f1)
NAME="DemuConnect-Setup-${BUILD}.exe"

echo "版本 $VER · 构建 $BUILD · $(awk "BEGIN{printf \"%.1f\", $SIZE/1048576}") MB"
echo "SHA-256 $SHA"

ssh -i "$KEY" -o StrictHostKeyChecking=no "$HOST" "mkdir -p $DIR"

# 先传成 .tmp 再改名：下载中的客户端不会读到半个文件
scp -i "$KEY" -o StrictHostKeyChecking=no "$EXE" "$HOST:$DIR/$NAME.tmp"
ssh -i "$KEY" -o StrictHostKeyChecking=no "$HOST" "mv '$DIR/$NAME.tmp' '$DIR/$NAME'"

# 清单最后写：安装包已就位，客户端读到的地址一定可用
ssh -i "$KEY" -o StrictHostKeyChecking=no "$HOST" "cat > '$DIR/latest.json'" <<EOF
{
  "version": "$VER",
  "build": $BUILD,
  "notes": "$NOTES",
  "url": "$PUBLIC/$NAME",
  "size": $SIZE,
  "sha256": "$SHA"
}
EOF

# 只留最新两个安装包
ssh -i "$KEY" -o StrictHostKeyChecking=no "$HOST" \
  "cd '$DIR' && ls -1t DemuConnect-Setup-*.exe 2>/dev/null | tail -n +3 | xargs -r rm -f"

echo "已发布 → $PUBLIC/latest.json"
curl -s -m 10 "$PUBLIC/latest.json" && echo