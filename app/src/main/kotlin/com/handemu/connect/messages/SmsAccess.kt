package com.handemu.connect.messages

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process

/**
 * 验证码能不能读到，用系统自己的判断回答，不靠「已授权」这种假象。
 *
 * 关键点是 [restrictedAllowed]：`READ_RESTRICTED_MESSAGES` 这个 appop 不置位时，
 * provider 和广播都会静默少掉验证码类短信，权限页却照样显示「已允许」。
 */
object SmsAccess {
    private const val OP_RESTRICTED = "READ_RESTRICTED_MESSAGES"

    fun readSmsGranted(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun receiveSmsGranted(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * 「通知类短信」的开关状态。Android 官方文档说明 unsafeCheckOp 就是给 UI 展示 op 状态用的，
     * 任何应用都能查自己的 op，不需要特权。
     *
     * MODE_DEFAULT 不能当作已允许：它表示“跟随权限”，而这个 op 恰恰是权限之外的额外闸门。
     */
    fun restrictedAllowed(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = manager.unsafeCheckOpNoThrow(OP_RESTRICTED, Process.myUid(), context.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** 各家用不同的系统应用管这个开关，路径不一样，按品牌给，别让用户自己找。 */
    fun restrictedPathHint(): String {
        val id = (Build.BRAND + Build.MANUFACTURER).lowercase()
        return when {
            id.contains("xiaomi") || id.contains("redmi") || id.contains("poco") ->
                "设置 → 应用设置 → 应用管理 → Demu 互联 → 权限 → 短信 → 通知类短信 → 始终允许"
            id.contains("huawei") || id.contains("honor") ->
                "信息 → 更多 → 设置 → 关闭「验证码安全保护」"
            id.contains("vivo") || id.contains("iqoo") ->
                "i管家 → 应用管理 → 权限管理 → Demu 互联 → 短信 → 通知类短信"
            id.contains("oppo") || id.contains("realme") || id.contains("oneplus") ->
                "手机管家 → 权限隐私 → 应用权限 → Demu 互联 → 短信 → 通知类短信"
            else ->
                "系统设置 → 应用权限 → Demu 互联 → 短信 → 允许「通知类短信」"
        }
    }
}
