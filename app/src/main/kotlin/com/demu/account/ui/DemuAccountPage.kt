package com.demu.account.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Contacts
import top.yukonga.miuix.kmp.preference.ArrowPreference
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 账户信息二级页 —— 版式照抄 DemuSteps 的 SettingsTab.accountPage：
 * Scaffold(surface) + TopAppBar(largeTitle「账户信息」+ MiuixBackButton)
 * → DemuAccountCard(large) 大账户卡（头像可点换图）
 * → Card 内「昵称」(ArrowPreference + 内联编辑) 与「邮箱/用户名/注册时间」只读行
 * → 「退出登录」TextButton(error 色)。
 *
 * 共享模块不碰网络与相册：换头像 / 改昵称都通过回调交给调用方（调用方自己去调 API）。
 */
@Composable
fun DemuAccountPage(
    profile: DemuProfile,
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onUpdateNickname: ((String) -> Unit)? = null,
    onPickAvatar: (() -> Unit)? = null,
    onActivate: (() -> Unit)? = null,
    /** 发送换绑邮箱验证码：target="old" 发到当前邮箱、"new" 发到 newEmail；成功返回提示文案，失败抛异常 */
    onSendEmailCode: (suspend (target: String, newEmail: String) -> String)? = null,
    /** 提交换绑：oldCode 旧邮箱验证码 + newCode 新邮箱验证码 + newEmail；成功返回最新资料，失败抛异常 */
    onChangeEmail: (suspend (oldCode: String, newCode: String, newEmail: String) -> DemuProfile)? = null,
    /** 修改密码：旧密码 + 新密码；成功返回提示文案，失败抛异常 */
    onChangePassword: (suspend (oldPassword: String, newPassword: String) -> String)? = null,
    /** 忘记密码：给当前绑定邮箱发重置验证码；成功返回提示文案，失败抛异常 */
    onSendResetCode: (suspend () -> String)? = null,
    /** 邮箱验证码重置密码：成功返回新的登录 token，失败抛异常 */
    onResetPassword: (suspend (code: String, newPassword: String) -> String)? = null,
    savingNickname: Boolean = false,
    logoutHint: String = "",
    /** 点退出先弹一次确认（Connect 等消费类应用需要，Steps 自己已有确认层，保持 false） */
    confirmLogoutOnTap: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    var showEmailChange by remember { mutableStateOf(false) }
    var showPwdChange by remember { mutableStateOf(false) }
    var showResetPwd by remember { mutableStateOf(false) }
    var emailOverride by remember { mutableStateOf("") }
    val currentEmail = emailOverride.ifBlank { profile.email }

    val sScroll = rememberScrollState()
    var editNickname by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    // 弹窗打开时光标默认在昵称末尾（最右），避免 String 重载从文本开头聚焦
    var nicknameInput by remember {
        mutableStateOf(TextFieldValue(profile.nickname, TextRange(profile.nickname.length)))
    }

    BackHandler { onBack() }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize(),
        topBar = {
            // 二级页用紧凑标题：返回键和「账户信息」同一行。大标题模式在小标题/大标题
            // 交接的首帧会闪一下，这也是课程表账户页同样闪烁的来源。
            SmallTopAppBar(
                title = "账户信息",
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
                profile = profile,
                large = true,
                avatar = { size ->
                    DemuAccountAvatar(
                        avatarUrl = profile.avatarUrl,
                        name = profile.displayName,
                        size = size.value.toInt(),
                        onClick = onPickAvatar,
                    )
                },
            )
            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    if (onUpdateNickname != null) {
                        DemuValueRow(
                            title = "昵称",
                            value = profile.nickname.takeIf { it.isNotBlank() } ?: "点击修改",
                            onClick = {
                                nicknameInput = TextFieldValue(profile.nickname, TextRange(profile.nickname.length))
                                editNickname = true
                            },
                        )
                    }
                    if (onSendEmailCode != null && onChangeEmail != null) {
                        DemuValueRow(
                            title = "邮箱",
                            value = currentEmail.ifBlank { "点击换绑" },
                            onClick = { showEmailChange = true },
                        )
                    } else {
                        AccountInfoRow("邮箱", currentEmail.ifBlank { "-" })
                    }
                    if (onChangePassword != null) {
                        DemuValueRow(title = "修改密码", value = "", onClick = { showPwdChange = true })
                    }
                    AccountInfoRow("用户名", profile.username.ifBlank { "-" })
                    AccountInfoRow("注册时间", profile.createdAt.replace("T", " ").take(16).ifBlank { "-" })
                }
            }

            if (onActivate != null) {
                Spacer(Modifier.height(12.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
                        Text(
                            text = if (profile.vip && profile.vipExpire > 0)
                                "会员 · 有效期至 ${demuFormatDate(profile.vipExpire)}"
                            else "会员 · 未开通",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (profile.vip) MiuixTheme.colorScheme.primary
                            else MiuixTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (profile.vip && profile.vipExpire > 0)
                                "剩余 ${demuDaysLeft(profile.vipExpire)}，续期在当前到期时间上叠加"
                            else "激活后可用云端课表备份与换机恢复",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        )
                        Spacer(Modifier.height(10.dp))
                        TextButton(
                            text = if (profile.vip) "续期 / 输入激活码" else "输入激活码激活",
                            onClick = onActivate,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            TextButton(
                text = "退出登录",
                onClick = {
                    if (confirmLogoutOnTap) showLogoutConfirm = true else onLogout()
                },
                colors = ButtonDefaults.textButtonColors(
                    textColor = MiuixTheme.colorScheme.error,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            if (logoutHint.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = logoutHint,
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            Spacer(Modifier.height(48.dp))
        }

        // ---------- 退出登录确认（与 Steps 的 showLogoutConfirm 行为一致） ----------
        if (showLogoutConfirm) {
            DemuSheetDialog(
                title = "退出登录",
                onDismiss = { showLogoutConfirm = false },
                footer = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextButton(
                            text = "取消",
                            onClick = { showLogoutConfirm = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "退出",
                            onClick = {
                                showLogoutConfirm = false
                                onLogout()
                            },
                            colors = ButtonDefaults.textButtonColors(
                                textColor = MiuixTheme.colorScheme.error,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
            ) {
                Text(
                    text = "确定退出当前账户吗？",
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (logoutHint.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = logoutHint,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // ---------- 昵称弹窗（官方底部贴边，跟随键盘上移） ----------
        if (editNickname) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            DemuSheetDialog(title = "修改昵称", onDismiss = { editNickname = false }) {
                TextField(
                    value = nicknameInput,
                    onValueChange = { nicknameInput = it.copy(text = it.text.take(24), selection = it.selection) },
                    label = "昵称",
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus),
                )
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        text = "取消",
                        onClick = { editNickname = false },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = if (savingNickname) "保存中…" else "保存",
                        onClick = {
                            val name = nicknameInput.text.trim()
                            if (name.isNotBlank()) onUpdateNickname?.invoke(name)
                            editNickname = false
                        },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        enabled = !savingNickname && nicknameInput.text.trim().isNotBlank(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ---------- 换绑邮箱弹窗：当前邮箱验证码 → 新邮箱 → 新邮箱验证码 ----------
        if (showEmailChange) {
            var newEmail by remember { mutableStateOf("") }
            var oldCode by remember { mutableStateOf("") }
            var newCode by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var oldSending by remember { mutableStateOf(false) }
            var newSending by remember { mutableStateOf(false) }
            var oldSent by remember { mutableStateOf(false) }
            var newSent by remember { mutableStateOf(false) }
            var hint by remember { mutableStateOf("换绑后原邮箱立即失效，一个月只能换一次") }
            var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
            LaunchedEffect(toast) {
                if (toast != null) { kotlinx.coroutines.delay(2200); toast = null }
            }
            DemuSheetDialog(
                title = "换绑邮箱",
                onDismiss = { if (!busy) showEmailChange = false },
                toast = toast,
                onToastDismiss = { toast = null },
                footer = {
                    // 按钮固定在面板底部，不跟字段一起滚动：键盘再怎么弹都在视野里
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextButton(
                            text = "取消",
                            onClick = { if (!busy) showEmailChange = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = if (busy) "提交中…" else "确认换绑",
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        val fresh = onChangeEmail?.invoke(
                                            oldCode.trim(), newCode.trim(), newEmail.trim()
                                        )
                                        if (fresh != null) {
                                            emailOverride = fresh.email
                                            toast = "邮箱已换绑" to false
                                            kotlinx.coroutines.delay(1800)
                                            showEmailChange = false
                                        }
                                    } catch (e: Exception) {
                                        toast = (e.message ?: "换绑失败") to true
                                    }
                                    busy = false
                                }
                            },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            enabled = !busy && oldCode.length >= 4 && newCode.length >= 4 && newEmail.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = hint,
                        style = MiuixTheme.textStyles.body2,
                        color = DialogDefaults.summaryColor(),
                    )
                    // ① 当前邮箱验证码（不用填旧邮箱，验证码直接发到当前绑定邮箱）
                    DemuCodeRow(
                        label = "当前邮箱验证码",
                        code = oldCode,
                        onCode = { oldCode = it },
                        actionText = if (oldSent) "已发送" else "获取",
                        sending = oldSending,
                        actionEnabled = !busy && !oldSending,
                        onSend = {
                            oldSending = true
                            scope.launch {
                                hint = try {
                                    onSendEmailCode?.invoke("old", "") ?: "验证码已发送到当前邮箱"
                                } catch (e: Exception) {
                                    e.message ?: "发送失败"
                                }
                                oldSent = hint.contains("已发送")
                                oldSending = false
                            }
                        },
                    )
                    // ② 新邮箱
                    TextField(
                        value = newEmail,
                        onValueChange = { newEmail = it.trim() },
                        label = "新邮箱",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // ③ 新邮箱验证码
                    DemuCodeRow(
                        label = "新邮箱验证码",
                        code = newCode,
                        onCode = { newCode = it },
                        actionText = if (newSent) "已发送" else "获取",
                        sending = newSending,
                        actionEnabled = !busy && !newSending && newEmail.isNotBlank(),
                        onSend = {
                            val target = newEmail.trim()
                            if (target.isBlank()) {
                                hint = "请先填写新邮箱"
                            } else {
                                newSending = true
                                scope.launch {
                                    hint = try {
                                        onSendEmailCode?.invoke("new", target) ?: "验证码已发送到新邮箱"
                                    } catch (e: Exception) {
                                        e.message ?: "发送失败"
                                    }
                                    newSent = hint.contains("已发送")
                                    newSending = false
                                }
                            }
                        },
                    )
                }
            }
        }

        // ---------- 修改密码弹窗 ----------
        if (showPwdChange) {
            var oldPwd by remember { mutableStateOf("") }
            var newPwd by remember { mutableStateOf("") }
            var confirmPwd by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
            LaunchedEffect(toast) {
                if (toast != null) { kotlinx.coroutines.delay(2200); toast = null }
            }
            DemuSheetDialog(
                title = "修改密码",
                onDismiss = { if (!busy) showPwdChange = false },
                toast = toast,
                onToastDismiss = { toast = null },
                footer = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextButton(
                            text = "取消",
                            onClick = { if (!busy) showPwdChange = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = if (busy) "提交中…" else "保存",
                            onClick = {
                                when {
                                    newPwd.length < 6 -> toast = "新密码至少 6 位" to true
                                    newPwd != confirmPwd -> toast = "两次输入的新密码不一致" to true
                                    else -> {
                                        busy = true
                                        scope.launch {
                                            try {
                                                onChangePassword?.invoke(oldPwd, newPwd)
                                                toast = "密码已修改" to false
                                                kotlinx.coroutines.delay(1800)
                                                showPwdChange = false
                                            } catch (e: Exception) {
                                                toast = (e.message ?: "修改失败") to true
                                            }
                                            busy = false
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            enabled = !busy && oldPwd.isNotBlank() && newPwd.isNotBlank() && confirmPwd.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        value = oldPwd,
                        onValueChange = { oldPwd = it },
                        label = "当前密码",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextField(
                        value = newPwd,
                        onValueChange = { newPwd = it },
                        label = "新密码（至少 6 位）",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextField(
                        value = confirmPwd,
                        onValueChange = { confirmPwd = it },
                        label = "确认新密码",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // 忘记当前密码：改用邮箱验证码重置（走 onResetPassword，不需要旧密码）
                    if (onResetPassword != null) {
                        TextButton(
                            text = "忘记密码？用邮箱验证码重置",
                            onClick = {
                                if (!busy) {
                                    showPwdChange = false
                                    showResetPwd = true
                                }
                            },
                            colors = ButtonDefaults.textButtonColors(
                                textColor = MiuixTheme.colorScheme.primary,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        // ---------- 邮箱验证码重置密码弹窗（修改密码里的「忘记密码」入口） ----------
        if (showResetPwd && onResetPassword != null) {
            var code by remember { mutableStateOf("") }
            var newPwd by remember { mutableStateOf("") }
            var confirmPwd by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var sending by remember { mutableStateOf(false) }
            var sent by remember { mutableStateOf(false) }
            var hint by remember { mutableStateOf("验证码会发到当前绑定邮箱：" + currentEmail.ifBlank { "-" }) }
            var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
            LaunchedEffect(toast) {
                if (toast != null) { kotlinx.coroutines.delay(2200); toast = null }
            }
            DemuSheetDialog(
                title = "找回密码",
                onDismiss = { if (!busy) showResetPwd = false },
                toast = toast,
                onToastDismiss = { toast = null },
                footer = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextButton(
                            text = "取消",
                            onClick = { if (!busy) showResetPwd = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = if (busy) "提交中…" else "重置密码",
                            onClick = {
                                when {
                                    code.length < 4 -> toast = "请填写邮箱验证码" to true
                                    newPwd.length < 6 -> toast = "新密码至少 6 位" to true
                                    newPwd != confirmPwd -> toast = "两次输入的新密码不一致" to true
                                    else -> {
                                        busy = true
                                        scope.launch {
                                            try {
                                                val msg = onResetPassword?.invoke(code.trim(), newPwd)
                                                if (!msg.isNullOrBlank()) emailOverride = currentEmail
                                                toast = "密码已重置" to false
                                                kotlinx.coroutines.delay(1800)
                                                showResetPwd = false
                                            } catch (e: Exception) {
                                                toast = (e.message ?: "重置失败") to true
                                            }
                                            busy = false
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            enabled = !busy && code.isNotBlank() && newPwd.isNotBlank() && confirmPwd.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = hint,
                        style = MiuixTheme.textStyles.body2,
                        color = DialogDefaults.summaryColor(),
                    )
                    DemuCodeRow(
                        label = "邮箱验证码",
                        code = code,
                        onCode = { code = it },
                        actionText = if (sent) "已发送" else "获取",
                        sending = sending,
                        actionEnabled = !busy && !sending && onSendResetCode != null,
                        onSend = {
                            sending = true
                            scope.launch {
                                hint = try {
                                    onSendResetCode?.invoke() ?: "验证码已发送"
                                } catch (e: Exception) {
                                    e.message ?: "发送失败"
                                }
                                sent = hint.contains("已发送")
                                sending = false
                            }
                        },
                    )
                    TextField(
                        value = newPwd,
                        onValueChange = { newPwd = it },
                        label = "新密码（至少 6 位）",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextField(
                        value = confirmPwd,
                        onValueChange = { confirmPwd = it },
                        label = "确认新密码",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/**
 * 底部输入弹窗 —— 真正的全屏 `Dialog` 窗口（不是 Miuix OverlayDialog 的 Popup）：
 *
 * - `usePlatformDefaultWidth=false` + `decorFitsSystemWindows=false`：窗口铺满全屏，不做系统栏适配，
 *   IME inset 完整传到 Compose。
 * - 面板底边只由 `imePadding()` 决定：键盘没弹=贴屏幕底，键盘弹出=贴键盘上沿。
 *   不做「系统上推 + imePadding」两套位移，所以不会出现「先弹上去、过一会儿又掉下来」的跳动。
 * - 面板高度上限 = 屏幕高 - 当前键盘高 - 44dp：字段再多也不会把弹窗顶出屏幕；
 *   字段区自己滚动，`footer` 里的按钮固定在面板底部，键盘弹出时永远看得见。
 * - 视觉仍按官方 DialogDefaults：纯白底、32dp 圆角、24dp 内距、左右 16dp 外距。
 */
@Composable
private fun DemuSheetDialog(
    title: String,
    onDismiss: () -> Unit,
    /** 固定底部按钮区：不参与滚动 */
    footer: (@Composable () -> Unit)? = null,
    /** 提示窗口：(文案, 是否错误)。居中弹一个小提示窗（遮罩 + 卡片 + 确定），不再用飘着的胶囊 */
    toast: Pair<String, Boolean>? = null,
    /** 点「知道了」/ 点遮罩关闭提示窗 */
    onToastDismiss: () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .background(Color.Black.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            // imePadding 已经把这个 Box 的可用高度按键盘缩过一遍，
            // 所以直接读 constraints.maxHeight 就是「键盘上沿到屏幕顶」的真实剩余高度。
            // 之前手动读 WindowInsets.ime 再减一次，Dialog 窗口拿不到 insets 时算出全屏高，
            // 面板就会被键盘顶出屏幕（表现为弹窗整体上移、标题被裁）。
            val panelMaxHeight = with(density) { constraints.maxHeight.toDp() } - 12.dp
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    // 小米原生弹窗口径：左右 16dp、底部离屏幕/键盘 24dp、圆角 32dp
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
                    .heightIn(max = panelMaxHeight.coerceAtLeast(180.dp))
                    .clip(RoundedCornerShape(32.dp))
                    .background(DialogDefaults.backgroundColor())
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = title,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(14.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    ) { content() }
                    if (footer != null) {
                        Spacer(Modifier.height(8.dp))
                        footer()
                    }
                }
                // 提示窗口：盖在整个面板上（遮罩 + 居中卡片 + 确定），比飘着的小胶囊显眼
                if (toast != null) {
                    SheetToast(
                        text = toast.first,
                        error = toast.second,
                        onDismiss = onToastDismiss,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
    }
}

/** 弹窗内的提示窗口：半透明遮罩 + 居中卡片 + 「知道了」；错误红字标题、成功正常色。 */
@Composable
private fun SheetToast(
    text: String,
    error: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.3f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.84f)
                .clip(RoundedCornerShape(28.dp))
                .background(DialogDefaults.backgroundColor())
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {}
                .padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (error) "操作失败" else "已完成",
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = if (error) MiuixTheme.colorScheme.error
                else MiuixTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = text,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                minHeight = 44.dp,
                insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("知道了", fontSize = 15.sp, lineHeight = 15.sp)
            }
        }
    }
}

/**
 * 验证码行：左边「获取」小按钮（定宽，不再是一整行大按钮），右边验证码输入框占满剩余宽度。
 * 换绑邮箱 / 找回密码共用。
 */
@Composable
private fun DemuCodeRow(
    label: String,
    code: String,
    onCode: (String) -> Unit,
    actionText: String,
    sending: Boolean,
    actionEnabled: Boolean,
    onSend: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TextButton(
            text = if (sending) "发送中" else actionText,
            onClick = onSend,
            enabled = actionEnabled && !sending,
            modifier = Modifier.width(88.dp).height(52.dp),
        )
        TextField(
            value = code,
            onValueChange = { v -> onCode(v.filter { it.isDigit() }.take(6)) },
            label = label,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
    }
}

/** 值在右侧箭头左边的一行（昵称/邮箱/修改密码）：整行可点 */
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
                overflow = TextOverflow.Ellipsis,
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

/** 只读信息行：无箭头、不可点（Steps 同款「没法点的不要给带小箭头的感觉」） */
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
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Miuix 原生返回按钮（同 Steps 的 MiuixBackButton：IconButton + Back 图标） */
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

/**
 * 头像：有 users.avatar（data URL）就画图，没有就画 Miuix 默认人形图标（与 Steps DemuAvatar 一致）。
 * onClick != null 时可点换图。
 */
@Composable
fun DemuAccountAvatar(
    avatarUrl: String,
    name: String,
    size: Int,
    onClick: (() -> Unit)? = null,
) {
    val bitmap = remember(avatarUrl) { demuDecodeAvatar(avatarUrl) }
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(MiuixTheme.colorScheme.primary)
            .then(
                if (onClick == null) Modifier else Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onClick.invoke() }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size.dp)
                    .clip(CircleShape),
            )
        } else {
            Icon(
                imageVector = MiuixIcons.Contacts,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size((size * 0.55f).dp),
            )
        }
    }
}

/** users.avatar 存 data URL（base64），解码成 Bitmap；失败返回 null 走默认图标 */
private fun demuDecodeAvatar(url: String): Bitmap? = runCatching {
    if (url.isBlank()) return null
    val base64 = if (url.startsWith("data:")) url.substringAfter("base64,", "") else ""
    if (base64.isBlank()) return null
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()

internal fun demuFormatDate(epochSec: Long): String {
    if (epochSec <= 0) return "—"
    val days = epochSec / 86400L
    val z = days + 719468L
    val era = (if (z >= 0) z else z - 146096L) / 146097L
    val doe = z - era * 146097L
    val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
    val y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = doy - (153L * mp + 2L) / 5L + 1L
    val m = mp + if (mp < 10L) 3L else -9L
    val year = y + if (m <= 2L) 1L else 0L
    return "$year-${demuPad2(m.toInt())}-${demuPad2(d.toInt())}"
}

internal fun demuDaysLeft(epochSec: Long): String {
    val diff = epochSec - System.currentTimeMillis() / 1000L
    if (diff <= 0) return "已到期"
    return "${(diff / 86400L).toInt()} 天"
}

private fun demuPad2(value: Int): String = if (value < 10) "0$value" else "$value"

/**
 * 设置页账户入口卡：Steps 当前样式（48dp 头像 + 昵称 17sp SemiBold +
 * 用户名 13sp + 右侧 Miuix 箭头，整卡可点）。调用方直接放进分组，不要再包 Card。
 */
@Composable
fun DemuAccountEntry(
    profile: DemuProfile,
    subtitle: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    avatar: (@Composable (Int) -> Unit)? = null,
) {
    Card(modifier = modifier.fillMaxWidth(), onClick = onClick) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (avatar != null) {
                avatar(48)
            } else {
                DemuAccountAvatar(profile.avatarUrl, profile.displayName, 48)
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = profile.displayName.ifBlank { "Demu 账户" },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle.ifBlank { profile.username.ifBlank { "-" } },
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = MiuixIcons.ChevronForward,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.4f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** 未登录入口卡：同 Steps 当前样式，纯文字，不放大头像。 */
@Composable
fun DemuAccountLoginEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "登录 / 注册 Demu 账户",
    subtitle: String = "登录后可跨设备同步账户与刷步配置",
) {
    Card(modifier = modifier.fillMaxWidth(), onClick = onClick) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                )
            }
            Icon(
                imageVector = MiuixIcons.ChevronForward,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.4f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
