'use strict'

/**
 * 与 Android 端 PairCrypto / DeviceIdentity 完全对齐的密码学实现。
 *
 * 关键点（改动前务必先读 Android 端）：
 * - 公钥是 X.509 SubjectPublicKeyInfo 的 DER，Base64 不带换行；
 * - 设备 id = SHA-256(DER 公钥) 的前 8 字节，小写 hex；
 * - 配对码 = HKDF(ECDH 共享密钥, salt = nonceA + nonceB, info = "demu-pair-code", 4 字节) % 1e6；
 * - 挑战签名是 SHA256withECDSA，Node 默认输出 DER，正好和 Java 一致。
 */

const crypto = require('crypto')

const CURVE = 'prime256v1' // secp256r1，与 Android ECGenParameterSpec("secp256r1") 等价

/** 生成一对 EC 密钥，返回可直接落盘的字段。 */
function generateKeyPair () {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: CURVE })
  const spki = publicKey.export({ type: 'spki', format: 'der' })
  return {
    publicKey: spki.toString('base64'),
    privateKey: privateKey.export({ type: 'pkcs8', format: 'der' }).toString('base64')
  }
}

/** Base64(DER) -> KeyObject（公钥）。 */
function decodePublic (b64) {
  if (!b64) throw new Error('公钥为空')
  return crypto.createPublicKey({
    key: Buffer.from(b64, 'base64'),
    format: 'der',
    type: 'spki'
  })
}

/** Base64(PKCS8 DER) -> KeyObject（私钥）。 */
function decodePrivate (b64) {
  return crypto.createPrivateKey({
    key: Buffer.from(b64, 'base64'),
    format: 'der',
    type: 'pkcs8'
  })
}

/** 规整为 Android 端的标准编码，避免同一把密钥出现两种字符串。 */
function normalizePublic (b64) {
  const der = decodePublic(b64).export({ type: 'spki', format: 'der' })
  return der.toString('base64')
}

/** 设备指纹：SHA-256(DER 公钥) 前 8 字节。 */
function fingerprint (publicB64) {
  const der = decodePublic(publicB64).export({ type: 'spki', format: 'der' })
  return crypto.createHash('sha256').update(der).digest().subarray(0, 8).toString('hex')
}

/** ECDH 共享密钥（32 字节原始 X 坐标）。 */
function sharedSecret (privateB64, peerPublicB64) {
  return crypto.diffieHellman({
    privateKey: decodePrivate(privateB64),
    publicKey: decodePublic(peerPublicB64)
  })
}

/** 16 字节随机 nonce，Base64 不带换行。 */
function randomNonce () {
  return crypto.randomBytes(16).toString('base64')
}

/** HKDF-SHA256，与 Android 端手写版本等价。 */
function hkdf (ikm, salt, info, length) {
  const out = crypto.hkdfSync('sha256', ikm, salt, info, length)
  return Buffer.from(out)
}

/** 6 位配对码。 */
function pairingCode (secret, nonceA, nonceB) {
  const bytes = hkdf(secret, Buffer.from(nonceA + nonceB, 'utf8'), Buffer.from('demu-pair-code', 'utf8'), 4)
  const value = bytes.readUInt32BE(0) % 1000000
  return String(value).padStart(6, '0')
}

/** HMAC-SHA256(Base64)。 */
function hmac (secret, message) {
  return crypto.createHmac('sha256', secret).update(message, 'utf8').digest('base64')
}

/** 定长比较，避免时序侧信道。 */
function verifyHmac (secret, message, macText) {
  const expected = Buffer.from(hmac(secret, message), 'base64')
  const actual = Buffer.from(macText || '', 'base64')
  return expected.length === actual.length && crypto.timingSafeEqual(expected, actual)
}

/** SHA256withECDSA，输出 Base64(DER)。 */
function sign (privateB64, message) {
  return crypto.sign('sha256', Buffer.from(message, 'utf8'), decodePrivate(privateB64)).toString('base64')
}

function verify (publicB64, message, signatureB64) {
  try {
    return crypto.verify(
      'sha256',
      Buffer.from(message, 'utf8'),
      decodePublic(publicB64),
      Buffer.from(signatureB64 || '', 'base64')
    )
  } catch (_) {
    return false
  }
}

/** 临时密钥对：配对时用一次即弃。 */
function ephemeralKeyPair () {
  return generateKeyPair()
}

module.exports = {
  generateKeyPair,
  ephemeralKeyPair,
  decodePublic,
  decodePrivate,
  normalizePublic,
  fingerprint,
  sharedSecret,
  randomNonce,
  pairingCode,
  hmac,
  verifyHmac,
  sign,
  verify
}