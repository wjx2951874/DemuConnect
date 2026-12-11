'use strict'

/**
 * 局域网发现。
 *
 * 与 Android 端 startDiscovery/handleIdentity 对齐：UDP 47821 广播，
 * 每 2 秒发一次 identity JSON，收到别人的广播就上报。
 * IPv6 组播（ff02::1:9 / 47822）在 Windows 上经常被防火墙拦，
 * 这里只在地址存在时附带 ip6 字段，不额外开组播，避免一启动就报错。
 */

const dgram = require('dgram')
const { EventEmitter } = require('events')
const netutil = require('./netutil')

const DISCOVERY_PORT = 47821
const PROTOCOL = 'demu-pair-v1'

class Discovery extends EventEmitter {
  constructor () {
    super()
    this.socket = null
    this.timer = null
    this.running = false
    this.payloadProvider = () => ({})
    this.selfId = ''
  }

  start (payloadProvider, selfId) {
    if (this.running) return
    this.payloadProvider = payloadProvider
    this.selfId = selfId
    this.running = true

    const socket = dgram.createSocket({ type: 'udp4', reuseAddr: true })
    this.socket = socket

    socket.on('error', error => {
      this.emit('error', error)
      // Windows 上端口被另一个实例占用是常见情况，收起监听但保留定时器不影响主流程。
      try {
        socket.close()
      } catch (_) {}
      this.socket = null
    })

    socket.on('message', (buffer, remote) => {
      if (!buffer || buffer.length === 0 || buffer.length > 4096) return
      let message
      try {
        message = JSON.parse(buffer.toString('utf8'))
      } catch (_) {
        return
      }
      if (message.type !== 'identity') return
      const peerId = String(message.id || '')
      if (!peerId || peerId === this.selfId) return
      const port = Number(message.port) || 0
      const port6 = Number(message.port6) || 0
      if (port <= 0 && port6 <= 0) return
      this.emit('peer', {
        id: peerId,
        name: String(message.name || 'Android 设备'),
        publicKey: String(message.pub || ''),
        ip: remote.address,
        port,
        port6,
        ip6: String(message.ip6 || ''),
        sameSubnet: netutil.sameSubnet(remote.address)
      })
    })

    socket.bind(DISCOVERY_PORT, () => {
      try {
        socket.setBroadcast(true)
      } catch (_) {}
      this._announce()
    })

    this.timer = setInterval(() => this._announce(), 2000)
  }

  _announce () {
    if (!this.socket || !this.running) return
    const payload = Buffer.from(JSON.stringify({
      type: 'identity',
      protocol: PROTOCOL,
      ...this.payloadProvider()
    }), 'utf8')
    for (const address of netutil.broadcastAddresses()) {
      this.socket.send(payload, 0, payload.length, DISCOVERY_PORT, address, () => {})
    }
  }

  stop () {
    this.running = false
    if (this.timer) clearInterval(this.timer)
    this.timer = null
    if (this.socket) {
      try {
        this.socket.close()
      } catch (_) {}
      this.socket = null
    }
  }
}

module.exports = { Discovery, DISCOVERY_PORT, PROTOCOL }