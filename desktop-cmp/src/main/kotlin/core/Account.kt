package core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class AccountUser(
    val id: String,
    val username: String,
    val nickname: String,
    val email: String,
    val avatar: String,
)

data class CloudDevice(
    val id: String,
    val name: String,
    val publicKey: String,
    val lastIp: String,
    val lastPort: Int,
    val pairedAt: Long,
    /** iroh 节点 id：有它才能跨网直连；老数据里可能为空 */
    val node: String = "",
)

/**
 * 账号中心客户端，只做桌面端真正需要的那几个接口：
 * 登录换会话、校验身份、把本机配对设备同步到账号下、删除。
 * 与 Android 端 DemuAccount 走同一个后端，字段名保持一致，两边设备列表才能互认。
 */
class Account(private val store: Store, private val onChange: () -> Unit) {

    companion object {
        const val BASE = "https://account.handemu.com"
    }

    private val file = File(store.home, "account.json")

    @Volatile var token: String = ""
        private set
    @Volatile var cookie: String = ""
        private set
    @Volatile var user: AccountUser? = null
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var busy: Boolean = false
        private set
    @Volatile var syncedCount: Int = -1
        private set
    @Volatile var syncedAt: Long = 0L
        private set

    val loggedIn: Boolean get() = token.isNotEmpty() && user != null

    /** 登录成功后触发一次，用来把同账号设备拉下来。 */
    var onLoggedIn: (() -> Unit)? = null

    init {
        load()
    }

    private fun load() {
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        token = json.optString("token")
        cookie = json.optString("cookie")
        val u = json.optJSONObject("user")
        if (u != null) {
            user = AccountUser(
                id = u.optString("id"),
                username = u.optString("username"),
                nickname = u.optString("nickname"),
                email = u.optString("email"),
                avatar = u.optString("avatar"),
            )
        }
    }

    private fun persist() {
        runCatching {
            val u = user
            val json = JSONObject()
                .put("token", token)
                .put("cookie", cookie)
            if (u != null) {
                json.put(
                    "user",
                    JSONObject()
                        .put("id", u.id)
                        .put("username", u.username)
                        .put("nickname", u.nickname)
                        .put("email", u.email)
                        .put("avatar", u.avatar),
                )
            }
            file.parentFile?.mkdirs()
            file.writeText(json.toString())
        }
    }

    /** 阻塞调用，调用方放后台线程。成功后 token 与用户信息落盘。 */
    fun login(identifier: String, password: String): Boolean {
        if (identifier.isBlank() || password.isBlank()) {
            lastError = "请输入账号和密码"
            onChange()
            return false
        }
        busy = true
        lastError = ""
        onChange()
        try {
            val body = JSONObject().put("identifier", identifier.trim()).put("password", password)
            val (code, text, setCookie) = request("/api/auth/login", "POST", body.toString(), authorized = false)
            val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (code !in 200..299) {
                lastError = json.optString("detail").ifBlank {
                    json.optString("message", "账号或密码错误")
                }
                return false
            }
            val newToken = extractToken(json)
            if (newToken.isBlank()) {
                lastError = "登录成功但没有拿到令牌"
                return false
            }
            token = newToken
            cookie = setCookie

            val me = runCatching { fetchMe() }.getOrNull() ?: parseUser(json)
            val resolvedName = me.optString("username").ifBlank { identifier.trim() }
            val accountId = me.optString("id")
                .ifBlank { me.optString("uid") }
                .ifBlank { me.optString("demuUserId") }
            if (accountId.isBlank()) {
                lastError = "账户信息缺少 id，无法归组设备"
                token = ""
                return false
            }
            user = AccountUser(
                id = accountId,
                username = resolvedName,
                nickname = me.optString("nickname").ifBlank { resolvedName },
                email = me.optString("email"),
                avatar = me.optString("avatar").ifBlank { me.optString("avatarUrl") },
            )
            persist()
            lastError = ""
            onLoggedIn?.invoke()
            return true
        } catch (e: Exception) {
            lastError = e.message ?: "网络异常，登录失败"
            return false
        } finally {
            busy = false
            onChange()
        }
    }

    fun logout() {
        token = ""
        cookie = ""
        user = null
        lastError = ""
        syncedCount = -1
        syncedAt = 0
        runCatching { file.delete() }
        onChange()
    }

    /** 刷新 /api/auth/me：token 被吊销时这里会返回 401，界面据此提示重新登录。 */
    fun refreshMe(): Boolean {
        if (!loggedIn) return false
        busy = true
        onChange()
        try {
            val me = fetchMe()
            val name = me.optString("username").ifBlank { user?.username.orEmpty() }
            user = user?.copy(
                username = name,
                nickname = me.optString("nickname").ifBlank { name },
                email = me.optString("email"),
                avatar = me.optString("avatar").ifBlank { me.optString("avatarUrl") },
            )
            persist()
            lastError = ""
            return true
        } catch (e: Exception) {
            lastError = e.message ?: "读取账户信息失败"
            return false
        } finally {
            busy = false
            onChange()
        }
    }

    /** 把本机已配对设备同步到账号，其它电脑/手机登录同一账号即可看到。 */
    fun syncDevices(peers: List<PairedPeer>, self: CloudDevice? = null): Boolean {
        if (!loggedIn) {
            lastError = "先登录再同步"
            onChange()
            return false
        }
        busy = true
        lastError = ""
        onChange()
        try {
            val array = JSONArray()
            // 先把自己登记进去：同账号的其它设备拉到这条记录，才认识我，
            // 否则它们会按“陌生设备”拒绝我，登录即互信就不成立。
            if (self != null) {
                array.put(
                    JSONObject()
                        .put("device_id", self.id)
                        .put("name", self.name)
                        .put("public_key", self.publicKey)
                        .put("last_ip", self.lastIp)
                        .put("last_port", self.lastPort)
                        .put("paired_at", self.pairedAt)
                        .put("node", self.node),
                )
            }
            peers.forEach { peer ->
                array.put(
                    JSONObject()
                        .put("device_id", peer.id)
                        .put("name", peer.name)
                        .put("public_key", peer.publicKey)
                        .put("last_ip", peer.lastIp)
                        .put("last_port", peer.lastPort)
                        .put("paired_at", peer.pairedAt)
                        .put("node", peer.node),
                )
            }
            val (code, text) = request(
                "/api/devices",
                "POST",
                JSONObject().put("devices", array).toString(),
                authorized = true,
            )
            if (code !in 200..299) {
                lastError = errorText(code, text, "同步设备失败")
                return false
            }
            syncedCount = peers.size
            syncedAt = System.currentTimeMillis()
            lastError = ""
            return true
        } catch (e: Exception) {
            lastError = e.message ?: "同步失败，检查网络"
            return false
        } finally {
            busy = false
            onChange()
        }
    }

    fun listDevices(): List<CloudDevice> {
        if (!loggedIn) return emptyList()
        return runCatching {
            val (code, text) = request("/api/devices", "GET", null, authorized = true)
            if (code !in 200..299) {
                lastError = errorText(code, text, "读取云端设备失败")
                return@runCatching emptyList()
            }
            parseDevices(JSONObject(text))
        }.getOrElse {
            lastError = it.message ?: "读取云端设备失败"
            onChange()
            emptyList()
        }
    }

    fun removeDevice(deviceId: String): Boolean {
        if (!loggedIn) return false
        return runCatching {
            val path = "/api/devices/" + URLEncoder.encode(deviceId, "UTF-8")
            val (code, text) = request(path, "DELETE", null, authorized = true)
            if (code !in 200..299) {
                lastError = errorText(code, text, "删除云端设备失败")
                onChange()
                false
            } else {
                true
            }
        }.getOrElse {
            lastError = it.message ?: "删除失败"
            onChange()
            false
        }
    }

    // ---------------- 内部 ----------------

    private fun fetchMe(): JSONObject {
        val (code, text) = request("/api/auth/me", "GET", null, authorized = true)
        if (code == 401 || code == 403) {
            token = ""
            user = null
            runCatching { file.delete() }
            throw IllegalStateException("登录已过期，请重新登录")
        }
        if (code !in 200..299) throw IllegalStateException(errorText(code, text, "读取账户信息失败"))
        return JSONObject(text).let { root ->
            // 有的部署把用户对象包在 data 里
            root.optJSONObject("data") ?: root
        }
    }

    private fun extractToken(json: JSONObject): String {
        json.optString("token").takeIf { it.isNotBlank() }?.let { return it }
        json.optString("access_token").takeIf { it.isNotBlank() }?.let { return it }
        json.optJSONObject("data")?.let { data ->
            data.optString("token").takeIf { it.isNotBlank() }?.let { return it }
            data.optString("access_token").takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    private fun parseUser(json: JSONObject): JSONObject =
        json.optJSONObject("user") ?: json.optJSONObject("data") ?: JSONObject()

    private fun parseDevices(json: JSONObject): List<CloudDevice> {
        val array = json.optJSONArray("devices")
            ?: json.optJSONObject("data")?.optJSONArray("devices")
            ?: JSONArray()
        val out = ArrayList<CloudDevice>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            out += CloudDevice(
                id = item.optString("device_id").ifBlank { item.optString("id") },
                name = item.optString("name"),
                publicKey = item.optString("public_key"),
                lastIp = item.optString("last_ip"),
                lastPort = item.optInt("last_port"),
                pairedAt = item.optLong("paired_at"),
                node = item.optString("node"),
            )
        }
        return out
    }

    private fun errorText(code: Int, body: String, fallback: String): String {
        if (code == 401 || code == 403) return "登录已过期，请重新登录"
        val json = runCatching { JSONObject(body) }.getOrNull()
        return json?.optString("detail")?.ifBlank { null }
            ?: json?.optString("message")?.ifBlank { null }
            ?: "$fallback（HTTP $code）"
    }

    private data class Resp(val code: Int, val body: String, val cookie: String)

    /** 给消息同步复用的带鉴权请求：返回 HTTP 状态码与响应体。 */
    fun api(path: String, method: String = "GET", body: String? = null): Pair<Int, String> {
        val resp = request(path, method, body, authorized = true)
        return resp.code to resp.body
    }

    private fun request(path: String, method: String, body: String?, authorized: Boolean): Resp {
        val connection = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            if (authorized) {
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
            }
        }
        try {
            if (body != null) {
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()
            val setCookie = connection.headerFields["Set-Cookie"]
                ?.joinToString("; ") { it.substringBefore(";") }
                .orEmpty()
            return Resp(code, text, setCookie)
        } finally {
            connection.disconnect()
        }
    }
}