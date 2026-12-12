package com.handemu.connect.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.demu.account.ui.DemuAccountPage
import com.demu.account.ui.DemuAccountScreen
import com.handemu.connect.account.DemuAccount

/**
 * 设置 → 账户。已登录看账户信息页，未登录看登录页，
 * 两个页面都直接来自共享账户模块（`com.demu.account.ui`），本文件不再自己拼 UI。
 */
@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    val api = remember(account) { ConnectAccountApi(account) }
    BackHandler { onBack() }

    if (state.loggedIn) {
        DemuAccountPage(
            api = api,
            profile = account.profile(),
            onBack = onBack,
            onLogout = {
                account.logout()
                onBack()
            },
            onSessionExpired = { account.logout() },
        )
    } else {
        DemuAccountScreen(
            api = api,
            subtitle = "Demu 互联 · 登录后设备归入账户互联分组，不登录也能局域网配对",
            showBrandHeader = false,
            compactTitle = true,
            showRegister = true,
            showReset = true,
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }
}
