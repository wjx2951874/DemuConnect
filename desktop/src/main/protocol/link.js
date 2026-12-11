'use strict'

/**
 * 已配对设备之间的信任链路。
 *
 * 握手（与 Android 端 linkOver / handleLinkIncoming 一致）：
 *   发起方  -> LINK_HELLO  {id, pub, nonce: A, port, port6}
 *   接收方  -> LINK_CHALLENGE {nonce: B}
 *   发起方  -> LINK_AUTH   {proof = sign("link:A:B")}
 *   接收方  -> LINK_OK     {proof = sign("link-ok:A:B")}
 *
 * 双向签名是重点：只验发起方等于「谁都能冒充已配对设备来推消息」。
 */

const { LineStream, writeJson } = require('./lines')
const crypto = require('./crypto')

const PROTOCOL = 'demu-pair-v1'

class LinkSession {
  constructor (socket, stream, peerId, peerPort, handlers = {}) {
    this.socket = socket
    this.stream = stream
    this.peerId = peerId
    this.peerPort = peerPort
    this.closed = false
    this.mode = handlers.mode || 'lan'
    this._onMessage = handlers.onMessage || (() => {})
    this._onClose = handlers.onClose || (() => {})
    this.lastSeen = Date.now()
    this._started = false

    socket.setNoDelay(true)
    socket.setTimeout(0)

    this._onSocketClose = () => this._finish()
    socket.on('close', this._onSocketClose)
    socket.on('error', this._onSocketClose)

    // 默认立刻开始消费；引擎里必须等这条会话登记进 links 之后再 begin()，
    // 否则握手后紧跟着的第一批消息会因为「查不到会话」而回不出去。
    if (!handlers.deferStart) this.begin()
  }

  begin () {
    if (this._started || this.closed) return
    this._started = true
    this.stream.start(line => {
      this.lastSeen = Date.now()
      let message
      try {
        message = JSON.parse(line)
      } catch (_) {
        return
      }
      try {
        this._onMessage(this.peerId, message)
      } catch (_) {
        // 单条消息处理失败不影响链路
      }
    })
  }

  send (message) {
    if (this.closed) return Promise.reject(new Error('链路已断开'))
    return writeJson(this.socket, message).catch(error => {
      this._finish()
      throw error
    })
  }

  _finish () {
    if (this.closed) return
    this.closed = true
    this.stream.detach()
    try {
      this.socket.destroy()
    } catch (_) {}
    this._onClose(this.peerId, this.mode)
  }

  close () {
    this._finish()
  }
}

/** 出站：拨号并完成签名握手。 */
async function dialLink ({ socket, identity, stored, ourPort, ourPort6 = 0, onMessage, onClose, mode = 'lan', deferStart = false }) {
  const stream = new LineStream(socket)
  const nonceA = crypto.randomNonce()
  await writeJson(socket, {
    type: 'LINK_HELLO',
    protocol: PROTOCOL,
    id: identity.id,
    name: identity.name,
    pub: identity.publicKey,
    nonce: nonceA,
    port: ourPort,
    port6: ourPort6,
    node: ''
  })

  const challenge = JSON.parse(await stream.readLine(10000))
  if (challenge.type !== 'LINK_CHALLENGE') throw new Error('重连挑战无效')

  const nonceB = String(challenge.nonce || '')
  await writeJson(socket, {
    type: 'LINK_AUTH',
    proof: crypto.sign(identity.privateKey, `link:${nonceA}:${nonceB}`)
  })

  const ok = JSON.parse(await stream.readLine(10000))
  if (ok.type !== 'LINK_OK') throw new Error(ok.message || '重连被拒绝')
  if (!crypto.verify(stored.publicKey, `link-ok:${nonceA}:${nonceB}`, ok.proof)) {
    throw new Error('对方身份校验失败')
  }

  return new LinkSession(socket, stream, stored.id, stored.lastPort, { onMessage, onClose, mode, deferStart: Boolean(deferStart) })
}

/** 入站：校验对方是已配对且公钥一致的设备。 */
async function acceptLink ({ socket, stream: existingStream, hello, store, identity, ourPort, onMessage, onClose, mode = 'lan', deferStart = false }) {
  const peerId = String(hello.id || '')
  const stored = store.peers.find(peer => peer.id === peerId)
  if (!stored) throw new Error('未配对设备')

  let matches = false
  try {
    matches = crypto.normalizePublic(hello.pub) === crypto.normalizePublic(stored.publicKey)
  } catch (_) {
    matches = false
  }
  if (!matches) throw new Error('公钥与配对记录不一致')

  const stream = existingStream || new LineStream(socket)
  const nonceA = String(hello.nonce || '')
  const nonceB = crypto.randomNonce()
  await writeJson(socket, { type: 'LINK_CHALLENGE', nonce: nonceB })

  const auth = JSON.parse(await stream.readLine(10000))
  if (auth.type !== 'LINK_AUTH') throw new Error('重连认证无效')
  if (!crypto.verify(stored.publicKey, `link:${nonceA}:${nonceB}`, auth.proof)) {
    throw new Error('重连签名校验失败')
  }

  await writeJson(socket, {
    type: 'LINK_OK',
    proof: crypto.sign(identity.privateKey, `link-ok:${nonceA}:${nonceB}`)
  })

  const peerPort = Number(hello.port6 && isIPv6(socket.remoteAddress) ? hello.port6 : hello.port) || 0
  return { session: new LinkSession(socket, stream, stored.id, peerPort, { onMessage, onClose, mode, deferStart: Boolean(deferStart) }), peer: stored, peerPort }
}

function isIPv6 (address) {
  return Boolean(address) && address.includes(':')
}

module.exports = { PROTOCOL, LinkSession, dialLink, acceptLink }