package com.handemu.connect.privilege

/**
 * 验证码短信探测：用提权通道（Root / Shizuku 的 shell 身份）直接查短信库，
 * 绕开第三方应用在 provider 层拿不到「通知类短信」的限制。
 *
 * 只做一次性查询，不建库、不常驻、不上传；查询结果只用于判断这条路是否可行。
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
     * 查询最近若干条收件箱短信。
     *
     * 命令走 `content query`，它是 shell 自带的，不需要额外二进制。
     * `--user 0` 只在第一次失败时补上：部分 ROM 的 content 命令必须显式指定用户。
     */
    suspend fun run(privilege: PrivilegeManager, limit: Int = 20): SmsProbeResult {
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


    /**
     * 短信通路诊断：把界面里看不到的东西读出来。
     *
     * 小米把「通知类短信」做成了 appop / 私有权限，新版 HyperOS 又把这个开关从界面删了。
     * 只要 op 还在，shell 就能用 `cmd appops set` 直接置位，不需要 Root，也不需要进设置。
     * 这里先把当前这台机器到底有什么打印出来，再决定能不能置位。
     */
    suspend fun diagnose(privilege: PrivilegeManager, pkg: String): String {
        val cmds = listOf(
            "cmd appops get $pkg 2>&1 | grep -iE 'sms|notice|message' | head -20",
            "cmd package list permissions 2>&1 | grep -iE 'sms|notice' | head -20",
            "dumpsys package $pkg 2>&1 | grep -iE 'sms|notice' | head -20",
        )
        val out = StringBuilder()
        for (cmd in cmds) {
            val r = privilege.exec(cmd, 15_000, preferRoot = true)
            val body = r.output.trim().ifBlank { "(无输出)" }
            out.append("$ ").append(cmd.substringBefore(" 2>&1")).append('\n')
            out.append(body.take(700)).append("\n\n")
        }
        return out.toString().trim()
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
