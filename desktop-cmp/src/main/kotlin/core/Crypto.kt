package core

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 与 Android 端 PairCrypto 逐位对齐：曲线、编码、HKDF、配对码取模方式必须完全一致，
 * 否则两边算出的 6 位码不同，配对直接失败。
 */
object Crypto {
    private const val CURVE = "secp256r1"
    private val B64: Base64.Encoder = Base64.getEncoder()
    private val B64D: Base64.Decoder = Base64.getDecoder()

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec(CURVE))
    }.generateKeyPair()

    fun encodePublic(key: PublicKey): String = B64.encodeToString(key.encoded)

    fun decodePublic(text: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(B64D.decode(text)))

    fun decodePrivate(text: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(B64D.decode(text)))

    fun encodePrivate(key: PrivateKey): String = B64.encodeToString(key.encoded)

    /** 同一把公钥可能有多种 DER 编码写法，统一成一种再做 id 与指纹比对。 */
    fun normalizePublic(text: String): String = encodePublic(decodePublic(text))

    fun sharedSecret(privateKey: PrivateKey, peerPublic: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").apply {
            init(privateKey)
            doPhase(peerPublic, true)
        }.generateSecret()

    fun randomNonce(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return B64.encodeToString(bytes)
    }

    fun pairingCode(secret: ByteArray, nonceA: String, nonceB: String): String {
        val bytes = hkdf(
            ikm = secret,
            salt = (nonceA + nonceB).toByteArray(Charsets.UTF_8),
            info = "demu-pair-code".toByteArray(Charsets.UTF_8),
            length = 4,
        )
        var value = 0L
        for (byte in bytes) value = (value shl 8) or (byte.toLong() and 0xFF)
        return (value % 1_000_000L).toString().padStart(6, '0')
    }

    fun hmac(secret: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return B64.encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun verifyHmac(secret: ByteArray, message: String, macText: String): Boolean = runCatching {
        MessageDigest.isEqual(B64D.decode(hmac(secret, message)), B64D.decode(macText))
    }.getOrDefault(false)

    fun sign(privateKey: PrivateKey, message: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(message.toByteArray(Charsets.UTF_8))
        return B64.encodeToString(signer.sign())
    }

    fun verify(publicKey: PublicKey, message: String, signature: String): Boolean = runCatching {
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey)
        verifier.update(message.toByteArray(Charsets.UTF_8))
        verifier.verify(B64D.decode(signature))
    }.getOrDefault(false)

    fun fingerprint(publicKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(B64D.decode(publicKey))
        return digest.take(8).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    /** 与手机端 PairCrypto.deriveSecret 同一套 HKDF：salt/info 用 UTF-8 字节参与。 */
    fun deriveSecret(ikm: ByteArray, salt: String, info: String, length: Int = 32): ByteArray =
        hkdf(ikm, salt.toByteArray(Charsets.UTF_8), info.toByteArray(Charsets.UTF_8), length)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val okm = mac.doFinal(info + byteArrayOf(1))
        return okm.copyOf(length)
    }
}