package com.handemu.connect.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.messages.MessageCenterState
import com.handemu.connect.privilege.PrivilegeState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置页的第二层：把「不常用但必须存在」的开关和排障信息收进来。
 *
 * 主设置页只留每天会动的开关；后台剪贴板、应用白名单、同步自检这些
 * 一周也用不上一次的东西放这里，主页面就不会长成一堵墙。
 */
@Composable
fun SyncAdvancedPage(
    shizukuEnabled: Boolean,
    shizukuAvailable: Boolean,
    shizukuAuthorized: Boolean,
    onShizukuEnabledChange: (Boolean) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    notifyAppCount: Int,
    messageState: MessageCenterState,
    smsForwardEnabled: Boolean = false,
    onSmsForwardChange: (Boolean) -> Unit = {},
    /** 补发最近 30 分钟的验证码，返回实际补发条数；-1 表示转发没开。 */
    onResendSms: suspend () -> Int = { 0 },
    /** 设置同步密码，返回给用户看的一句话结果（成功或失败原因）。 */
    onSetPassphrase: (String) -> String = { "未接入" },
    /** 把云端游标退回 0，重扫一遍把漏掉的消息补回来。 */
    onResync: () -> Unit = {},
    /** 是否已经设过同步密码；这个状态挂在 MessageCenter 上，不在 messageState 里。 */
    passphraseProtected: Boolean = false,
    /** 图标来源自检：本机能取到高清图标的条数 / 只能靠传输图的条数。 */
    iconLocal: Int = 0,
    iconTransfer: Int = 0,
    onOpen: (String) -> Unit,
) {
    val smsCtx = LocalContext.current
    val smsScope = rememberCoroutineScope()
    // 这三项是验证码能不能到的全部前提，用户从系统设置里改完回来要能立刻看到变化。
    var smsReadGranted by remember {
        mutableStateOf(com.handemu.connect.messages.SmsAccess.readSmsGranted(smsCtx))
    }
    var smsRestricted by remember {
        mutableStateOf(com.handemu.connect.messages.SmsAccess.restrictedAllowed(smsCtx))
    }
    var resendBusy by remember { mutableStateOf(false) }
    var resendText by remember { mutableStateOf("") }
    var smsBroadcast by remember {
        mutableStateOf(com.handemu.connect.messages.SmsAccess.receiveSmsGranted(smsCtx))
    }
    LaunchedEffect(Unit) {
        while (true) {
            smsReadGranted = com.handemu.connect.messages.SmsAccess.readSmsGranted(smsCtx)
            smsRestricted = com.handemu.connect.messages.SmsAccess.restrictedAllowed(smsCtx)
            smsBroadcast = com.handemu.connect.messages.SmsAccess.receiveSmsGranted(smsCtx)
            kotlinx.coroutines.delay(1500)
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
    ) {
        Spacer(Modifier.height(6.dp))

        SectionTitle("剪贴板")
        Card(Modifier.fillMaxWidth()) {
            Column {
                SwitchPreference(
                    title = "后台剪贴板（需要 Shizuku）",
                    summary = when {
                        !shizukuAvailable -> "未检测到 Shizuku，只在前台同步"
                        !shizukuAuthorized -> "已检测到 Shizuku，打开时会请求授权"
                        shizukuEnabled -> "已开启 · 后台也能读到新复制的内容"
                        else -> "已授权 · 开启后锁屏状态下也能同步"
                    },
                    checked = shizukuEnabled,
                    onCheckedChange = { value ->
                        onShizukuEnabledChange(value)
                        if (value && !shizukuAuthorized) onRequestShizukuPermission()
                    },
                )
            }
        }

        SectionTitle("通知")
        Card(Modifier.fillMaxWidth()) {
            Column {
                ArrowPreference(
                    title = "通知流转应用",
                    summary = if (notifyAppCount > 0) "$notifyAppCount 个应用发过通知，可逐个关闭" else "应用发过通知后会自动出现在这里",
                    onClick = { onOpen("通知流转应用") },
                )
            }
        }

        SectionTitle("验证码短信")
        Card(Modifier.fillMaxWidth()) {
            Column {
                SwitchPreference(
                    title = "自动转发验证码短信",
                    summary = if (smsForwardEnabled) {
                        "已开启 · 只转发含验证码的短信，营销和账单短信不发"
                    } else {
                        "关闭 · 开启后新到的验证码会同步到同账户设备"
                    },
                    checked = smsForwardEnabled,
                    onCheckedChange = onSmsForwardChange,
                )
                if (smsForwardEnabled) {
                    Spacer(Modifier.height(4.dp))
                    StatusLine("短信读取", if (smsReadGranted) "已给" else "未给 · 收不到任何短信")
                    StatusLine(
                        "通知类短信",
                        if (smsRestricted) "已允许 · 验证码可读" else "未允许 · 验证码读不到",
                    )
                    StatusLine("广播通道", if (smsBroadcast) "已给 · 被清理后台也能收" else "未给 · 只靠后台监听")
                    if (!smsRestricted) {
                        Text(
                            "去哪开：" + com.handemu.connect.messages.SmsAccess.restrictedPathHint(),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    ArrowPreference(
                        title = "补发最近的验证码",
                        summary = if (resendBusy) {
                            "正在扫描最近 30 分钟…"
                        } else {
                            resendText.ifBlank { "刚到的验证码没到对端？点这里按时间窗重扫一遍" }
                        },
                        onClick = {
                            if (resendBusy) return@ArrowPreference
                            resendBusy = true
                            resendText = ""
                            smsScope.launch {
                                val n = runCatching { onResendSms() }.getOrElse { -1 }
                                resendBusy = false
                                resendText = when {
                                    n == -1 -> "转发开关没开，先把上面的开关打开"
                                    n == -2 -> "未登录账户，验证码发不出去；先登录再补发"
                                    n == 0 -> "最近 30 分钟没有验证码短信"
                                    else -> "已补发 $n 条，去对端看看"
                                }
                            }
                        },
                    )
                }
            }
        }

        SectionTitle("同步密钥")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                StatusLine(
                    "加密方式",
                    if (passphraseProtected) "同步密码 · 服务端解不开"
                    else "设备间分发 · 依赖服务端转发公钥",
                )
                if (!passphraseProtected) {
                    Spacer(Modifier.height(10.dp))
                    var pass by remember { mutableStateOf("") }
                    var note by remember { mutableStateOf("") }
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = pass,
                            onValueChange = { pass = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                            visualTransformation = PasswordVisualTransformation(),
                            decorationBox = { inner ->
                                if (pass.isEmpty()) {
                                    Text(
                                        "设置同步密码（至少 6 位）",
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                                    )
                                }
                                inner()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "启用",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable {
                                    if (pass.isBlank()) return@clickable
                                    note = onSetPassphrase(pass)
                                    pass = ""
                                }
                                .padding(vertical = 2.dp),
                        )
                    }
                    if (note.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            note,
                            fontSize = 11.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "开启后新消息的密钥由这个密码派生，服务器只经手密文，也不再参与分发密钥。两台设备都要设成同一个密码，没设的那台会收不到新消息。密码从不上传，忘了就解不开。",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        }

        SectionTitle("同步状态")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                StatusLine(
                    "通道",
                    when {
                        messageState.authStale -> "凭证已作废，重新登录"
                        !messageState.loggedIn -> "未登录账户"
                        messageState.needsKey -> "等待另一台设备授权密钥"
                        else -> "${messageState.connection} · ${messageState.deviceCount} 台"
                    },
                )
                Spacer(Modifier.height(8.dp))
                StatusLine(
                    "待发送",
                    if (messageState.pending > 0) "${messageState.pending} 条未上传" else "没有积压",
                )
                Spacer(Modifier.height(8.dp))
                StatusLine(
                    "最近上传",
                    agoText(messageState.lastUploadAt) +
                        if (messageState.error.isNotBlank()) " · ${messageState.error}" else "",
                )
                Spacer(Modifier.height(8.dp))
                // 图标糊不糊，先看走的是哪条路：本机高清 288px，还是对方传过来的 192px。
                StatusLine(
                    "图标来源",
                    when {
                        iconLocal + iconTransfer == 0 -> "还没有消息"
                        iconTransfer == 0 -> "本机高清 $iconLocal 条"
                        iconLocal == 0 -> "传输图 $iconTransfer 条（本机都没装）"
                        else -> "本机高清 $iconLocal 条 · 传输图 $iconTransfer 条"
                    },
                )
                Spacer(Modifier.height(10.dp))
                // 之前漏掉的消息，靠把游标退回 0 重扫一遍补回来，不用等它自己冒出来。
                var resyncing by remember { mutableStateOf(false) }
                Text(
                    if (resyncing) "已发起，正在重拉云端消息…" else "重新拉取云端消息",
                    fontSize = 12.5.sp,
                    color = MiuixTheme.colorScheme.primary.copy(alpha = 0.9f),
                    modifier = Modifier
                        .clickable {
                            if (resyncing) return@clickable
                            resyncing = true
                            onResync()
                        }
                        .padding(vertical = 4.dp),
                )
            }
        }
    }
}

/**
 * 权限与提权：所有「要用户去系统里点一下」的东西集中在一页。
 * 主设置页只显示一行状态，缺哪项在那一行直接说，不用进来才发现。
 */
@Composable
fun PermissionPage(
    privilege: PrivilegeState,
    onDiagnoseSms: suspend () -> String = { "" },
    onProbeSms: suspend () -> com.handemu.connect.privilege.SmsProbeResult = {
        com.handemu.connect.privilege.SmsProbeResult(false, 0, 0, emptyList(), "未接入")
    },
    onRequestSmsPermission: () -> Unit = {},
    onUnlockSms: suspend () -> String = { "" },
    onRequestShizuku: () -> Unit,
    onCheckRoot: () -> Unit,
    onSelfTest: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var ignoringBattery by remember { mutableStateOf(isIgnoringBattery(ctx)) }
    var nlEnabled by remember { mutableStateOf(isNotificationListenerOn(ctx)) }
    var smsGranted by remember {
        mutableStateOf(
            ctx.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var smsRestricted by remember {
        mutableStateOf(com.handemu.connect.messages.SmsAccess.restrictedAllowed(ctx))
    }
    var overlayOn by remember { mutableStateOf(isOverlayAllowed(ctx)) }
    var notificationsOn by remember { mutableStateOf(areNotificationsOn(ctx)) }
    var diagnosing by remember { mutableStateOf(false) }
    var diagText by remember { mutableStateOf("") }
    var probing by remember { mutableStateOf(false) }
    var probeText by remember { mutableStateOf("") }
    var probeDetail by remember { mutableStateOf("") }
    var unlocking by remember { mutableStateOf(false) }
    var unlockText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    // 用户切到系统设置里点完再回来，页面不会重建，所以轻量轮询一次状态。
    LaunchedEffect(Unit) {
        while (true) {
            ignoringBattery = isIgnoringBattery(ctx)
            notificationsOn = areNotificationsOn(ctx)
            nlEnabled = isNotificationListenerOn(ctx)
            smsGranted = ctx.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
            smsRestricted = com.handemu.connect.messages.SmsAccess.restrictedAllowed(ctx)
            overlayOn = isOverlayAllowed(ctx)
            kotlinx.coroutines.delay(1500)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
    ) {
        Spacer(Modifier.height(6.dp))

        SectionTitle("系统权限")
        Card(Modifier.fillMaxWidth()) {
            Column {
                ArrowPreference(
                    title = "系统通知读取",
                    summary = if (nlEnabled) "已开启 · 通知按系统实际内容同步" else "未开启 · 微信、短信等通知进不了消息中心",
                    onClick = {
                        runCatching {
                            ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中开启通知使用权", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "短信读取权限",
                    summary = when {
                        !smsGranted -> "未允许 · 点击授权，HyperOS 才会显示「通知类短信」"
                        !smsRestricted -> "已给读取，但「通知类短信」未开 · 验证码仍读不到"
                        else -> "已允许 · 通知类短信已开，验证码可读"
                    },
                    onClick = onRequestSmsPermission,
                )
                ArrowPreference(
                    title = "通知权限",
                    summary = if (notificationsOn) "已开启 · 可收到同步提醒" else "未开启 · 点击去开启",
                    onClick = {
                        runCatching {
                            ctx.startActivity(
                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            )
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中允许通知", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "后台拉起应用",
                    summary = if (overlayOn) {
                        "已允许 · 对方点通知时能自动打开对应页面"
                    } else {
                        "未允许 · 点通知只会提示一句话，应用不会真的打开"
                    },
                    onClick = {
                        runCatching {
                            ctx.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${ctx.packageName}"),
                                )
                            )
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置里允许「显示在其他应用上层」", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "电池优化",
                    summary = if (ignoringBattery) "已加入白名单 · 后台更稳" else "未加入 · 可能被系统清理",
                    onClick = {
                        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:${ctx.packageName}"))
                        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        val opened = runCatching { ctx.startActivity(request); true }
                            .getOrElse { runCatching { ctx.startActivity(fallback); true }.getOrDefault(false) }
                        if (!opened) {
                            Toast.makeText(ctx, "请在系统设置中允许后台运行", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "后台保活",
                    summary = "前台服务运行中 · 退出界面也保持连接",
                    onClick = {
                        runCatching {
                            ctx.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.parse("package:${ctx.packageName}"))
                            )
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中允许自启动与后台运行", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }

        SectionTitle("提权（屏幕控制 / 静默操作）")
        Card(Modifier.fillMaxWidth()) {
            Column {
                BadgeLine(
                    "通道自动选择",
                    when {
                        privilege.rootAvailable && privilege.shizukuAvailable ->
                            "Root 优先，Root 不可用时自动换 Shizuku"
                        privilege.rootAvailable -> "当前走 Root"
                        privilege.shizukuAvailable -> "当前走 Shizuku（Root 可用时会自动改走 Root）"
                        else -> "两条都还没就绪，下面两条点一下"
                    },
                )
                ArrowPreference(
                    title = "Shizuku",
                    summary = when {
                        privilege.shizukuAvailable && privilege.shizukuAuthorized -> "已授权 · 点一下可实测"
                        privilege.shizukuAvailable -> "服务已连接 · 点击授权"
                        privilege.shizukuInstalled -> "已安装，服务未启动 · 点击打开"
                        else -> "未检测到 Shizuku 应用 · 点击查看"
                    },
                    onClick = onRequestShizuku,
                )
                ArrowPreference(
                    title = "Root",
                    summary = when {
                        privilege.rootAvailable -> "已拿到 su · 可直接执行"
                        privilege.rootChecked -> "未拿到 Root · ${privilege.rootDetail.ifBlank { "点击重新检测" }}"
                        else -> "未检测 · 点击检测"
                    },
                    onClick = onCheckRoot,
                )
                ArrowPreference(
                    title = "权限自检",
                    summary = when {
                        privilege.testing -> "检测中…"
                        privilege.selfTestOutput.isNotBlank() ->
                            "${privilege.active?.label ?: "通道"} · ${privilege.selfTestOutput}"
                        else -> "用当前通道执行一次 id，确认真能用"
                    },
                    onClick = onSelfTest,
                )
                ArrowPreference(
                    title = "短信通路诊断",
                    summary = if (diagnosing) "读取系统状态中…" else "列出短信相关 appop 与私有权限，判断能否直接置位",
                    onClick = {
                        if (diagnosing) return@ArrowPreference
                        diagnosing = true
                        diagText = ""
                        scope.launch {
                            diagText = runCatching { onDiagnoseSms() }
                                .getOrElse { "诊断失败：${it.message?.take(60)}" }
                            diagnosing = false
                        }
                    },
                )
                if (diagText.isNotBlank()) {
                    Text(
                        diagText,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                }
                ArrowPreference(
                    title = "一键开验证码读取",
                    summary = when {
                        unlocking -> "执行中…"
                        unlockText.isNotBlank() -> unlockText
                        else -> "用 Root 直接置位 READ_RESTRICTED_MESSAGES（通知类短信）"
                    },
                    onClick = {
                        if (unlocking) return@ArrowPreference
                        unlocking = true
                        unlockText = ""
                        scope.launch {
                            unlockText = runCatching { onUnlockSms() }
                                .getOrElse { "执行失败：${it.message?.take(60)}" }
                            unlocking = false
                        }
                    },
                )
                ArrowPreference(
                    title = "提权读取短信（探测）",
                    summary = when {
                        probing -> "查询中…"
                        probeText.isNotBlank() -> probeText
                        else -> "用提权身份查一次收件箱，看能否读到服务商验证码"
                    },
                    onClick = {
                        if (probing) return@ArrowPreference
                        probing = true
                        probeText = ""
                        probeDetail = ""
                        scope.launch {
                            val r = runCatching { onProbeSms() }.getOrElse {
                                com.handemu.connect.privilege.SmsProbeResult(
                                    false, 0, 0, emptyList(), "查询异常：${it.message?.take(60)}",
                                )
                            }
                            probeText = r.message
                            if (r.rows.isNotEmpty()) {
                                probeDetail = r.rows.take(4).joinToString("\n") { row ->
                                    "${row.address} · ${agoText(row.date)}\n" +
                                        row.body.replace("\n", " ").take(80)
                                }
                            }
                            probing = false
                        }
                    },
                )
                if (probeDetail.isNotBlank()) {
                    Text(
                        probeDetail,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.5f),
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun StatusLine(label: String, value: String) {
    Text(
        "$label · $value",
        fontSize = 13.sp,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.72f),
    )
}

private fun agoText(at: Long): String {
    if (at <= 0L) return "还没上传过"
    val diff = System.currentTimeMillis() - at
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3_600_000 -> "${diff / 60_000} 分钟前"
        diff < 86_400_000 -> "${diff / 3_600_000} 小时前"
        else -> "${diff / 86_400_000} 天前"
    }
}

private fun isOverlayAllowed(ctx: Context): Boolean =
    runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)

private fun isIgnoringBattery(ctx: Context): Boolean = runCatching {
    (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
        .isIgnoringBatteryOptimizations(ctx.packageName)
}.getOrDefault(false)

private fun isNotificationListenerOn(ctx: Context): Boolean = runCatching {
    androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
}.getOrDefault(false)

private fun areNotificationsOn(ctx: Context): Boolean = runCatching {
    androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
}.getOrDefault(true)

@Composable
private fun BadgeLine(title: String, detail: String) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            title,
            fontSize = 15.sp,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            detail,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
        )
    }
}
