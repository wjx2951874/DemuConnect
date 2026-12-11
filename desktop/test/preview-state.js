// 界面验收用的假数据（只在 DEMU_SCREENSHOT_PREVIEW 时注入）
window.__demuPreview({
  identity: { id: '9f3c1d7a5b2e4c60', name: '书房的电脑', port: 47823, ip: '192.168.31.88', ip6: '' },
  peers: [
    { id: 'a1', name: '小米 15', ip: '192.168.31.42', port: 41234, connected: true, mode: 'lan',
      info: { battery: 76, charging: true, network: 'Wi-Fi', model: '小米 15' }, grants: ['clipboard','messages','files','mirror'] },
    { id: 'b2', name: 'Redmi Note 12 Turbo', ip: '192.168.31.57', port: 39871, connected: true, mode: 'relay',
      info: { battery: 32, charging: false, network: '移动网络', model: 'Redmi Note 12 Turbo' }, grants: ['clipboard','messages','files','mirror'] }
  ],
  nearby: [{ id: 'c3', name: '小米平板 6', ip: '192.168.31.66', port: 45512 }],
  pairing: window.__page === 'devices'
    ? { phase: 'confirm', direction: 'outgoing', code: '418205', peerName: '小米 15', message: '请核对两台设备上的数字是否一致', peerId: 'a1' }
    : { phase: 'idle', direction: '', code: '', peerName: '', message: '', peerId: '' },
  settings: { clipboardEnabled: true, clipboardAutoApply: true, autoAcceptFiles: true, allowRelay: false, closeToTray: true, receiveDir: '' },
  permissions: [
    { key: 'clipboard', title: '剪贴板同步', hint: '对方复制的内容会写入本机剪贴板' },
    { key: 'messages', title: '短信同步', hint: '对方可以读取本机的短信与验证码' },
    { key: 'files', title: '文件接收', hint: '对方可以把文件传到本机' },
    { key: 'mirror', title: '屏幕共享', hint: '对方可以查看本机屏幕画面' },
    { key: 'control', title: '远程控制', hint: '对方可以在本机屏幕上点击、滑动、输入文字' },
    { key: 'system', title: '控制面板', hint: '对方可以改本机网络与定位开关、显示与声音' }
  ],
  transfers: [
    { id: 't1', name: '假期照片.zip', size: 268435456, transferred: 97203200, direction: 'send', status: 'transferring', message: '正在发送 12.4 MB/s', startedAt: Date.now() },
    { id: 't2', name: '录音 2026-12-10.m4a', size: 18642176, transferred: 18642176, direction: 'receive', status: 'done', message: '已保存', startedAt: Date.now() - 60000, path: 'C:\\Users\\wjx\\Downloads\\DemuConnect' }
  ],
  relayEnabled: true
})
