#!/usr/bin/env bash
# DemuConnect 中继服务一键部署（systemd）
# 用法：在服务器上执行
#   sudo bash install-relay.sh <端口> <口令>
# 例：sudo bash install-relay.sh 8443 'hX9k2mZpQw'
set -euo pipefail

PORT="${1:-8443}"
TOKEN="${2:-}"
BIN_SRC="$(cd "$(dirname "$0")" && pwd)/demu-relay-linux-$(uname -m | sed 's/x86_64/amd64/;s/aarch64/arm64/')"
BIN_DST=/usr/local/bin/demu-relay

if [ ! -f "$BIN_SRC" ]; then
  echo "找不到二进制：$BIN_SRC" >&2
  exit 1
fi
if [ -z "$TOKEN" ]; then
  echo "请提供一个口令，例如：sudo bash $0 $PORT 'hX9k2mZpQw'" >&2
  exit 1
fi

install -m 0755 "$BIN_SRC" "$BIN_DST"

id -u demurelay >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin demurelay

cat >/etc/systemd/system/demu-relay.service <<EOF
[Unit]
Description=DemuConnect relay
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=demurelay
ExecStart=$BIN_DST -addr :$PORT -token $TOKEN
Restart=always
RestartSec=2
LimitNOFILE=65535
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now demu-relay
sleep 1
systemctl --no-pager --full status demu-relay | head -12

echo
echo "端口检查："
ss -lntp | grep ":$PORT" || echo "  未监听，请查看 journalctl -u demu-relay -n 50"
echo
echo "如果云厂商有安全组，请放行 TCP $PORT。"
echo "验证：nc -vz 127.0.0.1 $PORT"