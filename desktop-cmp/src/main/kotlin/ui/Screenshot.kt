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
        runCatching {
            val size = Toolkit.getDefaultToolkit().screenSize
            val img = Robot().createScreenCapture(Rectangle(size))
            ImageIO.write(img, "png", File(out))
            println("SHOT_SAVED $out ${img.width}x${img.height}")
        }.onFailure { println("SHOT_FAILED ${it.message}") }
        Runtime.getRuntime().halt(0)
    }
}