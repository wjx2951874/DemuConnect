package com.demu.account.ui

/** 统一账户返回的登录态。token 是 Worker 签发的 JWT。 */
data class DemuAuthSession(
    val token: String,
    val email: String = "",
    val username: String = "",
    val nickname: String = "",
)

/**
 * 各项目只实现这一层网络适配，UI 不直接依赖 Ktor / OkHttp / HttpURLConnection。
 * 所有方法都应抛出带可读 message 的异常；UI 会把它显示在表单内。
 */
interface DemuAuthApi {
    suspend fun login(identifier: String, password: String): DemuAuthSession
    suspend fun sendCode(email: String)
    suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String = "",
    ): DemuAuthSession
    suspend fun forgotCode(identifier: String)
    suspend fun resetPassword(identifier: String, code: String, password: String): DemuAuthSession
}
