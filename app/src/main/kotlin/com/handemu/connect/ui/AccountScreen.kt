package com.handemu.connect.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.demu.account.ui.DemuAccountPage
import com.demu.account.ui.DemuAccountScreen
import com.handemu.connect.account.DemuAccount
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置 → 账户。已登录看账户信息页，未登录看登录页，
 * 两个页面都直接来自共享账户模块（`com.demu.account.ui`），本文件不再自己拼 UI。
 *
 * 两页统一用大标题：之前登录页传了 `compactTitle = true`，顶栏被压成只剩一个返回箭头，
 * 和账户信息页的「账户信息」大标题对不上，看着像少了一块。
 * 退出登录库里是直接回调，没有二次确认，容易误触，所以在这一层拦一道。
 */
@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    val api = remember(account) { ConnectAccountApi(account) }
    var confirmLogout by remember { mutableStateOf(false) }
    BackHandler { onBack() }

    // 令牌作废时本地登录态还在（为了保留历史消息），但不能再展示旧资料页，
    // 否则点“重新登录”找不到表单；这里直接落登录页。
    if (state.loggedIn && !state.authStale) {
        DemuAccountPage(
            api = api,
            profile = account.profile(),
            onBack = onBack,
            onLogout = { confirmLogout = true },
            onSessionExpired = { account.logout() },
        )
    } else {
        DemuAccountScreen(
            api = api,
            title = if (state.authStale) "登录凭证已失效" else "登录 Demu 账户",
            subtitle = if (state.authStale) {
                "本机登录令牌已被云端作废，重新登录后即可恢复消息同步"
            } else {
                "Demu 互联 · 登录后设备归入账户互联分组，不登录也能局域网配对"
            },
            showBrandHeader = false,
            compactTitle = false,
            showRegister = true,
            showReset = true,
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }

    if (confirmLogout) {
        OverlayBottomSheet(
            show = true,
            title = "退出登录",
            onDismissRequest = { confirmLogout = false },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = "退出后本机不再归入该账户的互联分组，已配对的设备不受影响。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = {
                        confirmLogout = false
                        account.logout()
                        onBack()
                    },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = 48.dp,
                ) {
                    Text("退出登录")
                }
                Spacer(Modifier.height(8.dp))
                TextButton(
                    text = "取消",
                    onClick = { confirmLogout = false },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}