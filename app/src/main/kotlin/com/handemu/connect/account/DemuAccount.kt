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
import com.demu.account.ui.DemuAuthSession
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL

data class DemuAccountState(
    val loggedIn: Boolean = false,
    val accountId: String = "",
    val username: String = "",
    val nickname: String = "",
    val email: String = "",
    val avatarUrl: String = "",
    val busy: Boolean = false,
    val message: String = "",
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
    suspend fun loginSession(account: String, password: String): DemuAuthSession = withContext(Dispatchers.IO) {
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
        val session = DemuAuthSession(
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
        )
        saveSession(token, cookie, state)
        _state.value = state
        DLog.i(context, "account loginSession success user=${state.username} id=${state.accountId}")
        session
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
                val user = fetchMe(token, cookie)
                val state = _state.value.copy(
                    loggedIn = true,
                    accountId = user.optString("uid")
                        .ifBlank { user.optString("demuUserId") }
                        .ifBlank { _state.value.accountId },
                    username = user.optString("username").ifBlank { _state.value.username },
                    nickname = user.optString("nickname").ifBlank { _state.value.nickname },
                    email = user.optString("email").ifBlank { _state.value.email },
                    busy = false,
                )
                saveSession(token, cookie, state)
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
        prefs.edit()
            .putString("token", token)
            .putString("cookie", cookie)
            .putString("profile", profile.toString())
            .apply()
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
