package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.window.MiuixWindow
import top.yukonga.miuix.kmp.window.MiuixWindowProperties

fun main() {
    maybeScreenshotAndExit()
    runApp()
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runApp() = application {
    val state = rememberWindowState(
        size = DpSize(1080.dp, 720.dp),
        position = WindowPosition.Aligned(Alignment.Center),
    )
    val ui = remember { AppUiState() }.also {
        System.getenv("DEMU_SHOT_PAGE")?.toIntOrNull()?.let { p -> it.page = p }
        if (System.getenv("DEMU_SHOT_PAIR") == "1") {
            it.pairCode = "394 817"
            it.pairPeerName = "小米 15"
            it.pairing = true
        }
    }

    MiuixWindow(
        state = state,
        onCloseRequest = ::exitApplication,
        title = "Demu 互联",
        // 静态玻璃：Windows 11 走 Mica/Acrylic 系统材质，不做逐帧模糊，避免持续占用 CPU
        properties = MiuixWindowProperties.default(
            minSize = DpSize(880.dp, 560.dp),
            backgroundType = when {
                top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType.Acrylic.isSupported() ->
                    top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType.Acrylic
                top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType.Mica.isSupported() ->
                    top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType.Mica
                else -> top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType.None
            },
        ),
    ) {
        MiuixTheme(colors = lightColorScheme()) {
            androidx.compose.foundation.layout.Box(
                modifier = Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface),
            ) {
                App(ui)
            }
        }
    }
}