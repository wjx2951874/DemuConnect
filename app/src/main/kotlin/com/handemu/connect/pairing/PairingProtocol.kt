package com.handemu.connect.pairing

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class DiscoveredPeer(
    val id: String,
    val name: String,
    val publicKey: String,
    val ip: String,
    val port: Int,
    val port6: Int = 0,
    val address: InetAddress? = null,
)

data class PairedPeer(
    val id: String,
    val name: String,
    val publicKey: String,
    val lastIp: String,
    val lastPort: Int,
    /** 对端公网 IPv6（有的话优先用它直连，IPv6 没有 NAT，不用打洞）。 */
    val lastIp6: String = "",
    /** 对端 IPv6 监听端口（与 IPv4 端口不是同一个）。 */
    val lastPort6: Int = 0,
    /** 对端的 iroh node id（Ed25519 公钥）。有它就能按公钥拨号，不必再交换地址。 */
    val node: String = "",
    val pairedAt: Long,
    val owner: String = "local",
)

enum class PairPhase { Idle, Connecting, Confirm, Waiting, Success, Error }

data class RemoteDeviceInfo(
    val battery: Int,
    val charging: Boolean,
    val network: String,
    val ip: String,
    /** 设备名称（用户自定义的 DEVICE_NAME 优先），用于列表展示 */
    val model: String,
    /** 真实机型（ro.product.marketname / Build.MODEL），与昵称区分 */
    val deviceModel: String = "",
    val brand: String = "",
    val sdk: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class PairingUiState(
    val phase: PairPhase = PairPhase.Idle,
    val nearby: List<DiscoveredPeer> = emptyList(),
    val code: String = "",
    val peerName: String = "",
    val message: String = "",
    val paired: PairedPeer? = null,
)

object PairCrypto {
    private const val CURVE = "secp256r1"

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec(CURVE))
    }.generateKeyPair()

    fun encodePublic(key: PublicKey): String =
        Base64.encodeToString(key.encoded, Base64.NO_WRAP)

    fun decodePublic(text: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(text, Base64.NO_WRAP))
        )

    fun normalizePublic(text: String): String = encodePublic(decodePublic(text))

    fun sharedSecret(privateKey: PrivateKey, peerPublic: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").apply {
            init(privateKey)
            doPhase(peerPublic, true)
        }.generateSecret()

    fun randomNonce(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun pairingCode(secret: ByteArray, nonceA: String, nonceB: String): String {
        val bytes = hkdf(
            ikm = secret,
            salt = (nonceA + nonceB).toByteArray(Charsets.UTF_8),
            info = "demu-pair-code".toByteArray(Charsets.UTF_8),
            length = 4,
        )
        var value = 0L
        for (byte in bytes) {
            value = (value shl 8) or (byte.toLong() and 0xFF)
        }
        return (value % 1_000_000L).toString().padStart(6, '0')
    }

    fun hmac(secret: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return Base64.encodeToString(
            mac.doFinal(message.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
    }

    fun verifyHmac(secret: ByteArray, message: String, macText: String): Boolean {
        val expected = Base64.decode(hmac(secret, message), Base64.NO_WRAP)
        val actual = Base64.decode(macText, Base64.NO_WRAP)
        return MessageDigest.isEqual(expected, actual)
    }

    fun sign(privateKey: PrivateKey, message: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(message.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(signer.sign(), Base64.NO_WRAP)
    }

    fun verify(publicKey: PublicKey, message: String, signature: String): Boolean =
        runCatching {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(message.toByteArray(Charsets.UTF_8))
            verifier.verify(Base64.decode(signature, Base64.NO_WRAP))
        }.getOrDefault(false)

    /** 供账户同步密钥封装复用；不暴露账户同步密钥本身。 */
    fun deriveSecret(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int = 32,
    ): ByteArray = hkdf(ikm, salt, info, length)

    private fun hkdf(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val okm = mac.doFinal(info + byteArrayOf(1))
        return okm.copyOf(length)
    }
}

class DeviceIdentity(context: Context) {
    private val prefs = context.getSharedPreferences("demu_identity", Context.MODE_PRIVATE)
    val publicKey: String
    val privateKey: PrivateKey
    val id: String
    val name: String
    /** 真实机型：优先系统市场名，其次型号映射，最后 Build.MODEL */
    val modelName: String

    init {
        val storedPrivate = prefs.getString("private_key", null)
        val storedPublic = prefs.getString("public_key", null)
        if (storedPrivate != null && storedPublic != null) {
            privateKey = decodePrivate(storedPrivate)
            publicKey = storedPublic
            id = prefs.getString("device_id", null) ?: fingerprint(publicKey)
        } else {
            val pair = PairCrypto.newKeyPair()
            privateKey = pair.private
            publicKey = PairCrypto.encodePublic(pair.public)
            id = fingerprint(publicKey)
            prefs.edit()
                .putString("private_key", Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
                .putString("public_key", publicKey)
                .putString("device_id", id)
                .apply()
        }
        modelName = marketingName(context)
        val storedName = prefs.getString("device_name", null)
        name = if (storedName != null && storedName != Build.MODEL?.trim().orEmpty()) {
            storedName
        } else {
            marketingName(context).also {
                prefs.edit().putString("device_name", it).apply()
            }
        }
    }

    /** 优先取系统市场名（小米 HyperOS 的 ro.product.marketname），其次机型映射，最后才用型号串号。 */
    private fun marketingName(context: Context): String {
        val model = Build.MODEL?.trim().orEmpty()
        val globalName = runCatching {
            android.provider.Settings.Global.getString(
                context.contentResolver,
                android.provider.Settings.Global.DEVICE_NAME,
            )
        }.getOrNull()?.trim().orEmpty()
        val marketName = systemProperty("ro.product.marketname")
            ?: systemProperty("ro.product.vendor.marketname")
            ?: systemProperty("ro.product.model")
        val mapped = MODEL_NAMES.entries.firstOrNull { model.startsWith(it.key, ignoreCase = true) }?.value
        return listOf(globalName, marketName, mapped, model)
            .firstOrNull { it != null && it.isNotBlank() && it != "Android" }
            ?: "Android 设备"
    }

    private fun systemProperty(key: String): String? = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.trim().takeUnless { it.isNullOrBlank() }
    }.getOrNull()

    private companion object {
        // 只补常见的小米/红米型号；读不到市场名时至少不把串号直接丢给用户。
        val MODEL_NAMES = mapOf(
            "24129PN74" to "小米 15",
            "23127PN0" to "小米 14",
            "23049RAD8" to "Redmi Note 12 Turbo",
        )
    }

    private fun decodePrivate(text: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(
            PKCS8EncodedKeySpec(Base64.decode(text, Base64.NO_WRAP))
        )

    private fun fingerprint(publicKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(Base64.decode(publicKey, Base64.NO_WRAP))
        return digest.take(8).joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }
}

class PeerStore(context: Context) {
    private val prefs = context.getSharedPreferences("demu_peers", Context.MODE_PRIVATE)

    fun load(): List<PairedPeer> {
        val raw = prefs.getString("peers", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    add(
                        PairedPeer(
                            id = item.getString("id"),
                            name = item.getString("name"),
                            publicKey = item.getString("public_key"),
                            lastIp = item.optString("last_ip"),
                            lastPort = item.optInt("last_port"),
                            lastIp6 = item.optString("last_ip6"),
                            lastPort6 = item.optInt("last_port6"),
                            node = item.optString("node"),
                            pairedAt = item.optLong("paired_at"),
                            owner = item.optString("owner", "local"),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun remove(peerId: String) {
        save(load().filterNot { it.id == peerId })
    }

    fun upsert(peer: PairedPeer) {
        val peers = load().filterNot { it.id == peer.id } + peer
        val array = JSONArray()
        peers.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("public_key", item.publicKey)
                    .put("last_ip", item.lastIp)
                    .put("last_port", item.lastPort)
                    .put("last_ip6", item.lastIp6)
                    .put("last_port6", item.lastPort6)
                    .put("node", item.node)
                    .put("paired_at", item.pairedAt)
                    .put("owner", item.owner)
            )
        }
        prefs.edit().putString("peers", array.toString()).apply()
    }

    fun load(owner: String): List<PairedPeer> = load().filter { it.owner == owner }

    fun assignOwner(peerId: String, owner: String) {
        val peers = load().map { if (it.id == peerId) it.copy(owner = owner) else it }
        save(peers)
    }

    fun moveLocalTo(owner: String) {
        if (owner.isBlank() || owner == "local") return
        save(load().map { if (it.owner == "local") it.copy(owner = owner) else it })
    }

    private fun save(peers: List<PairedPeer>) {
        val array = JSONArray()
        peers.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("public_key", item.publicKey)
                    .put("last_ip", item.lastIp)
                    .put("last_port", item.lastPort)
                    .put("last_ip6", item.lastIp6)
                    .put("last_port6", item.lastPort6)
                    .put("node", item.node)
                    .put("paired_at", item.pairedAt)
                    .put("owner", item.owner)
            )
        }
        prefs.edit().putString("peers", array.toString()).apply()
    }
}
