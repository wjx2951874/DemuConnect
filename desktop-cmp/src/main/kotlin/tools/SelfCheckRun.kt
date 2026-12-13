package tools

import core.Account
import core.CheckLevel
import core.Engine
import core.SelfCheck
import core.Store

/**
 * 命令行版通道自检：和界面里那个「自检」页跑的是同一套逻辑，
 * 方便在没有图形界面的机器上一眼看结果（也用于回归验证）。
 *
 * 用法：DEMU_E2E_USER=xxx DEMU_E2E_PASS=yyy gradle selfcheck
 */
fun main() {
    val user = System.getenv("DEMU_E2E_USER").orEmpty()
    val pass = System.getenv("DEMU_E2E_PASS").orEmpty()

    val store = Store()
    val account = Account(store) {}
    if (user.isNotBlank() && pass.isNotBlank()) {
        if (!account.login(user, pass) && account.loggedIn) {
            println("登录接口暂不可用，沿用本地登录态")
        }
    }

    val engine = Engine(store) {}
    engine.start()
    Thread.sleep(2_500)

    println("通道自检")
    println("─".repeat(64))
    var passCount = 0
    var failCount = 0
    SelfCheck.run(engine, account) { item ->
        val tag = when (item.level) {
            CheckLevel.PASS -> "✓"
            CheckLevel.WARN -> "!"
            CheckLevel.FAIL -> "✗"
            CheckLevel.SKIP -> "–"
        }
        if (item.level == CheckLevel.PASS) passCount++
        if (item.level == CheckLevel.FAIL) failCount++
        val cost = if (item.ms > 0) " (${item.ms}ms)" else ""
        println("$tag ${item.name}$cost")
        println("    ${item.detail}")
    }
    println("─".repeat(64))
    println("$passCount 项通过 · $failCount 项失败")
    engine.stop()
    kotlin.system.exitProcess(0)
}
