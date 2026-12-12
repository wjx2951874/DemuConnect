package com.handemu.connect.web

import android.util.Base64
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 浏览器 ↔ 手机的端到端加密：ECDH(P-256) 协商，HKDF 派两把 AES-GCM 密钥，
 * 之后中继（香港这台服务器）只转发密文，看不到画面和控制指令。
 *
 * 只作用在走中继的那段；WebRTC 数据通道本来就有 DTLS，不再重复加密。
 */
class E2eChannel {

    private val random = SecureRandom()
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"), random)
    }.generateKeyPair()

    /** 本机公钥，按 JWK 的写法给浏览器（WebCrypto 直接能吃）。 */
    fun publicJwk(): JSONObject {
        val point = (keyPair.public as java.security.interfaces.ECPublicKey).w
        return JSONObject()
            .put("crv", "P-256")
            .put("kty", "EC")
            .put("x", b64(point.affineX))
            .put("y", b64(point.affineY))
    }

    private var sendKey: SecretKeySpec? = null
    private var recvKey: SecretKeySpec? = null

    /** 拿到浏览器公钥后算共享密钥：手机→浏览器、浏览器→手机各一把，方向不同防止重放。 */
    fun acceptPeer(x: String, y: String): Boolean = runCatching {
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val peer = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(ECPoint(unb64(x), unb64(y)), params),
        )
        val agreement = KeyAgreement.getInstance("ECDH").apply {
            init(keyPair.private)
            doPhase(peer, true)
        }
        val shared = agreement.generateSecret()
        sendKey = SecretKeySpec(hkdf(shared, "demu-web-down"), "AES")
        recvKey = SecretKeySpec(hkdf(shared, "demu-web-up"), "AES")
        true
    }.getOrDefault(false)

    val ready: Boolean get() = sendKey != null && recvKey != null

    fun seal(plain: ByteArray): ByteArray? {
        val key = sendKey ?: return null
        return runCatching {
            val nonce = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val body = cipher.doFinal(plain)
            ByteArray(12 + body.size).also {
                System.arraycopy(nonce, 0, it, 0, 12)
                System.arraycopy(body, 0, it, 12, body.size)
            }
        }.getOrNull()
    }

    fun open(data: ByteArray): ByteArray? {
        val key = recvKey ?: return null
        if (data.size <= 12) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
            cipher.doFinal(data, 12, data.size - 12)
        }.getOrNull()
    }

    private fun hkdf(secret: ByteArray, info: String): ByteArray {
        val salt = ByteArray(32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray())
        mac.update(byteArrayOf(1))
        return mac.doFinal().copyOf(32)
    }

    private fun b64(value: BigInteger): String =
        Base64.encodeToString(value.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it },
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun unb64(text: String): BigInteger = BigInteger(
        1, Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
    )
}