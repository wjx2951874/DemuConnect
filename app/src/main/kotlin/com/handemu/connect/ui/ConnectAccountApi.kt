package com.handemu.connect.ui

import com.demu.account.ui.DemuAccountApi
import com.demu.account.ui.DemuAccountException
import com.demu.account.ui.DemuProfile
import com.demu.account.ui.DemuSession
import com.handemu.connect.account.DemuAccount

/**
 * 把 Connect 现有的账户网络层（[DemuAccount]，指向 account.handemu.com）
 * 适配成共享账户模块的 [DemuAccountApi]。
 *
 * 模块只认这一层接口，UI（登录 / 注册 / 找回 / 账户信息）全部来自
 * `com.demu.account.ui`，各项目不再自己写账户页。
 */
internal class ConnectAccountApi(private val account: DemuAccount) : DemuAccountApi {

    override suspend fun login(identifier: String, password: String): DemuSession =
        mapErrors { account.loginSession(identifier, password) }

    override suspend fun sendCode(email: String) = mapErrors { account.sendCode(email) }

    override suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String,
    ): DemuSession = mapErrors { account.register(email, password, username, code, nickname) }

    override suspend fun forgotCode(identifier: String): String {
        account.forgotCode(identifier)
        return "验证码已发送"
    }

    override suspend fun resetPassword(
        identifier: String,
        code: String,
        password: String,
    ): DemuSession = account.resetPassword(identifier, code, password)

    override suspend fun checkUsername(username: String): Boolean =
        mapErrors { account.checkUsername(username) }

    /**
     * 注册第一步的「先验证码后填密码」预检。
     * 账户 Worker 目前只在 register / reset 时消费验证码，没有独立预检端点，
     * 这里不拦人，交给提交注册时统一校验（失败也只在表单内提示一次）。
     */
    override suspend fun checkCode(email: String, code: String) = Unit

    override suspend fun me(): DemuProfile = account.fetchProfile()

    override suspend fun updateNickname(nickname: String): DemuProfile = account.updateNickname(nickname)

    override suspend fun updateAvatar(dataUrl: String?): DemuProfile =
        if (dataUrl.isNullOrBlank()) account.clearAvatar() else account.updateAvatar(dataUrl)

    override suspend fun restoreAvatar(): DemuProfile = account.restoreAvatar()

    override suspend fun sendChangeEmailCode(target: String, newEmail: String): String =
        account.sendChangeEmailCode(target, newEmail)

    override suspend fun changeEmail(oldCode: String, newCode: String, newEmail: String): DemuProfile =
        account.changeEmail(oldCode, newCode, newEmail)

    override suspend fun changePassword(oldPassword: String, newPassword: String): DemuSession =
        account.changePasswordSession(oldPassword, newPassword)

    override suspend fun sendResetCode(): String = account.sendResetCodeAuthed()

    override suspend fun resetPasswordByCode(code: String, newPassword: String): DemuSession =
        account.resetPasswordByCode(code, newPassword)

    private suspend fun <T> mapErrors(block: suspend () -> T): T = try {
        block()
    } catch (e: DemuAccountException) {
        throw e
    } catch (e: Exception) {
        throw DemuAccountException(e.message ?: "网络异常")
    }
}
