'use strict'

const { contextBridge, ipcRenderer, webUtils } = require('electron')

const invoke = (channel, payload) => ipcRenderer.invoke(channel, payload)

contextBridge.exposeInMainWorld('demu', {
  state: () => invoke('state'),
  pair: peerId => invoke('pair', { peerId }),
  confirmPair: () => invoke('confirm-pair'),
  cancelPair: () => invoke('cancel-pair'),
  connect: peerId => invoke('connect', { peerId }),
  disconnect: peerId => invoke('disconnect', { peerId }),
  removePeer: peerId => invoke('remove-peer', { peerId }),
  setGrant: (peerId, key, value) => invoke('set-grant', { peerId, key, value }),
  patchSettings: patch => invoke('patch-settings', patch),
  rename: name => invoke('rename', { name }),
  sendClipboard: text => invoke('send-clipboard', { text }),
  clearTransfers: () => invoke('clear-transfers'),
  acceptFile: id => invoke('accept-file', { id }),
  rejectFile: id => invoke('reject-file', { id }),
  pickFiles: () => invoke('pick-files'),
  sendFiles: (peerId, paths) => invoke('send-files', { peerId, paths }),
  dragFiles: (peerId, paths) => invoke('drag-files', { peerId, paths }),
  openPath: target => invoke('open-path', { target }),
  showInFolder: target => invoke('show-in-folder', { target }),
  chooseReceiveDir: () => invoke('choose-receive-dir'),
  window: action => invoke('window', { action }),
  // 拖进来的 File 对象在渲染进程拿不到真实路径，必须走 webUtils。
  pathForFile: file => {
    try {
      return webUtils.getPathForFile(file)
    } catch (_) {
      return ''
    }
  },
  on: (channel, handler) => {
    const allowed = ['state', 'log', 'transfer', 'saved', 'incoming-file', 'clipboard-remote', 'clipboard-sent']
    if (!allowed.includes(channel)) return () => {}
    const listener = (event, payload) => handler(payload)
    ipcRenderer.on(channel, listener)
    return () => ipcRenderer.removeListener(channel, listener)
  }
})