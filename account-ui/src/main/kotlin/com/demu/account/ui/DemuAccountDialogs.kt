package com.demu.account.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 底部弹窗：系统 Dialog + 遮罩 + 官方 DialogDefaults 圆角面板，面板贴底、文案居中。 */
@Composable
internal fun DemuSheetDialog(
    title: String,
    onDismiss: () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    toast: Pair<String, Boolean>? = null,
    onToastDismiss: () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .background(Color.Black.copy(alpha = 0.2f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val density = LocalDensity.current
            val panelMaxHeight = with(density) { constraints.maxHeight.toDp() } - 12.dp
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = DialogDefaults.MaxWidth)
                    .padding(12.dp)
                    .heightIn(max = panelMaxHeight.coerceAtLeast(180.dp))
                    .clip(RoundedCornerShape(DialogDefaults.CornerRadius))
                    .background(DialogDefaults.backgroundColor())
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = title,
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        color = DialogDefaults.titleColor(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    ) { content() }
                    if (footer != null) {
                        Spacer(Modifier.height(12.dp))
                        footer()
                    }
                }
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
                color = if (error) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = text,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                minHeight = 44.dp,
                insideMargin = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("知道了", fontSize = 15.sp, lineHeight = 15.sp)
            }
        }
    }
}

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

// ------------------------------ 昵称 ------------------------------

@Composable
internal fun NicknameDialog(
    visible: Boolean,
    nickname: TextFieldValue,
    onNicknameChange: (TextFieldValue) -> Unit,
    onDismiss: () -> Unit,
    onSave: suspend (String) -> Unit,
) {
    if (!visible) return
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    var saving by remember { mutableStateOf(false) }
    DemuSheetDialog(title = "修改昵称", onDismiss = onDismiss) {
        TextField(
            value = nickname,
            onValueChange = {
                onNicknameChange(it.copy(text = it.text.take(24), selection = it.selection))
            },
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
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = if (saving) "保存中…" else "保存",
                onClick = {
                    val name = nickname.text.trim()
                    if (name.isBlank()) return@TextButton
                    saving = true
                    scope.launch {
                        runCatching { onSave(name) }
                            .onFailure { DemuHooks.toast(it.message ?: "昵称保存失败") }
                        saving = false
                        onDismiss()
                    }
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
                enabled = !saving && nickname.text.trim().isNotBlank(),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ------------------------------ 换绑邮箱 ------------------------------

@Composable
internal fun ChangeEmailDialog(
    visible: Boolean,
    currentEmail: String,
    api: DemuAccountApi,
    onDismiss: () -> Unit,
    onChanged: (DemuProfile) -> Unit,
) {
    if (!visible) return
    val scope = rememberCoroutineScope()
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
    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }

    DemuSheetDialog(
        title = "换绑邮箱",
        onDismiss = { if (!busy) onDismiss() },
        toast = toast,
        onToastDismiss = { toast = null },
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "取消",
                    onClick = { if (!busy) onDismiss() },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = if (busy) "提交中…" else "确认换绑",
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching {
                                api.changeEmail(oldCode.trim(), newCode.trim(), newEmail.trim())
                            }.onSuccess { fresh ->
                                onChanged(fresh)
                                toast = "邮箱已换绑" to false
                                delay(1800)
                                onDismiss()
                            }.onFailure {
                                toast = (it.message ?: "换绑失败") to true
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
                        hint = runCatching { api.sendChangeEmailCode("old", "") }
                            .getOrElse { it.message ?: "发送失败" }
                        oldSent = hint.contains("已发送")
                        oldSending = false
                    }
                },
            )
            TextField(
                value = newEmail,
                onValueChange = { newEmail = it.trim() },
                label = "新邮箱",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
            )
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
                            hint = runCatching { api.sendChangeEmailCode("new", target) }
                                .getOrElse { it.message ?: "发送失败" }
                            newSent = hint.contains("已发送")
                            newSending = false
                        }
                    }
                },
            )
        }
    }
}

// ------------------------------ 修改密码 ------------------------------

@Composable
internal fun ChangePasswordDialog(
    visible: Boolean,
    api: DemuAccountApi,
    onDismiss: () -> Unit,
    onForgot: () -> Unit,
    onChanged: (DemuSession) -> Unit,
) {
    if (!visible) return
    val scope = rememberCoroutineScope()
    var oldPwd by remember { mutableStateOf("") }
    var newPwd by remember { mutableStateOf("") }
    var confirmPwd by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }

    DemuSheetDialog(
        title = "修改密码",
        onDismiss = { if (!busy) onDismiss() },
        toast = toast,
        onToastDismiss = { toast = null },
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "取消",
                    onClick = { if (!busy) onDismiss() },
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
                                    runCatching { api.changePassword(oldPwd, newPwd) }
                                        .onSuccess { session ->
                                            onChanged(session)
                                            toast = "密码已修改" to false
                                            delay(1800)
                                            onDismiss()
                                        }
                                        .onFailure { toast = (it.message ?: "修改失败") to true }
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
            TextButton(
                text = "忘记密码？用邮箱验证码重置",
                onClick = { if (!busy) onForgot() },
                colors = ButtonDefaults.textButtonColors(textColor = MiuixTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ------------------------------ 找回密码 ------------------------------

@Composable
internal fun ResetPasswordDialog(
    visible: Boolean,
    currentEmail: String,
    api: DemuAccountApi,
    onDismiss: () -> Unit,
    onChanged: (DemuSession) -> Unit,
) {
    if (!visible) return
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var newPwd by remember { mutableStateOf("") }
    var confirmPwd by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("验证码会发到当前绑定邮箱：" + currentEmail.ifBlank { "-" }) }
    var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }

    DemuSheetDialog(
        title = "找回密码",
        onDismiss = { if (!busy) onDismiss() },
        toast = toast,
        onToastDismiss = { toast = null },
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "取消",
                    onClick = { if (!busy) onDismiss() },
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
                                    runCatching { api.resetPasswordByCode(code.trim(), newPwd) }
                                        .onSuccess { session ->
                                            onChanged(session)
                                            toast = "密码已重置" to false
                                            delay(1800)
                                            onDismiss()
                                        }
                                        .onFailure { toast = (it.message ?: "重置失败") to true }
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
                actionEnabled = !busy && !sending,
                onSend = {
                    sending = true
                    scope.launch {
                        hint = runCatching { api.sendResetCode() }
                            .getOrElse { it.message ?: "发送失败" }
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
