# get.handemu.com 下载短链（腾讯云上海）

下载页和 302 跳转都由腾讯云上海轻量服务器 `lhins-cngzfrms`（122.51.16.195）的 nginx 直接提供，
不经过 Cloudflare：页面从本机出，安装包 302 到腾讯云 COS 上海。

- `index.html` → 服务器 `/opt/demu-dist/get/index.html`
- `get-handemu.conf` → 服务器 `/etc/nginx/conf.d/get-handemu.conf`
- 证书：acme.sh + Cloudflare DNS-01（Let's Encrypt），装在 `/etc/nginx/ssl/get.handemu.com/`
- 轻量防火墙需放行 TCP 80 / 443
- Cloudflare DNS：`get.handemu.com` A → 122.51.16.195，仅 DNS（灰云）
