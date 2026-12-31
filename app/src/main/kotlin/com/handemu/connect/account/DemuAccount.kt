package com.handemu.connect.account

import android.content.Context
import com.handemu.connect.DLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.demu.account.ui.DemuSession
import com.demu.account.ui.DemuProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL

data class DemuCloudDevice(
    val id: String,
    val name: String,
    val publicKey: String,
    val lastIp: String,
    val lastPort: Int,
    val pairedAt: Long,
    /** iroh 节点 id：有它才能跨网直连；老数据里可能为空 */
    val node: String = "",
)

data class DemuAccountState(
    val loggedIn: Boolean = false,
    val accountId: String = "",
    val username: String = "",
    val nickname: String = "",
    val email: String = "",
    val avatarUrl: String = "",
    val createdAt: String = "",
    val busy: Boolean = false,
    val message: String = "",
    /** 本地令牌被云端判废（401 AUTH_STALE）：账户本身正常，需要重新登录。 */
    val authStale: Boolean = false,
)

/**
 * Demu 账户客户端。
 *
 * 当前账号中心同时存在两套登录入口：OIDC（/oauth/authorize）和网页登录
 * （/api/auth/login）。为了不让客户端依赖尚未注册的 OIDC client，这里先用
 * 账号中心的网页登录接口换取会话，再调用 /api/auth/me 校验身份。
 * 账号密码只在本次请求中使用，不写入本地。
 */
class DemuAccount(private val context: Context) {
    companion object {
        private const val BASE = "https://account.handemu.com"
    }

    private val prefs = context.getSharedPreferences("demu_account", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ALL).also {
        CookieHandler.setDefault(it)
    }
    /** 上一次头像（`avatar_previous`），只在内存里留一份，供账户页判断「恢复上次头像」是否可用。 */
    private var avatarPrevious: String? = null
    private val _state = MutableStateFlow(loadState())
    val state = _state.asStateFlow()

    init {
        val saved = prefs.getString("profile", null)
        if (saved != null) {
            runCatching { _state.value = parseState(JSONObject(saved)) }
        }
        if (_state.value.loggedIn) {
            refreshSilently()
        }
    }

    /**
     * 给统一 DemuAccountScreen 用的挂起登录：成功返回 session，并把本地登录态更新好。
     * 失败直接抛异常，UI 在表单内显示，不再靠全局 message 猜。
     */
    suspend fun loginSession(account: String, password: String): DemuSession = withContext(Dispatchers.IO) {
        if (account.isBlank() || password.isBlank()) error("请输入账号和密码")
        val loginBody = JSONObject()
            .put("identifier", account.trim())
            .put("password", password)
        val response = request("/api/auth/login", "POST", loginBody.toString())
        val body = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
        if (response.code !in 200..299) {
            throw IllegalMessage(
                body.optString("detail").ifBlank {
                    body.optString("message", "账号或密码错误")
                }
            )
        }
        val token = extractToken(body)
        if (token.isBlank()) error("登录成功但没有拿到 token")
        val cookie = cookieManager.cookieStore.cookies
            .filter { it.domain?.contains("handemu.com") == true }
            .joinToString("; ") { "${it.name}=${it.value}" }
        val user = runCatching { fetchMe(token, cookie) }.getOrNull() ?: parseUser(body)
        val resolvedName = user.optString("username").ifBlank { account.trim() }
        val accountId = user.optString("id")
            .ifBlank { user.optString("uid") }
            .ifBlank { user.optString("demuUserId") }
        if (accountId.isBlank()) error("账户信息缺少 id，无法归组设备")
        val session = DemuSession(
            token = token,
            email = user.optString("email"),
            username = resolvedName,
            nickname = user.optString("nickname").ifBlank { resolvedName },
        )
        val state = DemuAccountState(
            loggedIn = true,
            accountId = accountId,
            username = session.username,
            nickname = session.nickname,
            email = session.email,
            avatarUrl = user.optString("avatar").ifBlank { user.optString("avatarUrl") },
            createdAt = user.optString("created_at").ifBlank { user.optString("createdAt") },
        )
        saveSession(token, cookie, state)
        _state.value = state
        DLog.i(context, "account loginSession success user=${state.username} id=${state.accountId}")
        session
    }

    /** 注册/重置接口返回的 token 也走同一套登录态落库。 */
    private suspend fun sessionFromAuth(response: Response, fallbackIdentifier: String, failMessage: String): DemuSession {
        val body = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
        if (response.code !in 200..299) {
            throw IllegalMessage(body.optString("detail").ifBlank { body.optString("message", failMessage) })
        }
        val token = extractToken(body)
        if (token.isBlank()) error("操作成功但没有拿到 token")
        val cookie = cookieManager.cookieStore.cookies
            .filter { it.domain?.contains("handemu.com") == true }
            .joinToString("; ") { "${it.name}=${it.value}" }
        val user = runCatching { fetchMe(token, cookie) }.getOrNull() ?: parseUser(body)
        val resolvedName = user.optString("username").ifBlank { fallbackIdentifier }
        val accountId = user.optString("id")
            .ifBlank { user.optString("uid") }
            .ifBlank { user.optString("demuUserId") }
        if (accountId.isBlank()) error("账户信息缺少 id，无法归组设备")
        val session = DemuSession(
            token = token,
            email = user.optString("email"),
            username = resolvedName,
            nickname = user.optString("nickname").ifBlank { resolvedName },
        )
        val state = DemuAccountState(
            loggedIn = true,
            accountId = accountId,
            username = session.username,
            nickname = session.nickname,
            email = session.email,
            avatarUrl = user.optString("avatar").ifBlank { user.optString("avatarUrl") },
            createdAt = user.optString("created_at").ifBlank { user.optString("createdAt") },
        )
        saveSession(token, cookie, state)
        _state.value = state
        DLog.i(context, "account auth success user=${state.username} id=${state.accountId}")
        return session
    }

    /** 注册发邮箱验证码。 */
    suspend fun sendCode(email: String) = withContext(Dispatchers.IO) {
        if (email.isBlank()) error("请输入邮箱")
        val response = request(
            "/api/auth/send-code",
            "POST",
            JSONObject().put("email", email.trim()).toString(),
        )
        okJson(response, "验证码发送失败")
        Unit
    }

    /** 邮箱注册并直接登录。 */
    suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String = "",
    ): DemuSession = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
            .put("username", username.trim())
            .put("code", code.trim())
        val response = request("/api/auth/register", "POST", body.toString())
        val session = sessionFromAuth(response, username.trim(), "注册失败")
        if (nickname.isNotBlank()) {
            runCatching {
                authorizedRequest(
                    "/api/auth/profile",
                    "PATCH",
                    JSONObject().put("nickname", nickname.trim()).toString(),
                )
            }
        }
        session
    }

    /** 修改昵称：账号中心 PATCH /api/auth/profile。 */
    suspend fun updateNickname(nickname: String): DemuProfile = withContext(Dispatchers.IO) {
        val name = nickname.trim().take(24)
        if (name.isBlank()) error("昵称不能为空")
        val response = authorizedRequest(
            "/api/auth/profile",
            "PATCH",
            JSONObject().put("nickname", name).toString(),
        )
        val json = okJson(response, "修改昵称失败")
        val user = json.optJSONObject("data")
            ?: json.optJSONObject("user")
            ?: json.takeIf { it.has("username") || it.has("nickname") }
            ?: JSONObject().put("nickname", name)
        applyUser(user, null)
    }

    /** 更换头像：账号中心存 data URL，换设备 / 网页端共用同一张。 */
    suspend fun updateAvatar(dataUrl: String): DemuProfile = withContext(Dispatchers.IO) {
        if (dataUrl.isBlank()) error("图片为空")
        val response = authorizedRequest(
            "/api/auth/profile",
            "PATCH",
            JSONObject().put("avatar", dataUrl).toString(),
        )
        val json = okJson(response, "头像更新失败")
        val user = json.optJSONObject("data")
            ?: json.optJSONObject("user")
            ?: json.takeIf { it.has("username") || it.has("nickname") }
        val old = _state.value
        val next = old.copy(
            loggedIn = true,
            avatarUrl = user?.optString("avatar")?.takeIf { it.isNotBlank() }
                ?: user?.optString("avatarUrl")?.takeIf { it.isNotBlank() }
                ?: dataUrl,
        )
        saveSession(prefs.getString("token", null), prefs.getString("cookie", null), next)
        _state.value = next
        profile()
    }

    /** 忘记密码发重置验证码。 */
    suspend fun forgotCode(identifier: String) = withContext(Dispatchers.IO) {
        if (identifier.isBlank()) error("请输入邮箱或用户名")
        val response = request(
            "/api/auth/forgot-code",
            "POST",
            JSONObject().put("identifier", identifier.trim()).toString(),
        )
        okJson(response, "验证码发送失败")
        Unit
    }

    /** 验证码重置密码并直接登录。 */
    suspend fun resetPassword(identifier: String, code: String, password: String): DemuSession =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("identifier", identifier.trim())
                .put("code", code.trim())
                .put("password", password)
            val response = request("/api/auth/reset-password", "POST", body.toString())
            sessionFromAuth(response, identifier.trim(), "重置密码失败")
        }

    /** 当前登录态映射成共享账户页的 DemuProfile。 */
    fun profile(): DemuProfile {
        val s = _state.value
        return DemuProfile(
            username = s.username,
            nickname = s.nickname,
            email = s.email,
            avatarUrl = s.avatarUrl,
            avatarPrevious = avatarPrevious,
            createdAt = s.createdAt,
        )
    }

    /** 拉一次 `/api/auth/me` 并回写本地资料，供账户页进来时对齐服务端。 */
    suspend fun fetchProfile(): DemuProfile = withContext(Dispatchers.IO) {
        val response = authorizedRequest("/api/auth/me", "GET", null)
        val json = okJson(response, "读取账户资料失败")
        val user = json.optJSONObject("data") ?: json.optJSONObject("user") ?: json
        avatarPrevious = user.optString("avatar_previous").takeIf { it.isNotBlank() }
        applyUser(user, json.optString("token").ifBlank { null })
    }

    /** 清空头像：当前图移入历史，之后可以恢复。 */
    suspend fun clearAvatar(): DemuProfile = withContext(Dispatchers.IO) {
        val response = authorizedRequest(
            "/api/auth/profile",
            "PATCH",
            JSONObject().put("avatar", JSONObject.NULL).toString(),
        )
        val json = okJson(response, "清除头像失败")
        val user = json.optJSONObject("data") ?: json.optJSONObject("user") ?: json
        avatarPrevious = user.optString("avatar_previous").takeIf { it.isNotBlank() }
        applyUser(user, null)
    }

    /** 恢复上一次头像：服务端把 avatar_previous 回填成当前头像。 */
    suspend fun restoreAvatar(): DemuProfile = withContext(Dispatchers.IO) {
        val response = authorizedRequest(
            "/api/auth/profile",
            "PATCH",
            JSONObject().put("avatar", "__restore__").toString(),
        )
        val json = okJson(response, "恢复头像失败")
        val user = json.optJSONObject("data") ?: json.optJSONObject("user") ?: json
        avatarPrevious = user.optString("avatar_previous").takeIf { it.isNotBlank() }
        applyUser(user, null)
    }

    /** 注册第一步用：用户名是否还能注册。占用或格式不符都抛带原因异常。 */
    suspend fun checkUsername(username: String): Boolean = withContext(Dispatchers.IO) {
        val response = request(
            "/api/auth/check-username",
            "POST",
            JSONObject().put("username", username.trim()).toString(),
        )
        val json = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
        if (response.code in 200..299 && json.optBoolean("available")) return@withContext true
        throw IllegalMessage(json.optString("detail").ifBlank { "用户名不可用，请更换" })
    }

    /** 第一步预检：校验邮箱验证码是否正确，不消费验证码；错误抛异常带可读 message。 */
    suspend fun checkCode(email: String, code: String) = withContext(Dispatchers.IO) {
        val response = request(
            "/api/auth/check-code",
            "POST",
            JSONObject()
                .put("email", email.trim())
                .put("code", code.trim())
                .toString(),
        )
        // 老 Worker 没有这个路由时直接放过，交给正式注册统一校验，
        // 别把「接口不存在」误报成「验证码错误」。
        if (response.code == 404) return@withContext
        val json = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
        if (response.code !in 200..299) {
            throw IllegalMessage(json.optString("detail").ifBlank { "验证码校验失败，请重试" })
        }
    }

    /** 已登录时给当前绑定邮箱发重置码。 */
    suspend fun sendResetCodeAuthed(): String = withContext(Dispatchers.IO) {
        val response = authorizedRequest("/api/auth/send-reset-code", "POST", "{}")
        val json = okJson(response, "验证码发送失败")
        json.optString("message").ifBlank { "验证码已发送到当前邮箱" }
    }

    /** 已登录时用邮箱验证码重置密码，返回新登录态。 */
    suspend fun resetPasswordByCode(code: String, newPassword: String): DemuSession = withContext(Dispatchers.IO) {
        val response = authorizedRequest(
            "/api/auth/reset-password-by-code",
            "POST",
            JSONObject().put("code", code.trim()).put("password", newPassword).toString(),
        )
        val json = okJson(response, "重置密码失败")
        val newToken = extractToken(json)
        if (newToken.isNotBlank()) saveSession(newToken, prefs.getString("cookie", null), _state.value)
        DemuSession(
            token = newToken.ifBlank { token() },
            email = _state.value.email,
            username = _state.value.username,
            nickname = _state.value.nickname,
        )
    }

    /** 改密并返回新登录态（服务端会让旧 token 全部失效）。 */
    suspend fun changePasswordSession(oldPassword: String, newPassword: String): DemuSession =
        withContext(Dispatchers.IO) {
            val response = authorizedRequest(
                "/api/auth/change-password",
                "POST",
                JSONObject().put("oldPassword", oldPassword).put("newPassword", newPassword).toString(),
            )
            val json = okJson(response, "修改密码失败")
            val newToken = extractToken(json)
            if (newToken.isNotBlank()) saveSession(newToken, prefs.getString("cookie", null), _state.value)
            DemuSession(
                token = newToken.ifBlank { token() },
                email = _state.value.email,
                username = _state.value.username,
                nickname = _state.value.nickname,
            )
        }

    /** 拉取账户下已配对设备（只含元数据和公钥，不含私钥）。 */
    /** 当前登录令牌；未登录返回空串。给网页控制台这类「同账号互认」的模块用。 */
    fun token(): String = prefs.getString("token", "").orEmpty()

    suspend fun listCloudDevices(): List<DemuCloudDevice> = withContext(Dispatchers.IO) {
        val response = authorizedRequest("/api/devices", "GET", null)
        parseDevices(okJson(response, "读取设备列表失败"))
    }

    /** 把本机配对设备注册到账户；登录后才调用。 */
    suspend fun syncCloudDevices(devices: List<DemuCloudDevice>): List<DemuCloudDevice> = withContext(Dispatchers.IO) {
        val array = JSONArray()
        devices.forEach { device ->
            array.put(
                JSONObject()
                    .put("device_id", device.id)
                    .put("name", device.name)
                    .put("public_key", device.publicKey)
                    .put("last_ip", device.lastIp)
                    .put("last_port", device.lastPort)
                    .put("paired_at", device.pairedAt)
                    .put("node", device.node)
            )
        }
        val body = JSONObject().put("devices", array)
        val response = authorizedRequest("/api/devices", "POST", body.toString())
        parseDevices(okJson(response, "同步设备失败"))
    }

    suspend fun removeCloudDevice(deviceId: String) = withContext(Dispatchers.IO) {
        val response = authorizedRequest("/api/devices/${java.net.URLEncoder.encode(deviceId, "UTF-8")}", "DELETE", null)
        okJson(response, "删除设备失败")
        Unit
    }

    private fun parseDevices(json: JSONObject): List<DemuCloudDevice> {
        val array = json.optJSONArray("devices") ?: JSONArray()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("device_id")
                if (id.isBlank()) continue
                add(
                    DemuCloudDevice(
                        id = id,
                        name = item.optString("name"),
                        publicKey = item.optString("public_key"),
                        lastIp = item.optString("last_ip"),
                        lastPort = item.optInt("last_port"),
                        pairedAt = item.optLong("paired_at"),
                        node = item.optString("node"),
                    )
                )
            }
        }
    }

    /** 换绑邮箱：给旧邮箱 target="old" 或新邮箱 target="new" 发验证码。 */
    suspend fun sendChangeEmailCode(target: String, newEmail: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("target", target)
        if (newEmail.isNotBlank()) body.put("email", newEmail)
        val response = authorizedRequest("/api/auth/change-email/send-code", "POST", body.toString())
        val json = okJson(response, "验证码发送失败")
        json.optString("message").ifBlank { "验证码已发送" }
    }

    /** 换绑邮箱：旧邮箱 + 新邮箱双验证码；成功后刷新本地资料。 */
    suspend fun changeEmail(oldCode: String, newCode: String, newEmail: String): DemuProfile = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("oldCode", oldCode.trim())
            .put("newCode", newCode.trim())
            .put("newEmail", newEmail.trim())
        val response = authorizedRequest("/api/auth/change-email", "POST", body.toString())
        applyUser(okJson(response, "换绑失败"), null)
    }

    /** 修改密码：服务端让旧 token 全部失效并下发新 token，必须写回本地。 */
    suspend fun changePassword(oldPassword: String, newPassword: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("oldPassword", oldPassword)
            .put("newPassword", newPassword)
        val response = authorizedRequest("/api/auth/change-password", "POST", body.toString())
        val json = okJson(response, "修改密码失败")
        val newToken = extractToken(json)
        if (newToken.isNotBlank()) {
            saveSession(newToken, prefs.getString("cookie", null), _state.value)
        }
        json.optString("message").ifBlank { "密码已更新" }
    }

    /** 忘记密码：给当前绑定邮箱发重置验证码。 */
    suspend fun sendResetCode(): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("identifier", _state.value.email)
        val response = request("/api/auth/forgot-code", "POST", body.toString())
        val json = okJson(response, "验证码发送失败")
        json.optString("message").ifBlank { "验证码已发送到当前邮箱" }
    }

    /** 邮箱验证码重置密码：成功后写回新 token，保持登录。 */
    suspend fun resetPassword(code: String, newPassword: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("identifier", _state.value.email)
            .put("code", code.trim())
            .put("password", newPassword)
        val response = request("/api/auth/reset-password", "POST", body.toString())
        val json = okJson(response, "重置密码失败")
        val newToken = extractToken(json)
        if (newToken.isNotBlank()) {
            saveSession(newToken, prefs.getString("cookie", null), _state.value)
        }
        "密码已重置"
    }

    /** 消息中心复用现有账户 JWT；账户同步密钥永远不随令牌上传。 */
    internal fun syncToken(): String? = prefs.getString("token", null)?.takeIf { it.isNotBlank() }

    internal suspend fun syncRequest(
        path: String,
        method: String = "GET",
        payload: JSONObject? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val response = authorizedRequest(path, method, payload?.toString())
        if (response.code == 404) throw IllegalMessage("云端消息服务未部署，暂时只能本机查看")
        if (response.code == 401) {
            // 注意：这不是“掉线”也不是账户被封。云端只认 token_version 当前版本的令牌，
            // 账户改密 / 重置密码后所有旧令牌都会作废（token_version +1），
            // 本机存的还是旧版本令牌，所以每个请求都 401。这里保留会话不清空，
            // 由消息中心提示“本机凭证作废，重新登录一次”，历史消息不受影响。
            throw IllegalMessage("AUTH_STALE 本机登录凭证已作废，需重新登录一次")
        }
        okJson(response, "消息同步失败")
    }

    private fun authorizedRequest(path: String, method: String, body: String?): Response {
        val token = prefs.getString("token", "").orEmpty()
        if (token.isBlank()) error("登录已失效，请重新登录")
        return request(path, method, body, token = token, cookie = prefs.getString("cookie", null))
    }

    private fun okJson(response: Response, fallback: String): JSONObject {
        val json = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
        if (response.code !in 200..299) {
            throw IllegalMessage(
                json.optString("detail").ifBlank {
                    json.optString("message", fallback)
                }
            )
        }
        return json
    }

    private fun applyUser(user: JSONObject, newToken: String?): DemuProfile {
        val old = _state.value
        val next = old.copy(
            loggedIn = true,
            username = user.optString("username").ifBlank { old.username },
            nickname = user.optString("nickname").ifBlank { old.nickname },
            email = user.optString("email").ifBlank { old.email },
            avatarUrl = user.optString("avatar").ifBlank {
                user.optString("avatarUrl").ifBlank { old.avatarUrl }
            },
            createdAt = user.optString("created_at").ifBlank {
                user.optString("createdAt").ifBlank { old.createdAt }
            },
        )
        val token = newToken ?: prefs.getString("token", null)
        saveSession(token, prefs.getString("cookie", null), next)
        _state.value = next
        return profile()
    }

    fun login(account: String, password: String) {
        if (account.isBlank() || password.isBlank()) {
            _state.update { it.copy(message = "请输入账号和密码") }
            return
        }
        if (_state.value.busy) return
        scope.launch {
            _state.update { it.copy(busy = true, message = "") }
            DLog.i(context, "account login start")
            try {
                val loginBody = JSONObject()
                    .put("identifier", account.trim())
                    .put("password", password)
                val response = request("/api/auth/login", "POST", loginBody.toString())
                val body = runCatching { JSONObject(response.body) }.getOrDefault(JSONObject())
                val token = extractToken(body)
                val hasUser = parseUser(body).length() > 0
                val ok = response.code in 200..299 &&
                    (body.optBoolean("success", false) || body.optBoolean("ok", false) ||
                        token.isNotBlank() || hasUser)
                DLog.i(context, "account worker login code=${response.code} ok=$ok token=${token.isNotBlank()} user=$hasUser")
                if (!ok) {
                    throw IllegalMessage(
                        body.optString("message").ifBlank {
                            body.optString("detail", "账号或密码错误")
                        }
                    )
                }
                val cookie = cookieManager.cookieStore.cookies
                    .filter { it.domain?.contains("handemu.com") == true }
                    .joinToString("; ") { "${it.name}=${it.value}" }
                val user = runCatching { fetchMe(token, cookie) }.getOrNull()
                    ?: parseUser(body)
                val resolvedName = user.optString("username").ifBlank { account.trim() }
                val accountId = user.optString("uid")
                    .ifBlank { user.optString("demuUserId") }
                    .ifBlank { user.optString("id") }
                    .ifBlank { resolvedName }
                val state = DemuAccountState(
                    loggedIn = true,
                    accountId = accountId,
                    username = resolvedName,
                    nickname = user.optString("nickname").ifBlank { resolvedName },
                    email = user.optString("email"),
                    avatarUrl = user.optString("avatarUrl").ifBlank { user.optString("avatar_url") },
                )
                saveSession(token, cookie, state)
                _state.value = state
                DLog.i(context, "account login success user=${state.username} id=${state.accountId}")
            } catch (error: Exception) {
                DLog.e(context, "account login failed", error)
                _state.update {
                    it.copy(busy = false, message = error.message ?: "登录失败")
                }
            }
        }
    }

    fun logout() {
        // Worker 账户服务没有 logout 端点；JWT 到期/强制下线由 token_version 处理。
        clearSession()
        _state.value = DemuAccountState()
    }



    fun clearMessage() {
        _state.update { it.copy(message = "") }
    }

    private fun refreshSilently() {
        val token = prefs.getString("token", null)
        val cookie = prefs.getString("cookie", null)
        scope.launch {
            try {
                val response = request("/api/auth/me", "GET", null, token, cookie)
                // 401 = 令牌作废/过期：直接退出本地登录态，回到未登录引导页，
                // 不再挂着“已登录但云端失效”的半成品状态。历史消息存在本机，不受影响。
                if (response.code == 401) {
                    logout()
                    return@launch
                }
                if (response.code !in 200..299) return@launch
                val json = JSONObject(response.body)
                val user = json.optJSONObject("data") ?: json.optJSONObject("user") ?: json
                // 服务端校验通过后会回发新令牌（滑动续期），落地后把旧令牌换掉。
                val renewed = json.optString("token").ifBlank { token }
                val state = _state.value.copy(
                    loggedIn = true,
                    accountId = user.optString("uid")
                        .ifBlank { user.optString("demuUserId") }
                        .ifBlank { _state.value.accountId },
                    username = user.optString("username").ifBlank { _state.value.username },
                    nickname = user.optString("nickname").ifBlank { _state.value.nickname },
                    email = user.optString("email").ifBlank { _state.value.email },
                    busy = false,
                    authStale = false,
                )
                saveSession(renewed, cookie, state)
                _state.value = state
            } catch (_: Exception) {
                // 网络暂时不可用时保留本地登录态，真正 401 时才清除。
            }
        }
    }

    private fun fetchMe(token: String?, cookie: String?): JSONObject {
        val response = request("/api/auth/me", "GET", null, token, cookie)
        if (response.code !in 200..299) error("登录已失效")
        val json = JSONObject(response.body)
        return json.optJSONObject("data")
            ?: json.optJSONObject("user")
            ?: if (json.has("username")) json else error("无法读取账户信息")
    }

    private fun parseUser(json: JSONObject): JSONObject {
        val data = json.optJSONObject("data") ?: json.optJSONObject("user")
        if (data != null) {
            return data.optJSONObject("user") ?: data
        }
        return if (json.has("username") || json.has("id")) json else JSONObject()
    }

    private fun extractToken(json: JSONObject): String {
        val direct = json.optString("token").ifBlank { json.optString("access_token") }
        if (direct.isNotBlank()) return direct
        val data = json.optJSONObject("data") ?: json.optJSONObject("user")
        return data?.optString("token")
            ?.ifBlank { data.optString("access_token") }
            .orEmpty()
    }

    private fun saveSession(token: String?, cookie: String?, state: DemuAccountState) {
        val profile = JSONObject()
            .put("loggedIn", state.loggedIn)
            .put("accountId", state.accountId)
            .put("username", state.username)
            .put("nickname", state.nickname)
            .put("email", state.email)
            .put("avatarUrl", state.avatarUrl)
            .put("createdAt", state.createdAt)
        // 只有拿到新值时才覆盖：某些路径（头像更新、资料刷新）手上没有令牌，
        // 直接写 null 会把令牌抹掉，留下“已登录但无令牌”的坏状态。
        prefs.edit().apply {
            if (!token.isNullOrBlank()) putString("token", token)
            if (!cookie.isNullOrBlank()) putString("cookie", cookie)
            putString("profile", profile.toString())
        }.apply()
    }

    private fun clearSession() {
        prefs.edit().clear().apply()
        cookieManager.cookieStore.removeAll()
    }

    private fun loadState(): DemuAccountState {
        val saved = prefs.getString("profile", null) ?: return DemuAccountState()
        return runCatching { parseState(JSONObject(saved)) }.getOrDefault(DemuAccountState())
    }

    private fun parseState(json: JSONObject) = DemuAccountState(
        loggedIn = json.optBoolean("loggedIn", false),
        accountId = json.optString("accountId"),
        username = json.optString("username"),
        nickname = json.optString("nickname"),
        email = json.optString("email"),
        avatarUrl = json.optString("avatarUrl"),
        createdAt = json.optString("createdAt"),
    )

    private data class Response(val code: Int, val body: String)

    private fun request(
        path: String,
        method: String,
        body: String?,
        token: String? = null,
        cookie: String? = null,
    ): Response {
        val connection = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            if (!token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (!cookie.isNullOrBlank()) {
                setRequestProperty("Cookie", cookie)
            }
        }
        try {
            if (body != null) {
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use {
                    it.write(body)
                }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            return Response(code, text)
        } finally {
            connection.disconnect()
        }
    }

    private class IllegalMessage(override val message: String) : Exception(message)
}
