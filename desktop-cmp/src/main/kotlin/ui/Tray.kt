package ui

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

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
        useSystemMenuDefaults()
        val tray = SystemTray.getSystemTray()
        val icon = TrayIcon(appIcon(), "Demu 互联")
        icon.isImageAutoSize = true
        // 右键弹菜单、左键回主界面；AWT 原生 PopupMenu 在 Windows 高缩放下
        // 经常只画出一个空框，这里换成 Swing 菜单，字体也自己指定，中文才稳。
        icon.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                    val at = MouseInfo.getPointerInfo()?.location ?: return
                    SwingUtilities.invokeLater { popup(at, onShow, onExit) }
                }
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && !e.isPopupTrigger) onShow()
            }
        })
        // 点气泡和双击图标都会走到这里；有未读通知时优先执行通知动作。
        icon.addActionListener {
            val action = balloonAction
            balloonAction = null
            if (action != null) action() else onShow()
        }
        tray.add(icon)
        icon
    }.getOrNull()

    /**
     * 托盘菜单用的字体。Windows 上 AWT/Swing 默认字体不一定带中文字形，
     * 显式挑一个系统中文字体，找不到再退回逻辑字体。
     */
    private fun uiFont(size: Int = 13): Font {
        val families = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        }.getOrDefault(emptySet())
        val name = listOf(
            "Microsoft YaHei UI",
            "Microsoft YaHei",
            "PingFang SC",
            "Noto Sans CJK SC",
            "Source Han Sans SC",
            "WenQuanYi Micro Hei",
        ).firstOrNull { it in families } ?: Font.DIALOG
        return Font(name, Font.PLAIN, size)
    }

    /** 让 Swing 菜单用系统外观，并把等宽/菜单字体换成中文字体。 */
    private fun useSystemMenuDefaults() {
        runCatching {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        }
        val font = uiFont()
        listOf(
            "MenuItem.font", "Menu.font", "PopupMenu.font",
            "Label.font", "ToolTip.font", "OptionPane.messageFont",
        ).forEach { UIManager.put(it, font) }
    }

    private fun menuItem(text: String, action: () -> Unit): JMenuItem = JMenuItem(text).apply {
        font = uiFont()
        border = EmptyBorder(7, 16, 7, 16)
        addActionListener { action() }
    }

    /**
     * 在鼠标位置弹菜单。JPopupMenu 需要一个 invoker，托盘图标不是 Component，
     * 用一个零尺寸窗口顶上，菜单一关就销毁。
     */
    private fun popup(at: Point, onShow: () -> Unit, onExit: () -> Unit) {
        runCatching {
            val menu = JPopupMenu().apply {
                isLightWeightPopupEnabled = false
                font = uiFont()
                add(menuItem("打开主界面") { onShow() })
                addSeparator()
                add(menuItem("退出 Demu 互联") { onExit() })
            }
            val host = JWindow()
            host.setLocation(at)
            host.setSize(0, 0)
            host.isVisible = true
            menu.addPopupMenuListener(object : PopupMenuListener {
                override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                    SwingUtilities.invokeLater { host.dispose() }
                }

                override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {}
                override fun popupMenuCanceled(e: PopupMenuEvent) {
                    SwingUtilities.invokeLater { host.dispose() }
                }
            })
            menu.show(host, 0, 0)
        }
    }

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