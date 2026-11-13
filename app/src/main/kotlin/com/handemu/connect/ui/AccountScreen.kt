package com.handemu.connect.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Logout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.account.DemuAccountState
import androidx.compose.runtime.collectAsState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        TextButton(text = "‹ 返回", onClick = onBack)
        SmallTitle("Demu 账户")
        if (state.loggedIn) {
            LoggedInCard(state, account)
        } else {
            LoginCard(state, account)
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "不登录也可以使用局域网配对；登录后设备归入账户下的“互联”分组，便于以后云端发现和授权。",
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun LoginCard(state: DemuAccountState, account: DemuAccount) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.AccountCircle,
                    null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text("未登录", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "Demu 账号",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(6.dp))
            TextField(
                value = username,
                onValueChange = {
                    username = it
                    account.clearMessage()
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Next,
                ),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "密码",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(6.dp))
            TextField(
                value = password,
                onValueChange = {
                    password = it
                    account.clearMessage()
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !state.busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { account.login(username, password) },
                ),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "使用 Demu 账户的账号和密码登录，密码只用于本次请求，不会保存。",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            )
            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(state.message, fontSize = 12.sp, color = MiuixTheme.colorScheme.error)
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = { account.login(username, password) },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
            ) {
                Text(if (state.busy) "登录中…" else "登录")
            }
        }
    }
}

@Composable
private fun LoggedInCard(state: DemuAccountState, account: DemuAccount) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.AccountCircle,
                    null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        state.nickname.ifBlank { state.username },
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "@${state.username}",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "设备分组：互联",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "已登录后新配对的设备会写入这个账户的本机分组；退出登录后不再显示该分组，配对记录仍保存在本机。",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.52f),
            )
            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(state.message, fontSize = 12.sp, color = MiuixTheme.colorScheme.error)
            }
            Spacer(Modifier.height(14.dp))
            TextButton(
                text = "退出登录",
                onClick = { account.logout() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
