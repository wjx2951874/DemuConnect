package com.handemu.connect.messages

import android.content.Context
import android.util.Base64
import com.handemu.connect.pairing.DeviceIdentity
import com.handemu.connect.pairing.PairCrypto
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 同账户设备的公开身份和只能由目标设备私钥解开的密钥封装。 */
data class SyncDevice(
    val id: String,
    val name: String,
    val publicKey: String,
    val keyShare: String?,
    val keyVersion: Int,
    val keySourceDeviceId: String? = null,
)

data class CipherEvent(
    val sequence: Long = 0,
    val eventId: String,
    val deviceId: String,
    val createdAt: Long,
    val nonce: String,
    val ciphertext: String,
    val signature: String,
    val keyVersion: Int = 1,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("eventId", eventId)
        .put("deviceId", deviceId)
        .put("createdAt", createdAt)
        .put("nonce", nonce)
        .put("ciphertext", ciphertext)
        .put("signature", signature)
        .put("keyVersion", keyVersion)
        .also { if (sequence > 0) it.put("sequence", sequence) }

    companion object {
        fun fromJson(json: JSONObject) = CipherEvent(
            sequence = json.optLong("sequence"),
            eventId = json.getString("eventId"),
            deviceId = json.getString("deviceId"),
            createdAt = json.getLong("createdAt"),
            nonce = json.getString("nonce"),
            ciphertext = json.getString("ciphertext"),
            signature = json.getString("signature"),
            keyVersion = json.optInt("keyVersion", 1),
        )
    }
}

/**
 * 账户同步密钥只在客户端生成。服务器保存的是用各设备 ECDH 公钥封装的密钥。
 * 每条消息独立 AES-256-GCM nonce；ECDSA 签名阻止中继伪造来源或修改密文。
 */
class AccountMessageCrypto(context: Context) {
    private val prefs = context.getSharedPreferences("demu_message_crypto", Context.MODE_PRIVATE)
    private val identity = DeviceIdentity(context)
    val deviceId: String get() = identity.id
    val deviceName: String get() = identity.name
    val publicKey: String get() = identity.publicKey

    fun currentVersion(accountId: String): Int = prefs.getInt("version_$accountId", 1)

    fun groupKey(accountId: String, version: Int = currentVersion(accountId)): ByteArray? =
        prefs.getString(keyName(accountId, version), null)
            ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
            ?.takeIf { it.size == 32 }

    fun createGroupKey(accountId: String): ByteArray {
        groupKey(accountId)?.let { return it }
        val version = currentVersion(accountId)
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(keyName(accountId, version), Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        return key
    }

    /** 新设备只能拿到轮换后的密钥，旧版本仅保留给剩余设备读取既有历史。 */
    fun rotateGroupKey(accountId: String): Pair<ByteArray, Int> {
        val version = currentVersion(accountId) + 1
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit()
            .putString(keyName(accountId, version), Base64.encodeToString(key, Base64.NO_WRAP))
            .putInt("version_$accountId", version)
            .apply()
        return key to version
    }

    /** 是否已用「同步密码」接管密钥。 */
    fun hasPassphrase(accountId: String): Boolean = prefs.getBoolean("pass_$accountId", false)

    companion object {
        /**
         * 密码派生密钥固定用这个版本号。
         * 不能用「当前版本 +1」：两台设备各自加一版，版本不同就互相找不到密钥。
         */
        const val DERIVED_VERSION = 1001
    }

    /**
     * 用同步密码派生账户同步密钥。
     *
     * salt 由 accountId 固定推导，所以两台设备输入同一个密码会得到同一把密钥，
     * 不需要任何设备间密钥分发，服务端也就没法塞假公钥来劫持。
     * 密码只在本机参与 KDF，从不上行 —— 登录用的密码不算，那个服务器是知道的。
     */
    fun adoptPassphrase(accountId: String, passphrase: String): Int {
        val salt = java.security.MessageDigest.getInstance("SHA-256")
            .digest("demu-sync-kdf-v1:$accountId".toByteArray())
        val spec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, 210_000, 256)
        val key = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        prefs.edit()
            .putString(keyName(accountId, DERIVED_VERSION), Base64.encodeToString(key, Base64.NO_WRAP))
            .putInt("version_$accountId", DERIVED_VERSION)
            .putBoolean("pass_$accountId", true)
            .apply()
        return DERIVED_VERSION
    }

    fun wrapGroupKey(groupKey: ByteArray, target: SyncDevice, version: Int = 1): String {
        val secret = PairCrypto.sharedSecret(identity.privateKey, PairCrypto.decodePublic(target.publicKey))
        val wrappingKey = PairCrypto.deriveSecret(
            secret,
            "demu-account-group-v1:${deviceId}:${target.id}".toByteArray(),
            "demu-message-key-wrap-v1".toByteArray(),
        )
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val encrypted = encrypt(wrappingKey, nonce, groupKey, "wrap-v1:${target.id}:$version".toByteArray())
        return JSONObject()
            .put("nonce", b64(nonce))
            .put("ciphertext", b64(encrypted))
            .toString()
    }

    fun unwrapGroupKey(accountId: String, source: SyncDevice, envelope: String, version: Int): Boolean = runCatching {
        val json = JSONObject(envelope)
        val secret = PairCrypto.sharedSecret(identity.privateKey, PairCrypto.decodePublic(source.publicKey))
        val wrappingKey = PairCrypto.deriveSecret(
            secret,
            "demu-account-group-v1:${source.id}:${deviceId}".toByteArray(),
            "demu-message-key-wrap-v1".toByteArray(),
        )
        val plain = decrypt(
            wrappingKey,
            unb64(json.getString("nonce")),
            unb64(json.getString("ciphertext")),
            "wrap-v1:${deviceId}:$version".toByteArray(),
        )
        require(plain.size == 32)
        val current = groupKey(accountId, version)
        if (current != null && !current.contentEquals(plain)) return false
        if (version < currentVersion(accountId)) return false
        prefs.edit().putString(keyName(accountId, version), b64(plain))
            .putInt("version_$accountId", version).apply()
        true
    }.getOrDefault(false)

    fun seal(accountId: String, eventId: String, occurredAt: Long, payload: JSONObject): CipherEvent {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val version = currentVersion(accountId)
        val aad = eventAad(eventId, deviceId, occurredAt, version)
        val encrypted = encrypt(groupKey(accountId) ?: error("尚未获得账户同步密钥"), nonce, payload.toString().toByteArray(), aad)
        val cipherText = b64(encrypted)
        val nonceText = b64(nonce)
        return CipherEvent(
            eventId = eventId,
            deviceId = deviceId,
            createdAt = occurredAt,
            nonce = nonceText,
            ciphertext = cipherText,
            signature = PairCrypto.sign(identity.privateKey, signedText(eventId, deviceId, occurredAt, nonceText, cipherText, version)),
            keyVersion = version,
        )
    }

    fun open(accountId: String, event: CipherEvent, source: SyncDevice): JSONObject {
        require(event.deviceId == source.id) { "事件来源不匹配" }
        require(event.keyVersion in 1..10_000) { "暂不支持的密钥版本" }
        require(PairCrypto.verify(
            PairCrypto.decodePublic(source.publicKey),
            signedText(event.eventId, event.deviceId, event.createdAt, event.nonce, event.ciphertext, event.keyVersion),
            event.signature,
        )) { "事件签名无效" }
        val plain = decrypt(
            groupKey(accountId, event.keyVersion) ?: error("尚未获得该版本同步密钥"),
            unb64(event.nonce),
            unb64(event.ciphertext),
            eventAad(event.eventId, event.deviceId, event.createdAt, event.keyVersion),
        )
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    private fun eventAad(id: String, source: String, createdAt: Long, version: Int) =
        "demu-message-v1|$id|$source|$createdAt|$version".toByteArray()

    private fun signedText(id: String, source: String, createdAt: Long, nonce: String, cipher: String, version: Int) =
        "demu-message-v1|$id|$source|$createdAt|$nonce|$cipher|$version"

    private fun encrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(plain)
        }

    private fun decrypt(key: ByteArray, nonce: ByteArray, cipherText: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(cipherText)
        }

    private fun keyName(accountId: String, version: Int) = "group_${accountId}_$version"
    private fun b64(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun unb64(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
}
