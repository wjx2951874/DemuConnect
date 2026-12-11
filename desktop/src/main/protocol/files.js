'use strict'

/**
 * 文件传输。控制面走链路 JSON，数据面另开裸 TCP，与 Android 端 FileTransferManager 对齐。
 *
 * 发送时序（少一步就会被对端当陌生连接丢掉）：
 *   FILE_OFFER -> FILE_ACCEPT -> FILE_STREAM_REQ(id, token, streams)
 *   -> [等待 80ms 让对端登记 token] -> FILE_DATA_CONNECT{start,end} -> 期望 "DATA_OK2"
 *   -> 灌字节 -> FILE_DONE{size, sha256} -> 等 FILE_COMPLETE
 *
 * 接收端两种都要认：带 start/end 的按偏移写盘（DATA_OK2），
 * 不带的按旧版顺序整份写入（DATA_OK）。
 */

const net = require('net')
const fs = require('fs')
const fsp = fs.promises
const path = require('path')
const crypto = require('crypto')
const { EventEmitter } = require('events')

const IO_BUFFER = 1 << 20

class FileHub extends EventEmitter {
  constructor (context) {
    super()
    this.ctx = context // { store, sendToPeer, dataEndpoint, log }
    this.transfers = new Map() // id -> 状态（给 UI 用）
    this.pendingAccept = new Map() // id -> resolve(bool)
    this.pendingComplete = new Map() // id -> resolve
    this.incoming = new Map() // id -> { offer, part, handle, session }
    this.pendingOffers = new Map() // 等待用户点「接收」的报价
    this.sessions = new Map() // id -> { token, streams, expectedBytes, receivedBytes, pending, broken, resolveAll }
  }

  _publish (state) {
    this.transfers.set(state.id, state)
    this.emit('update', { ...state })
  }

  get list () {
    return [...this.transfers.values()].sort((a, b) => b.startedAt - a.startedAt)
  }

  // ---------------- 发送 ----------------

  async sendFiles (peerId, filePaths) {
    for (const filePath of filePaths) {
      // 逐个排队发送：并发多文件会互相抢带宽，进度也不好看。
      try {
        await this._sendOne(peerId, filePath)
      } catch (error) {
        this.ctx.log(`发送失败 ${filePath}: ${error.message}`)
      }
    }
  }

  async _sendOne (peerId, filePath) {
    const stat = await fsp.stat(filePath)
    if (!stat.isFile()) {
      this.emit('rejected', { name: path.basename(filePath), reason: '暂时只支持发送单个文件，不支持文件夹' })
      throw new Error('不支持发送文件夹')
    }
    const id = crypto.randomUUID()
    const name = path.basename(filePath)
    const size = stat.size

    this._publish({
      id,
      peerId,
      name,
      size,
      direction: 'send',
      status: 'waiting',
      transferred: 0,
      message: '等待对方接收',
      startedAt: Date.now(),
      path: filePath
    })

    const accepted = new Promise(resolve => this.pendingAccept.set(id, resolve))
    const ok = await this.ctx.sendToPeer(peerId, {
      type: 'FILE_OFFER',
      id,
      name,
      size,
      mime: guessMime(name)
    })
    if (!ok) {
      this.pendingAccept.delete(id)
      return this._fail(id, '对方不在线')
    }

    const allow = await Promise.race([
      accepted,
      new Promise(resolve => setTimeout(() => resolve(false), 60000))
    ])
    this.pendingAccept.delete(id)
    if (!allow) {
      const current = this.transfers.get(id)
      if (current && current.status === 'waiting') this._fail(id, '对方未接收或超时')
      return
    }

    await this._sendContent(id, peerId, filePath, size)
  }

  async _sendContent (id, peerId, filePath, size) {
    this._publish({ ...this.transfers.get(id), status: 'transferring', message: '正在发送' })
    const endpoint = this.ctx.dataEndpoint(peerId)
    if (!endpoint) return this._fail(id, '对方没有可用的数据通道')

    const token = crypto.randomUUID()
    await this.ctx.sendToPeer(peerId, { type: 'FILE_STREAM_REQ', id, token, v: 2, streams: 1 })
    // 对端要先登记 token 才认这条连接，Android 端这里是 80ms。
    await delay(80)

    const socket = await this._openData(endpoint, { type: 'FILE_DATA_CONNECT', id, token, start: 0, end: size })
    const ack = socket.reply
    if (ack !== 'DATA_OK2' && ack !== 'DATA_OK') {
      socket.socket.destroy()
      return this._fail(id, `对端拒绝数据连接（${ack}）`)
    }

    const digest = crypto.createHash('sha256')
    const startMs = Date.now()
    let sent = 0
    let lastTick = 0

    try {
      const input = fs.createReadStream(filePath, { highWaterMark: IO_BUFFER })
      await new Promise((resolve, reject) => {
        input.on('data', chunk => {
          digest.update(chunk)
          sent += chunk.length
          const now = Date.now()
          if (now - lastTick > 200) {
            lastTick = now
            const speed = sent / 1024 / 1024 / Math.max(0.001, (now - startMs) / 1000)
            this._publish({
              ...this.transfers.get(id),
              transferred: sent,
              message: `正在发送 ${speed.toFixed(1)} MB/s`
            })
          }
          if (!socket.socket.write(chunk)) {
            input.pause()
            socket.socket.once('drain', () => input.resume())
          }
        })
        input.on('end', resolve)
        input.on('error', reject)
        socket.socket.on('error', reject)
        socket.socket.on('close', () => {
          if (sent < size) reject(new Error('数据通道中途断开'))
        })
      })
      socket.socket.end()
    } catch (error) {
      socket.socket.destroy()
      return this._fail(id, error.message)
    }

    const sha256 = digest.digest('hex')
    this._publish({ ...this.transfers.get(id), transferred: size, message: '等待对方确认落盘' })
    await this.ctx.sendToPeer(peerId, { type: 'FILE_DONE', id, size, sha256 })
  }

  _openData (endpoint, handshake) {
    return new Promise((resolve, reject) => {
      const socket = net.connect({ host: endpoint.host, port: endpoint.port })
      socket.setNoDelay(true)
      socket.setTimeout(20000)
      let buffer = ''
      const cleanup = () => {
        socket.removeListener('data', onData)
        socket.removeListener('error', onError)
        socket.removeListener('timeout', onTimeout)
      }
      const onData = chunk => {
        buffer += chunk.toString('utf8')
        const index = buffer.indexOf('\n')
        if (index === -1) return
        const reply = buffer.slice(0, index).trim()
        cleanup()
        socket.setTimeout(0)
        resolve({ socket, reply })
      }
      const onError = error => {
        cleanup()
        reject(error)
      }
      const onTimeout = () => {
        cleanup()
        socket.destroy()
        reject(new Error('数据连接超时'))
      }
      socket.on('data', onData)
      socket.on('error', onError)
      socket.on('timeout', onTimeout)
      socket.on('connect', () => {
        socket.write(JSON.stringify(handshake) + '\n')
      })
    })
  }

  _fail (id, message) {
    const current = this.transfers.get(id)
    if (current) this._publish({ ...current, status: 'failed', message })
    this.ctx.log(`传输失败 ${id}: ${message}`)
  }

  // ---------------- 控制面消息 ----------------

  onLinkMessage (peerId, message) {
    switch (message.type) {
      case 'FILE_OFFER':
        return this._onOffer(peerId, message)
      case 'FILE_ACCEPT':
        this.pendingAccept.get(message.id)?.(true)
        return
      case 'FILE_REJECT': {
        this.pendingAccept.get(message.id)?.(false)
        const current = this.transfers.get(message.id)
        if (current) {
          this._publish({
            ...current,
            status: 'rejected',
            message: message.reason || '对方拒绝接收'
          })
        }
        return
      }
      case 'FILE_STREAM_REQ': {
        const id = message.id
        const token = message.token
        if (!id || !token) return
        const expected = this.incoming.get(id)?.offer?.size || 0
        this.sessions.set(id, {
          token,
          streams: Math.max(1, Math.min(8, Number(message.streams) || 1)),
          expectedBytes: expected,
          receivedBytes: 0,
          openStreams: 0,
          broken: false,
          resolveAll: null,
          startedAt: Date.now()
        })
        return
      }
      case 'FILE_ACK':
        return
      case 'FILE_DONE':
        return this._onDone(message)
      case 'FILE_COMPLETE': {
        const current = this.transfers.get(message.id)
        if (current) {
          this._publish({ ...current, status: 'done', transferred: current.size, message: '已送达' })
        }
        this.pendingComplete.get(message.id)?.(true)
        this.pendingComplete.delete(message.id)
        return
      }
      case 'FILE_ERROR': {
        this._fail(message.id, message.message || '传输失败')
        const incoming = this.incoming.get(message.id)
        if (incoming) this._abortIncoming(message.id, message.message || '传输失败')
        return
      }
      default:
    }
  }

  _onOffer (peerId, message) {
    const id = message.id
    if (!id) return
    const offer = {
      id,
      peerId,
      name: String(message.name || '文件'),
      size: Number(message.size) || 0,
      mime: String(message.mime || 'application/octet-stream')
    }
    if (!this.ctx.store.isAllowed(peerId, 'files')) {
      this.ctx.sendToPeer(peerId, { type: 'FILE_REJECT', id, reason: '对方未允许接收文件' })
      return
    }
    // 自动接收开关关掉时交给 UI 询问；默认自动收（桌面端没人守着确认框）。
    const auto = this.ctx.store.settings.autoAcceptFiles !== false
    if (auto) {
      this.accept(offer)
    } else {
      this.pendingOffers.set(id, offer)
      this.emit('incoming', offer)
    }
  }

  async accept (offer) {
    const dir = this.ctx.store.settings.receiveDir || defaultReceiveDir()
    await fsp.mkdir(dir, { recursive: true })
    const part = path.join(dir, `.${offer.id}.part`)
    const handle = await fsp.open(part, 'w+')
    this.incoming.set(offer.id, { offer, part, handle })

    this._publish({
      id: offer.id,
      peerId: offer.peerId,
      name: offer.name,
      size: offer.size,
      direction: 'receive',
      status: 'transferring',
      transferred: 0,
      message: '正在接收',
      startedAt: Date.now()
    })

    const ok = await this.ctx.sendToPeer(offer.peerId, { type: 'FILE_ACCEPT', id: offer.id })
    if (!ok) this._abortIncoming(offer.id, '连接已断开')
  }

  /** UI 上点了「接收」。 */
  acceptById (id) {
    const offer = this.pendingOffers.get(id)
    if (!offer) return false
    this.pendingOffers.delete(id)
    this.accept(offer)
    return true
  }

  rejectById (id) {
    const offer = this.pendingOffers.get(id)
    if (!offer) return false
    this.pendingOffers.delete(id)
    this.reject(offer)
    return true
  }

  reject (offer, reason = '对方拒绝接收') {
    this.ctx.sendToPeer(offer.peerId, { type: 'FILE_REJECT', id: offer.id, reason })
    this.emit('rejected', offer)
  }

  /** 接收端数据连接落点。返回值告诉调用方是不是我们已经接管的连接。 */
  handleDataConnection (socket, handshake) {
    const id = String(handshake.id || '')
    const token = String(handshake.token || '')
    const entry = this.incoming.get(id)
    const session = this.sessions.get(id)
    if (!entry || !session || session.token !== token) {
      socket.destroy()
      return false
    }

    const ranged = Object.prototype.hasOwnProperty.call(handshake, 'start') &&
      Object.prototype.hasOwnProperty.call(handshake, 'end')
    session.openStreams += 1

    socket.setNoDelay(true)
    socket.setTimeout(60000)

    const finish = broken => {
      if (broken) session.broken = true
      session.openStreams = Math.max(0, session.openStreams - 1)
      if (session.openStreams === 0) session.resolveAll?.()
    }

    ;(async () => {
      let completed = false
      try {
        socket.write(ranged ? 'DATA_OK2\n' : 'DATA_OK\n')
        if (!ranged) {
          const from = 0
          let position = 0
          for await (const chunk of socket) {
            await entry.handle.write(chunk, 0, chunk.length, from + position)
            position += chunk.length
            this._bumpReceive(id, session, chunk.length)
          }
          completed = true
          return
        }

        const from = Number(handshake.start)
        const to = Number(handshake.end)
        const size = entry.offer.size
        if (!(from >= 0) || !(to >= from) || (size > 0 && to > size)) {
          throw new Error('数据段范围无效')
        }
        let position = from
        for await (const chunk of socket) {
          const room = to - position
          if (room <= 0) break
          const slice = chunk.length > room ? chunk.subarray(0, room) : chunk
          await entry.handle.write(slice, 0, slice.length, position)
          position += slice.length
          this._bumpReceive(id, session, slice.length)
        }
        completed = position === to
      } catch (error) {
        this.ctx.log(`接收数据出错 ${id}: ${error.message}`)
      } finally {
        socket.destroy()
        finish(!completed)
      }
    })()

    return true
  }

  _bumpReceive (id, session, bytes) {
    session.receivedBytes += bytes
    const current = this.transfers.get(id)
    if (!current) return
    const now = Date.now()
    if (now - (session.lastUi || 0) < 200 && session.receivedBytes < session.expectedBytes) return
    session.lastUi = now
    const elapsed = Math.max(1, now - session.startedAt)
    const speed = session.receivedBytes / 1024 / 1024 / (elapsed / 1000)
    this._publish({
      ...current,
      transferred: session.receivedBytes,
      message: `正在接收 ${speed.toFixed(1)} MB/s`
    })
  }

  async _onDone (message) {
    const id = message.id
    if (!id) return
    const entry = this.incoming.get(id)
    const session = this.sessions.get(id)
    if (!entry) return

    if (session) {
      // 控制面的 FILE_DONE 经常比最后几 KB 先到，必须等数据连接收完再校验。
      await new Promise(resolve => {
        if (session.openStreams === 0 && session.receivedBytes >= session.expectedBytes) return resolve()
        session.resolveAll = resolve
        setTimeout(resolve, 60000)
      })
      if (session.broken) {
        return this._abortIncoming(id, `连接中断，文件不完整（${session.receivedBytes}/${session.expectedBytes} 字节）`)
      }
      if (session.expectedBytes > 0 && session.receivedBytes !== session.expectedBytes) {
        return this._abortIncoming(id, `文件字节不完整（${session.receivedBytes}/${session.expectedBytes}）`)
      }
    }

    try {
      await entry.handle.close()
      const stat = await fsp.stat(entry.part)
      const expected = Number(message.size) || entry.offer.size
      if (expected > 0 && stat.size !== expected) {
        throw new Error(`文件大小不一致：${stat.size}/${expected}`)
      }
      if (message.sha256) {
        const actual = await hashFile(entry.part)
        if (actual !== message.sha256) throw new Error('文件校验失败')
      }
      const target = await uniquePath(path.dirname(entry.part), sanitize(entry.offer.name))
      await fsp.rename(entry.part, target)
      this.incoming.delete(id)
      this.sessions.delete(id)
      this._publish({
        ...this.transfers.get(id),
        status: 'done',
        transferred: stat.size,
        message: '已保存',
        path: target
      })
      await this.ctx.sendToPeer(entry.offer.peerId, { type: 'FILE_COMPLETE', id })
      this.emit('saved', { id, path: target, name: path.basename(target) })
    } catch (error) {
      this._abortIncoming(id, error.message)
    }
  }

  async _abortIncoming (id, message) {
    const entry = this.incoming.get(id)
    if (!entry) return
    this.incoming.delete(id)
    this.sessions.delete(id)
    try {
      await entry.handle.close()
    } catch (_) {}
    try {
      await fsp.unlink(entry.part)
    } catch (_) {}
    this._fail(id, message)
    await this.ctx.sendToPeer(entry.offer.peerId, { type: 'FILE_ERROR', id, message })
  }

  clearFinished () {
    for (const [id, state] of this.transfers) {
      if (state.status !== 'transferring' && state.status !== 'waiting') this.transfers.delete(id)
    }
  }
}

function delay (ms) {
  return new Promise(resolve => setTimeout(resolve, ms))
}

function defaultReceiveDir () {
  try {
    return path.join(require('electron').app.getPath('downloads'), 'DemuConnect')
  } catch (_) {
    return path.join(require('os').homedir(), 'Downloads', 'DemuConnect')
  }
}

function sanitize (name) {
  const cleaned = String(name || 'file').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').trim()
  return cleaned || 'file'
}

async function uniquePath (dir, name) {
  const ext = path.extname(name)
  const base = path.basename(name, ext)
  let candidate = path.join(dir, name)
  let index = 1
  while (true) {
    try {
      await fsp.access(candidate)
      candidate = path.join(dir, `${base} (${index})${ext}`)
      index += 1
    } catch (_) {
      return candidate
    }
  }
}

async function hashFile (filePath) {
  const digest = crypto.createHash('sha256')
  const stream = fs.createReadStream(filePath, { highWaterMark: IO_BUFFER })
  for await (const chunk of stream) digest.update(chunk)
  return digest.digest('hex')
}

const MIME = {
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.png': 'image/png',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.mp4': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.mp3': 'audio/mpeg',
  '.flac': 'audio/flac',
  '.pdf': 'application/pdf',
  '.zip': 'application/zip',
  '.apk': 'application/vnd.android.package-archive',
  '.txt': 'text/plain',
  '.md': 'text/markdown',
  '.json': 'application/json',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
}

function guessMime (name) {
  return MIME[path.extname(name).toLowerCase()] || 'application/octet-stream'
}

module.exports = { FileHub }