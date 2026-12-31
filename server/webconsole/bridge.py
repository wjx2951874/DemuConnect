#!/usr/bin/env python3
"""DemuConnect 网页控制台桥接服务。

只做两件事：
  1. 给手机发一个 6 位配对码，等浏览器拿着同样的码接上来；
  2. 两边都到齐后，原样转发二进制帧（不解码、不落盘）。

帧格式（端到端，桥接不解析）：
    [1 字节 channel][4 字节大端长度][payload]
    channel 0 = 控制用 JSON 文本
    channel 1 = 视频（H.264 Annex-B）
    channel 2 = 音频（预留）
    channel 3 = 触摸/按键（scrcpy 控制协议原始字节）

HTTP 路由：
    GET  /                    网页控制台
    POST /api/session         手机申请配对码 → {"code","token"}
    GET  /ws?role=device&code&token   手机接入
    GET  /ws?role=client&code=        浏览器接入
"""

import asyncio
import base64
import collections
import hashlib
import json
import os
import random
import secrets
import sqlite3
import struct
import time
import urllib.error
import urllib.parse
import urllib.request

HOST = "0.0.0.0"
PORT = int(os.environ.get("PORT", "3020"))
HERE = os.path.dirname(os.path.abspath(__file__))
PAGE = os.path.join(HERE, "console.html")

# 设备端日志：实时落盘 + 内存环形缓冲，网页里能直接翻，出问题不用靠截图
LOG_DIR = os.environ.get("LOG_DIR", os.path.join(HERE, "logs"))
DEVICE_LOGS = {}
# 消息 flows 持久化到本地 SQLite：设备推上来的快照落盘，网页登录直接读库，
# 不再依赖这次会话有没有连过设备，也不怕 bridge 重启清空。
FLOW_DB_PATH = os.environ.get("FLOWS_DB", os.path.join(HERE, "flows.db"))
FLOW_DB = None
FLOW_KEEP = 200
# 互联记录（connlog）仍是内存环形缓冲，不持久化
FLOW_CACHE = {}
try:
    os.makedirs(LOG_DIR, exist_ok=True)
except Exception:
    pass


def record_log(owner, device, text):
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    line = f"{stamp} {text}"
    buf = DEVICE_LOGS.setdefault((owner, device), collections.deque(maxlen=1000))
    buf.append(line)
    safe = "".join(ch for ch in f"{owner}_{device}" if ch.isalnum() or ch in "_-")
    try:
        with open(os.path.join(LOG_DIR, safe + ".log"), "a", encoding="utf-8") as fh:
            fh.write(line + "\n")
    except Exception:
        pass

PREVIEW_HTML = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
<title>移动端预览</title>
<style>
 body{margin:0;background:#e9ebef;display:flex;justify-content:center;align-items:flex-start;
   font-family:-apple-system,"PingFang SC",sans-serif;padding:20px 0}
 .phone{width:390px;height:844px;background:#fff;border-radius:18px;overflow:hidden;
   box-shadow:0 12px 40px rgba(0,0,0,.18);border:1px solid #d6d9e0}
 iframe{width:390px;height:844px;border:0;display:block}
 .bar{position:fixed;left:0;top:0;right:0;padding:6px 12px;font-size:12px;color:#555;
   background:#f5f6f8;border-bottom:1px solid #ddd}
</style></head><body>
<div class="phone"><iframe id="f" src="/?v=m"></iframe></div>
<script>
// 仅用于检查移动端排版：拿示例数据把登录态和列表填上，不参与线上逻辑
document.getElementById('f').addEventListener('load', function(){
  var d = this.contentDocument;
  if (!d) return;
  setTimeout(function(){
    d.getElementById('login').style.display = 'none';
    d.getElementById('app').classList.add('on');
    d.getElementById('meName').textContent = '王家鑫';
    d.getElementById('meMail').textContent = 'wjx@handemu.com';
    var rows = [
      ['Redmi Note 12 Turbo','a0c1:6dff:fe7b:ab36',1],
      ['Xiaomi 15','785b:71ff:fe46:a13d',0]
    ];
    var PHONE = '<svg viewBox="0 0 16 16" fill="currentColor"><path d="M5 1h6a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V3a2 2 0 0 1 2-2Zm0 1.5a.5.5 0 0 0-.5.5v10a.5.5 0 0 0 .5.5h6a.5.5 0 0 0 .5-.5V3a.5.5 0 0 0-.5-.5H5ZM7 12h2v1H7v-1Z"/></svg>';
    d.getElementById('devBody').innerHTML = rows.map(function(r){
      return '<tr class="row"><td><div class="devcell"><span class="devicon">' + PHONE + '</span>' +
        '<div style="min-width:0"><div class="devname">' + r[0] + '</div>' +
        '<div class="devsub mono">' + r[1] + '</div></div></div></td>' +
        '<td><span class="pill ' + (r[2] ? 'on' : '') + '"><i></i><span>' + (r[2] ? '在线' : '离线') + '</span></span></td>' +
        '<td><div class="devsub">' + (r[2] ? '可直接连接' : '最后在线 12:41') + '</div></td>' +
        '<td style="text-align:right"><button class="btn sm ' + (r[2] ? 'primary' : '') + '"' + (r[2] ? '' : ' disabled') + '>' +
        (r[2] ? '连接' : '未上线') + '</button></td></tr>';
    }).join('');
    d.getElementById('devCountPill').innerHTML = '<i></i><span>2 台</span>';
    d.getElementById('stOnline').textContent = '1';
    d.getElementById('stTotal').textContent = '2';
    d.getElementById('stUptime').textContent = '0:42';
    d.getElementById('stSessionSub').textContent = 'Redmi Note 12 Turbo';
    d.getElementById('stBytes').innerHTML = '18.4 MB';
    d.getElementById('eventDash').innerHTML =
      '<div class="ev ok"><span class="t mono">12:58:40</span><span class="m">已登录：王家鑫</span></div>' +
      '<div class="ev"><span class="t mono">12:58:42</span><span class="m">已加载 2 台设备，在线 1 台</span></div>';
  }, 300);
});
</script></body></html>"""
CODE_TTL = 180          # 配对码有效期（秒）
PEER_IDLE_TIMEOUT = 600  # 一方断开后保留另一方的等待窗口

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
ACCOUNT = "https://account.handemu.com"

# token → owner_id 短 TTL 缓存：网页每个请求都先验权，不缓存的话每请求都要
# 反代一次 /api/auth/me 到 Worker。缓存命中就少跑一次 Worker 往返；失效/改密
# 最多延迟一个 TTL 生效，30 秒可接受。
AUTH_TTL = 30
AUTH_CACHE = {}

# (owner_id, device_id) -> {"conn": WsConn|None, "peer": WsConn|None, "name": str}
devices = {}

# code -> {"token": str, "device": WsConn|None, "client": WsConn|None,
#          "created": float, "device_name": str}
sessions = {}


def now():
    return time.time()


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def new_code():
    while True:
        code = "%06d" % random.randint(0, 999999)
        if code not in sessions:
            return code


class WsConn:
    """最小可用的 WebSocket 连接：够转发二进制大块，不实现扩展协商。"""

    def __init__(self, reader, writer):
        self.reader = reader
        self.writer = writer
        self.closed = False

    async def send(self, payload: bytes, opcode: int = 0x2):
        if self.closed:
            return
        header = bytearray()
        header.append(0x80 | opcode)
        n = len(payload)
        if n < 126:
            header.append(n)
        elif n < 65536:
            header.append(126)
            header += struct.pack(">H", n)
        else:
            header.append(127)
            header += struct.pack(">Q", n)
        try:
            self.writer.write(bytes(header) + payload)
            await self.writer.drain()
        except Exception:
            self.closed = True

    async def send_text(self, text: str):
        await self.send(text.encode("utf-8"), opcode=0x1)

    async def close(self, code: int = 1000):
        if self.closed:
            return
        self.closed = True
        try:
            self.writer.write(struct.pack(">BBH", 0x88, 2, code) + b"")
            await self.writer.drain()
        except Exception:
            pass
        try:
            self.writer.close()
        except Exception:
            pass


async def read_frame(conn: WsConn):
    """返回 (opcode, payload)；连接结束返回 (None, None)。"""
    data = b""
    opcode = None
    while True:
        head = await conn.reader.readexactly(2)
        b1, b2 = head[0], head[1]
        fin = b1 & 0x80
        op = b1 & 0x0F
        masked = b2 & 0x80
        length = b2 & 0x7F
        if length == 126:
            length = struct.unpack(">H", await conn.reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack(">Q", await conn.reader.readexactly(8))[0]
        mask = await conn.reader.readexactly(4) if masked else None
        payload = await conn.reader.readexactly(length) if length else b""
        if mask:
            payload = bytes(payload[i] ^ mask[i % 4] for i in range(len(payload)))
        if op >= 0x8:  # 控制帧
            if op == 0x8:
                return None, None
            if op == 0x9:  # ping
                await conn.send(payload, opcode=0xA)
            continue
        if op == 0x0:  # 续帧
            data += payload
            if fin:
                return opcode, data
            continue
        if not fin:
            opcode = op
            data = payload
            continue
        return op, payload


def account_call(path, method="GET", token=None, body=None):
    """直接转发到账户服务。网页同源访问这里，省掉 CORS 与 Cookie 的一堆麻烦。"""
    data = None
    request = urllib.request.Request(ACCOUNT + path, method=method)
    request.add_header("Accept", "application/json")
    # Cloudflare 会把 python-urllib 的默认 UA 当成机器人直接 1010 拦掉，这里伪装成普通客户端
    request.add_header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                     "AppleWebKit/537.36 (KHTML, like Gecko) "
                                     "Chrome/131.0.0.0 Safari/537.36")
    request.add_header("Accept-Language", "zh-CN,zh;q=0.9")
    if body is not None:
        data = body
        request.data = data
        request.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read() or b"{}"
    except Exception as exc:
        log("account call failed", path, repr(exc))
        return 502, json.dumps({"detail": "账户服务暂时不可达"}).encode()


def owner_of(token):
    """token 换成账户 id；无效就返回 None。验权结果缓存短 TTL，命中不再反代 Worker。"""
    if not token:
        return None
    cached = AUTH_CACHE.get(token)
    if cached and cached[1] > now():
        return cached[0]
    code, body = account_call("/api/auth/me", token=token)
    if code not in (200, 201):
        return None
    try:
        payload = json.loads(body or b"{}")
    except Exception:
        return None
    user = payload.get("data") or payload.get("user") or payload
    if not isinstance(user, dict):
        return None
    raw = user.get("id") or user.get("uid") or user.get("demuUserId")
    # 账号服务返回的 id 可能是数字，统一转字符串，后面都拿它当 key 用
    owner = str(raw) if raw is not None else None
    if owner is not None:
        if len(AUTH_CACHE) > 256:
            for k, v in list(AUTH_CACHE.items()):
                if v[1] <= now():
                    AUTH_CACHE.pop(k, None)
        AUTH_CACHE[token] = (owner, now() + AUTH_TTL)
    return owner


def flow_db():
    global FLOW_DB
    if FLOW_DB is None:
        FLOW_DB = sqlite3.connect(FLOW_DB_PATH, check_same_thread=False)
        FLOW_DB.execute(
            """CREATE TABLE IF NOT EXISTS flows(
                 owner TEXT NOT NULL, device TEXT NOT NULL, id TEXT NOT NULL,
                 kind TEXT, title TEXT, body TEXT, address TEXT, pkg TEXT,
                 at INTEGER, own INTEGER, src TEXT, icon TEXT, thumb TEXT,
                 PRIMARY KEY(owner, device, id))"""
        )
        FLOW_DB.commit()
    return FLOW_DB


def db_save_flows(owner, device, items, reset):
    """设备推来的明文快照落盘；reset 表示设备整批重推，先清旧再写。"""
    rows = []
    for item in items:
        if not item or not item.get("id"):
            continue
        rows.append((
            owner, device, item.get("id"),
            item.get("kind"), item.get("title"), item.get("body"),
            item.get("address"), item.get("pkg"), item.get("at") or 0,
            1 if item.get("own") else 0, item.get("src"),
            item.get("icon"), item.get("thumb"),
        ))
    if not rows:
        return
    db = flow_db()
    with db:
        if reset:
            db.execute("DELETE FROM flows WHERE owner=? AND device=?", (owner, device))
        db.executemany(
            """INSERT OR REPLACE INTO flows
               (owner, device, id, kind, title, body, address, pkg, at, own, src, icon, thumb)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""", rows)
        # 每台设备只留最近 FLOW_KEEP 条，超出按时间删旧
        db.execute(
            """DELETE FROM flows WHERE owner=? AND device=? AND id NOT IN (
                 SELECT id FROM flows WHERE owner=? AND device=? ORDER BY at DESC LIMIT ?)""",
            (owner, device, owner, device, FLOW_KEEP))


def db_load_flows(owner):
    """按账号读出所有设备的历史 flows，返回 {device: [flow, ...]}，按时间升序。"""
    db = flow_db()
    rows = db.execute(
        """SELECT device, id, kind, title, body, address, pkg, at, own, src, icon, thumb
           FROM flows WHERE owner=? ORDER BY at ASC""", (owner,)).fetchall()
    by = {}
    for r in rows:
        f = {
            "id": r[1], "kind": r[2], "title": r[3], "body": r[4], "address": r[5],
            "pkg": r[6], "at": r[7], "own": bool(r[8]), "src": r[9],
            "icon": r[10], "thumb": r[11],
        }
        by.setdefault(r[0], []).append(f)
    return by


def cache_push(owner, device, msg):
    """把设备推来的消息存一份：flows 落盘合并，connlog 整体覆盖到内存。"""
    slot = FLOW_CACHE.setdefault((owner, device), {"flows": [], "conn": [], "seen": 0})
    slot["seen"] = time.time()
    if msg.get("t") == "flows":
        db_save_flows(owner, device, msg.get("items") or [], bool(msg.get("reset")))
    else:
        slot["conn"] = list(msg.get("items") or [])[-300:]


async def pipe_loop(conn, peer_getter, tag="?", log_key=None):
    """把一端收到的帧原样丢给另一端。顺带记一笔，方便判断「没画面」到底卡在哪一段。"""
    frames = 0
    bytes_in = 0
    reported = False
    last_stat = time.time()
    while True:
        opcode, payload = await read_frame(conn)
        if opcode is None:
            if frames:
                log("pipe end", tag, "frames", frames, "bytes", bytes_in)
            return
        if opcode == 0x1:
            try:
                head = payload.decode("utf-8", "ignore")[:140]
            except Exception:
                head = "?"
            if '"ping"' in head:
                continue  # 心跳只用来养连接，不刷日志
            log("json", tag, head)
            if log_key and tag == "device":
                try:
                    msg = json.loads(payload)
                    if msg.get("t") == "log":
                        record_log(log_key[0], log_key[1], str(msg.get("msg"))[:500])
                    elif msg.get("t") in ("flows", "connlog"):
                        cache_push(log_key[0], log_key[1], msg)
                except Exception:
                    pass
        else:
            frames += 1
            bytes_in += len(payload)
            if not reported:
                reported = True
                log("first binary", tag, len(payload))
        peer = peer_getter()
        if peer and not peer.closed:
            await peer.send(payload, opcode=opcode)
            if log_key and tag == "device" and time.time() - last_stat >= 5:
                last_stat = time.time()
                record_log(log_key[0], log_key[1], f"中继已转发 {frames} 帧 {bytes_in} 字节")


KEEP_OFFLINE_SECONDS = 600

async def serve_device_token(conn, owner, device, name):
    key = (owner, device)
    old = devices.get(key)
    # 手机掉线重连时不能换一张新会话表：网页端还挂在旧表上，画面会发到没人看的地方。
    # 只要旧会话里还有浏览器在看，就沿用同一条会话，只把设备这一头换成新连接。
    if old is not None and old.get("peer") is not None and not old["peer"].closed:
        entry = old
        entry["conn"] = conn
        entry["name"] = name
        entry["seen"] = time.time()
        entry.pop("stale", None)
        log("device reconnected", owner[:8], device[:8])
        record_log(owner, device, "设备重连，沿用当前会话")
    else:
        entry = {"conn": conn, "peer": None, "name": name, "seen": time.time()}
        devices[key] = entry
        log("device online", owner[:8], device[:8], name)
        record_log(owner, device, f"设备上线 name={name}")
    try:
        await pipe_loop(conn, lambda: entry["peer"] if entry["conn"] is conn else None, "device", key)
    finally:
        if devices.get(key) is not entry:
            return
        if entry["conn"] is conn:
            entry["conn"] = None
        entry["seen"] = time.time()
        # 条目保留一段时间：网页端能看到「最后在线」，而不是设备凭空消失
        if devices.get(key) is entry:
            entry["stale"] = time.time()
        peer = entry["peer"]
        entry["peer"] = None
        if peer and not peer.closed:
            await peer.send_text(json.dumps({"t": "peer-gone"}))
        log("device offline", device[:8])
        record_log(owner, device, "设备离线（WebSocket 断开）")


async def serve_client_token(conn, owner, device):
    entry = devices.get((owner, device))
    if not entry or entry["conn"] is None or entry["conn"].closed:
        await conn.send_text(json.dumps({"t": "offline"}))
        return
    dev = entry["conn"]
    entry["peer"] = conn
    await conn.send_text(json.dumps({"t": "ready", "name": entry["name"]}))
    await dev.send_text(json.dumps({"t": "ready", "name": entry["name"]}))
    log("paired by account", device[:8])
    record_log(owner, device, "浏览器接入，开始会话")
    try:
        await pipe_loop(conn, lambda: entry["conn"] if entry["peer"] is conn else None, "client")
    finally:
        if entry["peer"] is conn:
            entry["peer"] = None
            if entry["conn"] is not None and not entry["conn"].closed:
                await entry["conn"].send_text(json.dumps({"t": "peer-gone"}))


def http_response(writer, status, body: bytes, ctype="text/plain; charset=utf-8", extra=""):
    head = (
        f"HTTP/1.1 {status}\r\n"
        f"Content-Type: {ctype}\r\n"
        f"Content-Length: {len(body)}\r\n"
        "Cache-Control: no-store\r\n"
        f"{extra}"
        "Connection: close\r\n\r\n"
    ).encode("utf-8")
    writer.write(head + body)


async def handle(request_line, headers, reader, writer):
    try:
        method, path, _ = request_line.split(" ", 2)
    except ValueError:
        writer.close()
        return
    parsed = urllib.parse.urlparse(path)
    route = parsed.path
    query = urllib.parse.parse_qs(parsed.query)

    body = b""
    clen = int(headers.get("content-length", "0") or 0)
    if clen and clen < 12 << 20:
        body = await reader.readexactly(clen)

    
# ---------- 网页 ----------
    if route in ("/", "/index.html"):
        try:
            with open(PAGE, "rb") as f:
                html = f.read()
        except FileNotFoundError:
            html = b"console.html missing"
        extra = (
            "Content-Security-Policy: default-src 'self' 'unsafe-inline' data: blob:; "
            "connect-src 'self' wss: ws:\r\n"
        )
        http_response(writer, "200 OK", html, "text/html; charset=utf-8", extra)
        writer.close()
        return

    if route in ("/icon.png", "/apple-touch-icon.png", "/favicon.ico"):
        icon = os.path.join(HERE, "icon.png")
        try:
            with open(icon, "rb") as f:
                data = f.read()
            http_response(writer, "200 OK", data, "image/png",
                          "Cache-Control: max-age=86400\r\n")
        except FileNotFoundError:
            http_response(writer, "404 Not Found", b"no icon", "text/plain")
        writer.close()
        return

    # ---------- 消息：服务端落盘的 flows 历史 ----------
    if route == "/api/flows":
        auth = headers.get("authorization", "")
        token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        owner = owner_of(token) if token else None
        if not owner:
            http_response(writer, "401 Unauthorized", b'{"detail":"bad token"}', "application/json")
            writer.close()
            return
        by = db_load_flows(owner)
        online = {d: e for (own, d), e in devices.items() if own == owner}
        device_ids = set(by.keys()) | set(online.keys())
        out = []
        for device in sorted(device_ids):
            entry = online.get(device) or {}
            slot = FLOW_CACHE.get((owner, device)) or {}
            out.append({
                "device_id": device,
                "name": entry.get("name") or device[:8],
                "online": entry.get("conn") is not None and not entry["conn"].closed,
                "seen": int(slot.get("seen") or 0),
                "flows": by.get(device) or [],
                "conn": slot.get("conn") or [],
            })
        body_out = json.dumps({"devices": out}, ensure_ascii=False).encode()
        http_response(writer, "200 OK", body_out, "application/json; charset=utf-8")
        writer.close()
        return

    # ---------- 从网页发消息给某台设备 ----------
    if route == "/api/send" and method == "POST":
        auth = headers.get("authorization", "")
        token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        owner = owner_of(token) if token else None
        if not owner:
            http_response(writer, "401 Unauthorized", b'{"detail":"bad token"}', "application/json")
            writer.close()
            return
        try:
            payload = json.loads(body or b"{}")
        except Exception:
            payload = {}
        device = str(payload.get("device") or "")
        kind = str(payload.get("kind") or "USER_TEXT")
        forward = {"t": "send", "kind": kind}
        if kind == "IMAGE":
            forward["name"] = str(payload.get("name") or "图片")[:80]
            forward["data"] = payload.get("data") or ""
        else:
            forward["body"] = str(payload.get("body") or "")[:8000]
        if not (forward.get("body") or forward.get("data")):
            http_response(writer, "400 Bad Request", b'{"detail":"empty"}', "application/json")
            writer.close()
            return
        # 目标：指定 device 就单发那台；不指定就转一台在线设备即可，
        # 其余终端由账号同步收到——广播多台会让同一消息在各端重复入库。
        online_entries = []
        for (own, dev_id), entry in devices.items():
            if own == owner and entry.get("conn") is not None and not entry["conn"].closed:
                online_entries.append((dev_id, entry))
        if device:
            targets = [e for d, e in online_entries if d == device]
            if not targets:
                http_response(writer, "409 Conflict",
                              json.dumps({"detail": "这台设备现在不在线"}).encode(), "application/json")
                writer.close()
                return
        else:
            targets = [e for _, e in online_entries[:1]]
            if not targets:
                http_response(writer, "409 Conflict",
                              json.dumps({"detail": "没有在线设备"}).encode(), "application/json")
                writer.close()
                return

        forward_text = json.dumps(forward, ensure_ascii=False)
        ok = 0
        for entry in targets:
            try:
                await entry["conn"].send_text(forward_text)
                ok += 1
            except Exception as exc:
                log("forward send failed", repr(exc))
        if ok == 0:
            http_response(writer, "502 Bad Gateway", b'{"detail":"device unreachable"}', "application/json")
            writer.close()
            return
        log("web ->", ("broadcast" if not device else device[:8]), kind,
            len(forward.get("body") or forward.get("data") or ""), f"{ok}/{len(targets)}")
        http_response(writer, "200 OK",
                      json.dumps({"ok": True, "sent": ok, "total": len(targets)}).encode(),
                      "application/json; charset=utf-8")
        writer.close()
        return

    if route == "/preview":
        http_response(writer, "200 OK", PREVIEW_HTML.encode(), "text/html; charset=utf-8")
        writer.close()
        return

    if route == "/healthz":
        http_response(writer, "200 OK", b"ok")
        writer.close()
        return

    # ---------- 账户代理（网页同源调用，避免 CORS） ----------
    if route.startswith("/acct/"):
        token = ""
        auth = headers.get("authorization", "")
        if auth.lower().startswith("bearer "):
            token = auth[7:].strip()
        code, payload = account_call(route[5:], method, token, body or None)
        http_response(writer, f"{code} RESPONSE", payload, "application/json; charset=utf-8")
        writer.close()
        return

    # ---------- 当前账号下在线的设备 ----------
    if route == "/api/logs":
        auth = headers.get("authorization", "")
        token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        owner = owner_of(token) if token else None
        if not owner:
            http_response(writer, "401 Unauthorized", b'{"detail":"bad token"}', "application/json")
            writer.close()
            return
        want = (query.get("device") or [""])[0]
        key = (owner, want)
        buf = DEVICE_LOGS.get(key)
        lines = list(buf) if buf else []
        if not lines:
            safe = "".join(ch for ch in f"{owner}_{want}" if ch.isalnum() or ch in "_-")
            path = os.path.join(LOG_DIR, safe + ".log")
            try:
                with open(path, "r", encoding="utf-8", errors="ignore") as fh:
                    lines = fh.read().splitlines()[-1000:]
            except Exception:
                lines = []
        body = json.dumps({"device": want, "lines": lines}, ensure_ascii=False).encode()
        http_response(writer, "200 OK", body, "application/json; charset=utf-8")
        writer.close()
        return

    if route == "/api/online":
        auth = headers.get("authorization", "")
        token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        owner = owner_of(token)
        if not owner:
            http_response(writer, "401 Unauthorized",
                          json.dumps({"detail": "登录已失效"}).encode(),
                          "application/json; charset=utf-8")
            writer.close()
            return
        now_ts = time.time()
        items = []
        for (own, device), entry in list(devices.items()):
            if own != owner:
                continue
            live = entry["conn"] is not None and not entry["conn"].closed
            if not live and now_ts - entry.get("seen", 0) > KEEP_OFFLINE_SECONDS:
                devices.pop((own, device), None)
                continue
            items.append({
                "device_id": device,
                "name": entry["name"],
                "online": live,
                "busy": live and entry["peer"] is not None,
                "last_seen": int(entry.get("seen", 0)),
            })
        http_response(writer, "200 OK", json.dumps({"devices": items}).encode(),
                      "application/json; charset=utf-8")
        writer.close()
        return

    # ---------- 手机申请配对码 ----------
    if route == "/api/session" and method == "POST":
        name = "未知设备"
        try:
            name = (json.loads(body or b"{}").get("name") or name)[:40]
        except Exception:
            pass
        # 顺手清理过期会话
        for key, value in list(sessions.items()):
            if now() - value["created"] > CODE_TTL and not value["device"] and not value["client"]:
                sessions.pop(key, None)
        code = new_code()
        token = secrets.token_hex(16)
        sessions[code] = {
            "token": token,
            "device": None,
            "client": None,
            "created": now(),
            "device_name": name,
        }
        log("session new", code, name)
        http_response(writer, "200 OK", json.dumps({"code": code, "token": token}).encode(),
                      "application/json")
        writer.close()
        return

    # ---------- WebSocket ----------
    if route == "/ws":
        role = (query.get("role") or [""])[0]
        code = (query.get("code") or [""])[0]
        token = (query.get("token") or [""])[0]
        key = headers.get("sec-websocket-key")
        if not key or "websocket" not in headers.get("upgrade", "").lower():
            http_response(writer, "400 Bad Request", b"websocket only")
            writer.close()
            return

        # ---- 账号直连：手机带着 token 上线，浏览器带着同一个账号的 token 来接 ----
        token_q = (query.get("token") or [""])[0]
        device_q = (query.get("device") or [""])[0]
        log(
            "ws open",
            role or "?",
            ("token" if token_q else ("code:" + code if code else "anon")),
            (device_q[:8] if device_q else "-"),
        )
        if token_q and device_q and role in ("device", "client"):
            owner = owner_of(token_q)
            accept = base64.b64encode(
                hashlib.sha1((key + WS_GUID).encode()).digest()
            ).decode()
            if not owner:
                log("token rejected", role, device_q[:8])
                http_response(writer, "401 Unauthorized", b"bad token")
                writer.close()
                return
            writer.write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\n"
                    "Upgrade: websocket\r\n"
                    "Connection: Upgrade\r\n"
                    f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
                ).encode()
            )
            await writer.drain()
            conn = WsConn(reader, writer)
            try:
                if role == "device":
                    name = (query.get("name") or ["设备"])[0][:40]
                    await serve_device_token(conn, owner, device_q, name)
                else:
                    await serve_client_token(conn, owner, device_q)
            except Exception as exc:
                log("token ws error", role, repr(exc))
            finally:
                await conn.close()
            return

        session = sessions.get(code)
        if session is None:
            http_response(writer, "404 Not Found", b"no such code")
            writer.close()
            return
        if role == "device" and token != session["token"]:
            http_response(writer, "403 Forbidden", b"bad token")
            writer.close()
            return
        if role not in ("device", "client"):
            http_response(writer, "400 Bad Request", b"bad role")
            writer.close()
            return

        accept = base64.b64encode(
            hashlib.sha1((key + WS_GUID).encode()).digest()
        ).decode()
        writer.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            ).encode()
        )
        await writer.drain()

        conn = WsConn(reader, writer)
        session[role] = conn
        log("ws join", role, code)
        try:
            await bridge(session, code, role, conn)
        except Exception as exc:
            log("ws error", role, code, repr(exc))
        finally:
            if session.get(role) is conn:
                session[role] = None
            await conn.close()
            other = session.get("client" if role == "device" else "device")
            if other and not other.closed:
                await other.send_text(json.dumps({"t": "peer-gone"}))
            if not session.get("device") and not session.get("client"):
                sessions.pop(code, None)
                log("session drop", code)
        return

    http_response(writer, "404 Not Found", b"not found")
    writer.close()


async def bridge(session, code, role, conn):
    """两边都在就互推；谁先到谁等。"""
    other_role = "client" if role == "device" else "device"
    other = session.get(other_role)

    if other and not other.closed:
        # 建链通知：把对方的设备名带给浏览器
        await conn.send_text(json.dumps({"t": "ready", "name": session["device_name"]}))
        if role == "device":
            await other.send_text(json.dumps({"t": "ready", "name": session["device_name"]}))
        log("paired", code)
    else:
        # 先到的一方：告诉浏览器「还在等手机」
        if role == "client":
            await conn.send_text(json.dumps({"t": "waiting"}))
        # 等对方出现（最多 PEER_IDLE_TIMEOUT）
        deadline = now() + PEER_IDLE_TIMEOUT
        while now() < deadline:
            await asyncio.sleep(0.3)
            other = session.get(other_role)
            if other and not other.closed:
                await conn.send_text(json.dumps({"t": "ready", "name": session["device_name"]}))
                await other.send_text(json.dumps({"t": "ready", "name": session["device_name"]}))
                log("paired-late", code)
                break
            if conn.closed:
                return
        else:
            await conn.send_text(json.dumps({"t": "timeout"}))
            return

    while True:
        opcode, payload = await read_frame(conn)
        if opcode is None:
            return
        peer = session.get(other_role)
        if peer and not peer.closed:
            await peer.send(payload, opcode=opcode)


async def client_connected(reader, writer):
    try:
        request_line = (await reader.readline()).decode("latin-1").strip()
        headers = {}
        while True:
            line = await reader.readline()
            if line in (b"\r\n", b"\n", b""):
                break
            k, _, v = line.decode("latin-1").partition(":")
            headers[k.strip().lower()] = v.strip()
        await handle(request_line, headers, reader, writer)
    except (asyncio.IncompleteReadError, ConnectionResetError):
        try:
            writer.close()
        except Exception:
            pass
    except Exception as exc:
        log("conn error", repr(exc))
        try:
            writer.close()
        except Exception:
            pass


async def main():
    server = await asyncio.start_server(client_connected, HOST, PORT)
    log(f"demu-webconsole listening on {HOST}:{PORT}")
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass