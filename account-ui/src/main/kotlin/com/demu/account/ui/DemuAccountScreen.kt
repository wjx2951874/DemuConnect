package com.demu.account.ui

import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.Close
import top.yukonga.miuix.kmp.icon.extended.Hide
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.icon.extended.Show
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val EMAIL_RE = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
private val USERNAME_RE = Regex("^[a-z0-9_]{4,16}$")
private val CODE_RE = Regex("^\\d{6}$")

enum class DemuAuthMode { Login, Register, Reset }

private enum class UserCheck { Idle, Checking, Available, Taken }

private data class PasswordRules(
    val lengthOk: Boolean,
    val kindsOk: Boolean,
    val match: Boolean,
)

private fun evaluatePassword(pw: String, confirm: String): PasswordRules {
    val lengthOk = pw.length in 6..16
    var kinds = 0
    if (Regex("[a-z]").containsMatchIn(pw)) kinds++
    if (Regex("[A-Z]").containsMatchIn(pw)) kinds++
    if (Regex("[0-9]").containsMatchIn(pw)) kinds++
    if (Regex("[^A-Za-z0-9]").containsMatchIn(pw)) kinds++
    val kindsOk = kinds >= 2
    val match = confirm.isNotEmpty() && confirm == pw
    return PasswordRules(lengthOk, kindsOk, match)
}

/**
 * 统一的 Demu 登录/注册/忘记密码页（共享库基线）。
 *
 * 设计约束：
 * 1. 全屏二级页，Miuix TopAppBar 大标题；表单按分组卡片直铺，不塞重复大标题。
 * 2. 登录 / 注册用分段 TabRow 切换；重置由登录态「忘记密码」进入。
 * 3. 错误只显示在表单内，不再用弹窗。
 * 4. 协议行固定在主按钮上方；重置态不展示协议。
 * 5. 密码眼睛图标语义固定：明文时显示 Hide，密文时显示 Show。
 * 6. 副标题只描述当前服务，不点名其他项目；调用方可通过 [subtitle] 传入本服务名称。
 */
@Composable
fun DemuAccountScreen(
    api: DemuAccountApi,
    onLoggedIn: (DemuSession) -> Unit,
    onClose: () -> Unit,
    subtitle: String = "登录 Demu 账户后即可畅享完整服务",
    initialMode: DemuAuthMode = DemuAuthMode.Login,
    showRegister: Boolean = true,
    showReset: Boolean = true,
    embedded: Boolean = false,
    showBrandHeader: Boolean = true,
    compactTitle: Boolean = false,
) {
    var mode by remember { mutableStateOf(initialMode) }
    var identifier by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var nickname by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var cooldown by remember { mutableIntStateOf(0) }
    var formError by remember { mutableStateOf<String?>(null) }
    var agreed by remember { mutableStateOf(false) }
    var legalDoc by remember { mutableStateOf<LegalDoc?>(null) }
    var showAgreePrompt by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var regStep by remember { mutableIntStateOf(1) }
    var avatarDataUrl by remember { mutableStateOf<String?>(null) }
    var userCheck by remember { mutableStateOf(UserCheck.Idle) }
    var createdSession by remember { mutableStateOf<DemuSession?>(null) }
    val scope = rememberCoroutineScope()

    fun resetError() { formError = null }
    fun fail(message: String) { formError = message }

    fun switchMode(target: DemuAuthMode) {
        mode = target
        identifier = ""; email = ""; username = ""; nickname = ""
        password = ""; confirmPassword = ""; code = ""; agreed = false
        regStep = 1; avatarDataUrl = null; userCheck = UserCheck.Idle; createdSession = null
        showAgreePrompt = false; pendingAction = null
        formError = null
    }

    fun checkPassword(): Boolean {
        val r = evaluatePassword(password, confirmPassword)
        if (!r.lengthOk) {
            fail("密码长度需为 6-16 位")
            return false
        }
        if (!r.kindsOk) {
            fail("密码需包含大小写字母、数字、特殊字符中的至少两类")
            return false
        }
        return true
    }

    fun sendCode(target: String, reset: Boolean) {
        val addr = target.trim()
        if (addr.isBlank()) {
            fail(if (reset) "请输入邮箱或用户名" else "请输入邮箱")
            return
        }
        if (!reset && !EMAIL_RE.matches(addr)) {
            fail("请输入正确的邮箱格式")
            return
        }
        loading = true
        formError = null
        scope.launch {
            try {
                if (reset) api.forgotCode(addr) else api.sendCode(addr)
                cooldown = 60
                for (left in 59 downTo 0) {
                    delay(1000)
                    cooldown = left
                    if (left == 0) break
                }
            } catch (e: Exception) {
                fail(e.message ?: "验证码发送失败")
            } finally {
                loading = false
            }
        }
    }

    fun requireAgreed(action: () -> Unit) {
        if (agreed) {
            action()
        } else {
            pendingAction = action
            showAgreePrompt = true
        }
    }

    fun agreeAndContinue() {
        agreed = true
        showAgreePrompt = false
        val action = pendingAction
        pendingAction = null
        action?.invoke()
    }

    fun dismissAgreePrompt() {
        showAgreePrompt = false
        pendingAction = null
    }

    fun login() {
        if (identifier.isBlank()) {
            fail("请输入邮箱或用户名")
            return
        }
        if (!checkPassword()) return
        requireAgreed {
            loading = true
            formError = null
            scope.launch {
                try {
                    onLoggedIn(api.login(identifier.trim(), password))
                } catch (e: Exception) {
                    fail(e.message ?: "登录失败，请检查账号密码")
                } finally {
                    loading = false
                }
            }
        }
    }

    // ---------- 注册三步：① 用户名/邮箱/验证码 ② 设密码创建 ③ 头像昵称 ----------
    val pickAvatar = rememberAvatarPicker { avatarDataUrl = it }

    LaunchedEffect(username) {
        val u = username.trim()
        if (u.isBlank()) { userCheck = UserCheck.Idle; return@LaunchedEffect }
        userCheck = UserCheck.Checking
        delay(500)
        try {
            userCheck = if (api.checkUsername(u)) UserCheck.Available else UserCheck.Taken
        } catch (e: Exception) {
            userCheck = UserCheck.Idle
            fail(e.message ?: "用户名检测失败")
        }
    }

    fun stepOneNext() {
        if (!USERNAME_RE.matches(username.trim())) {
            fail("用户名需为 4-16 位小写字母、数字或下划线")
            return
        }
        if (userCheck != UserCheck.Available) {
            fail("该用户名不可用，请更换")
            return
        }
        if (!EMAIL_RE.matches(email.trim())) {
            fail("请输入正确的邮箱格式")
            return
        }
        if (!CODE_RE.matches(code.trim())) {
            fail("请输入 6 位数字验证码")
            return
        }
        requireAgreed { regStep = 2 }
    }

    fun submitCreate() {
        if (!checkPassword()) return
        if (!evaluatePassword(password, confirmPassword).match) {
            fail("两次输入的密码不一致")
            return
        }
        requireAgreed {
            loading = true
            formError = null
            scope.launch {
                try {
                    createdSession = api.register(
                        email = email.trim(),
                        password = password,
                        username = username.trim(),
                        code = code.trim(),
                        nickname = "",
                    )
                    regStep = 3
                } catch (e: Exception) {
                    fail(e.message ?: "注册失败，请稍后重试")
                } finally {
                    loading = false
                }
            }
        }
    }

    fun finishProfile(skip: Boolean) {
        val session = createdSession ?: return
        loading = true
        formError = null
        scope.launch {
            try {
                if (!skip) {
                    if (nickname.trim().isNotEmpty()) api.updateNickname(nickname.trim())
                    avatarDataUrl?.let { api.updateAvatar(it) }
                }
                onLoggedIn(session)
            } catch (e: Exception) {
                fail(e.message ?: "资料保存失败")
            } finally {
                loading = false
            }
        }
    }

    fun reset() {
        if (identifier.isBlank()) {
            fail("请输入邮箱或用户名")
            return
        }
        if (!CODE_RE.matches(code.trim())) {
            fail("请输入 6 位数字验证码")
            return
        }
        if (!checkPassword()) return
        loading = true
        formError = null
        scope.launch {
            try {
                onLoggedIn(api.resetPassword(identifier.trim(), code.trim(), password))
            } catch (e: Exception) {
                fail(e.message ?: "重置失败，请稍后重试")
            } finally {
                loading = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            // 走大标题 TopAppBar 时它自带状态栏 padding，这里再让一次就是双份留白；
            // 只有「返回箭头 + 表单」的紧凑标题形态才需要自己让。
            .then(if (!embedded && compactTitle) Modifier.statusBarsPadding() else Modifier)
            .background(MiuixTheme.colorScheme.surface),
    ) {
        val scroll = MiuixScrollBehavior()
        if (!embedded) {
            if (compactTitle) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = MiuixIcons.Back,
                            contentDescription = "返回",
                            tint = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                }
            } else {
                TopAppBar(
                    title = "Demu 账户",
                    largeTitle = "Demu 账户",
                    scrollBehavior = scroll,
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(
                                imageVector = MiuixIcons.Back,
                                contentDescription = "返回",
                                tint = MiuixTheme.colorScheme.onSurface,
                            )
                        }
                    },
                )
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .imePadding(),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .nestedScroll(scroll.nestedScrollConnection)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(top = 4.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(if (compactTitle) 20.dp else 8.dp))
                if (showBrandHeader) {
                    Text(
                        text = subtitle,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(16.dp))
                }

                if (mode != DemuAuthMode.Reset) {
                    TabRow(
                        tabs = listOf("登录", "注册"),
                        selectedTabIndex = if (mode == DemuAuthMode.Register) 1 else 0,
                        onTabSelected = { idx ->
                            switchMode(if (idx == 1) DemuAuthMode.Register else DemuAuthMode.Login)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(16.dp))
                }

                when (mode) {
                    DemuAuthMode.Login -> {
                        Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                            Column(Modifier.padding(16.dp)) {
                                FormError(formError)
                                TextField(
                                    value = identifier,
                                    onValueChange = { identifier = it; resetError() },
                                    label = "邮箱或用户名",
                                    singleLine = true,
                                    enabled = !loading,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(12.dp))
                                PasswordField(
                                    value = password,
                                    onValueChange = { password = it; resetError() },
                                    visible = passwordVisible,
                                    onVisibleChange = { passwordVisible = it },
                                    enabled = !loading,
                                )
                                Spacer(Modifier.height(2.dp))
                                if (showReset) Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    Text(
                                        text = "忘记密码？",
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .padding(vertical = 8.dp)
                                            .clickable { switchMode(DemuAuthMode.Reset) },
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                AgreementRow(
                                    checked = agreed,
                                    onCheckedChange = { agreed = it },
                                    onOpen = { legalDoc = it },
                                )
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = { login() },
                                    enabled = !loading,
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("登录")
                                }
                            }
                        }
                    }

                    DemuAuthMode.Register -> {
                        when (regStep) {
                            1 -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(Modifier.padding(16.dp)) {
                                        GroupTitle("创建账户")
                                        FormError(formError)
                                        TextField(
                                            value = username,
                                            onValueChange = { username = it; resetError() },
                                            label = "用户名（4-16 位小写字母/数字/下划线）",
                                            singleLine = true,
                                            enabled = !loading,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                                            trailingIcon = { UserCheckIcon(userCheck) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        TextField(
                                            value = email,
                                            onValueChange = { email = it; resetError() },
                                            label = "邮箱",
                                            singleLine = true,
                                            enabled = !loading,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        CodeRow(
                                            code = code,
                                            onCodeChange = { code = it.take(6); resetError() },
                                            enabled = !loading,
                                            cooldown = cooldown,
                                            onSend = { sendCode(email, reset = false) },
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        AgreementRow(
                                            checked = agreed,
                                            onCheckedChange = { agreed = it },
                                            onOpen = { legalDoc = it },
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        Button(
                                            onClick = { stepOneNext() },
                                            enabled = !loading,
                                            colors = ButtonDefaults.buttonColorsPrimary(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text("下一步")
                                        }
                                    }
                                }
                            }

                            2 -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(Modifier.padding(16.dp)) {
                                        GroupTitle("设置密码")
                                        FormError(formError)
                                        PasswordField(
                                            value = password,
                                            onValueChange = { password = it; resetError() },
                                            visible = passwordVisible,
                                            onVisibleChange = { passwordVisible = it },
                                            enabled = !loading,
                                            label = "密码",
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        PasswordField(
                                            value = confirmPassword,
                                            onValueChange = { confirmPassword = it; resetError() },
                                            visible = passwordVisible,
                                            onVisibleChange = { passwordVisible = it },
                                            enabled = !loading,
                                            label = "确认密码",
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        PasswordRulesList(evaluatePassword(password, confirmPassword))
                                        Button(
                                            onClick = { submitCreate() },
                                            enabled = !loading,
                                            colors = ButtonDefaults.buttonColorsPrimary(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text("创建账户")
                                        }
                                        TextButton(
                                            text = "返回上一步",
                                            onClick = { regStep = 1 },
                                            colors = ButtonDefaults.textButtonColors(),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }

                            else -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        GroupTitle("完善资料")
                                        FormError(formError)
                                        DemuAccountAvatar(
                                            avatarUrl = avatarDataUrl ?: "",
                                            name = nickname.ifBlank { username },
                                            size = 88,
                                            onClick = pickAvatar,
                                        )
                                        Spacer(Modifier.height(16.dp))
                                        TextField(
                                            value = nickname,
                                            onValueChange = { nickname = it; resetError() },
                                            label = "昵称",
                                            singleLine = true,
                                            enabled = !loading,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        Button(
                                            onClick = { finishProfile(skip = false) },
                                            enabled = !loading,
                                            colors = ButtonDefaults.buttonColorsPrimary(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text("完成")
                                        }
                                        TextButton(
                                            text = "跳过",
                                            onClick = { finishProfile(skip = true) },
                                            colors = ButtonDefaults.textButtonColors(),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    DemuAuthMode.Reset -> {
                        Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                            Column(Modifier.padding(16.dp)) {
                                FormError(formError)
                                TextField(
                                    value = identifier,
                                    onValueChange = { identifier = it; resetError() },
                                    label = "邮箱或用户名",
                                    singleLine = true,
                                    enabled = !loading,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(12.dp))
                                CodeRow(
                                    code = code,
                                    onCodeChange = { code = it.take(6); resetError() },
                                    enabled = !loading,
                                    cooldown = cooldown,
                                    onSend = { sendCode(identifier, reset = true) },
                                )
                                Spacer(Modifier.height(12.dp))
                                PasswordField(
                                    value = password,
                                    onValueChange = { password = it; resetError() },
                                    visible = passwordVisible,
                                    onVisibleChange = { passwordVisible = it },
                                    enabled = !loading,
                                    label = "新密码（6-16 位，至少两类）",
                                )
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = { reset() },
                                    enabled = !loading,
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("重置并登录")
                                }
                                Spacer(Modifier.height(10.dp))
                                TextButton(
                                    text = "返回登录",
                                    onClick = { switchMode(DemuAuthMode.Login) },
                                    colors = ButtonDefaults.textButtonColors(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            if (loading) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MiuixTheme.colorScheme.surface.copy(alpha = 0.78f)),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(size = 28.dp, color = MiuixTheme.colorScheme.onSurface)
                }
            }
        }
    }

    LegalWebDialog(
        legalDoc,
        onDismiss = { legalDoc = null },
        onAgree = { agreed = true; legalDoc = null },
    )

    AgreePromptDialog(
        visible = showAgreePrompt,
        onAgree = { agreeAndContinue() },
        onDismiss = { dismissAgreePrompt() },
    )
}

enum class LegalDoc(val title: String, val url: String) {
    Terms("Demu 统一账户服务协议", "https://step.handemu.com/legal/account"),
    Privacy("隐私政策", "https://step.handemu.com/legal/privacy"),
}

@Composable
private fun LegalWebDialog(doc: LegalDoc?, onDismiss: () -> Unit, onAgree: () -> Unit) {
    if (doc == null) return
    val context = LocalContext.current
    val cardBg = DialogDefaults.backgroundColor()
    val onSurface = MiuixTheme.colorScheme.onSurface
    val fgHex = String.format("%06X", onSurface.toArgb() and 0xFFFFFF)
    val bgHex = String.format("%06X", cardBg.toArgb() and 0xFFFFFF)
    val webView = remember(doc, fgHex, bgHex) {
        WebView(context).apply {
            webViewClient = WebViewClient()
            settings.javaScriptEnabled = false
            settings.domStorageEnabled = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            setBackgroundColor(cardBg.toArgb())
            loadUrl("${doc.url}?embedded=1&fg=$fgHex&bg=$bgHex&t=" + System.currentTimeMillis())
        }
    }
    DisposableEffect(doc) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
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
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
                    .heightIn(max = 620.dp)
                    .clip(RoundedCornerShape(32.dp))
                    .background(cardBg)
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
                        text = doc.title,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        color = onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(14.dp))
                    AndroidView(
                        factory = { webView },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(440.dp)
                            .clip(RoundedCornerShape(14.dp)),
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextButton(
                            text = "不同意",
                            onClick = onDismiss,
                            colors = ButtonDefaults.textButtonColors(),
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = onAgree,
                            colors = ButtonDefaults.buttonColorsPrimary(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("同意")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgreePromptDialog(
    visible: Boolean,
    onAgree: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    DemuSheetDialog(
        title = "服务协议与隐私政策",
        onDismiss = onDismiss,
        footer = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "不同意",
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onAgree,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("同意")
                }
            }
        },
    ) {
        Text(
            text = "是否同意《Demu 统一账户服务协议》和《隐私政策》？同意后将自动勾选并继续。",
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.75f),
        )
    }
}

@Composable
private fun PasswordRulesList(rules: PasswordRules) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PasswordRuleRow(rules.lengthOk, "长度 6-16 位")
        PasswordRuleRow(rules.kindsOk, "包含字母 / 数字 / 特殊字符至少两类")
        PasswordRuleRow(rules.match, "两次输入一致")
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun PasswordRuleRow(ok: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (ok) {
            Icon(
                imageVector = MiuixIcons.Ok,
                contentDescription = null,
                tint = Color(0xFF34C759),
                modifier = Modifier.size(14.dp),
            )
        } else {
            Box(
                Modifier
                    .size(14.dp)
                    .border(1.5.dp, MiuixTheme.colorScheme.onBackground.copy(alpha = 0.3f), CircleShape),
            )
        }
        Text(
            text,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onBackground.copy(alpha = if (ok) 0.75f else 0.45f),
        )
    }
}

@Composable
private fun UserCheckIcon(state: UserCheck) {
    when (state) {
        UserCheck.Checking -> InfiniteProgressIndicator(size = 20.dp)
        UserCheck.Available -> Icon(
            imageVector = MiuixIcons.Ok,
            contentDescription = "用户名可用",
            tint = Color(0xFF34C759),
        )
        UserCheck.Taken -> Icon(
            imageVector = MiuixIcons.Close,
            contentDescription = "用户名不可用",
            tint = Color(0xFFE5484D),
        )
        UserCheck.Idle -> Unit
    }
}

@Composable
private fun GroupTitle(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.subtitle,
        color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
    )
}

@Composable
private fun FormError(message: String?) {
    message ?: return
    Text(
        text = message,
        color = Color(0xFFE5484D),
        fontSize = 13.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
    )
}

@Composable
private fun AgreementRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onOpen: (LegalDoc) -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val muted = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f)
    val body2 = MiuixTheme.textStyles.body2
    val linkColors = ButtonDefaults.textButtonColors(
        color = Color.Transparent,
        disabledColor = Color.Transparent,
        textColor = primary,
        disabledTextColor = muted,
    )
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            state = ToggleableState(checked),
            onClick = { onCheckedChange(!checked) },
        )
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(0.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "我已阅读并同意",
                style = body2.copy(color = muted),
            )
            Spacer(Modifier.width(2.dp))
            TextButton(
                text = "《Demu 统一账户服务协议》",
                onClick = { onOpen(LegalDoc.Terms) },
                colors = linkColors,
                insideMargin = PaddingValues(0.dp),
                minWidth = 0.dp,
                minHeight = 0.dp,
                cornerRadius = 0.dp,
                textStyle = body2.copy(color = primary),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "和",
                style = body2.copy(color = muted),
            )
            Spacer(Modifier.width(4.dp))
            TextButton(
                text = "《隐私政策》",
                onClick = { onOpen(LegalDoc.Privacy) },
                colors = linkColors,
                insideMargin = PaddingValues(0.dp),
                minWidth = 0.dp,
                minHeight = 0.dp,
                cornerRadius = 0.dp,
                textStyle = body2.copy(color = primary),
            )
        }
    }
}

@Composable
private fun CodeRow(
    code: String,
    onCodeChange: (String) -> Unit,
    enabled: Boolean,
    cooldown: Int,
    onSend: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TextField(
            value = code,
            onValueChange = onCodeChange,
            label = "验证码",
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = onSend,
            enabled = enabled && cooldown == 0,
            colors = ButtonDefaults.buttonColors(),
        ) {
            Text(
                text = if (cooldown > 0) "${cooldown}s" else "发送验证码",
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    visible: Boolean,
    onVisibleChange: (Boolean) -> Unit,
    enabled: Boolean,
    label: String = "密码",
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { onVisibleChange(!visible) }, enabled = enabled) {
                Icon(
                    imageVector = if (visible) MiuixIcons.Hide else MiuixIcons.Show,
                    contentDescription = if (visible) "隐藏密码" else "显示密码",
                    tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}
