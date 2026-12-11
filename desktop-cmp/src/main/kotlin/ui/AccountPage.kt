package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import core.AccountUser
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AccountsSync
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 账户页：登录后把本机配对设备同步到账号，换台电脑登录同一账号就能看到同一份设备。
 * 登录/同步都是阻塞网络请求，一律丢到后台线程，界面只读 Account 的快照 + revision。
 */
fun LazyListScope.accountPage(state: AppUiState) {
    if (!state.loggedIn) {
        item { LoginCard(state) }
        item { AccountHintCard() }
    } else {
        item { ProfileCard(state, state.account.user) }
        item { SyncCard(state) }
        item { LogoutCard(state) }
    }
}

@Composable
private fun LoginCard(state: AppUiState) {
    var identifier by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val account = state.account

    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
        Column {
            Text("登录 Demu 账号", style = MiuixTheme.textStyles.title4)
            Spacer(Modifier.height(3.dp))
            Text(
                "设备列表跟账号走，换电脑不用重新配对",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(12.dp))
            TextField(
                value = identifier,
                onValueChange = { identifier = it },
                label = "邮箱或用户名",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            TextField(
                value = password,
                onValueChange = { password = it },
                label = "密码",
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (account.lastError.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    account.lastError,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = {
                    if (account.busy) return@Button
                    val id = identifier
                    val pwd = password
                    // 网络请求放后台，登录过程不冻界面
                    kotlin.concurrent.thread(isDaemon = true, name = "demu-login") {
                        if (account.login(id, pwd)) {
                            account.syncDevices(state.engine.store.peers(), state.engine.selfCloudDevice())
                        }
                    }
                },
                modifier = Modifier.widthIn(min = 128.dp).align(Alignment.End),
                colors = ButtonDefaults.buttonColorsPrimary(),
                enabled = !account.busy,
            ) {
                Text(if (account.busy) "正在登录…" else "登录")
            }
        }
    }
}

@Composable
private fun AccountHintCard() {
    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
        Column {
            listOf(
                "同步设备列表：名字、公钥、最近地址",
                "不同步私钥、聊天记录、文件内容",
                "同账号的另一台电脑可直接看到这些设备",
            ).forEach { line ->
                Row(modifier = Modifier.padding(vertical = 2.dp)) {
                    Text("·", style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        line,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileCard(state: AppUiState, user: AccountUser?) {
    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(52.dp).clip(CircleShape).background(MiuixTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MiuixIcons.Symbol.AccountsSync.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    tint = MiuixTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    user?.nickname?.ifBlank { user.username } ?: "已登录",
                    style = MiuixTheme.textStyles.title4,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    user?.email?.ifBlank { user.username }.orEmpty(),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "账号",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SyncCard(state: AppUiState) {
    val account = state.account
    val paired = state.peers.size

    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
        Column {
            Text("设备同步", style = MiuixTheme.textStyles.title4)
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    account.busy -> "正在同步…"
                    account.syncedCount >= 0 -> "上次同步：${account.syncedCount} 台设备"
                    else -> "本机已配对 $paired 台，尚未同步"
                },
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (account.lastError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    account.lastError,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    if (account.busy) return@Button
                    kotlin.concurrent.thread(isDaemon = true, name = "demu-sync") {
                        account.syncDevices(state.engine.store.peers(), state.engine.selfCloudDevice())
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
                enabled = !account.busy,
            ) {
                Text("同步到账号")
            }
        }
    }
}

@Composable
private fun LogoutCard(state: AppUiState) {
    val account = state.account
    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("退出登录", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                Text(
                    "只清本机登录态，已配对设备不受影响",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            TextButton(
                text = "退出",
                onClick = { account.logout() },
            )
        }
    }
}