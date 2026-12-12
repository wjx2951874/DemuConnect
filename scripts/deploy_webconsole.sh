#!/usr/bin/env bash
# 把网页控制台推到线上（阿里香港 47.86.39.70 / demu-webconsole.service）。
# 只用改 console.html 和 bridge.py 时跑这个，手机 App 不需要重新打包。
#
#   ./scripts/deploy_webconsole.sh
#
# 依赖：本机已能免密 ssh root@47.86.39.70（公钥已在服务器 authorized_keys）。
set -euo pipefail

HOST="${DEMU_WEB_HOST:-root@47.86.39.70}"
DIR="${DEMU_WEB_DIR:-/opt/demu-webconsole}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$HERE/server/webconsole"

echo "→ 检查远端目录 $HOST:$DIR"
ssh -o LogLevel=ERROR "$HOST" "test -f $DIR/bridge.py" || {
  echo "远端没有 $DIR/bridge.py，别乱覆盖，先人工确认"; exit 1; }

# 覆盖前先把线上那份存一份，出问题能立刻回滚
STAMP=$(date +%Y%m%d-%H%M%S)
ssh -o LogLevel=ERROR "$HOST" "cp $DIR/console.html $DIR/console.html.bak-$STAMP; cp $DIR/bridge.py $DIR/bridge.py.bak-$STAMP"
echo "→ 已备份为 *.bak-$STAMP"

scp -q "$SRC/console.html" "$HOST:$DIR/console.html"
scp -q "$SRC/bridge.py"    "$HOST:$DIR/bridge.py"
echo "→ 文件已上传"

ssh -o LogLevel=ERROR "$HOST" "systemctl restart demu-webconsole && sleep 2 && systemctl is-active demu-webconsole"
echo "→ 服务已重启"

code=$(curl -s -o /dev/null -w "%{http_code}" https://connect.handemu.com/)
echo "→ https://connect.handemu.com/ 返回 $code"
[ "$code" = "200" ] || { echo "线上不是 200，去看 journalctl -u demu-webconsole -n 50"; exit 1; }
echo "完成。浏览器 Ctrl+Shift+R 强刷即可。"