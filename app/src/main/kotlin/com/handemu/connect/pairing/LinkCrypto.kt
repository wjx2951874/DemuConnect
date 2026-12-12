package com.handemu.connect.pairing

import android.util.Base64
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 链路层的端到端加密。
 *
 * 密钥不是服务器发的，是两端用**已配对的 P-256 密钥现场协商**出来的：
 * ECDH 求共享秘密 → HKDF-SHA256（盐 = 双方本次握手的随机数）→ 32 字节会话密钥。
 * 中继服务器只转发密文，拿不到密钥，也没有任何一步需要它参与。
 *
 * 每帧独立 AES-256-GCM，IV 随机 12 字节附在密文前面，整条帧 Base64 成一行，
 * 所以还是「一行一条消息」的老格式，外层读写逻辑不用改。
 */
class LinkCrypto private constructor(private val key: SecretKeySpec) {

    fun seal(plain: String): String {
        val iv = ByteArray(IV_SIZE).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(body, 0, out, iv.size, body.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    /**
     * 解不开就抛异常——绝不返回“原文”，否则对方一旦被中间人替换，
     * 我们会把伪造内容当成正常消息处理。上层看到异常就断链重连。
     */
    fun open(line: String): String {
        val raw = Base64.decode(line, Base64.NO_WRAP)
        require(raw.size > IV_SIZE) { "加密帧过短" }
        val iv = raw.copyOfRange(0, IV_SIZE)
        val body = raw.copyOfRange(IV_SIZE, raw.size)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    companion object {
        /** 握手里携带的能力位。对端不回这个值就说明它还是老版本，整条链路按明文走。 */
        const val FLAG = "aead1"

        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128

        /**
         * nonceA 必须是**发起方**的随机数，nonceB 是应合方的；两端顺序一致，
         * 盐才不会算出两个值。
         */
        fun derive(
            ownPrivate: PrivateKey,
            peerPublic: PublicKey,
            nonceA: String,
            nonceB: String,
        ): LinkCrypto {
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(ownPrivate)
            agreement.doPhase(peerPublic, true)
            val shared = agreement.generateSecret()
            val salt = "$nonceA:$nonceB".toByteArray(Charsets.UTF_8)
            return LinkCrypto(SecretKeySpec(hkdf(shared, salt, "demu-link-v1"), "AES"))
        }

        /** 极简 HKDF-SHA256：extract 一次 + expand 一次就够 32 字节。 */
        private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)

            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(info.toByteArray(Charsets.UTF_8))
            expand.update(0x01)
            return expand.doFinal().copyOf(32)
        }

        fun decodePeerKey(text: String): PublicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.decode(text, Base64.NO_WRAP)))
    }
}