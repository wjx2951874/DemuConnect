package com.demu.account.ui

/** 共享账户错误：各项目适配层把自家网络异常映射成这个类型，UI 据此区分状态码 / 结构化错误码。 */
open class DemuAccountException(
    message: String,
    val status: Int = 0,
    val code: String? = null,
) : Exception(message)

/** 登录态：token 是 Worker 签发的 JWT，由调用方保存。 */
data class DemuSession(
    val token: String,
    val email: String = "",
    val username: String = "",
    val nickname: String = "",
)

/** 共享账户数据模型；各项目从自己的 session / `/api/auth/me` 映射过来。 */
data class DemuProfile(
    val id: Int = 0,
    val email: String = "",
    val username: String = "",
    val nickname: String = "",
    /** users.avatar：账号 Worker 存 data URL（base64），为空时回退默认人形图标 */
    val avatarUrl: String = "",
    /** 上一次使用的头像（恢复上次头像用）；无历史为 null */
    val avatarPrevious: String? = null,
    val createdAt: String = "",
) {
    val displayName: String
        get() = nickname.ifBlank { username.ifBlank { email.ifBlank { "Demu 账户" } } }
}

/**
 * 各项目只实现这一层网络适配，UI 不直接依赖 OkHttp / Ktor / HttpURLConnection。
 * 所有方法都应抛出带可读 message 的异常；UI 会把它显示在表单内。
 *
 * 方法分两组：
 * - 认证：登录 / 注册 / 发码 / 忘记密码 / 邮箱验证码重置；
 * - 资料：拉取资料、改昵称、换头像、恢复上次头像、换绑邮箱、改密码。
 */
interface DemuAccountApi {
    // ---------- 认证 ----------
    suspend fun login(identifier: String, password: String): DemuSession
    suspend fun sendCode(email: String)
    suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String = "",
    ): DemuSession
    suspend fun forgotCode(identifier: String): String
    suspend fun resetPassword(identifier: String, code: String, password: String): DemuSession
    /** 检测用户名是否可注册：true=未被占用；不可用 / 格式不符抛异常并带可读 message */
    suspend fun checkUsername(username: String): Boolean
    /** 第一步预检：校验邮箱验证码是否正确，不消费验证码；错误抛异常并带可读 message */
    suspend fun checkCode(email: String, code: String)

    // ---------- 资料 / 头像 ----------
    /** 拉取当前账户资料（含 avatar、avatar_previous） */
    suspend fun me(): DemuProfile
    suspend fun updateNickname(nickname: String): DemuProfile
    /** 上传新头像（data URL）；传 null 为主动清空，旧图入历史 */
    suspend fun updateAvatar(dataUrl: String?): DemuProfile
    /** 恢复上一次头像：后端把 avatar_previous 回填为当前头像 */
    suspend fun restoreAvatar(): DemuProfile

    // ---------- 邮箱 / 密码 ----------
    /** 发送换绑邮箱验证码：target="old" 发到当前邮箱、"new" 发到 newEmail */
    suspend fun sendChangeEmailCode(target: String, newEmail: String): String
    /** 提交换绑：成功返回最新资料，失败抛异常 */
    suspend fun changeEmail(oldCode: String, newCode: String, newEmail: String): DemuProfile
    /** 修改密码：旧会话全部失效，返回带新 token 的登录态 */
    suspend fun changePassword(oldPassword: String, newPassword: String): DemuSession
    /** 给当前绑定邮箱发重置验证码 */
    suspend fun sendResetCode(): String
    /** 邮箱验证码重置密码：成功返回带新 token 的登录态 */
    suspend fun resetPasswordByCode(code: String, newPassword: String): DemuSession
}
