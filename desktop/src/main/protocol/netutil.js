'use strict'

/**
 * 本机地址与广播地址计算。
 *
 * Android 端在 NetAddresses 里刻意跳过 100.64/10（Tailscale 等点对点网段），
 * 这里必须保持一致：把 100.64 报给对方，对方拨过来必然超时。
 */

const os = require('os')

function isPrivateIPv4 (ip) {
  if (!ip) return false
  const parts = ip.split('.').map(Number)
  if (parts.length !== 4 || parts.some(n => Number.isNaN(n))) return false
  const [a, b] = parts
  if (a === 10) return true
  if (a === 172 && b >= 16 && b <= 31) return true
  if (a === 192 && b === 168) return true
  return false
}

/** CGNAT / 点对点隧道网段，不能作为局域网直连地址。 */
function isCgnat (ip) {
  const parts = String(ip || '').split('.').map(Number)
  return parts.length === 4 && parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127
}

function ipv4Interfaces () {
  const result = []
  const interfaces = os.networkInterfaces()
  for (const [name, list] of Object.entries(interfaces)) {
    for (const item of list || []) {
      if (item.internal) continue
      const family = typeof item.family === 'string' ? item.family : ''
      if (family !== 'IPv4' && item.family !== 4) continue
      result.push({ name, address: item.address, netmask: item.netmask })
    }
  }
  return result
}

/** 首选局域网地址：私有网段 > 其它，排除 CGNAT。 */
function preferredIPv4 () {
  const list = ipv4Interfaces().filter(i => !isCgnat(i.address))
  const priv = list.find(i => isPrivateIPv4(i.address))
  return (priv || list[0] || {}).address || ''
}

/** 全局 IPv6（非 fe80 链路本地、非回环）。 */
function globalIPv6 () {
  const result = []
  const interfaces = os.networkInterfaces()
  for (const list of Object.values(interfaces)) {
    for (const item of list || []) {
      const family = typeof item.family === 'string' ? item.family : ''
      if (family !== 'IPv6' && item.family !== 6) continue
      if (item.internal) continue
      const address = item.address.split('%')[0]
      if (/^fe80:/i.test(address) || /^::1$/.test(address)) continue
      result.push(address)
    }
  }
  return result
}

/** 每个网卡的定向广播地址（受 netmask 约束），用于发现广播。 */
function broadcastAddresses () {
  const result = new Set(['255.255.255.255'])
  for (const item of ipv4Interfaces()) {
    const ip = item.address.split('.').map(Number)
    const mask = String(item.netmask || '').split('.').map(Number)
    if (ip.length !== 4 || mask.length !== 4 || mask.some(n => Number.isNaN(n))) continue
    const broadcast = ip.map((octet, index) => (octet & mask[index]) | (~mask[index] & 0xff))
    if (broadcast.some(n => Number.isNaN(n))) continue
    result.add(broadcast.join('.'))
  }
  return [...result]
}

/** 两个地址是否同一网段，用于判断「对方就在我的局域网里」。 */
function sameSubnet (ip, otherIp) {
  if (!ip || !otherIp) return false
  for (const item of ipv4Interfaces()) {
    const mask = String(item.netmask || '').split('.').map(Number)
    const base = item.address.split('.').map(Number)
    const a = ip.split('.').map(Number)
    const b = otherIp.split('.').map(Number)
    if ([mask, base, a, b].some(list => list.length !== 4 || list.some(n => Number.isNaN(n)))) continue
    const strip = value => value.map((octet, index) => octet & mask[index]).join('.')
    if (strip(base) === strip(a) && strip(base) === strip(b)) return true
  }
  return false
}

module.exports = {
  isPrivateIPv4,
  isCgnat,
  preferredIPv4,
  globalIPv6,
  broadcastAddresses,
  sameSubnet,
  ipv4Interfaces
}