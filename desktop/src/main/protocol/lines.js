'use strict'

/**
 * TCP 行协议：控制连接上「一行一个 JSON」。
 *
 * 这里刻意不用「临时挂一次 data 监听读一行」的写法：
 * 握手应答和随后的业务消息经常落在同一个 TCP 段里，
 * 一次性读取会把后面的消息一起吞掉，表现就是「连上了但不发消息」。
 * 所以统一用 LineStream 持有缓冲，握手阶段 pull，进入会话后转 callback。
 */

class LineStream {
  constructor (socket, options = {}) {
    this.socket = socket
    this.maxLine = options.maxLine || 8 * 1024 * 1024
    this.buffer = Buffer.alloc(0)
    this.queue = []
    this.waiter = null
    this.consumer = null
    this.closed = false
    this.error = null

    this._onData = chunk => this._push(chunk)
    this._onError = error => this._fail(error)
    this._onClose = () => this._fail(new Error('连接已关闭'))
    socket.on('data', this._onData)
    socket.on('error', this._onError)
    socket.on('close', this._onClose)
  }

  _push (chunk) {
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk
    let index = this.buffer.indexOf(0x0a)
    while (index !== -1) {
      const line = this.buffer.subarray(0, index).toString('utf8').trim()
      this.buffer = this.buffer.subarray(index + 1)
      if (line) this._deliver(line)
      index = this.buffer.indexOf(0x0a)
    }
    if (this.buffer.length > this.maxLine) this.buffer = Buffer.alloc(0)
  }

  _deliver (line) {
    if (this.consumer) {
      try {
        this.consumer(line)
      } catch (_) {
        // 业务回调里的异常不能污染读循环
      }
      return
    }
    if (this.waiter) {
      const resolve = this.waiter
      this.waiter = null
      resolve(line)
      return
    }
    this.queue.push(line)
  }

  _fail (error) {
    if (this.closed) return
    this.closed = true
    this.error = error
    if (this.waiter) {
      const reject = this.waiterReject
      this.waiter = null
      this.waiterReject = null
      reject(error)
    }
  }

  /** 取一行；超时抛错。 */
  readLine (timeoutMs = 10000) {
    if (this.queue.length) return Promise.resolve(this.queue.shift())
    if (this.closed) return Promise.reject(this.error || new Error('连接已关闭'))
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.waiter === wrapped) {
          this.waiter = null
          this.waiterReject = null
        }
        reject(new Error('等待响应超时'))
      }, timeoutMs)
      const wrapped = line => {
        clearTimeout(timer)
        resolve(line)
      }
      this.waiter = wrapped
      this.waiterReject = error => {
        clearTimeout(timer)
        reject(error)
      }
    })
  }

  /** 切换到持续消费模式，缓冲里已有的消息会立即按序回放。 */
  start (onLine) {
    this.consumer = onLine
    const pending = this.queue
    this.queue = []
    for (const line of pending) {
      try {
        onLine(line)
      } catch (_) {
        // 同上
      }
    }
  }

  detach () {
    this.socket.removeListener('data', this._onData)
    this.socket.removeListener('error', this._onError)
    this.socket.removeListener('close', this._onClose)
  }
}

function writeJson (socket, object) {
  return new Promise((resolve, reject) => {
    if (!socket.writable) {
      reject(new Error('连接已关闭'))
      return
    }
    socket.write(JSON.stringify(object) + '\n', 'utf8', error => {
      if (error) reject(error)
      else resolve()
    })
  })
}

module.exports = { LineStream, writeJson }