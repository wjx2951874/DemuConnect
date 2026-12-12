package com.handemu.connect.messages

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import com.handemu.connect.DLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 判断一条短信是不是验证码类，转发前用它过滤营销、账单、快递短信。 */
internal object SmsCode {
    private val digits = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")
    private val words = listOf(
        "验证码", "校验码", "动态码", "确认码", "激活码", "动态密码", "code", "OTP",
    )

    fun looksLikeCode(body: String): Boolean {
        if (body.isBlank()) return false
        if (!digits.containsMatchIn(body)) return false
        return words.any { body.contains(it, ignoreCase = true) }
    }
}

/**
 * 验证码短信转发。
 *
 * 监听 provider 的变化事件，只有真的来了新短信才查一次「_id 比上次大」的那几条：
 * 不轮询、不常驻读库、不把历史短信补发出去。只有同时含验证码关键词和数字才转发，
 * 营销短信、账单短信不进消息中心。
 *
 * 前提是 READ_SMS 已授予，且 HyperOS 的「通知类短信」开关（appop
 * READ_RESTRICTED_MESSAGES）已打开，否则 provider 只回点对点短信。
 */
class SmsInboxWatcher(
    private val context: Context,
    private val onCode: (address: String, body: String, date: Long) -> Unit,
) {
    private data class InboxRow(val id: Long, val address: String, val body: String, val date: Long)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observer: ContentObserver? = null
    private var sweeper: kotlinx.coroutines.Job? = null

    val enabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        if (value) start() else stop()
    }

    fun start() {
        if (!enabled || observer != null) return
        scope.launch {
            // 第一次开启只记住当前最大 id，避免把库里历史短信一次性全转发出去。
            if (prefs.getLong(KEY_LAST_ID, 0L) == 0L) {
                val top = maxId()
                if (top > 0) {
                    prefs.edit().putLong(KEY_LAST_ID, top).apply()
                    return@launch
                }
            }
            // 不是首次：说明上次退出到这次启动之间进来过短信，补一次，把漏掉的验证码发出去。
            drain()
        }
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                scope.launch { drain() }
            }
        }
        // 只靠 provider 的变化回调不够：小米上非默认短信应用经常收不到 onChange
        // （也不一定每次都能拿到 SMS_RECEIVED 广播），验证码就这么被吞掉了。
        // 这里加一条兜底轮询：只要开关开着、进程活着，20 秒扫一次库。
        // 扫的是「_id 比上次大」的行，扫到过就推进游标，不会重复上报。
        if (sweeper == null) {
            sweeper = scope.launch {
                while (isActive) {
                    delay(SWEEP_INTERVAL_MS)
                    if (enabled) drain()
                }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                Telephony.Sms.Inbox.CONTENT_URI,
                true,
                obs,
            )
        }.onSuccess {
            observer = obs
            DLog.i(context, "sms watcher started")
        }.onFailure {
            DLog.i(context, "sms watcher register failed: ${it.message}")
        }
    }

    fun stop() {
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
        sweeper?.cancel()
        sweeper = null
    }

    /**
     * 把最近一段时间里的验证码重新上报一遍。
     *
     * 用途是「以前漏了、现在补上」：不受 [_lastId] 限制，按时间窗直接翻库。
     * 去重交给 MessageCenter 的事件 id（号码 + 分钟 + 正文）。
     */
    suspend fun resendRecent(withinMinutes: Long = 30): Int {
        val since = System.currentTimeMillis() - withinMinutes * 60_000L
        val rows = queryRows("${Telephony.Sms.DATE} >= ?", arrayOf(since.toString()))
            .filter { SmsCode.looksLikeCode(it.body) }
        rows.forEach { onCode(it.address, it.body, it.date) }
        if (rows.isNotEmpty()) {
            prefs.edit().putLong(KEY_LAST_ID, maxId()).apply()
        }
        return rows.size
    }

    /** 自检用：当前游标，0 表示还没建立过。 */
    val lastId: Long get() = prefs.getLong(KEY_LAST_ID, 0L)

    /**
     * 广播送来的新短信。广播比 observer 及时，但两条路都会到达，
     * 去重交给 MessageCenter 的事件 id（按分钟 + 正文归并）。
     */
    fun onBroadcastSms(address: String, body: String, at: Long) {
        if (!enabled) return
        if (!SmsCode.looksLikeCode(body)) return
        onCode(address, body, at)
    }

    /** 外部（广播、回到前台）要求补一次：把 provider 里比 last_id 新的都翻一遍。 */
    fun kick() {
        if (!enabled) return
        scope.launch { drain() }
    }

    private fun maxId(): Long = runCatching {
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            "${Telephony.Sms._ID} DESC",
        )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)

    private fun drain() {
        val last = prefs.getLong(KEY_LAST_ID, 0L)
        val rows = queryRows("${Telephony.Sms._ID} > ?", arrayOf(last.toString()))
        if (rows.isEmpty()) return
        var newest = last
        rows.forEach { row ->
            if (row.id > newest) newest = row.id
            if (SmsCode.looksLikeCode(row.body)) {
                onCode(row.address, row.body, row.date)
            }
        }
        if (newest > last) prefs.edit().putLong(KEY_LAST_ID, newest).apply()
    }

    private fun queryRows(selection: String?, args: Array<String>?): List<InboxRow> =
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                ),
                selection,
                args,
                "${Telephony.Sms._ID} ASC",
            )?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add(
                            InboxRow(
                                id = c.getLong(0),
                                address = c.getString(1).orEmpty(),
                                body = c.getString(2).orEmpty(),
                                date = c.getLong(3),
                            ),
                        )
                    }
                }
            }.orEmpty()
        }.getOrElse {
            // 没授权时每次变化都会抛 SecurityException，记一行就够，别刷日志。
            DLog.i(context, "sms query failed: ${it.message}")
            emptyList()
        }

    private companion object {
        const val PREFS = "demu_sms_forward"
        const val KEY_ENABLED = "enabled"
        const val KEY_LAST_ID = "last_id"
        const val SWEEP_INTERVAL_MS = 20_000L
    }
}
