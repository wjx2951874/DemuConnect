package com.handemu.connect.privilege

import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.provider.Telephony
import java.io.File

/**
 * 验证码短信探测。
 *
 * 两条路线，优先级不同：
 * 1. Root 直读 `/data/data/com.android.providers.telephony/databases/mmssms.db`，
 *    绕开 SMS provider 里那层「通知类短信不给第三方看」的过滤。这是唯一不受 ROM
 *    过滤影响的方式，所以必须连 `-wal` / `-shm` 一起复制：新到的短信常还在 WAL 里
 *    没合并进主库，只拷主库会读不到最新的验证码。
 * 2. 拿不到 Root 时才退回 `content query`，它走 provider，能被过滤，结果只作参照。
 *
 * 只做一次性查询：副本读完立即删除，不建库、不常驻、不上传。
 */
data class SmsProbeRow(
    val address: String,
    val body: String,
    val date: Long,
)

data class SmsProbeResult(
    val ok: Boolean,
    val scanned: Int,
    val codeCount: Int,
    val rows: List<SmsProbeRow>,
    val message: String,
)

object SmsProbe {
    private val codePattern = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")
    private val codeWords = listOf("验证码", "校验码", "动态码", "确认码", "激活码", "code", "OTP")

    /**
     * SMS 库的常见落点。Android 10 起 telephony provider 的库搬到 user_de（设备加密存储），
     * 老路径 `/data/data/...` 在新系统上根本不存在，所以必须逐条试，再兜底 find。
     */
    private val dbCandidates = listOf(
        "/data/user_de/0/com.android.providers.telephony/databases/mmssms.db",
        "/data/data/com.android.providers.telephony/databases/mmssms.db",
        "/data/user/0/com.android.providers.telephony/databases/mmssms.db",
    )

    /** 复制失败的原因，仅在本次调用内用于提示，不缓存、不上报。 */
    @Volatile
    private var lastDirectError: String = ""

    suspend fun run(context: Context, privilege: PrivilegeManager, limit: Int = 20): SmsProbeResult {
        // 先问清楚这次到底以谁的身份在跑，否则「读到 4 条」无法归因。
        val identity = privilege.exec("id", 8_000, preferRoot = true)
        val who = identity.channel?.label ?: "无通道"
        val asRoot = identity.ok && identity.output.contains("uid=0")

        if (asRoot) {
            val direct = directRead(context, privilege, limit)
            if (direct != null) {
                return direct.copy(message = "[$who 直读库] ${direct.message}")
            }
        }

        // 路线二：应用自己拿着 READ_SMS 去问 provider。小米勾上「通知类短信」后，
        // provider 才会把验证码类短信返回给这个 uid，所以这条路和 SmsForwarder 同源。
        val viaApp = appRead(context, limit)
        if (viaApp != null) {
            val gp = if (hasSmsPermission(context)) "已给" else "系统谎报表已给"
            return viaApp.copy(message = "[应用短信权限$gp] ${viaApp.message}")
        }

        val viaProvider = providerRead(privilege, limit)
        val hint = when {
            !asRoot -> "[$who 非 root] "
            else -> "[$who 直读库失败：${lastDirectError.ifBlank { "无输出" }}] "
        }
        return viaProvider.copy(message = hint + viaProvider.message)
    }

    private fun hasSmsPermission(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * 应用自身权限读 provider。
     *
     * 小米对短信权限的 `checkSelfPermission` 会误报 true，所以不做前置判断：直接读，
     * 真没授权时抛 SecurityException，返回 null 让调用方退回 shell 通道。
     */
    private fun appRead(context: Context, limit: Int): SmsProbeResult? = runCatching {
        val cursor = context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            null,
            null,
            "${Telephony.Sms.DATE} DESC",
        ) ?: return@runCatching null
        cursor.use { c ->
            val rows = mutableListOf<SmsProbeRow>()
            while (c.moveToNext() && rows.size < limit) {
                rows += SmsProbeRow(
                    address = c.getString(0).orEmpty(),
                    body = c.getString(1).orEmpty(),
                    date = c.getLong(2),
                )
            }
            val codes = rows.count { it.hasCode() }
            SmsProbeResult(
                ok = true,
                scanned = rows.size,
                codeCount = codes,
                rows = rows,
                message = if (codes > 0) {
                    "读到 ${rows.size} 条，其中 $codes 条像验证码"
                } else {
                    "读到 ${rows.size} 条，但没有验证码类短信"
                },
            )
        }
    }.getOrNull()

    /**
     * Root 直读：把 db + wal + shm 复制到应用私有目录，用 SQLite 打开。
     * 必须复制到私有目录——`/data/local/tmp` 第三方应用进不去。
     */
    private suspend fun directRead(
        context: Context,
        privilege: PrivilegeManager,
        limit: Int,
    ): SmsProbeResult? {
        val dir = context.filesDir
        val base = File(dir, "probe_mmssms.db")
        val wal = File(dir, "probe_mmssms.db-wal")
        val shm = File(dir, "probe_mmssms.db-shm")
        listOf(base, wal, shm).forEach { runCatching { if (it.exists()) it.delete() } }

        // 先定位：候选路径逐个试，都不在再用 find 兜底。路径写死过一次，教训。
        val locate = privilege.exec(
            "for p in ${dbCandidates.joinToString(" ")}; do [ -f \"\$p\" ] && echo \"FOUND \$p\"; done; " +
                "find /data/user_de /data/data -maxdepth 5 -name 'mmssms.db' 2>/dev/null | head -5",
            25_000,
            preferRoot = true,
        )
        val sources = locate.output.lineSequence()
            .map { it.removePrefix("FOUND ").trim() }
            .filter { it.startsWith("/") && it.endsWith("mmssms.db") }
            .distinct()
            .toList()

        var copiedOutput = ""
        var copiedFrom = ""
        for (src in sources) {
            val script = buildString {
                append("cp -f '$src' '${base.absolutePath}'")
                append("; [ -f '$src-wal' ] && cp -f '$src-wal' '${wal.absolutePath}'")
                append("; [ -f '$src-shm' ] && cp -f '$src-shm' '${shm.absolutePath}'")
                append("; chmod 666 '${base.absolutePath}'")
                append("; [ -f '${wal.absolutePath}' ] && chmod 666 '${wal.absolutePath}'")
                append("; [ -f '${shm.absolutePath}' ] && chmod 666 '${shm.absolutePath}'")
                append("; ls -l '${base.absolutePath}'")
            }
            val r = privilege.exec(script, 25_000, preferRoot = true)
            copiedOutput = r.output.trim()
            if (base.exists() && base.length() > 0L) {
                copiedFrom = src
                break
            }
        }

        try {
            if (!base.exists() || base.length() <= 0L) {
                lastDirectError = when {
                    sources.isEmpty() ->
                        "没找到 mmssms.db（root 可进 /data，但库里没有这个文件）"
                    else -> copiedOutput.replace("\n", " ").take(120)
                }
                return null
            }
            val snapshot = runCatching { readSnapshot(base, limit) }.getOrElse {
                lastDirectError = "打开副本失败：${it.message?.take(80)}"
                null
            } ?: return null
            val (all, inbox, rows) = snapshot
            val codes = rows.count { it.hasCode() }
            val where = if (copiedFrom.contains("/user_de/")) "user_de" else "data"
            val message = if (codes > 0) {
                "库内 $all 条、收件 $inbox 条（$where）；最近 ${rows.size} 条里 $codes 条像验证码"
            } else {
                "库内 $all 条、收件 $inbox 条（$where）；最近 ${rows.size} 条里没有验证码类"
            }
            return SmsProbeResult(
                ok = true,
                scanned = rows.size,
                codeCount = codes,
                rows = rows,
                message = message,
            )
        } finally {
            listOf(base, wal, shm).forEach { runCatching { if (it.exists()) it.delete() } }
        }
    }

    private fun readSnapshot(file: File, limit: Int): Triple<Int, Int, List<SmsProbeRow>> {
        // 副本在自己目录里：优先可写打开，让 SQLite 能把 WAL 里未合并的事务套上去。
        val db = runCatching {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        }.getOrElse {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        }
        db.use { d ->
            val all = d.rawQuery("select count(*) from sms", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val inbox = d.rawQuery("select count(*) from sms where type = 1", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val rows = mutableListOf<SmsProbeRow>()
            d.rawQuery(
                "select address, body, date from sms where type = 1 order by date desc limit $limit",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    rows += SmsProbeRow(
                        address = c.getString(0).orEmpty(),
                        body = c.getString(1).orEmpty(),
                        date = c.getLong(2),
                    )
                }
            }
            return Triple(all, inbox, rows)
        }
    }

    /**
     * provider 兜底：`content query` 是 shell 自带命令，不需要额外二进制。
     * 这条路经过 SMS provider，验证码类短信可能被 ROM 过滤。
     */
    private suspend fun providerRead(privilege: PrivilegeManager, limit: Int): SmsProbeResult {
        val base = "content query --uri content://sms/inbox " +
            "--projection _id:address:body:date"
        val attempts = listOf(
            "$base | tail -n $limit",
            "$base --user 0 | tail -n $limit",
        )
        var lastOutput = ""
        for (cmd in attempts) {
            val result = privilege.exec(cmd, 8_000, preferRoot = true)
            lastOutput = result.output
            val rows = parse(result.output)
            if (rows.isNotEmpty()) {
                val codes = rows.count { it.hasCode() }
                return SmsProbeResult(
                    ok = true,
                    scanned = rows.size,
                    codeCount = codes,
                    rows = rows,
                    message = if (codes > 0) {
                        "读到 ${rows.size} 条，其中 $codes 条像验证码"
                    } else {
                        "读到 ${rows.size} 条，但没有验证码类短信"
                    },
                )
            }
        }
        return SmsProbeResult(
            ok = false,
            scanned = 0,
            codeCount = 0,
            rows = emptyList(),
            message = when {
                lastOutput.isBlank() -> "命令没有输出，提权通道可能没就绪"
                lastOutput.contains("Permission", true) ||
                    lastOutput.contains("denied", true) -> "提权身份也被拒绝读取短信库"
                else -> lastOutput.trim().take(120)
            },
        )
    }

    /** 短信通路诊断：把界面里看不到的东西读出来，并标明每条命令是谁跑的。 */
    suspend fun diagnose(privilege: PrivilegeManager, pkg: String): String {
        val cmds = listOf(
            "id",
            "find /data/user_de /data/data -maxdepth 5 -name 'mmssms.db' 2>/dev/null | head -5",
            "for p in ${dbCandidates.joinToString(" ")}; do echo \"-- \$p\"; " +
                "ls -l \"\$p\"* 2>/dev/null || echo '(无)'; done",
            "cmd appops get $pkg 2>&1 | grep -iE 'sms|notice|message|restricted' | head -20",
            "dumpsys package $pkg 2>&1 | grep -iE 'READ_SMS|RESTRICTED' | head -10",
        )
        val out = StringBuilder()
        for (cmd in cmds) {
            val r = privilege.exec(cmd, 15_000, preferRoot = true)
            val tag = r.channel?.label ?: "无通道"
            val body = r.output.trim().ifBlank { "(无输出)" }
            out.append("[$tag] $ ").append(cmd.substringBefore(" 2>&1")).append('\n')
            out.append(body.take(700)).append("\n\n")
        }
        return out.toString().trim()
    }

    /**
     * 一键开闸：直接授 READ_SMS，并把「通知类短信」对应的 appop 置 allow。
     *
     * HyperOS 把通知类短信做成了独立的 `READ_RESTRICTED_MESSAGES`，设置界面里翻不到，
     * 但有 root 就能用 appops 直接置位，省得在系统设置里找入口。
     */
    suspend fun unlock(context: Context, privilege: PrivilegeManager): String {
        val pkg = context.packageName
        val cmd = "pm grant $pkg android.permission.READ_SMS; " +
            "cmd appops set $pkg READ_SMS allow; " +
            "cmd appops set $pkg READ_RESTRICTED_MESSAGES allow; " +
            "cmd appops get $pkg 2>&1 | grep -iE 'read_sms|restricted' | head -4"
        val r = privilege.exec(cmd, 20_000, preferRoot = true)
        val tag = r.channel?.label ?: "无通道"
        val body = r.output.trim().ifBlank { "(无输出)" }.replace("\n", "；")
        return "[$tag] $body".take(300)
    }

    private fun SmsProbeRow.hasCode(): Boolean {
        if (!codePattern.containsMatchIn(body)) return false
        return codeWords.any { body.contains(it, ignoreCase = true) }
    }

    /**
     * `content query` 的输出形如：
     * Row: 0 _id=123, address=10086, body=【xx】验证码 123456，5 分钟内有效, date=1765000000000
     * body 里可能有逗号，所以按 ` 键=` 切分而不是按逗号。
     */
    private fun parse(output: String): List<SmsProbeRow> {
        val rows = mutableListOf<SmsProbeRow>()
        output.lineSequence().forEach { line ->
            if (!line.startsWith("Row:")) return@forEach
            val fields = splitFields(line)
            val body = fields["body"] ?: return@forEach
            if (body.isBlank()) return@forEach
            rows += SmsProbeRow(
                address = fields["address"].orEmpty().ifBlank { "未知号码" },
                body = body,
                date = fields["date"]?.toLongOrNull() ?: 0L,
            )
        }
        return rows
    }

    private fun splitFields(line: String): Map<String, String> {
        val bodyStart = line.indexOf("body=")
        if (bodyStart < 0) return emptyMap()
        val head = line.substring(0, bodyStart)
        val tail = line.substring(bodyStart + 5)
        // body 一直到 ", date=" 或行尾，中间的逗号都属于正文
        val dateIdx = tail.lastIndexOf(", date=")
        val body = if (dateIdx >= 0) tail.substring(0, dateIdx) else tail
        val date = if (dateIdx >= 0) tail.substring(dateIdx + 7).trim() else ""
        val result = mutableMapOf<String, String>("body" to body)
        head.split(",").forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) result[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
        }
        if (date.isNotBlank()) result["date"] = date
        return result
    }
}
