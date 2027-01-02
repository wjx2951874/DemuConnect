package com.handemu.connect.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import com.demu.account.ui.DemuAccountScreen
import com.handemu.connect.account.DemuAccount

import androidx.compose.ui.unit.sp
import com.handemu.connect.R
import com.handemu.connect.privilege.ExecResult
import com.handemu.connect.privilege.PermissionWizard
import com.handemu.connect.privilege.PrivilegeChannel
import com.handemu.connect.privilege.PrivilegeManager
import com.handemu.connect.privilege.ShizukuRequestResult
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Contacts
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Unlock
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.sin

/**
 * 首次启动引导，六步：
 * 0 欢迎 → 1 条款与声明 → 2 控制权限（Root / Shizuku）→ 3 更多权限 → 4 登录 → 5 完成。
 *
 * 视觉统一走 Miuix：卡片一律 `Card { BasicComponent(...) }`，图标用 `MiuixIcons`，
 * 文字样式和颜色都取 `MiuixTheme`，跟 HyperIsland 的引导页是同一套观感。
 */
private const val STEP_WELCOME = 0
private const val STEP_TERMS = 1
private const val STEP_PRIVILEGE = 2
private const val STEP_PERMISSIONS = 3
private const val STEP_LOGIN = 4
private const val STEP_DONE = 5

@Composable
fun OnboardingScreen(
    privilege: PrivilegeManager,
    account: DemuAccount,
    loggedIn: Boolean,
    onFinish: (openLogin: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val state by privilege.state.collectAsState()
    val scope = rememberCoroutineScope()
    val items = remember { PermissionWizard.items(context) }
    val granted = remember { mutableStateMapOf<String, Boolean>() }

    var step by remember { mutableIntStateOf(STEP_WELCOME) }
    var termsChecked by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var lastMsg by remember { mutableStateOf("") }
    var skipDialog by remember { mutableStateOf(false) }
    // 上次批量操作里没改成功的项，单独标出来，别让人以为已经开好了。
    val failedIds = remember { mutableStateMapOf<String, Boolean>() }

    // 进到「控制权限」时刷一次通道状态：之前已经授过权的，进来就该显示对号。
    // 每一步都有各自的提示，切页必须清空，否则上一页的批量结果会串到这一页。
    LaunchedEffect(step) {
        lastMsg = ""
        failedIds.clear()
        if (step == STEP_PRIVILEGE) runCatching { privilege.refresh() }
    }

    // 已经拿到 Root 时持续轻量复核：用户在管理器里撤掉授权，
    // 这里几秒内就会自动翻回「未授权」，重新露出检测按钮。
    LaunchedEffect(step, state.rootAvailable) {
        if (step != STEP_PRIVILEGE || !state.rootAvailable) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(3_000)
            val stillOk = runCatching { privilege.verifyRoot() }.getOrDefault(true)
            if (!stillOk) break
        }
    }

    // 进到「更多权限」时先探一遍现状，卡片上才能显示真实状态。
    LaunchedEffect(step) {
        if (step != STEP_PERMISSIONS) return@LaunchedEffect
        probing = true
        items.forEach { item ->
            granted[item.id] = PermissionWizard.readState(privilege, item)
        }
        probing = false
    }

    // 已经登录过就不该再让人看登录页，直接跳到完成。
    LaunchedEffect(step, loggedIn) {
        if (step == STEP_LOGIN && loggedIn) step = STEP_DONE
    }

    fun togglePermission(item: PermissionWizard.Item) {
        if (busy) return
        if (!state.anyReady) {
            openSystemPage(context, item)
            return
        }
        busy = true
        lastMsg = ""
        scope.launch {
            val wasOn = granted[item.id] == true
            val r = runCatching {
                if (wasOn) PermissionWizard.applyDisable(privilege, item)
                else PermissionWizard.apply(privilege, item)
            }.getOrElse { ExecResult(-1, it.message ?: "执行失败", null) }
            // 命令成功不等于生效：appops / settings 写入有延迟，等一拍再回读，否则会误判成失败。
            kotlinx.coroutines.delay(250)
            val real = PermissionWizard.readState(privilege, item)
            granted[item.id] = real
            failedIds.remove(item.id)
            busy = false
            lastMsg = when {
                r.ok && real -> "「${item.title}」已生效"
                else -> {
                    failedIds[item.id] = true
                    // 改不动就直接把人送到对应系统页面，不能只留一句文字。
                    openSystemPage(context, item)
                    "「${item.title}」需要在系统设置里手动修改，已为你打开"
                }
            }
        }
    }

    /** 点击一项：能改就改，改不了（没通道 / 上次失败）就直接进系统设置。 */
    fun clickItem(item: PermissionWizard.Item) {
        if (busy) return
        if (!state.anyReady || failedIds[item.id] == true) {
            openSystemPage(context, item)
        } else {
            togglePermission(item)
        }
    }

    /** 批量改：开或关都走这里。返回实际生效项数。 */
    suspend fun applyAll(open: Boolean): Int {
        var done = 0
        items.forEach { item ->
            if (!open && !item.canDisable) return@forEach
            val r = runCatching {
                if (open) PermissionWizard.apply(privilege, item)
                else PermissionWizard.applyDisable(privilege, item)
            }.getOrElse { ExecResult(-1, "", null) }
            kotlinx.coroutines.delay(200)
            val real = PermissionWizard.readState(privilege, item)
            granted[item.id] = real
            val hit = if (open) real else (r.ok && !real)
            if (hit) {
                done++
                failedIds.remove(item.id)
            } else {
                failedIds[item.id] = true
            }
        }
        return done
    }

    fun runAll(open: Boolean) {
        if (busy) return
        busy = true
        lastMsg = ""
        scope.launch {
            val done = applyAll(open)
            busy = false
            lastMsg = if (open) {
                "已开启 $done / ${items.size} 项，其余的需要手动处理"
            } else {
                "已关闭 $done 项；标着「需手动」的系统不让改"
            }
        }
    }

    // 登录这一步整屏交给共享库：它自带 TopAppBar（大标题 + 滚动折叠）。
    // 之前套在引导页的 Column 里只能传 embedded = true + compactTitle = true，
    // 顶部条被压成只剩一个返回箭头，标题在引导流程里根本看不到。
    if (step == STEP_LOGIN) {
        // 库页面自己占满屏，跳过入口单独浮在底部：引导流程里登录是可选的，
        // 不能因为整屏接管就把「跳过」弄丢了。
        Box(Modifier.fillMaxSize()) {
            DemuAccountScreen(
                api = ConnectAccountApi(account),
                title = "登录 Demu 账户",
                showRegister = true,
                showReset = true,
                showBrandHeader = false,
                subtitle = "登录后设备列表会同步到网页控制台，换设备无需重新配对",
                onLoggedIn = { _ -> step = STEP_DONE },
                onClose = { step = STEP_DONE },
            )
            Button(
                onClick = { step = STEP_DONE },
                colors = ButtonDefaults.buttonColors(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 28.dp),
            ) {
                Text("跳过，稍后登录")
            }
        }
        return
    }

    Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            if (step != STEP_WELCOME) {
                OnboardingHeader(
                    onBack = { step -= 1 },
                )
            }

            Box(Modifier.weight(1f)) {
                when (step) {
                    STEP_WELCOME -> WelcomePage(onContinue = { step = STEP_TERMS })

                    STEP_TERMS -> StepPage(
                        icon = rememberMiuixIcon(MiuixIcons.Symbol.Lock),
                        title = "条款与声明",
                        subtitle = "请先阅读以下说明，同意后继续",
                    ) {
                        TermsPanel()
                        Spacer(Modifier.height(12.dp))
                        AgreementRow(
                            checked = termsChecked,
                            onCheckedChange = { termsChecked = it },
                        )
                    }

                    STEP_PRIVILEGE -> StepPage(
                        icon = rememberMiuixIcon(MiuixIcons.Symbol.Unlock),
                        title = "提升权限",
                        subtitle = "授予后可免确认控制系统画面、声音与通知，未授予时部分功能不可用",
                    ) {
                        PrivilegePanel(
                            rootAvailable = state.rootAvailable,
                            shizukuAuthorized = state.shizukuAuthorized,
                            shizukuAvailable = state.shizukuAvailable,
                            shizukuInstalled = state.shizukuInstalled,
                            busy = busy,
                            statusText = lastMsg,
                            onCheckRoot = {
                                if (!busy) {
                                    busy = true
                                    lastMsg = ""
                                    scope.launch {
                                        // 先真去要一次（未决时会弹授权框），再读结果；
                                        // 拿不到就把人送到管理器，否则这里永远只是“未授权”。
                                        val r = privilege.requestRoot()
                                        privilege.checkRoot()
                                        busy = false
                                        lastMsg = if (r.ok) {
                                            ""
                                        } else {
                                            val opened = privilege.openRootManager() != null
                                            if (opened) "未获得 Root 权限，已打开管理器"
                                            else "未获得 Root 权限，请先安装并授权 Root 管理器"
                                        }
                                    }
                                }
                            },
                            onShizuku = {
                                val r = runCatching { privilege.requestShizuku() }.getOrNull()
                                lastMsg = when (r) {
                                    ShizukuRequestResult.Authorized -> ""
                                    ShizukuRequestResult.Requested -> ""
                                    ShizukuRequestResult.NeedsStart -> "已跳转到 Shizuku，请在其中启动服务"
                                    ShizukuRequestResult.NotInstalled -> "未安装 Shizuku"
                                    null -> "Shizuku 请求失败"
                                }
                            },
                        )
                    }

                    STEP_PERMISSIONS -> StepPage(
                        icon = rememberMiuixIcon(MiuixIcons.Symbol.Settings),
                        title = "更多权限",
                        subtitle = if (state.anyReady) {
                            "可自动完成的会直接生效，其余需在系统设置中开启\n当前通道：${state.primary.label}"
                        } else {
                            "未获得提权通道，点击每一项将打开对应的系统设置"
                        },
                    ) {
                        if (state.anyReady) {
                            AppCard {
                                BasicComponent(
                                    title = "批量操作",
                                    summary = if (busy) "正在处理" else "开启或关闭所有可自动修改的项目",
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Button(
                                        onClick = { runAll(true) },
                                        enabled = !busy,
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(if (busy) "处理中" else "一键开启")
                                    }
                                    Button(
                                        onClick = { runAll(false) },
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("一键关闭")
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                        }

                        items.forEach { item ->
                            val okState = granted[item.id]
                            val failed = failedIds[item.id] == true
                            AppCard(
                                onClick = { clickItem(item) },
                            ) {
                                BasicComponent(
                                    title = item.title,
                                    summary = if (failed) {
                                        "${item.desc}\n未生效，点此前往系统设置"
                                    } else {
                                        item.desc
                                    },
                                    summaryColor = if (failed) {
                                        BasicComponentDefaults.summaryColor(
                                            color = MiuixTheme.colorScheme.error,
                                            disabledColor = MiuixTheme.colorScheme.error,
                                        )
                                    } else {
                                        BasicComponentDefaults.summaryColor(
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            disabledColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    },
                                    endActions = {
                                        when {
                                            probing || okState == null -> CircularProgressIndicator(
                                                modifier = Modifier.size(20.dp),
                                            )
                                            else -> Column(horizontalAlignment = Alignment.End) {
                                                Switch(
                                                    checked = okState == true,
                                                    onCheckedChange = { clickItem(item) },
                                                )
                                                if (failed) {
                                                    Text(
                                                        text = "未生效",
                                                        style = MiuixTheme.textStyles.footnote2,
                                                        color = MiuixTheme.colorScheme.error,
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Icon(
                                            imageVector = rememberMiuixIcon(MiuixIcons.Symbol.ChevronForward),
                                            contentDescription = null,
                                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    },
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        // 系统不让第三方代改的（小米省电策略、自启动、最近任务加锁），
                        // 只给路径，点了直接进应用详情页。
                        AppCard(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:${context.packageName}"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                        ) {
                            BasicComponent(
                                title = "后台保活（小米必看）",
                                summary = "系统不允许应用自己改这几项，需要你手动点：\n" +
                                    "省电策略 → 无限制；自启动 → 允许；最近任务里把本应用下拉加锁",
                                endActions = {
                                    Icon(
                                        imageVector = rememberMiuixIcon(MiuixIcons.Symbol.ChevronForward),
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                },
                            )
                        }

                        if (lastMsg.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = lastMsg,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    // STEP_LOGIN 在上面整屏提前返回了，不走这里。
                    else -> CenteredFinish()
                }
            }

            if (skipDialog) {
                NormalModeDialog(
                    onDismiss = { skipDialog = false },
                    onConfirm = {
                        skipDialog = false
                        step = STEP_PERMISSIONS
                    },
                )
            }

            // 欢迎页的圆键画在页面内部（按屏宽比例定位），底部条只服务其余步骤。
            if (step != STEP_WELCOME) {
                OnboardingControls(
                    primaryEnabled = when (step) {
                        STEP_TERMS -> termsChecked
                        else -> !busy
                    },
                    primaryText = when (step) {
                        STEP_LOGIN -> ""
                        STEP_DONE -> "开始使用"
                        STEP_PRIVILEGE -> if (state.anyReady) "继续" else "跳过"
                        else -> "继续"
                    },
                    onBack = { step -= 1 },
                    onPrimary = {
                        when (step) {
                            STEP_TERMS -> step = STEP_PRIVILEGE
                            STEP_PRIVILEGE ->
                                if (state.anyReady) step = STEP_PERMISSIONS else skipDialog = true
                            STEP_PERMISSIONS -> step = if (loggedIn) STEP_DONE else STEP_LOGIN
                            STEP_LOGIN -> onFinish(true)
                            STEP_DONE -> onFinish(false)
                        }
                    },
                    secondaryText = when (step) {
                        STEP_LOGIN -> "跳过"
                        else -> null
                    },
                    onSecondary = {
                        if (step == STEP_LOGIN) {
                            step = STEP_DONE
                        }
                    },
                )
            }
        }
    }
}

/** 顶部条：只留返回箭头。 */
@Composable
private fun OnboardingHeader(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = rememberMiuixIcon(MiuixIcons.Symbol.ChevronBackward),
                contentDescription = "上一步",
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

/** 设置类页面统一布局：图标 + 标题 + 副标题，下面是可滚动的卡片区。 */
@Composable
private fun StepPage(
    icon: ImageVector,
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp),
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = title,
            style = MiuixTheme.textStyles.title1,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 460.dp),
        )
        Spacer(Modifier.height(20.dp))
        Column(Modifier.fillMaxWidth(), content = content)
        Spacer(Modifier.height(20.dp))
    }
}

/** 统一卡片壳：Miuix Card，内容由 BasicComponent 撑起。 */
@Composable
private fun AppCard(
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        content = content,
    )
}

/** 条款与声明：一段隐私说明。 */
@Composable
private fun TermsPanel() {
    AppCard {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
            Text(
                text = "我们收集什么",
                style = MiuixTheme.textStyles.subtitle,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "设备名称、型号与连接状态，用于在两台设备之间建立连接并显示列表。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "数据怎么走",
                style = MiuixTheme.textStyles.subtitle,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "剪贴板、通知和画面只在你的设备之间通过局域网或加密隧道传输，不经过我们的服务器。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "你能改什么",
                style = MiuixTheme.textStyles.subtitle,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "任何一项权限都可以在系统设置里撤回，登录的账户也可以在应用内退出。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

/** 同意行：Miuix Checkbox + 文案，整行可点。 */
@Composable
private fun AgreementRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Checkbox) { onCheckedChange(!checked) }
            .padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            state = if (checked) ToggleableState.On else ToggleableState.Off,
            onClick = { onCheckedChange(!checked) },
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = "我已阅读并同意上述说明",
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

/** 已授权标记：直接用 Miuix 原生复选框（固定 On 态，点击不改变）。 */
@Composable
private fun CheckBoxMark() {
    Checkbox(
        state = ToggleableState.On,
        onClick = {},
    )
}

/** 控制权限：Root 与 Shizuku 两张同构卡，只有一处动作按钮。 */
@Composable
private fun PrivilegePanel(
    rootAvailable: Boolean,
    shizukuAuthorized: Boolean,
    shizukuAvailable: Boolean,
    shizukuInstalled: Boolean,
    busy: Boolean,
    statusText: String,
    onCheckRoot: () -> Unit,
    onShizuku: () -> Unit,
) {
    AppCard {
        BasicComponent(
            title = "Root",
            summary = when {
                rootAvailable -> "已授权"
                busy -> "检测中"
                else -> "未授权"
            },
            endActions = { if (rootAvailable) CheckBoxMark() },
        )
        if (!rootAvailable) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    text = if (busy) "检测中" else "重新检测",
                    onClick = onCheckRoot,
                    enabled = !busy,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    AppCard {
        BasicComponent(
            title = "Shizuku",
            summary = when {
                shizukuAuthorized -> "已授权"
                shizukuAvailable -> "已运行，等待授权"
                shizukuInstalled -> "已安装，未运行"
                else -> "未安装"
            },
            endActions = { if (shizukuAuthorized) CheckBoxMark() },
        )
        if (!shizukuAuthorized) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    text = if (shizukuAvailable) "授权" else "跳转",
                    onClick = onShizuku,
                    enabled = !busy,
                )
            }
        }
    }
    if (statusText.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = statusText,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
    }
}

/** 普通权限说明：Miuix 原生底部弹层（OverlayBottomSheet），从下往上推。 */
@Composable
private fun NormalModeDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    OverlayBottomSheet(
        show = true,
        title = "以普通权限继续",
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                text = "投屏时每次都要在系统弹窗里手动确认；系统声音无法转发；" +
                    "通知同步与部分控制功能不可用。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "之后可以在设置里补授权，不影响正常使用。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
                minHeight = 48.dp,
            ) {
                Text("继续")
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                text = "返回",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** 完成页：应用图标 + 标题 + 一句说明，居中。 */
@Composable
private fun CenteredFinish() {
    val icon = rememberAppIcon()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(88.dp),
            )
        }
        Spacer(Modifier.height(22.dp))
        Text(
            text = "准备完成",
            style = MiuixTheme.textStyles.title1,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "引导完成后也可以在设置里随时调整这些开关",
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * 底部操作区：欢迎页是一颗圆形箭头，其余页面是「上一步 / 继续」并排，
 * 跟 HyperIsland 引导页的按钮布局一致。
 */
@Composable
private fun OnboardingControls(
    primaryEnabled: Boolean,
    primaryText: String,
    onBack: () -> Unit,
    onPrimary: () -> Unit,
    secondaryText: String?,
    onSecondary: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 16.dp, bottom = 34.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = onBack,
                modifier = Modifier.weight(1f),
                minHeight = 48.dp,
            ) {
                Text("上一步")
            }
            if (primaryText.isNotBlank()) {
                Button(
                    onClick = onPrimary,
                    enabled = primaryEnabled,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                    minHeight = 48.dp,
                ) {
                    Text(primaryText)
                }
            }
        }
        if (secondaryText != null) {
            Spacer(Modifier.height(4.dp))
            TextButton(
                text = secondaryText,
                onClick = onSecondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 欢迎页：纯色底，图标在上、应用名在下，底部一颗圆形继续按钮。
 * 入场只做缩放与淡入，不引入任何渐变或流光。
 */
@Composable
private fun WelcomePage(onContinue: () -> Unit) {
    val alpha = remember { Animatable(0f) }
    val scale = remember { Animatable(0.9f) }

    LaunchedEffect(Unit) {
        launch { alpha.animateTo(1f, tween(320, easing = IntroSinOut)) }
        scale.animateTo(1f, tween(460, easing = IntroCubicOut))
    }

    val icon = rememberAppIcon()

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(96.dp)
                        .graphicsLayer {
                            this.alpha = alpha.value
                            scaleX = scale.value
                            scaleY = scale.value
                        },
                )
            }
            Spacer(Modifier.height(22.dp))
            Text(
                text = "Demu 互联",
                fontSize = 30.sp,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onBackground,
                modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "手机与电脑之间直传剪贴板、通知和文件",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                textAlign = TextAlign.Center,
                modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
            )
        }

        // 底部主操作：与系统首启页一致的一整枚主色胶囊，不再用圆球。
        Button(
            onClick = onContinue,
            colors = ButtonDefaults.buttonColorsPrimary(),
            cornerRadius = 25.dp,
            minHeight = 50.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 48.dp)
                .fillMaxWidth(),
        ) {
            Text("开始使用")
        }
    }
}

/**
 * 运行时从系统读取应用图标。
 *
 * 不能直接 painterResource(R.mipmap.ic_launcher)：Android 8+ 会解析到自适应图标的 XML，
 * Compose 画不出来。这里拿 Drawable 自己画到位图上，自适应图标和换图标都能正常跟随。
 */
@Composable
private fun rememberAppIcon(): ImageBitmap? {
    val context = LocalContext.current
    val density = LocalDensity.current
    val px = with(density) { 128.dp.roundToPx() }
    return remember(px) {
        val drawable = runCatching { context.getDrawable(R.mipmap.ic_launcher) }.getOrNull()
            ?: runCatching { context.applicationInfo.loadIcon(context.packageManager) }.getOrNull()
            ?: return@remember null
        runCatching {
            val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, px, px)
            drawable.draw(canvas)
            bitmap.asImageBitmap()
        }.getOrNull()
    }
}

/** 没有提权通道时，点权限项跳到对应的系统设置页。 */
private fun openSystemPage(context: android.content.Context, item: PermissionWizard.Item) {
    val pkg = context.packageName
    val intent = when (item.id) {
        "notification_listener" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        "post_notification" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
        "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))
        "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
    }
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** 入场曲线：sinOut 淡入 + cubicOut 收尾。 */
private val IntroSinOut = Easing { fraction -> sin(fraction * PI.toFloat() / 2f) }
private val IntroCubicOut = Easing { fraction ->
    val inverse = 1f - fraction
    1f - inverse * inverse * inverse
}
