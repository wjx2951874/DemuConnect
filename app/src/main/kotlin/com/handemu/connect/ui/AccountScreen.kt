package com.handemu.connect.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.demu.account.ui.DemuAccountPage
import com.demu.account.ui.DemuAccountScreen
import com.demu.account.ui.DemuAuthApi
import com.demu.account.ui.DemuAuthSession
import com.handemu.connect.account.DemuAccount

@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    BackHandler { onBack() }
    if (state.loggedIn) {
        DemuAccountPage(
            profile = account.profile(),
            onBack = onBack,
            onLogout = { account.logout() },
            onSendEmailCode = { target, newEmail ->
                account.sendChangeEmailCode(target, newEmail)
            },
            onChangeEmail = { oldCode, newCode, newEmail ->
                account.changeEmail(oldCode, newCode, newEmail)
            },
            onChangePassword = { oldPassword, newPassword ->
                account.changePassword(oldPassword, newPassword)
            },
            onSendResetCode = { account.sendResetCode() },
            onResetPassword = { code, newPassword ->
                account.resetPassword(code, newPassword)
            },
            logoutHint = "退出只清除本机登录态，配对记录仍保存在本机。",
        )
    } else {
        DemuAccountScreen(
            api = ConnectAuthApi(account),
            embedded = false,
            showRegister = false,
            showReset = false,
            showBrandHeader = false,
            compactTitle = true,
            subtitle = "登录后设备归入 Demu 账户的互联分组；不登录也能局域网配对",
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }
}

/**
 * Connect 只开放登录。注册、找回密码走 account.handemu.com 网页，
 * 不在配对工具里塞完整账户流程。
 */
private class ConnectAuthApi(private val account: DemuAccount) : DemuAuthApi {
    override suspend fun login(identifier: String, password: String): DemuAuthSession =
        account.loginSession(identifier, password)

    override suspend fun sendCode(email: String) {
        error("请在 account.handemu.com 网页注册")
    }

    override suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String,
    ): DemuAuthSession = error("请在 account.handemu.com 网页注册")

    override suspend fun forgotCode(identifier: String) {
        error("请在 account.handemu.com 网页找回密码")
    }

    override suspend fun resetPassword(identifier: String, code: String, password: String): DemuAuthSession =
        error("请在 account.handemu.com 网页找回密码")
}
