'use strict'

/**
 * 本地状态落盘。不依赖 Electron，测试里可以指向临时目录。
 *
 * 文件布局（全部在 dataDir 下）：
 *   identity.json   本机身份（私钥、设备名）
 *   peers.json      已配对设备
 *   settings.json   偏好开关
 *   permissions.json 每台设备「对方可以对我做什么」
 */

const fs = require('fs')
const path = require('path')
const os = require('os')
const crypto = require('./crypto')

const PERMISSIONS = [
  { key: 'clipboard', title: '剪贴板同步', hint: '对方复制的内容会写入本机剪贴板', defaultGranted: true },
  { key: 'messages', title: '短信同步', hint: '对方可以读取本机的短信与验证码', defaultGranted: true },
  { key: 'files', title: '文件接收', hint: '对方可以把文件传到本机', defaultGranted: true },
  { key: 'mirror', title: '屏幕共享', hint: '对方可以查看本机屏幕画面', defaultGranted: true },
  { key: 'control', title: '远程控制', hint: '对方可以在本机屏幕上点击、滑动、输入文字', defaultGranted: false },
  { key: 'system', title: '控制面板', hint: '对方可以改本机网络与定位开关、显示与声音', defaultGranted: false }
]

const DEFAULT_PERMISSIONS = PERMISSIONS.filter(p => p.defaultGranted).map(p => p.key)

class Store {
  constructor (dataDir) {
    this.dir = dataDir
    fs.mkdirSync(this.dir, { recursive: true })
    this._identity = null
    this._peers = null
    this._settings = null
    this._permissions = null
  }

  _read (name, fallback) {
    try {
      return JSON.parse(fs.readFileSync(path.join(this.dir, name), 'utf8'))
    } catch (_) {
      return fallback
    }
  }

  _write (name, value) {
    const target = path.join(this.dir, name)
    const temp = target + '.tmp'
    fs.writeFileSync(temp, JSON.stringify(value, null, 2))
    fs.renameSync(temp, target)
  }

  /** 本机身份：首次启动生成，之后固定。 */
  get identity () {
    if (this._identity) return this._identity
    const stored = this._read('identity.json', null)
    if (stored && stored.privateKey && stored.publicKey) {
      this._identity = stored
      return stored
    }
    const pair = crypto.generateKeyPair()
    this._identity = {
      publicKey: pair.publicKey,
      privateKey: pair.privateKey,
      id: crypto.fingerprint(pair.publicKey),
      name: defaultDeviceName(),
      createdAt: Date.now()
    }
    this._write('identity.json', this._identity)
    return this._identity
  }

  saveIdentity (patch) {
    this._identity = { ...this.identity, ...patch }
    this._write('identity.json', this._identity)
    return this._identity
  }

  get peers () {
    if (!this._peers) this._peers = this._read('peers.json', [])
    return this._peers
  }

  upsertPeer (peer) {
    const list = this.peers.filter(p => p.id !== peer.id)
    list.push(peer)
    this._peers = list
    this._write('peers.json', list)
    return list
  }

  removePeer (id) {
    this._peers = this.peers.filter(p => p.id !== id)
    this._write('peers.json', this._peers)
    const perms = { ...this.permissions }
    delete perms[id]
    this._permissions = perms
    this._write('permissions.json', perms)
    return this._peers
  }

  getPeer (id) {
    return this.peers.find(p => p.id === id) || null
  }

  get settings () {
    if (!this._settings) {
      this._settings = {
        clipboardEnabled: true,
        clipboardAutoApply: true,
        allowRelay: false,
        closeToTray: true,
        launchAtLogin: false,
        receiveDir: '',
        ...this._read('settings.json', {})
      }
    }
    return this._settings
  }

  patchSettings (patch) {
    this._settings = { ...this.settings, ...patch }
    this._write('settings.json', this._settings)
    return this._settings
  }

  /** 「对方可以对我做什么」。 */
  get permissions () {
    if (!this._permissions) this._permissions = this._read('permissions.json', {})
    return this._permissions
  }

  grantsOf (peerId) {
    const saved = this.permissions[peerId]
    return Array.isArray(saved) ? saved : [...DEFAULT_PERMISSIONS]
  }

  isAllowed (peerId, permission) {
    return this.grantsOf(peerId).includes(permission)
  }

  setGrant (peerId, permission, granted) {
    const current = new Set(this.grantsOf(peerId))
    if (granted) current.add(permission)
    else current.delete(permission)
    // 关掉屏幕共享时远程控制必须一起掉，否则「看不见却能点」自相矛盾。
    if (permission === 'mirror' && !granted) current.delete('control')
    if (permission === 'control' && granted) current.add('mirror')
    const all = { ...this.permissions, [peerId]: [...current] }
    this._permissions = all
    this._write('permissions.json', all)
    return [...current]
  }
}

function defaultDeviceName () {
  const host = os.hostname().replace(/\.local$/i, '').trim()
  return host || 'Windows 电脑'
}

module.exports = { Store, PERMISSIONS, DEFAULT_PERMISSIONS, defaultDeviceName }