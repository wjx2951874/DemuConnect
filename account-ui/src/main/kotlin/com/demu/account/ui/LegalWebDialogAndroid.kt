package com.demu.account.ui

import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 协议 / 隐私政策弹窗（Android 实现：WebView 内嵌，跟随 Miuix 深浅色）。
 *
 * 为什么要独立成文件：网页端（wasmJs）直接复用 android/app 下的共享 UI 源码，
 * 而 WebView / LocalContext / AndroidView 在 wasm 目标下不存在，之前就把整个 web 构建卡死。
 * 网页端有一份同签名的 `LegalDocDialog`（webapp/composeApp/src/wasmJsMain），打开新标签页即可。
 */
@Composable
internal fun LegalDocDialog(doc: LegalDoc?, onDismiss: () -> Unit, onAgree: () -> Unit = {}) {
    if (doc == null) return
    val context = LocalContext.current
    // WebView 与弹窗卡片共用 Miuix 官方背景 / 前景色，避免深色模式下出现黑底突兀感。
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
            // 协议正文整体放大一档，避免内嵌 WebView 字号偏小
            settings.textZoom = 120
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
    // 登录页本身处于独立 Dialog 窗口内，Miuix OverlayDialog 依赖外层 Scaffold 的 overlay 宿主，
    // 在这一层挂不上宿主会不显示；这里自己开系统窗口（同 DemuSheetDialog / WindowConfirmDialog），
    // 卡片仍走 Miuix 官方背景与圆角，保持 MX 观感。
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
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
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = DialogDefaults.MaxWidth)
                    .padding(12.dp)
                    .heightIn(max = 620.dp)
                    .clip(RoundedCornerShape(DialogDefaults.CornerRadius))
                    .background(cardBg)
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
                        text = doc.title,
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        color = DialogDefaults.titleColor(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    AndroidView(
                        factory = { webView },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp)
                            .clip(RoundedCornerShape(14.dp)),
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = onDismiss,
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("我知道了")
                    }
                }
            }
        }
    }
}