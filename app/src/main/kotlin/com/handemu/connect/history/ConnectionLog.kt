package com.handemu.connect.history

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 互联记录：本机与对端之间发生过什么，全部落在本地，不上传。
 *
 * 记录的是「谁、什么时候、干了什么」：链路建立/断开、文件收发、屏幕共享、
 * 授权开关。只写本机文件，云端拿不到，删设备时也不清——用户自己的账本。
 */
object ConnectionLog {

    enum class Kind(val label: String) {
        Connect("连接"),
        Disconnect("断开"),
        File("文件"),
        Screen("屏幕"),
        Grant("授权"),
    }

    data class Entry(
        val at: Long,
        val peerId: String,
        val peerName: String,
        val kind: Kind,
        val detail: String,
    )

    private const val FILE_NAME = "connection-log.json"
    private const val MAX_ENTRIES = 2000
    private const val TRIM_TO = 1500

    private var file: File? = null
    private var entries: MutableList<Entry> = mutableListOf()
    private var nameResolver: ((String) -> String)? = null
    private val writer = Executors.newSingleThreadExecutor()

    fun init(context: Context) {
        if (file != null) return
        synchronized(this) {
            if (file != null) return
            file = File(context.filesDir, FILE_NAME)
            entries = load(file!!).toMutableList()
        }
    }

    /** 由 App 注入：把 peerId 翻成人能认的设备名。 */
    fun setNameResolver(resolver: (String) -> String) {
        nameResolver = resolver
    }

    fun add(peerId: String, kind: Kind, detail: String) {
        val name = runCatching { nameResolver?.invoke(peerId) }.getOrNull().orEmpty()
        add(peerId, name, kind, detail)
    }

    @Synchronized
    fun add(peerId: String, peerName: String, kind: Kind, detail: String) {
        val entry = Entry(
            at = System.currentTimeMillis(),
            peerId = peerId,
            peerName = peerName.ifBlank { runCatching { nameResolver?.invoke(peerId) }.getOrNull().orEmpty() },
            kind = kind,
            detail = detail,
        )
        entries += entry
        if (entries.size > MAX_ENTRIES) {
            entries = entries.takeLast(TRIM_TO).toMutableList()
        }
        val snapshot = entries.toList()
        writer.execute { runCatching { save(snapshot) } }
    }

    @Synchronized
    fun all(): List<Entry> = entries.toList()

    /** 按设备过滤，时间倒序，给「某台设备都干过什么」用。 */
    fun ofPeer(peerId: String): List<Entry> = all().filter { it.peerId == peerId }

    private fun load(target: File): List<Entry> = runCatching {
        if (!target.exists()) return emptyList()
        val array = JSONArray(target.readText())
        buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val kind = Kind.entries.firstOrNull { it.name == o.optString("kind") } ?: continue
                add(
                    Entry(
                        at = o.optLong("at"),
                        peerId = o.optString("peerId"),
                        peerName = o.optString("peerName"),
                        kind = kind,
                        detail = o.optString("detail"),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun save(list: List<Entry>) {
        val target = file ?: return
        val array = JSONArray()
        list.forEach { e ->
            array.put(
                JSONObject()
                    .put("at", e.at)
                    .put("peerId", e.peerId)
                    .put("peerName", e.peerName)
                    .put("kind", e.kind.name)
                    .put("detail", e.detail),
            )
        }
        target.writeText(array.toString())
    }

    fun dayLabel(at: Long): String {
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.CHINA)
        val day = fmt.format(Date(at))
        return when (day) {
            fmt.format(Date(now)) -> "今天"
            fmt.format(Date(now - 86_400_000L)) -> "昨天"
            else -> SimpleDateFormat("M 月 d 日", Locale.CHINA).format(Date(at))
        }
    }

    fun timeLabel(at: Long): String = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(at))

    fun sizeLabel(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.CHINA, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024L -> String.format(Locale.CHINA, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}