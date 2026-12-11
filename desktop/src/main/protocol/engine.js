'use strict'

/**
 * 桌面端引擎：把发现、配对、链路、文件、剪贴板串成一个可以给 UI 用的对象。
 *
 * 不含任何 Electron 依赖，node test/protocol.test.js 可以脱离图形界面验证协议。
 */

const net = require('net')
const crypto = require('./crypto')
const { Store, PERMISSIONS } = require('./store')
const { Discovery } = require('./discovery')
const { LineStream, writeJson } = require('./lines')
const { PROTOCOL, LinkSession, dialLink, acceptLink } = require('./link')
const { FileHub } = require('./files')
const netutil = require('./netutil')
const relay = require('./relay')
const { EventEmitter } = require('events')

class Engine extends EventEmitter {
  constructor (options = {}) {
    super()
    this.dataDir = options.dataDir
    this.options = options
    this.store = new Store(this.dataDir)
    this.discovery = new Discovery()
    this.files = new FileHub({
      store: this.store,
      sendToPeer: (peerId, message) => this.sendToPeer(peerId, message),
      dataEndpoint: peerId => this.dataEndpoint(peerId),
      log: text => this.log(text)
    })

    this.server = null
    this.serverPort = 0
    this.links = new Map() // peerId -> LinkSession
    this.dialing = new Set()
    this.peerInfo = new Map() // peerId -> 对方上报的电量等
    this.peerGrants = new Map() // peerId -> 对方允许我做的事
    this.nearby = new Map() // 附近未配对设备
    this.reconnectTimers = new Map()
    this.heartbeat = null
    this.clipboardHashes = { applied: '', sent: '' }

    this.pairing = {
      phase: 'idle', // idle | connecting | confirm | waiting | success | error
      direction: '',
      code: '',
      peerName: '',
      message: '',
      peerId: ''
    }
    this._pairPending = null

    this.files.on('update', state => this.emit('transfer', state))
    this.files.on('saved', info => {
      this.emit('saved', info)
      this.notify('文件已保存', info.name)
    })
    this.files.on('incoming', offer => this.emit('incoming-file', offer))
  }

  log (text) {
    this.emit('log', text)
  }

  notify (title, body) {
    this.emit('notify', { title, body })
  }

  // ---------------- 生命周期 ----------------

  async start () {
    await this._listen()
    if (!this.options.noDiscovery) {
      this.discovery.start(() => ({
        id: this.store.identity.id,
        name: this.store.identity.name,
        pub: this.store.identity.publicKey,
        port: this.serverPort,
        port6: 0,
        ip6: netutil.globalIPv6()[0] || ''
      }), this.store.identity.id)

      this.discovery.on('peer', peer => this._onDiscovered(peer))
      this.discovery.on('error', error => this.log(`发现服务异常：${error.message}`))
    }

    this.heartbeat = setInterval(() => this._tick(), 3000)
    this.emit('changed')
  }

  async _listen () {
    this.server = net.createServer(socket => this._onConnection(socket))
    await new Promise((resolve, reject) => {
      this.server.once('error', reject)
      this.server.listen(0, '0.0.0.0', () => {
        this.serverPort = this.server.address().port
        resolve()
      })
    })
    this.log(`监听端口 ${this.serverPort}`)
  }

  stop () {
    if (this.heartbeat) clearInterval(this.heartbeat)
    this.heartbeat = null
    this.discovery.stop()
    for (const timer of this.reconnectTimers.values()) clearTimeout(timer)
    this.reconnectTimers.clear()
    for (const link of this.links.values()) link.close()
    this.links.clear()
    if (this.server) this.server.close()
  }

  // ---------------- 入站连接 ----------------

  async _onConnection (socket) {
    socket.setTimeout(60000)
    try {
      const line = await readHandshakeLine(socket)
      if (!line) {
        socket.destroy()
        return
      }
      let message
      try {
        message = JSON.parse(line)
      } catch (_) {
        socket.destroy()
        return
      }
      const type = message.type
      if (type === 'FILE_DATA_CONNECT' || type === 'SCREEN_DATA_CONNECT') {
        socket.setTimeout(0)
        const handled = this.files.handleDataConnection(socket, message)
        if (!handled) socket.destroy()
        return
      }
      if (type === 'LINK_HELLO') {
        await this._acceptLink(socket, message)
        return
      }
      if (type === 'PAIR_REQ') {
        this._acceptPair(socket, message)
        return
      }
      socket.destroy()
    } catch (error) {
      this.log(`入站连接失败：${error.message}`)
      socket.destroy()
    }
  }

  async _acceptLink (socket, hello) {
    socket.setTimeout(0)
    socket.resume()
    const stream = new LineStream(socket)
    try {
      const { session } = await acceptLink({
        socket,
        stream,
        hello,
        store: this.store,
        identity: this.store.identity,
        ourPort: this.serverPort,
        mode: 'lan',
        deferStart: true,
        onMessage: (peerId, message) => this._onLinkMessage(peerId, message),
        onClose: (peerId, mode) => this._onLinkClosed(peerId, mode)
      })
      this._adoptSession(session)
    } catch (error) {
      this.log(`拒绝入站链路：${error.message}`)
      socket.destroy()
    }
  }

  _acceptPair (socket, request) {
    if (this._pairPending) {
      socket.destroy()
      return
    }
    const peerId = String(request.id || '')
    const peerName = String(request.name || 'Android 设备')
    const peerEphemeral = String(request.epub || '')
    const nonceA = String(request.nonce || '')
    if (!peerId || !peerEphemeral || !nonceA) {
      socket.destroy()
      return
    }

    const ephemeral = crypto.ephemeralKeyPair()
    const nonceB = crypto.randomNonce()
    const secret = crypto.sharedSecret(ephemeral.privateKey, peerEphemeral)
    const code = crypto.pairingCode(secret, nonceA, nonceB)

    socket.resume()
    const stream = new LineStream(socket)
    const peerPort = Number(request.port) || 0
    const peer = {
      id: peerId,
      name: peerName,
      publicKey: crypto.normalizePublic(String(request.pub || '')),
      lastIp: socket.remoteAddress?.replace(/^::ffff:/, '') || '',
      lastPort: peerPort,
      pairedAt: Date.now()
    }

    this._pairPending = { socket, stream, secret, code, peer, nonceA, nonceB, initiator: false }
    this.pairing = {
      phase: 'confirm',
      direction: 'incoming',
      code,
      peerName,
      message: '对方请求配对，请核对两台设备上的数字是否一致',
      peerId
    }
    this.emit('changed')

    writeJson(socket, {
      type: 'PAIR_RESP',
      protocol: PROTOCOL,
      id: this.store.identity.id,
      name: this.store.identity.name,
      pub: this.store.identity.publicKey,
      epub: ephemeral.publicKey,
      nonce: nonceB
    }).catch(() => this._failPair('配对响应发送失败'))
  }

  // ---------------- 出站配对 ----------------

  async pair (peerId) {
    const target = this.nearby.get(peerId) || this.store.getPeer(peerId)
    if (!target) throw new Error('设备不在附近')
    if (this._pairPending) throw new Error('已有进行中的配对')

    this.pairing = {
      phase: 'connecting',
      direction: 'outgoing',
      code: '',
      peerName: target.name,
      message: '正在连接',
      peerId
    }
    this.emit('changed')

    const socket = net.connect({ host: target.ip, port: target.port })
    socket.setTimeout(15000)
    try {
      await new Promise((resolve, reject) => {
        socket.once('connect', resolve)
        socket.once('error', reject)
        socket.once('timeout', () => reject(new Error('连接超时')))
      })
      socket.setTimeout(0)
      socket.resume()
      const stream = new LineStream(socket)
      const ephemeral = crypto.ephemeralKeyPair()
      const nonceA = crypto.randomNonce()

      await writeJson(socket, {
        type: 'PAIR_REQ',
        protocol: PROTOCOL,
        id: this.store.identity.id,
        name: this.store.identity.name,
        pub: this.store.identity.publicKey,
        epub: ephemeral.publicKey,
        nonce: nonceA,
        port: this.serverPort,
        port6: 0,
        node: ''
      })

      const response = JSON.parse(await stream.readLine(20000))
      if (response.type !== 'PAIR_RESP') throw new Error('配对响应无效')

      const secret = crypto.sharedSecret(ephemeral.privateKey, String(response.epub || ''))
      const nonceB = String(response.nonce || '')
      const code = crypto.pairingCode(secret, nonceA, nonceB)
      const peer = {
        id: String(response.id || peerId),
        name: String(response.name || target.name),
        publicKey: crypto.normalizePublic(String(response.pub || '')),
        lastIp: target.ip,
        lastPort: target.port,
        pairedAt: Date.now()
      }

      this._pairPending = { socket, stream, secret, code, peer, nonceA, nonceB, initiator: true }
      this.pairing = {
        phase: 'confirm',
        direction: 'outgoing',
        code,
        peerName: peer.name,
        message: '请核对两台设备上的数字是否一致',
        peerId: peer.id
      }
      this.emit('changed')
    } catch (error) {
      socket.destroy()
      this._failPair(error.message)
    }
  }

  /** 用户点了「一致，确认配对」。 */
  async confirmPair () {
    const pending = this._pairPending
    if (!pending) throw new Error('没有进行中的配对')
    this.pairing = { ...this.pairing, phase: 'waiting', message: '等待对方确认' }
    this.emit('changed')

    try {
      await writeJson(pending.socket, {
        type: 'PAIR_CONFIRM',
        mac: crypto.hmac(pending.secret, `confirm:${pending.code}`)
      })
      const line = await pending.stream.readLine(60000)
      const message = JSON.parse(line)
      if (message.type !== 'PAIR_CONFIRM') throw new Error('确认消息无效')
      if (!crypto.verifyHmac(pending.secret, `confirm:${pending.code}`, message.mac)) {
        throw new Error('确认码校验失败')
      }

      this.store.upsertPeer(pending.peer)
      this.nearby.delete(pending.peer.id)
      this._pairPending = null
      this.pairing = {
        phase: 'success',
        direction: '',
        code: '',
        peerName: pending.peer.name,
        message: '配对该设备成功',
        peerId: pending.peer.id
      }

      // 配对通道已经双向验证过，直接升级成链路，不用再拨一次。
      const session = new LinkSession(pending.socket, pending.stream, pending.peer.id, pending.peer.lastPort, {
        mode: 'lan',
        deferStart: true,
        onMessage: (peerId, msg) => this._onLinkMessage(peerId, msg),
        onClose: (peerId, mode) => this._onLinkClosed(peerId, mode)
      })
      this._adoptSession(session)
      this.emit('changed')
      return pending.peer
    } catch (error) {
      this._failPair(error.message)
      throw error
    }
  }

  cancelPair () {
    const pending = this._pairPending
    this._pairPending = null
    if (pending) {
      try {
        pending.socket.destroy()
      } catch (_) {}
    }
    this.pairing = { phase: 'idle', direction: '', code: '', peerName: '', message: '', peerId: '' }
    this.emit('changed')
  }

  _failPair (message) {
    const pending = this._pairPending
    this._pairPending = null
    if (pending) {
      try {
        pending.socket.destroy()
      } catch (_) {}
    }
    this.pairing = { ...this.pairing, phase: 'error', message: message || '配对失败' }
    this.emit('changed')
  }

  // ---------------- 已配对链路 ----------------

  _adoptSession (session) {
    const existing = this.links.get(session.peerId)
    if (existing && existing !== session) existing.close()
    this.links.set(session.peerId, session)
    // 先登记再开始消费：握手后立刻到达的消息要能通过 sendToPeer 回到对端。
    session.begin()
    this.log(`链路已建立：${this.store.getPeer(session.peerId)?.name || session.peerId}（${session.mode}）`)
    // 链路一好就互推授权，避免界面上入口一直灰着。
    this._pushGrants(session.peerId)
    this.sendToPeer(session.peerId, { type: 'INFO_REQ' })
    this.emit('changed')
  }

  _onLinkClosed (peerId, mode) {
    const session = this.links.get(peerId)
    if (session && session.closed) this.links.delete(peerId)
    this.log(`链路断开：${this.store.getPeer(peerId)?.name || peerId}`)
    this.emit('changed')
    // 断链常见原因是换了网络，稍等一下用新地址补连一次。
    const stored = this.store.getPeer(peerId)
    if (stored && !this.reconnectTimers.has(peerId)) {
      const timer = setTimeout(() => {
        this.reconnectTimers.delete(peerId)
        if (!this.links.has(peerId)) this.connect(peerId, { silent: true })
      }, 1500)
      this.reconnectTimers.set(peerId, timer)
    }
  }

  _onDiscovered (peer) {
    const stored = this.store.getPeer(peer.id)
    if (!stored) {
      this.nearby.set(peer.id, peer)
      this.emit('changed')
      return
    }
    // 广播里的地址就是它现在的真实地址，先落库再重估。
    if (peer.sameSubnet && (stored.lastIp !== peer.ip || stored.lastPort !== peer.port)) {
      this.store.upsertPeer({ ...stored, lastIp: peer.ip, lastPort: peer.port })
      this.emit('changed')
    }
    if (!this.links.has(peer.id) && !this.dialing.has(peer.id)) this.connect(peer.id, { silent: true })
  }

  async connect (peerId, options = {}) {
    if (this.links.has(peerId) || this.dialing.has(peerId)) return true
    const stored = this.store.getPeer(peerId)
    if (!stored) return false
    this.dialing.add(peerId)
    try {
      if (stored.lastIp && stored.lastPort) {
        const ok = await this._dialDirect(stored)
        if (ok) return true
      }
      if (this.store.settings.allowRelay) {
        const ok = await this._dialRelay(stored)
        if (ok) return true
      }
      if (!options.silent) this.log('连接失败：对方不在线或不在同一网络')
      return false
    } finally {
      this.dialing.delete(peerId)
    }
  }

  async _dialDirect (stored) {
    const socket = net.connect({ host: stored.lastIp, port: stored.lastPort })
    socket.setTimeout(8000)
    try {
      await new Promise((resolve, reject) => {
        socket.once('connect', resolve)
        socket.once('error', reject)
        socket.once('timeout', () => reject(new Error('连接超时')))
      })
      socket.setTimeout(0)
      const session = await dialLink({
        socket,
        identity: this.store.identity,
        stored,
        ourPort: this.serverPort,
        mode: 'lan',
        deferStart: true,
        onMessage: (peerId, message) => this._onLinkMessage(peerId, message),
        onClose: (peerId, mode) => this._onLinkClosed(peerId, mode)
      })
      this._adoptSession(session)
      return true
    } catch (error) {
      socket.destroy()
      return false
    }
  }

  async _dialRelay (stored) {
    if (!relay.available()) return false
    try {
      const socket = await relay.openPair(this.store.identity.id, stored.id, 'link')
      const session = await dialLink({
        socket,
        identity: this.store.identity,
        stored,
        ourPort: this.serverPort,
        mode: 'relay',
        deferStart: true,
        onMessage: (peerId, message) => this._onLinkMessage(peerId, message),
        onClose: (peerId, mode) => this._onLinkClosed(peerId, mode)
      })
      this._adoptSession(session)
      return true
    } catch (error) {
      this.log(`中继连接失败：${error.message}`)
      return false
    }
  }

  sendToPeer (peerId, message) {
    const session = this.links.get(peerId)
    if (!session) return Promise.resolve(false)
    if (process.env.DEBUG_LINK) this.log(`-> ${message.type}`)
    return session.send(message).then(() => true).catch(() => false)
  }

  dataEndpoint (peerId) {
    const session = this.links.get(peerId)
    if (!session) return null
    // 中继链路没有直连端口，数据面走不了（与 Android 端一致）。
    if (session.mode === 'relay') return null
    const address = session.socket.remoteAddress?.replace(/^::ffff:/, '')
    if (!address || !session.peerPort) return null
    return { host: address, port: session.peerPort }
  }

  disconnect (peerId) {
    const session = this.links.get(peerId)
    if (session) session.close()
  }

  // ---------------- 链路消息 ----------------

  _onLinkMessage (peerId, message) {
    if (process.env.DEBUG_LINK) this.log(`<- ${message.type}`)
    switch (message.type) {
      case 'PING':
        this.sendToPeer(peerId, { type: 'PONG' })
        return
      case 'PONG':
        return
      case 'INFO_REQ':
        this.sendToPeer(peerId, this._infoPayload(peerId))
        return
      case 'INFO_RES':
        this._applyInfo(peerId, message)
        return
      case 'GRANTS':
        this.peerGrants.set(peerId, Array.isArray(message.grants) ? message.grants : [])
        this.emit('changed')
        return
      case 'CLIPBOARD_SET':
        return this._onRemoteClipboard(peerId, message)
      default:
        this.files.onLinkMessage(peerId, message)
    }
  }

  _infoPayload (peerId) {
    return {
      type: 'INFO_RES',
      battery: -1,
      charging: false,
      network: '有线网络',
      ip: netutil.preferredIPv4(),
      port: this.serverPort,
      ip6: netutil.globalIPv6()[0] || '',
      port6: 0,
      model: this.store.identity.name,
      deviceModel: 'Windows 电脑',
      brand: 'Demu',
      sdk: 0,
      grants: this.store.grantsOf(peerId)
    }
  }

  _applyInfo (peerId, message) {
    this.peerInfo.set(peerId, {
      battery: Number(message.battery),
      charging: Boolean(message.charging),
      network: String(message.network || ''),
      model: String(message.model || ''),
      deviceModel: String(message.deviceModel || ''),
      ip: String(message.ip || ''),
      updatedAt: Date.now()
    })
    if (Array.isArray(message.grants)) this.peerGrants.set(peerId, message.grants)
    const stored = this.store.getPeer(peerId)
    const ip = String(message.ip || '')
    const port = Number(message.port) || 0
    if (stored && netutil.isPrivateIPv4(ip) && port > 0 && (stored.lastIp !== ip || stored.lastPort !== port)) {
      this.store.upsertPeer({ ...stored, lastIp: ip, lastPort: port })
    }
    this.emit('changed')
  }

  _pushGrants (peerId) {
    this.sendToPeer(peerId, { type: 'GRANTS', grants: this.store.grantsOf(peerId) })
  }

  _tick () {
    for (const [peerId, session] of this.links) {
      if (session.closed) continue
      session.send({ type: 'PING' }).catch(() => {})
      session.ticks = (session.ticks || 0) + 1
      if (session.ticks % 5 === 0) session.send({ type: 'INFO_REQ' }).catch(() => {})
    }
    // 心跳之外顺手兜底：已配对但掉线的设备，30 秒补一次直连。
    this._reconnectSweep = (this._reconnectSweep || 0) + 1
    if (this._reconnectSweep % 10 === 0) {
      for (const peer of this.store.peers) {
        if (!this.links.has(peer.id) && !this.dialing.has(peer.id) && peer.lastIp) {
          this.connect(peer.id, { silent: true })
        }
      }
    }
  }

  // ---------------- 剪贴板 ----------------

  broadcastClipboard (text) {
    const value = String(text || '')
    if (!value.trim()) return
    const hash = sha256(value)
    if (hash === this.clipboardHashes.sent) return
    this.clipboardHashes.sent = hash
    for (const peerId of this.links.keys()) {
      this.sendToPeer(peerId, { type: 'CLIPBOARD_SET', text: value, sentAt: Date.now() })
    }
    this.emit('clipboard-sent', { text: value, at: Date.now() })
  }

  _onRemoteClipboard (peerId, message) {
    if (!this.store.isAllowed(peerId, 'clipboard')) {
      this.log(`拒绝剪贴板：${this.store.getPeer(peerId)?.name || peerId} 未获授权`)
      return
    }
    const text = String(message.text || '')
    if (!text) return
    const hash = sha256(text)
    if (hash === this.clipboardHashes.applied) return
    this.clipboardHashes.applied = hash
    this.clipboardHashes.sent = hash // 别把刚收到的内容再回传出去
    this.emit('clipboard', { text, peerId, at: Date.now() })
  }

  /** 本机剪贴板变化时由主进程调用，避免把自己改的回声再发一遍。 */
  onLocalClipboard (text) {
    const value = String(text || '')
    if (!value.trim()) return
    const hash = sha256(value)
    if (hash === this.clipboardHashes.applied) return
    this.broadcastClipboard(value)
  }

  // ---------------- 设置与权限 ----------------

  setGrant (peerId, permission, granted) {
    const grants = this.store.setGrant(peerId, permission, granted)
    this._pushGrants(peerId)
    this.emit('changed')
    return grants
  }

  patchSettings (patch) {
    const settings = this.store.patchSettings(patch)
    this.emit('changed')
    return settings
  }

  rename (name) {
    const cleaned = String(name || '').trim().slice(0, 32) || 'Windows 电脑'
    this.store.saveIdentity({ name: cleaned })
    this.emit('changed')
    return cleaned
  }

  removePeer (peerId) {
    this.disconnect(peerId)
    this.store.removePeer(peerId)
    this.emit('changed')
  }

  // ---------------- 给 UI 的快照 ----------------

  snapshot () {
    const peers = this.store.peers.map(peer => {
      const session = this.links.get(peer.id)
      return {
        id: peer.id,
        name: peer.name,
        ip: peer.lastIp,
        port: peer.lastPort,
        connected: Boolean(session && !session.closed),
        mode: session ? session.mode : '',
        info: this.peerInfo.get(peer.id) || null,
        grants: this.store.grantsOf(peer.id),
        peerGrants: this.peerGrants.get(peer.id) || null
      }
    })
    return {
      identity: {
        id: this.store.identity.id,
        name: this.store.identity.name,
        port: this.serverPort,
        ip: netutil.preferredIPv4(),
        ip6: netutil.globalIPv6()[0] || ''
      },
      peers,
      nearby: [...this.nearby.values()].map(peer => ({
        id: peer.id,
        name: peer.name,
        ip: peer.ip,
        port: peer.port
      })),
      pairing: { ...this.pairing },
      settings: { ...this.store.settings },
      permissions: PERMISSIONS,
      transfers: this.files.list,
      relayEnabled: relay.available()
    }
  }
}

// ---------------- 工具 ----------------

/**
 * 只读到第一个换行，剩下的字节原样 unshift 回 socket。
 * 数据连接握手行后面紧跟二进制，绝不能把它们读进行缓冲里丢掉。
 */
function readHandshakeLine (socket, timeoutMs = 30000) {
  return new Promise((resolve, reject) => {
    let buffer = Buffer.alloc(0)
    const cleanup = () => {
      socket.removeListener('data', onData)
      socket.removeListener('error', onError)
      socket.removeListener('close', onClose)
      clearTimeout(timer)
    }
    const onData = chunk => {
      buffer = buffer.length ? Buffer.concat([buffer, chunk]) : chunk
      const index = buffer.indexOf(0x0a)
      if (index === -1) {
        if (buffer.length > 8192) {
          cleanup()
          socket.destroy()
          reject(new Error('握手行过长'))
        }
        return
      }
      const line = buffer.subarray(0, index).toString('utf8').trim()
      const rest = buffer.subarray(index + 1)
      cleanup()
      socket.pause()
      if (rest.length) socket.unshift(rest)
      resolve(line)
    }
    const onError = error => {
      cleanup()
      reject(error)
    }
    const onClose = () => {
      cleanup()
      reject(new Error('连接已关闭'))
    }
    const timer = setTimeout(() => {
      cleanup()
      reject(new Error('握手超时'))
    }, timeoutMs)
    socket.on('data', onData)
    socket.on('error', onError)
    socket.on('close', onClose)
  })
}

function sha256 (text) {
  return cryptoHash(text)
}

function cryptoHash (text) {
  const nodeCrypto = require('crypto')
  return nodeCrypto.createHash('sha256').update(text, 'utf8').digest('hex')
}

module.exports = { Engine }