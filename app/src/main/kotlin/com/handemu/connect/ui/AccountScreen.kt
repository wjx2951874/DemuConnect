package com.handemu.connect.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.demu.account.ui.DemuAccountPage
import com.demu.account.ui.DemuAccountScreen
import com.demu.account.ui.DemuAuthApi
import com.demu.account.ui.DemuAuthSession
import com.handemu.connect.account.DemuAccount
import kotlinx.coroutines.launch

@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var savingNickname by remember { mutableStateOf(false) }
    BackHandler { onBack() }
    if (state.loggedIn) {
        DemuAccountPage(
            profile = account.profile(),
            onBack = onBack,
            onLogout = { account.logout() },
            onUpdateNickname = { nickname ->
                if (!savingNickname) {
                    savingNickname = true
                    scope.launch {
                        runCatching { account.updateNickname(nickname) }
                            .onFailure {
                                Toast.makeText(context, it.message ?: "修改昵称失败", Toast.LENGTH_SHORT).show()
                            }
                        savingNickname = false
                    }
                }
            },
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
            savingNickname = savingNickname,
            logoutHint = "退出只清除本机登录态，配对记录仍保存在本机。",
        )
    } else {
        DemuAccountScreen(
            api = ConnectAuthApi(account),
            embedded = false,
            showRegister = true,
            showReset = true,
            showBrandHeader = false,
            compactTitle = true,
            subtitle = "登录后设备归入 Demu 账户的互联分组；不登录也能局域网配对",
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }
}

/** Connect 登录页直接接入注册与找回密码，不再跳网页。 */
private class ConnectAuthApi(private val account: DemuAccount) : DemuAuthApi {
    override suspend fun login(identifier: String, password: String): DemuAuthSession =
        account.loginSession(identifier, password)

    override suspend fun sendCode(email: String) {
        account.sendCode(email)
    }

    override suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String,
    ): DemuAuthSession = account.register(email, password, username, code, nickname)

    override suspend fun forgotCode(identifier: String) {
        account.forgotCode(identifier)
    }

    override suspend fun resetPassword(identifier: String, code: String, password: String): DemuAuthSession =
        account.resetPassword(identifier, code, password)
}
