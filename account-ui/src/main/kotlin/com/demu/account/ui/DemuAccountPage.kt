package com.demu.account.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Contacts
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 账户信息二级页（共享库基线）：
 * Scaffold + TopAppBar(大标题「账户信息」+ 返回键) → 大账户卡（头像可点）
 * → 昵称 / 邮箱 / 用户名 / 注册时间 / 修改密码 → 退出登录。
 *
 * 网络全部走 [api]，不依赖宿主工程的具体实现；业务定制（如会员卡）通过 [extraContent] 插槽注入。
 */
@Composable
fun DemuAccountPage(
    api: DemuAccountApi,
    profile: DemuProfile,
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onSessionExpired: () -> Unit = {},
    /** 修改 / 重置密码成功后回写新登录态（新 token） */
    onSessionUpdated: (DemuSession) -> Unit = {},
    extraContent: @Composable (ColumnScope.() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var me by remember { mutableStateOf(profile) }
    var showEmailChange by remember { mutableStateOf(false) }
    var showPwdChange by remember { mutableStateOf(false) }
    var showResetPwd by remember { mutableStateOf(false) }
    var editNickname by remember { mutableStateOf(false) }
    var showAvatarMenu by remember { mutableStateOf(false) }
    var emailOverride by remember { mutableStateOf("") }
    val currentEmail = emailOverride.ifBlank { me.email }
    val scroll = MiuixScrollBehavior()
    val sScroll = rememberScrollState()
    var nicknameInput by remember {
        mutableStateOf(TextFieldValue(me.nickname, TextRange(me.nickname.length)))
    }

    BackHandler { onBack() }

    fun applyMe(fresh: DemuProfile) {
        me = fresh
    }

    fun fail(message: String) = DemuHooks.toast(message)

    // ---------- 头像 ----------
    val pickAvatar = rememberAvatarPicker { dataUrl ->
        if (dataUrl == null) return@rememberAvatarPicker // 取消：不上传、不清空、不提示
        scope.launch {
            runCatching { api.updateAvatar(dataUrl) }
                .onSuccess { applyMe(it); DemuHooks.toast("头像已同步到 Demu 账户") }
                .onFailure { fail(it.message ?: "同步失败") }
        }
    }

    fun clearAvatar() {
        showAvatarMenu = false
        scope.launch {
            runCatching { api.updateAvatar(null) }
                .onSuccess { applyMe(it); DemuHooks.toast("头像已清除") }
                .onFailure { fail(it.message ?: "操作失败") }
        }
    }

    fun restoreAvatar() {
        showAvatarMenu = false
        scope.launch {
            runCatching { api.restoreAvatar() }
                .onSuccess { applyMe(it); DemuHooks.toast("已恢复上一次头像") }
                .onFailure { fail(it.message ?: "恢复失败") }
        }
    }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.surface,
        // TopAppBar 自带状态栏 padding，Scaffold 默认又让一份 systemBars，
        // 两份叠起来就是标题上面那一大段空白（Steps 没有这段，就是因为它不吃第二份）。
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier
            .fillMaxSize()
            // 大标题折叠要靠这条连接把列表滚动量派发给 TopAppBar，
            // 不绑的话「账户信息」永远停在收起后的小标题形态（用户实测打回）。
            .nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            TopAppBar(
                largeTitle = "账户信息",
                title = "账户信息",
                scrollBehavior = scroll,
                navigationIcon = { MiuixBackButton(onClick = onBack) },
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(sScroll)
                .padding(paddingValues)
                .padding(16.dp),
        ) {
            DemuAccountCard(
                profile = me,
                large = true,
                avatar = { size ->
                    DemuAccountAvatar(
                        avatarUrl = me.avatarUrl,
                        name = me.displayName,
                        size = size.value.toInt(),
                        onClick = { showAvatarMenu = true },
                    )
                },
            )
            Spacer(Modifier.height(16.dp))
            // 每一项各自一张卡，行间留 8dp：和设置页一致，不把五件事塞进同一张卡。
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    DemuValueRow(
                        title = "昵称",
                        value = me.nickname.takeIf { it.isNotBlank() } ?: "点击修改",
                        onClick = {
                            nicknameInput = TextFieldValue(
                                me.nickname,
                                TextRange(me.nickname.length),
                            )
                            editNickname = true
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    DemuValueRow(
                        title = "邮箱",
                        value = currentEmail.ifBlank { "点击换绑" },
                        onClick = { showEmailChange = true },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    DemuValueRow(title = "修改密码", value = "", onClick = { showPwdChange = true })
                }
            }
            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    AccountInfoRow("用户名", me.username.ifBlank { "-" })
                    AccountInfoRow("注册时间", me.createdAt.replace("T", " ").take(16).ifBlank { "-" })
                }
            }

            extraContent?.let {
                Spacer(Modifier.height(12.dp))
                it()
            }

            Spacer(Modifier.height(24.dp))
            TextButton(
                text = "退出登录",
                onClick = onLogout,
                colors = ButtonDefaults.textButtonColors(
                    textColor = MiuixTheme.colorScheme.error,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(48.dp))
        }
    }

    // ---------- 头像操作菜单：修改 / 清除 / 恢复上一次 ----------
    if (showAvatarMenu) {
        DemuSheetDialog(title = "头像", onDismiss = { showAvatarMenu = false }) {
            TextButton(
                text = "修改头像",
                onClick = { showAvatarMenu = false; pickAvatar() },
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            TextButton(
                text = "恢复上一次头像",
                onClick = { restoreAvatar() },
                enabled = me.avatarPrevious != null,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            TextButton(
                text = "清除头像",
                onClick = { clearAvatar() },
                colors = ButtonDefaults.textButtonColors(
                    color = MiuixTheme.colorScheme.error,
                    textColor = MiuixTheme.colorScheme.error,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(20.dp))
            TextButton(
                text = "取消",
                onClick = { showAvatarMenu = false },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // 昵称 / 换绑邮箱 / 修改密码 / 重置密码弹窗在文件后半部分
    NicknameDialog(
        visible = editNickname,
        nickname = nicknameInput,
        onNicknameChange = { nicknameInput = it },
        onDismiss = { editNickname = false },
        onSave = { name ->
            scope.launch {
                runCatching { api.updateNickname(name) }
                    .onSuccess { applyMe(it) }
                    .onFailure { fail(it.message ?: "昵称保存失败") }
            }
        },
    )

    ChangeEmailDialog(
        visible = showEmailChange,
        currentEmail = currentEmail,
        api = api,
        onDismiss = { showEmailChange = false },
        onChanged = { fresh ->
            applyMe(fresh)
            emailOverride = fresh.email
        },
    )

    ChangePasswordDialog(
        visible = showPwdChange,
        api = api,
        onDismiss = { showPwdChange = false },
        onForgot = { showPwdChange = false; showResetPwd = true },
        onChanged = onSessionUpdated,
    )

    ResetPasswordDialog(
        visible = showResetPwd,
        currentEmail = currentEmail,
        api = api,
        onDismiss = { showResetPwd = false },
        onChanged = onSessionUpdated,
    )
}

/** Miuix 原生返回按钮（IconButton + Back 图标） */
@Composable
fun MiuixBackButton(
    onClick: () -> Unit,
    contentDescription: String = "返回",
) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = MiuixIcons.Back,
            contentDescription = contentDescription,
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

/** 值在右侧箭头左边的一行：整行可点 */
@Composable
private fun DemuValueRow(
    title: String,
    value: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .heightIn(min = 52.dp)
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        if (value.isNotBlank()) {
            Text(
                text = value,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(6.dp))
        }
        Icon(
            imageVector = MiuixIcons.ChevronForward,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.35f),
            modifier = Modifier.size(18.dp),
        )
    }
}

/** 只读信息行：无箭头、不可点 */
@Composable
private fun AccountInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        Text(
            text = value,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}
