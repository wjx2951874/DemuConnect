package ui

import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.io.File
import javax.imageio.ImageIO
import kotlin.concurrent.thread

/**
 * 仅用于无显示器环境（xvfb）下的界面验收：设置 DEMU_SHOT=/path/out.png 后
 * 启动若干秒截取整屏并退出，方便 CI 与本地回归时比对界面。
 * 正常运行时该函数立即返回，不影响任何行为。
 */
fun maybeScreenshotAndExit() {
    val out = System.getenv("DEMU_SHOT") ?: return
    val delayMs = System.getenv("DEMU_SHOT_DELAY")?.toLongOrNull() ?: 6000L
    thread(isDaemon = true, name = "demu-shot") {
        Thread.sleep(delayMs)
        // 截图前先摆好要拍的东西（比如把托盘右键菜单弹出来）。
        runCatching { preShot?.invoke() }
        if (preShot != null) Thread.sleep(1200)
        runCatching {
            val size = Toolkit.getDefaultToolkit().screenSize
            val img = Robot().createScreenCapture(Rectangle(size))
            ImageIO.write(img, "png", File(out))
            println("SHOT_SAVED $out ${img.width}x${img.height}")
        }.onFailure { println("SHOT_FAILED ${it.message}") }
        Runtime.getRuntime().halt(0)
    }
}

/**
 * 截图前要做的动作。托盘菜单这类"必须交互才出现"的界面靠它在无人值守时摆出来，
 * 否则 Windows 上的中文菜单永远是没被验证过的状态。
 */
@Volatile
var preShot: (() -> Unit)? = null