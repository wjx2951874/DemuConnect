'use strict'

/**
 * 协议联通测试：两个引擎实例在 127.0.0.1 上走完整流程。
 *
 * 覆盖：ECDH 配对码一致性 -> 双向 HMAC 确认 -> 信任链路握手 ->
 *       心跳/设备信息 -> 剪贴板 -> 文件直传（含 SHA-256 校验）。
 * 跑法：node test/protocol.test.js
 */

const assert = require('assert')
const fs = require('fs')
const os = require('os')
const path = require('path')
const crypto = require('crypto')

const { Engine } = require('../src/main/protocol/engine')

let passed = 0
function ok (name) {
  passed += 1
  console.log(`  ✓ ${name}`)
}

function waitFor (predicate, timeoutMs = 8000, label = '条件') {
  return new Promise((resolve, reject) => {
    const started = Date.now()
    const tick = () => {
      let value = false
      try {
        value = predicate()
      } catch (_) {}
      if (value) return resolve(value)
      if (Date.now() - started > timeoutMs) return reject(new Error(`等待${label}超时`))
      setTimeout(tick, 50)
    }
    tick()
  })
}

function tempDir (name) {
  return fs.mkdtempSync(path.join(os.tmpdir(), `demu-${name}-`))
}

async function main () {
  const dirA = tempDir('a')
  const dirB = tempDir('b')

  const a = new Engine({ dataDir: dirA, noDiscovery: true })
  const b = new Engine({ dataDir: dirB, noDiscovery: true })

  b.patchSettings({ receiveDir: path.join(dirB, 'received') })
  a.store.saveIdentity({ name: '测试电脑' })
  b.store.saveIdentity({ name: '测试手机' })

  const logFile = process.env.LOGFILE
  const write = (tag, text) => {
    if (logFile) fs.appendFileSync(logFile, `${Date.now()} ${tag} ${text}\n`)
  }
  a.on('log', text => write('[A]', text))
  b.on('log', text => write('[B]', text))

  await a.start()
  await b.start()
  ok(`两端监听成功（A:${a.serverPort} B:${b.serverPort}）`)

  // ---- 1. 配对 ----
  a.nearby.set(b.store.identity.id, {
    id: b.store.identity.id,
    name: '测试手机',
    ip: '127.0.0.1',
    port: b.serverPort
  })

  await a.pair(b.store.identity.id)
  assert.strictEqual(a.pairing.phase, 'confirm', '发起方应进入确认阶段')
  await waitFor(() => b.pairing.phase === 'confirm', 5000, '接收方弹出确认')
  assert.strictEqual(a.pairing.code, b.pairing.code, '两端配对码必须一致')
  assert.match(a.pairing.code, /^\d{6}$/, '配对码应为 6 位数字')
  ok(`配对码一致：${a.pairing.code}`)

  await Promise.all([a.confirmPair(), b.confirmPair()])
  await waitFor(() => a.links.size === 1 && b.links.size === 1, 5000, '链路建立')
  ok('双向确认 + 信任链路建立')

  // ---- 2. 设备信息 ----
  await waitFor(() => a.peerInfo.get(b.store.identity.id), 6000, '收到对端 INFO_RES')
  const info = a.peerInfo.get(b.store.identity.id)
  assert.strictEqual(info.model, '测试手机', '对端应上报自己的设备名')
  assert.ok(Array.isArray(a.peerGrants.get(b.store.identity.id)), '应收到对端授权列表')
  ok('心跳与设备信息互通')

  // ---- 3. 剪贴板 ----
  const clipPromise = new Promise(resolve => b.once('clipboard', resolve))
  a.onLocalClipboard('来自电脑的剪贴板内容')
  const clip = await clipPromise
  assert.strictEqual(clip.text, '来自电脑的剪贴板内容')
  ok('剪贴板同步：电脑 -> 手机')

  const backPromise = new Promise(resolve => a.once('clipboard', resolve))
  b.onLocalClipboard('来自手机的回复')
  const back = await backPromise
  assert.strictEqual(back.text, '来自手机的回复')
  ok('剪贴板同步：手机 -> 电脑')

  // ---- 4. 文件传输 ----
  const payload = crypto.randomBytes(2 * 1024 * 1024 + 12345)
  const sourcePath = path.join(dirA, 'payload.bin')
  fs.writeFileSync(sourcePath, payload)

  const savedPromise = new Promise(resolve => b.once('saved', resolve))
  await a.files.sendFiles(b.store.identity.id, [sourcePath])
  const saved = await Promise.race([
    savedPromise,
    waitFor(() => false, 20000, '接收文件').catch(error => {
      throw error
    })
  ])

  const received = fs.readFileSync(saved.path)
  assert.strictEqual(received.length, payload.length, '文件大小应一致')
  assert.strictEqual(
    crypto.createHash('sha256').update(received).digest('hex'),
    crypto.createHash('sha256').update(payload).digest('hex'),
    '文件内容应完全一致'
  )
  ok(`文件传输完整（${(received.length / 1024 / 1024).toFixed(2)} MB，SHA-256 校验通过）`)

  const senderState = a.files.list.find(item => item.direction === 'send')
  await waitFor(() => senderState && a.files.transfers.get(senderState.id).status === 'done', 5000, '发送方收到完成回执')
  ok('发送方收到 FILE_COMPLETE 回执')

  a.stop()
  b.stop()
  console.log(`\n全部通过：${passed} 项`)
}

main().catch(error => {
  console.error('\n测试失败：', error.message)
  process.exit(1)
})