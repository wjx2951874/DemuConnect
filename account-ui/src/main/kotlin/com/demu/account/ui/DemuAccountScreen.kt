package com.demu.account.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import top.yukonga.miuix.kmp.basic.TabRowDefaults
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

private enum class UserCheck { Idle, Checking, Available, Taken, Invalid }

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
    title: String = "Demu 账户",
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
    var usernameHint by remember { mutableStateOf<String?>(null) }
    var createdSession by remember { mutableStateOf<DemuSession?>(null) }
    var emailTaken by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun resetError() { formError = null }
    fun fail(message: String) { formError = message }

    fun switchMode(target: DemuAuthMode) {
        mode = target
        identifier = ""; email = ""; username = ""; nickname = ""
        password = ""; confirmPassword = ""; code = ""; agreed = false
        regStep = 1; avatarDataUrl = null; userCheck = UserCheck.Idle; createdSession = null
        usernameHint = null
        showAgreePrompt = false; pendingAction = null; emailTaken = false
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
                // 发码请求返回即结束加载态；倒计时只置灰按钮、不再占用全屏加载
                loading = false
                cooldown = 60
                for (left in 59 downTo 0) {
                    delay(1000)
                    cooldown = left
                    if (left == 0) break
                }
            } catch (e: Exception) {
                val ex = e as? DemuAccountException
                if (!reset && (ex?.status == 409 || e.message?.contains("邮箱") == true)) {
                    emailTaken = true
                    fail("该邮箱已注册，可直接登录")
                } else {
                    fail(e.message ?: "验证码发送失败")
                }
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
        if (u.isBlank()) { userCheck = UserCheck.Idle; usernameHint = null; return@LaunchedEffect }
        // 还没填成合规格式：保持转圈等待，不发后端、不弹红字、不出红叉
        if (!USERNAME_RE.matches(u)) { userCheck = UserCheck.Checking; usernameHint = null; return@LaunchedEffect }
        userCheck = UserCheck.Checking
        delay(500)
        try {
            if (api.checkUsername(u)) {
                userCheck = UserCheck.Available
                usernameHint = null
            } else {
                userCheck = UserCheck.Taken
                usernameHint = "该用户名已被占用，换一个试试"
            }
        } catch (e: Exception) {
            userCheck = UserCheck.Idle
        }
    }

    fun stepOneNext() {
        if (!USERNAME_RE.matches(username.trim())) {
            usernameHint = "用户名需为 4-16 位小写字母、数字或下划线"
            return
        }
        if (userCheck != UserCheck.Available) {
            usernameHint = when (userCheck) {
                UserCheck.Taken -> "该用户名已被占用，换一个试试"
                UserCheck.Checking -> "用户名校验中，请稍候"
                else -> "该用户名不可用，请更换"
            }
            return
        }
        if (!EMAIL_RE.matches(email.trim())) {
            fail("请输入正确的邮箱格式")
            return
        }
        if (emailTaken) {
            fail("该邮箱已注册，请直接登录")
            return
        }
        if (!CODE_RE.matches(code.trim())) {
            fail("请输入 6 位数字验证码")
            return
        }
        // 先向后端预检验证码是否正确，错误当场拦住；不必等到填完密码提交注册才报错
        requireAgreed {
            scope.launch {
                loading = true
                formError = null
                try {
                    api.checkCode(email.trim(), code.trim())
                    regStep = 2
                } catch (e: Exception) {
                    fail(e.message ?: "验证码校验失败，请重试")
                } finally {
                    loading = false
                }
            }
        }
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
                    val ex = e as? DemuAccountException
                    if (ex?.code == "email_taken" || e.message?.contains("邮箱") == true) {
                        emailTaken = true
                        fail("该邮箱已注册，可直接登录")
                    } else {
                        emailTaken = false
                        fail(e.message ?: "注册失败，请稍后重试")
                    }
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
            .then(if (embedded) Modifier else Modifier.statusBarsPadding())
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
                    title = title,
                    largeTitle = title,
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
                    val segColors = TabRowDefaults.tabRowColors(
                        backgroundColor = Color.Transparent,
                        contentColor = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                        selectedBackgroundColor = MiuixTheme.colorScheme.primary,
                        selectedContentColor = Color.White,
                    )
                    TabRow(
                        tabs = listOf("登录", "注册"),
                        selectedTabIndex = if (mode == DemuAuthMode.Register) 1 else 0,
                        onTabSelected = { idx ->
                            switchMode(if (idx == 1) DemuAuthMode.Register else DemuAuthMode.Login)
                        },
                        colors = segColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(16.dp))
                }

                when (mode) {
                    DemuAuthMode.Login -> {
                        Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                            Column(Modifier.padding(16.dp)) {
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
                                    if (loading) {
                                        InfiniteProgressIndicator(size = 18.dp, color = Color.White)
                                        Spacer(Modifier.size(8.dp))
                                    }
                                    Text(if (loading) "正在登录" else "登录")
                                }
                            }
                        }
                    }

                    DemuAuthMode.Register -> {
                        when (regStep) {
                            1 -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(Modifier.padding(16.dp)) {
                                        TextField(
                                            value = username,
                                            onValueChange = { username = it; resetError(); usernameHint = null },
                                            label = "用户名（4-16 位小写字母/数字/下划线）",
                                            singleLine = true,
                                            enabled = !loading,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                                            trailingIcon = { UserCheckIcon(userCheck) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        if (usernameHint != null) {
                                            Spacer(Modifier.height(8.dp))
                                            Text(
                                                text = usernameHint!!,
                                                style = MiuixTheme.textStyles.body2,
                                                color = MiuixTheme.colorScheme.error,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Spacer(Modifier.height(12.dp))
                                        TextField(
                                            value = email,
                                            onValueChange = { email = it; resetError(); emailTaken = false },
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
                                            canSend = EMAIL_RE.matches(email.trim()) && userCheck == UserCheck.Available,
                                            onSend = { sendCode(email, reset = false) },
                                        )
                                        if (emailTaken) {
                                            Spacer(Modifier.height(8.dp))
                                            TextButton(
                                                text = "使用该邮箱直接登录",
                                                onClick = {
                                                    identifier = email.trim()
                                                    switchMode(DemuAuthMode.Login)
                                                },
                                                colors = ButtonDefaults.textButtonColors(
                                                    textColor = MiuixTheme.colorScheme.primary,
                                                ),
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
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
                                            if (loading) {
                                                InfiniteProgressIndicator(size = 18.dp, color = Color.White)
                                                Spacer(Modifier.size(8.dp))
                                            }
                                            Text(if (loading) "校验中…" else "下一步")
                                        }
                                    }
                                }
                            }

                            2 -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(Modifier.padding(16.dp)) {
                                        GroupTitle("设置密码")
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
                                            if (loading) {
                                                InfiniteProgressIndicator(size = 18.dp, color = Color.White)
                                                Spacer(Modifier.size(8.dp))
                                            }
                                            Text(if (loading) "注册中…" else "创建账户")
                                        }
                                        TextButton(
                                            text = "返回上一步",
                                            onClick = { regStep = 1 },
                                            colors = ButtonDefaults.textButtonColors(),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        if (emailTaken) {
                                            Spacer(Modifier.height(8.dp))
                                            TextButton(
                                                text = "使用该邮箱直接登录",
                                                onClick = {
                                                    identifier = email.trim()
                                                    switchMode(DemuAuthMode.Login)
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

                            else -> {
                                Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        GroupTitle("完善资料")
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
                                            if (loading) {
                                                InfiniteProgressIndicator(size = 18.dp, color = Color.White)
                                                Spacer(Modifier.size(8.dp))
                                            }
                                            Text(if (loading) "提交中…" else "完成")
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
                                    canSend = identifier.trim().isNotBlank(),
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
                                    if (loading) {
                                        InfiniteProgressIndicator(size = 18.dp, color = Color.White)
                                        Spacer(Modifier.size(8.dp))
                                    }
                                    Text(if (loading) "重置中…" else "重置并登录")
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

        }
    }

    LegalDocDialog(
        legalDoc,
        onDismiss = { legalDoc = null },
    )

    AgreePromptDialog(
        visible = showAgreePrompt,
        onAgree = { agreeAndContinue() },
        onDismiss = { dismissAgreePrompt() },
        onOpen = { legalDoc = it },
    )

    ErrorPromptDialog(
        message = formError,
        onDismiss = { formError = null },
    )
}

enum class LegalDoc(val title: String, val url: String) {
    Terms("Demu 统一账户服务协议", "https://step.handemu.com/legal/account"),
    Privacy("隐私政策", "https://step.handemu.com/legal/privacy"),
}


@Composable
private fun AgreePromptDialog(
    visible: Boolean,
    onAgree: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: (LegalDoc) -> Unit,
) {
    if (!visible) return
    val primary = MiuixTheme.colorScheme.primary
    val muted = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.75f)
    val bodyStyle = MiuixTheme.textStyles.body1.copy(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        textAlign = TextAlign.Center,
    )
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
        val annotated = buildAnnotatedString {
            withStyle(SpanStyle(color = muted)) { append("是否同意") }
            pushStringAnnotation("doc", LegalDoc.Terms.name)
            withStyle(SpanStyle(color = primary)) { append("《${LegalDoc.Terms.title}》") }
            pop()
            withStyle(SpanStyle(color = muted)) { append("和") }
            pushStringAnnotation("doc", LegalDoc.Privacy.name)
            withStyle(SpanStyle(color = primary)) { append("《${LegalDoc.Privacy.title}》") }
            pop()
            withStyle(SpanStyle(color = muted)) { append("？同意后将自动勾选并继续。") }
        }
        ClickableText(
            text = annotated,
            style = bodyStyle,
            modifier = Modifier.fillMaxWidth(),
            onClick = { offset ->
                annotated.getStringAnnotations("doc", offset, offset).firstOrNull()?.let {
                    onOpen(LegalDoc.valueOf(it.item))
                }
            },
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
        UserCheck.Checking, UserCheck.Invalid -> InfiniteProgressIndicator(
            modifier = Modifier.padding(end = 16.dp),
            size = 20.dp,
            color = MiuixTheme.colorScheme.onSurface,
        )
        UserCheck.Available -> Icon(
            imageVector = MiuixIcons.Ok,
            contentDescription = "用户名可用",
            tint = Color(0xFF34C759),
            modifier = Modifier.padding(end = 16.dp),
        )
        UserCheck.Taken -> Icon(
            imageVector = MiuixIcons.Close,
            contentDescription = "用户名已被占用",
            tint = Color(0xFFE5484D),
            modifier = Modifier.padding(end = 16.dp),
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
private fun ErrorPromptDialog(
    message: String?,
    onDismiss: () -> Unit,
) {
    if (message == null) return
    DemuSheetDialog(
        title = "提示",
        onDismiss = onDismiss,
        footer = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("我知道了")
            }
        },
    ) {
        Text(
            text = message,
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.75f),
            lineHeight = 22.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AgreementRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onOpen: (LegalDoc) -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val muted = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f)
    val style = MiuixTheme.textStyles.body2
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(
            state = ToggleableState(checked),
            onClick = { onCheckedChange(!checked) },
        )
        val annotated = buildAnnotatedString {
            withStyle(SpanStyle(color = muted)) { append("我已阅读并同意") }
            pushStringAnnotation("doc", LegalDoc.Terms.name)
            withStyle(SpanStyle(color = primary)) { append("《${LegalDoc.Terms.title}》") }
            pop()
            withStyle(SpanStyle(color = muted)) { append("和") }
            pushStringAnnotation("doc", LegalDoc.Privacy.name)
            withStyle(SpanStyle(color = primary)) { append("《${LegalDoc.Privacy.title}》") }
            pop()
        }
        ClickableText(
            text = annotated,
            style = style.copy(color = muted),
            modifier = Modifier.weight(1f),
            onClick = { offset ->
                annotated.getStringAnnotations("doc", offset, offset).firstOrNull()?.let {
                    onOpen(LegalDoc.valueOf(it.item))
                }
            },
        )
    }
}

@Composable
private fun CodeRow(
    code: String,
    onCodeChange: (String) -> Unit,
    enabled: Boolean,
    cooldown: Int,
    canSend: Boolean,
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
            enabled = enabled && canSend && cooldown == 0,
            colors = if (canSend) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors(),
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
