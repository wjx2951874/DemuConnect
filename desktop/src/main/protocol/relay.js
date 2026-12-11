'use strict'

/**
 * 公网中继：两台设备都不在同一局域网时，各自连到中继，由中继把两条 TCP 拼成一条。
 *
 * 协议（与 Android 端 RelayClient 一致）：
 *   客户端发  "DEMU1 pair <selfId> <peerId> <token> <tag>\n"
 *   中继回    "READY\n"  之后这条 socket 就是纯管道，byte-for-byte 转发。
 *
 * 端点和令牌与 Android 端共用：两端必须落在同一台中继上，否则互相看不见，
 * 所以这里保持和 RelayEndpoints 完全相同的顺序（国内主 / 香港备）。
 */

const net = require('net')

const ENDPOINTS = [
  { host: '122.51.16.195', port: 8443 },
  { host: '47.86.39.70', port: 8443 }
]

const TOKEN = 'be55628694d58da7'

let activeIndex = 0

function available () {
  return true
}

/** 逐字节读一行，读到换行即止，剩余字节 unshift 回去（后面是纯二进制管道）。 */
function readLine (socket, timeoutMs) {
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
        if (buffer.length > 4096) {
          cleanup()
          reject(new Error('中继握手行过长'))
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
      reject(new Error('中继断开'))
    }
    const timer = setTimeout(() => {
      cleanup()
      reject(new Error('中继等待对端超时'))
    }, timeoutMs)
    socket.on('data', onData)
    socket.on('error', onError)
    socket.on('close', onClose)
  })
}

/**
 * 请求一条到指定设备的管道，等到 READY 才返回。
 * 主台不通自动切备台，保证两端选路顺序一致。
 */
async function openPair (selfId, peerId, tag, waitMs = 19000) {
  const order = [activeIndex, ...ENDPOINTS.map((_, i) => i).filter(i => i !== activeIndex)]
  let failure = null
  for (const index of order) {
    const endpoint = ENDPOINTS[index]
    const socket = net.connect({ host: endpoint.host, port: endpoint.port })
    socket.setNoDelay(true)
    socket.setTimeout(8000)
    try {
      await new Promise((resolve, reject) => {
        socket.once('connect', resolve)
        socket.once('error', reject)
        socket.once('timeout', () => reject(new Error('中继连接超时')))
      })
      socket.write(`DEMU1 pair ${selfId} ${peerId} ${TOKEN} ${tag}\n`)
      socket.setTimeout(0)
      socket.resume()
      const line = await readLine(socket, waitMs)
      if (line === 'READY') {
        activeIndex = index
        return socket
      }
      if (line.startsWith('ERR')) throw new Error(`中继拒绝：${line}`)
      throw new Error(`中继握手异常：${line}`)
    } catch (error) {
      failure = error
      socket.destroy()
    }
  }
  throw failure || new Error('中继不可达')
}

module.exports = { available, openPair, ENDPOINTS, TOKEN }