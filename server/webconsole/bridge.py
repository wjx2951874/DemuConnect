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
import hashlib
import json
import os
import random
import secrets
import struct
import time
import urllib.parse

HOST = "0.0.0.0"
PORT = int(os.environ.get("PORT", "3020"))
HERE = os.path.dirname(os.path.abspath(__file__))
PAGE = os.path.join(HERE, "console.html")
CODE_TTL = 180          # 配对码有效期（秒）
PEER_IDLE_TIMEOUT = 600  # 一方断开后保留另一方的等待窗口

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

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
    if clen and clen < 1 << 20:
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

    if route == "/healthz":
        http_response(writer, "200 OK", b"ok")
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