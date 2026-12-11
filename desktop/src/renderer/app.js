'use strict'

const api = window.demu
let state = null
let dragPaths = []
let clipboardHistory = []
let logs = []
let currentPage = 'devices'
let openModalKey = ''

const $ = selector => document.querySelector(selector)
const $$ = selector => [...document.querySelectorAll(selector)]

// ---------------- 基础 ----------------

function toast (text) {
  const wrap = $('#toast-wrap')
  const item = document.createElement('div')
  item.className = 'toast'
  item.textContent = text
  wrap.appendChild(item)
  setTimeout(() => {
    item.style.opacity = '0'
    item.style.transition = 'opacity .3s'
    setTimeout(() => item.remove(), 320)
  }, 2400)
}

function formatBytes (bytes) {
  const value = Number(bytes) || 0
  if (value < 1024) return `${value} B`
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`
  if (value < 1024 * 1024 * 1024) return `${(value / 1024 / 1024).toFixed(1)} MB`
  return `${(value / 1024 / 1024 / 1024).toFixed(2)} GB`
}

function escapeHtml (text) {
  return String(text == null ? '' : text)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

function initial (name) {
  return (String(name || '?').trim()[0] || '?').toUpperCase()
}

async function call (promise, successText) {
  const result = await promise
  if (!result || result.ok === false) {
    toast(result?.error || '操作失败')
    return null
  }
  if (successText) toast(successText)
  return result.data
}

// ---------------- 渲染 ----------------

function render () {
  if (!state) return
  renderSidebar()
  renderDevices()
  renderTransfers()
  renderClipboard()
  renderSettings()
  renderPairing()
}

function renderSidebar () {
  const identity = state.identity
  $('#self-name').textContent = identity.name
  const address = identity.ip ? `${identity.ip}:${identity.port}` : '无局域网地址'
  $('#self-addr').textContent = address
  $('#self-dot').classList.toggle('off', !identity.ip)
  $('#brand-sub').textContent = identity.ip ? '本机在线' : '未连接网络'

  const connected = state.peers.filter(peer => peer.connected).length
  const badge = $('#badge-devices')
  badge.textContent = connected ? String(connected) : ''
  badge.classList.toggle('show', connected > 0)

  const active = state.transfers.filter(item => item.status === 'transferring' || item.status === 'waiting').length
  const fileBadge = $('#badge-files')
  fileBadge.textContent = active ? String(active) : ''
  fileBadge.classList.toggle('show', active > 0)
}

function batteryText (info) {
  if (!info || typeof info.battery !== 'number' || info.battery < 0) return ''
  return `${info.battery}%${info.charging ? ' 充电中' : ''}`
}

function renderDevices () {
  const paired = $('#paired-list')
  const nearby = $('#nearby-list')

  if (!state.peers.length) {
    paired.innerHTML = '<div class="empty">还没有配对的设备，在下面选中手机开始配对</div>'
  } else {
    paired.innerHTML = state.peers.map(peer => {
      const info = peer.info || {}
      const meta = []
      if (peer.connected) {
        meta.push(`<span class="pill ${peer.mode === 'relay' ? 'relay' : 'lan'}">${peer.mode === 'relay' ? '中继' : '直连'}</span>`)
      } else {
        meta.push('<span class="pill">未连接</span>')
      }
      const battery = batteryText(info)
      if (battery) meta.push(`<span>${escapeHtml(battery)}</span>`)
      if (info.network) meta.push(`<span>${escapeHtml(info.network)}</span>`)
      if (info.model && info.model !== peer.name) meta.push(`<span>${escapeHtml(info.model)}</span>`)
      const actions = peer.connected
        ? `<button class="btn ghost small" data-action="detail" data-peer="${peer.id}">详情</button>
           <button class="btn ghost small" data-action="disconnect" data-peer="${peer.id}">断开</button>`
        : `<button class="btn ghost small" data-action="detail" data-peer="${peer.id}">详情</button>
           <button class="btn primary small" data-action="connect" data-peer="${peer.id}">连接</button>`
      return `<div class="device">
        <div class="avatar ${peer.connected ? '' : 'dim'}">${escapeHtml(initial(peer.name))}</div>
        <div class="device-main">
          <div class="device-name">${escapeHtml(peer.name)}${peer.connected ? '' : ''}</div>
          <div class="device-meta">${meta.join('')}</div>
        </div>
        <div class="device-actions">${actions}</div>
      </div>`
    }).join('')
  }

  $('#devices-sub').textContent = state.peers.length
    ? `${state.peers.filter(p => p.connected).length} / ${state.peers.length} 台在线`
    : '正在搜索同一网络下的设备…'

  if (!state.nearby.length) {
    nearby.innerHTML = '<div class="empty">没有发现新设备。确认手机端已打开 Demu 互联，并在同一 Wi-Fi 下</div>'
  } else {
    nearby.innerHTML = state.nearby.map(peer => `
      <div class="device">
        <div class="avatar dim">${escapeHtml(initial(peer.name))}</div>
        <div class="device-main">
          <div class="device-name">${escapeHtml(peer.name)}</div>
          <div class="device-meta"><span>${escapeHtml(peer.ip)}</span><span>未配对</span></div>
        </div>
        <div class="device-actions">
          <button class="btn primary small" data-action="pair" data-peer="${peer.id}">配对</button>
        </div>
      </div>`).join('')
  }
}

function renderTransfers () {
  const list = $('#transfer-list')
  const items = state.transfers
  if (!items.length) {
    list.innerHTML = '<div class="empty">暂无传输</div>'
  } else {
    list.innerHTML = items.map(item => {
      const percent = item.size > 0 ? Math.min(100, Math.round((item.transferred / item.size) * 100)) : 0
      const stateClass = item.status === 'done' ? 'done' : (item.status === 'failed' || item.status === 'rejected' ? 'failed' : '')
      const direction = item.direction === 'send' ? '发送' : '接收'
      const label = item.status === 'done'
        ? `已${item.direction === 'send' ? '送达' : '保存'} · ${formatBytes(item.size)}`
        : `${item.message || direction} · ${formatBytes(item.transferred)} / ${formatBytes(item.size)}`
      return `<div class="transfer">
        <div class="transfer-top">
          <div class="transfer-name">${escapeHtml(item.name)}</div>
          <div class="transfer-state ${stateClass}">${escapeHtml(label)}</div>
          ${item.status === 'done' && item.path ? `<button class="btn ghost small" data-action="reveal" data-path="${escapeHtml(item.path)}">打开位置</button>` : ''}
        </div>
        <div class="progress"><div class="progress-bar ${stateClass}" style="width:${item.status === 'done' ? 100 : percent}%"></div></div>
      </div>`
    }).join('')
  }

  const connected = state.peers.filter(peer => peer.connected)
  $('#drop-sub').textContent = connected.length
    ? `拖进文件后点设备即可发送（已连接 ${connected.length} 台）`
    : '先把文件拖进来，再选择设备发送'
  $('#drop-target').innerHTML = dragPaths.length
    ? connected.map(peer => `<button class="btn primary small" data-action="drop-send" data-peer="${peer.id}">发送到 ${escapeHtml(peer.name)}</button>`).join('') ||
      '<span class="hint">没有在线设备</span>'
    : ''
}

function renderClipboard () {
  const connected = state.peers.filter(peer => peer.connected).length
  $('#clipboard-hint').textContent = `已连接 ${connected} 台设备`
  $('#clipboard-toggle').checked = Boolean(state.settings.clipboardEnabled)
  $('#clipboard-auto').checked = Boolean(state.settings.clipboardAutoApply)

  const list = $('#clipboard-history')
  if (!clipboardHistory.length) {
    list.innerHTML = '<div class="empty">还没有同步记录</div>'
    return
  }
  list.innerHTML = clipboardHistory.slice(0, 12).map(item => `
    <div class="card">
      <div class="card-row">
        <div style="min-width:0">
          <div class="row-title" style="font-weight:500;word-break:break-all">${escapeHtml(item.text.slice(0, 160))}${item.text.length > 160 ? '…' : ''}</div>
          <div class="row-sub">${item.direction === 'in' ? '来自手机' : '发自电脑'} · ${new Date(item.at).toLocaleTimeString('zh-CN', { hour12: false })}</div>
        </div>
        <button class="btn ghost small" data-action="copy" data-text="${escapeHtml(item.text)}">复制</button>
      </div>
    </div>`).join('')
}

function renderSettings () {
  const identity = state.identity
  if (document.activeElement !== $('#device-name')) $('#device-name').value = identity.name
  $('#device-id').textContent = identity.id
  $('#receive-dir').textContent = state.settings.receiveDir || '默认：下载/DemuConnect'
  $('#auto-accept').checked = state.settings.autoAcceptFiles !== false
  $('#allow-relay').checked = Boolean(state.settings.allowRelay)
  $('#close-to-tray').checked = Boolean(state.settings.closeToTray)
  $('#log-box').textContent = logs.slice(-40).join('\n') || '暂无日志'
}

// ---------------- 弹窗 ----------------

function closeModal () {
  $('#modal-root').innerHTML = ''
  openModalKey = ''
}

function renderPairing () {
  const pairing = state.pairing
  if (pairing.phase === 'confirm') {
    const key = `pair-${pairing.peerId}-${pairing.code}`
    if (openModalKey === key) return
    openModalKey = key
    const digits = String(pairing.code).split('').map(digit => `<span>${digit}</span>`).join('')
    $('#modal-root').innerHTML = `
      <div class="modal-mask">
        <div class="modal">
          <h3>与「${escapeHtml(pairing.peerName)}」配对</h3>
          <p>两台设备上显示的数字必须一致</p>
          <div class="code">${digits}</div>
          <p style="margin-top:10px">${escapeHtml(pairing.message)}</p>
          <div class="modal-actions">
            <button class="btn ghost" data-action="pair-cancel">取消</button>
            <button class="btn primary" data-action="pair-confirm">一致，确认</button>
          </div>
        </div>
      </div>`
    return
  }
  if (pairing.phase === 'waiting') {
    if (openModalKey !== 'pair-waiting') {
      openModalKey = 'pair-waiting'
      $('#modal-root').innerHTML = `
        <div class="modal-mask">
          <div class="modal">
            <h3>等待对方确认</h3>
            <div class="spinner"></div>
            <p>请在手机上核对同一个数字并点确认</p>
            <div class="modal-actions"><button class="btn ghost" data-action="pair-cancel">取消</button></div>
          </div>
        </div>`
    }
    return
  }
  if (pairing.phase === 'success' || pairing.phase === 'error' || pairing.phase === 'idle') {
    if (openModalKey.startsWith('pair-')) closeModal()
  }
}

function openDeviceDetail (peerId) {
  const peer = state.peers.find(item => item.id === peerId)
  if (!peer) return
  openModalKey = `detail-${peerId}`
  const permissions = state.permissions.map(permission => {
    const granted = peer.grants.includes(permission.key)
    return `<div class="perm-row">
      <div>
        <div class="perm-title">${escapeHtml(permission.title)}</div>
        <div class="perm-hint">${escapeHtml(permission.hint)}</div>
      </div>
      <label class="switch small">
        <input type="checkbox" data-perm="${permission.key}" data-peer="${peerId}" ${granted ? 'checked' : ''} />
        <span class="switch-track"><span class="switch-thumb"></span></span>
      </label>
    </div>`
  }).join('')

  const info = peer.info || {}
  $('#modal-root').innerHTML = `
    <div class="modal-mask">
      <div class="modal" style="width:440px;text-align:left">
        <h3 style="text-align:center">${escapeHtml(peer.name)}</h3>
        <p style="text-align:center">${escapeHtml(peer.ip || '未知地址')} · ${peer.connected ? (peer.mode === 'relay' ? '中继连接' : '直连') : '未连接'}${batteryText(info) ? ' · ' + escapeHtml(batteryText(info)) : ''}</p>
        <div class="section-label">对方可以对我做什么</div>
        <div>${permissions}</div>
        <div class="modal-actions">
          <button class="btn danger" data-action="remove-peer" data-peer="${peerId}">解除配对</button>
          <button class="btn primary" data-action="close-modal">完成</button>
        </div>
      </div>
    </div>`
}

// ---------------- 事件 ----------------

document.addEventListener('click', async event => {
  const nav = event.target.closest('.nav-item')
  if (nav) {
    currentPage = nav.dataset.page
    $$('.nav-item').forEach(item => item.classList.toggle('active', item === nav))
    $$('.page').forEach(page => page.classList.toggle('active', page.dataset.page === currentPage))
    return
  }

  const button = event.target.closest('[data-action]')
  if (!button) return
  const action = button.dataset.action
  const peerId = button.dataset.peer

  switch (action) {
    case 'minimize':
    case 'maximize':
    case 'close':
      await api.window(action)
      break
    case 'pair':
      await call(api.pair(peerId))
      break
    case 'pair-confirm':
      await call(api.confirmPair(), '配对成功')
      break
    case 'pair-cancel':
      await call(api.cancelPair())
      closeModal()
      break
    case 'connect':
      toast('正在连接…')
      await call(api.connect(peerId))
      break
    case 'disconnect':
      await call(api.disconnect(peerId))
      break
    case 'detail':
      openDeviceDetail(peerId)
      break
    case 'close-modal':
      closeModal()
      break
    case 'remove-peer':
      await call(api.removePeer(peerId), '已解除配对')
      closeModal()
      break
    case 'drop-send':
      if (!dragPaths.length) return toast('请先拖入文件')
      await call(api.sendFiles(peerId, dragPaths))
      dragPaths = []
      render()
      break
    case 'reveal':
      await call(api.showInFolder(button.dataset.path))
      break
    case 'file-accept':
      await call(api.acceptFile(button.dataset.id))
      closeModal()
      break
    case 'file-reject':
      await call(api.rejectFile(button.dataset.id))
      closeModal()
      break
    case 'copy':
      navigator.clipboard.writeText(button.dataset.text || '')
      toast('已复制')
      break
    default:
  }
})

document.addEventListener('change', async event => {
  const target = event.target
  if (target.dataset.perm) {
    await call(api.setGrant(target.dataset.peer, target.dataset.perm, target.checked))
    return
  }
  if (target.id === 'clipboard-toggle') {
    await call(api.patchSettings({ clipboardEnabled: target.checked }))
  } else if (target.id === 'clipboard-auto') {
    await call(api.patchSettings({ clipboardAutoApply: target.checked }))
  } else if (target.id === 'auto-accept') {
    await call(api.patchSettings({ autoAcceptFiles: target.checked }))
  } else if (target.id === 'allow-relay') {
    await call(api.patchSettings({ allowRelay: target.checked }))
  } else if (target.id === 'close-to-tray') {
    await call(api.patchSettings({ closeToTray: target.checked }))
  } else if (target.id === 'device-name') {
    const name = await call(api.rename(target.value))
    if (name) toast(`设备名已改为「${name}」`)
  }
})

$('#clipboard-send').addEventListener('click', async () => {
  const input = $('#clipboard-input')
  const text = input.value.trim()
  if (!text) return toast('先输入内容')
  if (!state.peers.some(peer => peer.connected)) return toast('没有在线设备')
  await call(api.sendClipboard(text))
  input.value = ''
  toast('已发送')
})

$('#choose-dir').addEventListener('click', async () => {
  await call(api.chooseReceiveDir())
})

$('#copy-id').addEventListener('click', async () => {
  navigator.clipboard.writeText(state?.identity.id || '')
  toast('已复制设备 ID')
})

$('#clear-transfers').addEventListener('click', async () => {
  await call(api.clearTransfers())
})

$('#rescan').addEventListener('click', () => toast('正在重新搜索同一网络下的设备'))

// 拖放
const dropCard = $('#drop-card')
window.addEventListener('dragover', event => {
  event.preventDefault()
  dropCard.classList.add('over')
})
window.addEventListener('dragleave', event => {
  if (event.clientX === 0 && event.clientY === 0) dropCard.classList.remove('over')
})
window.addEventListener('drop', async event => {
  event.preventDefault()
  dropCard.classList.remove('over')
  const files = [...(event.dataTransfer?.files || [])]
  if (!files.length) return
  dragPaths = files.map(file => api.pathForFile(file)).filter(Boolean)
  if (!dragPaths.length) return toast('读不到文件路径')
  if (currentPage !== 'files') {
    const nav = $('.nav-item[data-page="files"]')
    nav?.click()
  }
  renderTransfers()
  const connected = state.peers.filter(peer => peer.connected)
  if (connected.length === 1) {
    await call(api.sendFiles(connected[0].id, dragPaths))
    toast(`正在发送 ${dragPaths.length} 个文件`)
    dragPaths = []
    render()
  } else if (!connected.length) {
    toast('没有在线设备，先连接手机')
  }
})

// 仅用于界面验收：注入一份假数据，不参与真实逻辑。
window.__demuPreview = snapshot => { state = snapshot; render() }

// ---------------- 启动 ----------------

api.on('state', snapshot => {
  state = snapshot
  render()
})

api.on('transfer', transfer => {
  if (!state) return
  const index = state.transfers.findIndex(item => item.id === transfer.id)
  if (index >= 0) state.transfers[index] = transfer
  else state.transfers.unshift(transfer)
  renderTransfers()
  renderSidebar()
})

api.on('saved', info => toast(`文件已保存：${info.name}`))

api.on('clipboard', payload => {
  clipboardHistory.unshift({ ...payload, direction: 'in' })
  if (clipboardHistory.length > 30) clipboardHistory.pop()
  renderClipboard()
  toast(payload.applied ? '已接收手机剪贴板' : '收到剪贴板内容（未自动写入）')
})

api.on('clipboard-sent', payload => {
  clipboardHistory.unshift({ ...payload, direction: 'out' })
  if (clipboardHistory.length > 30) clipboardHistory.pop()
  renderClipboard()
})

api.on('incoming-file', offer => {
  openModalKey = `incoming-${offer.id}`
  const peer = state?.peers.find(item => item.id === offer.peerId)
  $('#modal-root').innerHTML = `
    <div class="modal-mask">
      <div class="modal">
        <h3>收到文件</h3>
        <p>${escapeHtml(peer?.name || '对方')} 想发送「${escapeHtml(offer.name)}」<br/>${formatBytes(offer.size)}</p>
        <div class="modal-actions">
          <button class="btn ghost" data-action="file-reject" data-id="${offer.id}">拒绝</button>
          <button class="btn primary" data-action="file-accept" data-id="${offer.id}">接收</button>
        </div>
      </div>
    </div>`
})

api.on('log', payload => {
  logs.push(`${new Date().toLocaleTimeString('zh-CN', { hour12: false })} ${payload.text}`)
  if (logs.length > 200) logs.shift()
  const box = $('#log-box')
  if (box) box.textContent = logs.slice(-40).join('\n')
})

api.state().then(result => {
  if (!result || result.ok === false) throw new Error(result?.error || '无法读取状态')
  state = result.data
  render()
}).catch(error => toast(`初始化失败：${error.message}`))