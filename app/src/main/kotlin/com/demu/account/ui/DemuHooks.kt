package com.demu.account.ui

/**
 * 库内可注入的宿主钩子：默认空实现，宿主接入时按需赋值。
 * - [toast]：轻提示（成功/失败短句）；
 * - [nowMillis]：当前时间毫秒，默认系统时钟。
 */
object DemuHooks {
    var toast: (String) -> Unit = {}
    var nowMillis: () -> Long = { System.currentTimeMillis() }
}
