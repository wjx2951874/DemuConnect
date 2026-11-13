package com.handemu.connect.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.demu.account.ui.DemuAccountScreen
import com.demu.account.ui.DemuAuthApi
import com.demu.account.ui.DemuAuthSession
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.account.DemuAccountState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    BackHandler { onBack() }
    if (state.loggedIn) {
        LoggedInPage(state, account)
    } else {
        DemuAccountScreen(
            api = ConnectAuthApi(account),
            embedded = true,
            showRegister = false,
            showReset = false,
            subtitle = "登录后设备归入 Demu 账户的互联分组；不登录也能局域网配对",
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }
}

/**
 * Connect 只开放登录。注册、找回密码走 account.handemu.com 网页，
 * 不在配对工具里塞完整账户流程，避免和 Steps 的入口互相打架。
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

@Composable
private fun LoggedInPage(
    state: DemuAccountState,
    account: DemuAccount,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        SmallTitle("Demu 账户")

        Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.AccountCircle,
                    null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(56.dp),
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        state.nickname.ifBlank { state.username },
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "@${state.username}",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                    if (state.email.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            state.email,
                            fontSize = 11.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        SmallTitle("互联")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
                Text("设备分组", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "已登录设备归入这个 Demu 账户的“互联”分组。退出登录后只显示本机分组，配对记录仍保存在本机。",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                )
            }
        }

        if (state.message.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                state.message,
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            TextButton(
                text = "退出登录",
                onClick = { account.logout() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "退出只清除本机登录态；Worker 没有 logout 端点，JWT 会在过期或版本失效时自动下线。",
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}
