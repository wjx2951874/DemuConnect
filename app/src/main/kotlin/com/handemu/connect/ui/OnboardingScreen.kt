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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.unit.sp
import com.handemu.connect.R
import com.handemu.connect.privilege.ExecResult
import com.handemu.connect.privilege.PermissionWizard
import com.handemu.connect.privilege.PrivilegeChannel
import com.handemu.connect.privilege.PrivilegeManager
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
import top.yukonga.miuix.kmp.icon.extended.ChevronBackward
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Close
import top.yukonga.miuix.kmp.icon.extended.Contacts
import top.yukonga.miuix.kmp.icon.extended.Lock
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.icon.extended.Unlock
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
    // 上次批量操作里没改成功的项，单独标出来，别让人以为已经开好了。
    val failedIds = remember { mutableStateMapOf<String, Boolean>() }

    // 进到「控制权限」时刷一次通道状态：之前已经授过权的，进来就该显示对号。
    LaunchedEffect(step) {
        if (step == STEP_PRIVILEGE) runCatching { privilege.refresh() }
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
            // 命令成功不等于生效，一律回读为准。
            val real = PermissionWizard.readState(privilege, item)
            granted[item.id] = real
            failedIds.remove(item.id)
            busy = false
            lastMsg = when {
                r.ok && real -> "「${item.title}」已生效"
                r.ok && !real -> {
                    failedIds[item.id] = true
                    "「${item.title}」命令执行了但系统没接受，请按下面的路径手动改"
                }
                else -> {
                    failedIds[item.id] = true
                    "「${item.title}」自动修改失败：${r.output.take(60).ifBlank { "权限不足" }}"
                }
            }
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
                        icon = MiuixIcons.Lock,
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
                        icon = MiuixIcons.Unlock,
                        title = "控制权限",
                        subtitle = "两个都能授，也可以只授一个；同时有时优先走 Root，Root 掉线再用 Shizuku",
                    ) {
                        PrivilegePanel(
                            rootAvailable = state.rootAvailable,
                            rootDetail = state.rootDetail,
                            shizukuAuthorized = state.shizukuAuthorized,
                            shizukuAvailable = state.shizukuAvailable,
                            shizukuInstalled = state.shizukuInstalled,
                            busy = busy,
                            onRetest = { privilege.checkRoot() },
                            onRoot = {
                                if (!busy) {
                                    busy = true
                                    lastMsg = ""
                                    scope.launch {
                                        val r = privilege.exec("id", preferRoot = true)
                                        busy = false
                                        // 成功也可能是 Shizuku 通道顶上的，别把功劳记到 Root 头上，
                                        // 否则面板显示“已获得 Root 权限”，Root 那行却还是“去授权”。
                                        lastMsg = when {
                                            r.ok && r.channel == PrivilegeChannel.Root -> "Root 已授权"
                                            r.ok -> "Root 没成功，当前走 ${r.channel?.label ?: "其他"} 通道"
                                            else -> "Root 未授权：${r.output.take(40)}"
                                        }
                                    }
                                }
                            },
                            onShizuku = {
                                lastMsg = runCatching {
                                    val r = privilege.requestShizuku()
                                    if (r.toString().contains("Granted", true)) "Shizuku 已授权" else "Shizuku：$r"
                                }.getOrElse { "Shizuku 调用失败" }
                            },
                        )
                        // 两个通道都没有授权时，才给「普通用户继续」这条退路；有权限就不必出现。
                        if (!state.rootAvailable && !state.shizukuAuthorized) {
                            Spacer(Modifier.height(12.dp))
                            NormalModeCard(onContinue = { step = STEP_PERMISSIONS })
                        }
                        // 以前这里只丢一行字，用户看不出是没授权还是 su 不在默认路径。
                        // 现在结果和逐条实测记录都摊在 Root 卡片里，这行只在有明确动作反馈时出现。
                        if (lastMsg.isNotBlank() && lastMsg.startsWith("Root 没")) {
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

                    STEP_PERMISSIONS -> StepPage(
                        icon = MiuixIcons.Settings,
                        title = "更多权限",
                        subtitle = if (state.anyReady) {
                            "能替你改的直接改，改不动的会告诉你手动路径"
                        } else {
                            "没有提权通道，点每一项会跳到对应的系统页面手动开"
                        },
                    ) {
                        if (state.anyReady) {
                            AppCard {
                                BasicComponent(
                                    title = "批量操作",
                                    summary = if (busy) "正在处理…" else "开和关都能一键，改不动的会标出来",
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
                                        Text(if (busy) "处理中…" else "一键开启")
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
                                onClick = { togglePermission(item) },
                            ) {
                                BasicComponent(
                                    title = item.title,
                                    // 小字按状态分级：没拿到权限就只说这项管什么，
                                    // 拿到了才补“已生效/怎么关”，失败才摊手动路径。
                                    summary = when {
                                        failed -> "${item.desc}\n自动修改没生效，${item.manualHint}"
                                        okState == true -> "${item.desc}\n已生效，点右侧开关可以关掉"
                                        okState == false -> "${item.desc}\n还没开启，点这一行可以打开"
                                        else -> item.desc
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
                                                    onCheckedChange = { togglePermission(item) },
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
                                            imageVector = MiuixIcons.ChevronForward,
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
                                        imageVector = MiuixIcons.ChevronForward,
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

                    STEP_LOGIN -> StepPage(
                        icon = MiuixIcons.Contacts,
                        title = "登录账户",
                        subtitle = "登录后设备列表会同步到网页控制台，换设备不用重新配对",
                    ) {
                        AppCard {
                            BasicComponent(
                                title = "登录后自动同步",
                                summary = "网页端、另一台手机看到的都是同一份设备列表",
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "不登录也能用，局域网内配对照常工作，只是不会同步到云端。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                        )
                    }

                    else -> CenteredFinish()
                }
            }

            // 欢迎页的圆键画在页面内部（按屏宽比例定位），底部条只服务其余步骤。
            if (step != STEP_WELCOME) {
                OnboardingControls(
                    primaryEnabled = when (step) {
                        STEP_TERMS -> termsChecked
                        else -> !busy
                    },
                    primaryText = when (step) {
                        STEP_LOGIN -> "去登录"
                        STEP_DONE -> "开始使用"
                        else -> "继续"
                    },
                    onBack = { step -= 1 },
                    onPrimary = {
                        when (step) {
                            STEP_TERMS -> step = STEP_PRIVILEGE
                            STEP_PRIVILEGE -> step = STEP_PERMISSIONS
                            STEP_PERMISSIONS -> step = if (loggedIn) STEP_DONE else STEP_LOGIN
                            STEP_LOGIN -> onFinish(true)
                            STEP_DONE -> onFinish(false)
                        }
                    },
                    secondaryText = when (step) {
                        STEP_LOGIN -> "以后再说"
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
                imageVector = MiuixIcons.ChevronBackward,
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

/** 控制权限：Root 与 Shizuku 各一张卡。 */
@Composable
private fun PrivilegePanel(
    rootAvailable: Boolean,
    rootDetail: String,
    shizukuAuthorized: Boolean,
    shizukuAvailable: Boolean,
    shizukuInstalled: Boolean,
    busy: Boolean,
    onRoot: () -> Unit,
    onRetest: () -> Unit,
    onShizuku: () -> Unit,
) {
    AppCard {
        BasicComponent(
            title = "Root 权限",
            summary = if (rootAvailable) "已接管：画面、声音、控制全部直接可用" else "最高权限通道，画面与声音都能免确认",
            endActions = {
                if (rootAvailable) CheckBoxMark()
            },
        )
        if (!rootAvailable) {
            Button(
                onClick = onRoot,
                enabled = !busy,
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(if (busy) "正在检测…" else "去授权")
            }
        }
        // 检测失败不该只丢一句“检测不到”。把每条 su 的真实返回摊开，
        // 用户自己就能看出是没授予、还是 su 在别的路径。
        if (rootDetail.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
            ) {
                Text(
                    text = if (rootAvailable) "检测记录" else "没检测到 Root，实测记录如下",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = rootDetail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MiuixTheme.colorScheme.surfaceContainer,
                            RoundedCornerShape(10.dp),
                        )
                        .padding(10.dp),
                )
            }
        }
        TextButton(
            text = if (busy) "检测中…" else "重新检测 Root",
            onClick = onRetest,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
    Spacer(Modifier.height(12.dp))
    AppCard {
        BasicComponent(
            title = "Shizuku",
            summary = when {
                shizukuAuthorized -> "已授权，可以抓取系统播放的声音"
                shizukuAvailable -> "已运行，等待授权"
                shizukuInstalled -> "已安装，还没有运行"
                else -> "没有安装也能用，之后可以再开"
            },
            endActions = {
                if (shizukuAuthorized) CheckBoxMark()
            },
        )
        if (!shizukuAuthorized) {
            TextButton(
                text = "去授权",
                onClick = onShizuku,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

/** 普通模式入口：不授权也能继续，之后可改。 */
@Composable
private fun NormalModeCard(onContinue: () -> Unit) {
    AppCard {
        BasicComponent(
            title = "先不提权也能用",
            summary = "普通模式下每次投屏需要确认一次，声音无法转发；随时可以在设置里补上",
        )
        TextButton(
            text = "以普通用户继续",
            onClick = onContinue,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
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
    val scale = remember { Animatable(0.86f) }

    LaunchedEffect(Unit) {
        launch { alpha.animateTo(1f, tween(320, easing = IntroSinOut)) }
        scale.animateTo(1f, tween(460, easing = IntroCubicOut))
    }

    val icon = rememberAppIcon()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 照 Nexio 首启页的比例：圆键直径约屏宽 26%，圆心落在屏高 78% 附近。
        val diameter = (maxWidth * 0.26f).coerceAtMost(112.dp)
        val arrowSize = diameter * 0.34f
        val bottomGap = (maxHeight * 0.216f - diameter / 2).coerceAtLeast(40.dp)

        Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(120.dp)
                        .graphicsLayer {
                            this.alpha = alpha.value
                            scaleX = scale.value
                            scaleY = scale.value
                        },
                )
            } else {
                Text(
                    text = "Demu",
                    fontSize = 48.sp,
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.height(26.dp))
            Text(
                text = "Demu互联",
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                color = MiuixTheme.colorScheme.onBackground,
                modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
            )
        }

        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomGap),
            contentAlignment = Alignment.Center,
        ) {
            Button(
                onClick = onContinue,
                cornerRadius = diameter / 2,
                minWidth = diameter,
                minHeight = diameter,
                insideMargin = PaddingValues(0.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Icon(
                    imageVector = MiuixIcons.ChevronForward,
                    contentDescription = "继续",
                    tint = MiuixTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(arrowSize),
                )
            }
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
