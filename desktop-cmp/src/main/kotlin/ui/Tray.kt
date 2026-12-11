package ui

import java.awt.Color
import java.awt.Graphics2D
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * 托盘与开机自启。
 *
 * 桌面端要能「关掉窗口还在跑」：手机想连的时候电脑得在听，否则远端永远看到一个离线设备。
 * 所以关窗只隐藏，真正退出走托盘菜单。
 */
object TraySupport {

    /** Windows 用注册表 Run 键，Linux 用 XDG autostart，都不需要管理员权限。 */
    const val APP_KEY = "DemuConnect"

    /** 气球被点时要做什么；Windows 上托盘气球就是通知中心里的那条。 */
    @Volatile
    private var balloonAction: (() -> Unit)? = null

    /**
     * 弹一条系统通知。Windows 10/11 会进通知中心，点一下回到 [onClick]。
     * 没有托盘（headless / 无桌面环境）就安静地什么都不做。
     */
    fun balloon(icon: TrayIcon?, title: String, body: String, onClick: () -> Unit) {
        icon ?: return
        balloonAction = onClick
        runCatching { icon.displayMessage(title, body, TrayIcon.MessageType.NONE) }
    }

    fun install(onShow: () -> Unit, onExit: () -> Unit): TrayIcon? = runCatching {
        if (!SystemTray.isSupported()) return null
        val tray = SystemTray.getSystemTray()
        val icon = TrayIcon(appIcon(), "Demu 互联", PopupMenu().apply {
            add(MenuItem("打开主界面").apply { addActionListener { onShow() } })
            addSeparator()
            add(MenuItem("退出").apply { addActionListener { onExit() } })
        })
        icon.isImageAutoSize = true
        // 点气泡和点图标都会走到这里；有未读通知时优先执行通知动作。
        icon.addActionListener {
            val action = balloonAction
            balloonAction = null
            if (action != null) action() else onShow()
        }
        tray.add(icon)
        icon
    }.getOrNull()

    fun remove(icon: TrayIcon?) {
        if (icon == null) return
        runCatching { SystemTray.getSystemTray().remove(icon) }
    }

    /** 优先用 App 的定稿图标，找不到就画一个同色系的兜底。 */
    private fun appIcon(): BufferedImage {
        candidates().forEach { file ->
            runCatching {
                if (file.isFile) ImageIO.read(file)?.let { return it }
            }
        }
        return runCatching {
            val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
            val g: Graphics2D = image.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(0x34, 0x7A, 0xFF)
            g.fillOval(2, 2, 60, 60)
            g.color = Color.WHITE
            g.stroke = java.awt.BasicStroke(5f)
            g.drawArc(16, 20, 32, 24, 120, 150)
            g.drawArc(20, 24, 24, 16, -60, 150)
            g.dispose()
            image
        }.getOrElse { BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB) }
    }

    private fun candidates(): List<File> {
        val list = mutableListOf<File>()
        System.getenv("DEMU_ICON")?.let { list += File(it) }
        list += File("resources/common/app-icon.png")
        list += File("desktop-cmp/resources/common/app-icon.png")
        // jpackage 装完之后，资源在 app 目录（resources 根）旁边
        val appPath = System.getProperty("jpackage.app-path")
        if (appPath != null) {
            val dir = File(appPath).parentFile
            list += File(dir, "app-icon.png")
            list += File(dir, "resources/app-icon.png")
        }
        return list
    }
}

object Startup {

    fun isEnabled(): Boolean = when {
        isWindows() -> runCatching {
            val process = ProcessBuilder(
                "reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", TraySupport.APP_KEY,
            ).redirectErrorStream(true).start()
            process.waitFor() == 0
        }.getOrDefault(false)
        else -> desktopFile().isFile
    }

    fun set(enabled: Boolean): Boolean = when {
        isWindows() -> if (enabled) enableWindows() else disableWindows()
        else -> if (enabled) enableLinux() else runCatching { desktopFile().delete() }.isSuccess
    }

    private fun command(): String {
        val handle = ProcessHandle.current()
        val commandLine = handle.info().commandLine().orElse("")
        // jpackage 安装后直接是 exe；开发态是 java -cp ...，直接照搬整条命令行也能用。
        return commandLine.ifBlank {
            handle.info().command().orElse("")
        }
    }

    private fun enableWindows(): Boolean = runCatching {
        val process = ProcessBuilder(
            "reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
            "/v", TraySupport.APP_KEY, "/t", "REG_SZ", "/d", command(), "/f",
        ).redirectErrorStream(true).start()
        process.waitFor() == 0
    }.getOrDefault(false)

    private fun disableWindows(): Boolean = runCatching {
        val process = ProcessBuilder(
            "reg", "delete", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
            "/v", TraySupport.APP_KEY, "/f",
        ).redirectErrorStream(true).start()
        process.waitFor() == 0
    }.getOrDefault(false)

    private fun desktopFile(): File = File(
        System.getProperty("user.home"),
        ".config/autostart/demu-connect.desktop",
    )

    private fun enableLinux(): Boolean = runCatching {
        val file = desktopFile()
        file.parentFile?.mkdirs()
        file.writeText(
            """
            [Desktop Entry]
            Type=Application
            Name=Demu 互联
            Comment=手机与电脑互联
            Exec=${command().replace("\"", "")}
            Terminal=false
            X-GNOME-Autostart-enabled=true
            """.trimIndent(),
        )
        true
    }.getOrDefault(false)

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")
}