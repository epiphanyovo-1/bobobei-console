package com.bobobei.capture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一条战绩记录：一次连接或一次功能使用（从开始到结束/中止）。 */
data class PlayRecord(
    val startAt: Long,
    val durationMs: Long,
    val project: String,
    val outcome: String,
)

/**
 * 本地持久化战绩账本。
 * 文件位于 app 内部 filesDir/play_records.json；Android 覆盖安装/应用更新不会清除内部文件，
 * 因此战绩不会随应用更新消失（卸载或系统清除应用数据才会删除）。
 */
class PlayRecordStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "play_records.json")
    private val lock = Any()
    private val records = mutableListOf<PlayRecord>()
    private val maxRecords = 1000

    init {
        load()
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                records.add(
                    PlayRecord(
                        startAt = o.optLong("time", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        project = o.optString("project", ""),
                        outcome = o.optString("outcome", ""),
                    )
                )
            }
        } catch (_: Exception) {
            // 文件损坏时保留空账本，不阻塞启动
        }
    }

    private fun saveLocked() {
        try {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for (r in records) {
                arr.put(
                    JSONObject()
                        .put("time", r.startAt)
                        .put("durationMs", r.durationMs)
                        .put("project", r.project)
                        .put("outcome", r.outcome)
                )
            }
            val tmp = File(file.parentFile, "play_records.json.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun add(record: PlayRecord) {
        synchronized(lock) {
            records.add(0, record)
            while (records.size > maxRecords) records.removeAt(records.size - 1)
            saveLocked()
        }
    }

    fun all(): List<PlayRecord> = synchronized(lock) { records.toList() }

    fun clear() {
        synchronized(lock) {
            records.clear()
            saveLocked()
        }
    }

    companion object {
        fun formatTime(startAt: Long): String {
            return java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(startAt))
        }

        fun formatDuration(ms: Long): String {
            val sec = Math.max(0L, ms / 1000)
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
            else String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
        }
    }
}
