'use strict'

/**
 * 主进程：窗口、托盘、剪贴板轮询、IPC。
 *
 * 引擎（协议层）不依赖 Electron，这里只做"把系统能力和引擎接起来"。
 */

const { app, BrowserWindow, ipcMain, clipboard, Tray, Menu, nativeImage, dialog, shell, Notification } = require('electron')
const path = require('path')
const fs = require('fs')
const { Engine } = require('./protocol/engine')

const isDev = !app.isPackaged
let engine = null
let win = null
let tray = null
let clipTimer = null
let lastClipboardText = ''
let quitting = false

// 同一时间只允许一个实例，否则两台"自己"会在发现里互相打架。
if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  app.on('second-instance', () => {
    if (win) {
      if (win.isMinimized()) win.restore()
      win.show()
      win.focus()
    }
  })
  app.whenReady().then(bootstrap)
}

async function bootstrap () {
  // Windows 通知需要 AppUserModelID，否则会显示成 electron.app。
  if (process.platform === 'win32') app.setAppUserModelId('com.demu.connect')
  createWindow()
  createTray()
  startEngine()
  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow()
  })
}

function createWindow () {
  win = new BrowserWindow({
    width: 1120,
    height: 740,
    minWidth: 920,
    minHeight: 620,
    show: false,
    frame: false,
    backgroundColor: '#f2f3f5',
    titleBarStyle: 'hidden',
    icon: path.join(__dirname, '..', 'assets', 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, '..', 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      spellcheck: false
    }
  })

  win.loadFile(path.join(__dirname, '..', 'renderer', 'index.html'))
  win.once('ready-to-show', () => {
    win.show()
    if (isDev && !process.env.DEMU_SCREENSHOT) win.webContents.openDevTools({ mode: 'detach' })
    // 仅在验收脚本里开启：把窗口渲染结果存成图片后退出。
    if (process.env.DEMU_SCREENSHOT) {
      setTimeout(async () => {
        try {
          const page = process.env.DEMU_SCREENSHOT_PAGE
          if (page) {
            await win.webContents.executeJavaScript(
              `document.querySelector('.nav-item[data-page="${page}"]')?.click()`)
            await new Promise(resolve => setTimeout(resolve, 400))
          }
          if (process.env.DEMU_SCREENSHOT_PREVIEW) {
            await win.webContents.executeJavaScript(`window.__page = "${page || 'devices'}"`)
            const previewPath = path.join(__dirname, '..', '..', 'test', 'preview-state.js')
            if (fs.existsSync(previewPath)) {
              await win.webContents.executeJavaScript(fs.readFileSync(previewPath, 'utf8'))
              await new Promise(resolve => setTimeout(resolve, 500))
            }
          }
          const image = await win.webContents.capturePage()
          fs.writeFileSync(process.env.DEMU_SCREENSHOT, image.toPNG())
        } catch (error) {
          console.error('screenshot failed', error)
        }
        app.exit(0)
      }, 2200)
    }
  })

  win.on('close', event => {
    // 关窗口默认收进托盘，避免用户以为互联断了。
    if (!quitting && engine && engine.store.settings.closeToTray) {
      event.preventDefault()
      win.hide()
    }
  })

  win.on('closed', () => {
    win = null
  })
}

function createTray () {
  const iconPath = path.join(__dirname, '..', 'assets', 'tray.png')
  const image = fs.existsSync(iconPath)
    ? nativeImage.createFromPath(iconPath)
    : nativeImage.createEmpty()
  tray = new Tray(image)
  tray.setToolTip('Demu 互联')
  const rebuild = () => {
    const peers = engine ? engine.snapshot().peers : []
    const connected = peers.filter(peer => peer.connected).length
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: `Demu 互联 · ${connected}/${peers.length} 台在线`, enabled: false },
      { type: 'separator' },
      { label: '打开主界面', click: () => { win?.show(); win?.focus() } },
      { label: '剪贴板同步', type: 'checkbox', checked: Boolean(engine?.store.settings.clipboardEnabled), click: item => {
        engine?.patchSettings({ clipboardEnabled: item.checked })
        broadcast()
      } },
      { type: 'separator' },
      { label: '退出', click: () => { quitting = true; app.quit() } }
    ]))
  }
  tray.on('click', () => { win?.show(); win?.focus() })
  rebuild()
  setInterval(rebuild, 5000)
}

function startEngine () {
  engine = new Engine({ dataDir: app.getPath('userData') })

  engine.on('changed', broadcast)
  engine.on('log', text => send('log', { text }))
  engine.on('transfer', state => send('transfer', state))
  engine.on('saved', info => send('saved', info))
  engine.on('incoming-file', offer => send('incoming-file', offer))

  engine.on('clipboard', ({ text, peerId }) => {
    if (!engine.store.settings.clipboardAutoApply) {
      send('clipboard-remote', { text, peerId, applied: false })
      return
    }
    clipboard.writeText(text)
    lastClipboardText = text
    send('clipboard-remote', { text, peerId, applied: true })
  })

  engine.on('clipboard-sent', info => send('clipboard-sent', info))
  engine.on('notify', ({ title, body }) => {
    if (Notification.isSupported()) new Notification({ title, body }).show()
  })

  engine.start().then(() => {
    broadcast()
    startClipboardWatch()
  }).catch(error => send('log', { text: `启动失败：${error.message}` }))
}

/** 本机剪贴板轮询：桌面端没有"剪贴板变化"事件，只能轮询。 */
function startClipboardWatch () {
  if (clipTimer) clearInterval(clipTimer)
  lastClipboardText = clipboard.readText()
  clipTimer = setInterval(() => {
    if (!engine) return
    const settings = engine.store.settings
    if (!settings.clipboardEnabled) return
    const text = clipboard.readText()
    if (!text || text === lastClipboardText) return
    lastClipboardText = text
    engine.onLocalClipboard(text)
  }, 900)
}

function send (channel, payload) {
  if (win && !win.isDestroyed()) win.webContents.send(channel, payload)
}

function broadcast () {
  if (!engine) return
  send('state', engine.snapshot())
}

// ---------------- IPC ----------------

const handle = (channel, handler) => {
  ipcMain.handle(channel, async (event, payload) => {
    try {
      return { ok: true, data: await handler(payload || {}) }
    } catch (error) {
      return { ok: false, error: error.message || '操作失败' }
    }
  })
}

handle('state', () => engine.snapshot())
handle('pair', ({ peerId }) => engine.pair(peerId))
handle('confirm-pair', () => engine.confirmPair())
handle('cancel-pair', () => engine.cancelPair())
handle('connect', ({ peerId }) => engine.connect(peerId))
handle('disconnect', ({ peerId }) => engine.disconnect(peerId))
handle('remove-peer', ({ peerId }) => engine.removePeer(peerId))
handle('set-grant', ({ peerId, key, value }) => engine.setGrant(peerId, key, value))
handle('patch-settings', patch => engine.patchSettings(patch))
handle('rename', ({ name }) => engine.rename(name))
handle('send-clipboard', ({ text }) => { engine.broadcastClipboard(text); return true })
handle('clear-transfers', () => { engine.files.clearFinished(); return true })
handle('accept-file', ({ id }) => engine.files.acceptById(id))
handle('reject-file', ({ id }) => engine.files.rejectById(id))

handle('pick-files', async () => {
  const result = await dialog.showOpenDialog(win, { properties: ['openFile', 'multiSelections'] })
  return result.canceled ? [] : result.filePaths
})

handle('send-files', async ({ peerId, paths }) => {
  engine.files.sendFiles(peerId, paths).catch(() => {})
  return true
})

handle('drag-files', ({ peerId, paths }) => {
  engine.files.sendFiles(peerId, paths).catch(() => {})
  return true
})

handle('open-path', async ({ target }) => {
  if (!target) return false
  await shell.openPath(target)
  return true
})

handle('show-in-folder', ({ target }) => {
  if (target) shell.showItemInFolder(target)
  return true
})

handle('choose-receive-dir', async () => {
  const result = await dialog.showOpenDialog(win, { properties: ['openDirectory', 'createDirectory'] })
  if (result.canceled || !result.filePaths.length) return engine.store.settings.receiveDir
  engine.patchSettings({ receiveDir: result.filePaths[0] })
  return result.filePaths[0]
})

handle('window', ({ action }) => {
  if (!win) return false
  if (action === 'minimize') win.minimize()
  else if (action === 'maximize') win.isMaximized() ? win.unmaximize() : win.maximize()
  else if (action === 'close') win.close()
  return win.isMaximized()
})

app.on('before-quit', () => { quitting = true })

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit()
})

app.on('will-quit', () => {
  if (clipTimer) clearInterval(clipTimer)
  engine?.stop()
})