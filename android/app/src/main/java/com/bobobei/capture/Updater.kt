package com.bobobei.capture

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App 内更新：GitHub Releases API → 版本比较 → 弹窗 → DownloadManager 下载
 * → SHA-256 校验 → FileProvider 调起系统安装器（覆盖安装）。
 *
 * 注意：不包含任何 GitHub Token；此接口是公开只读接口，未认证限流 60 次/小时/IP，
 * 因此只在启动时静默检查一次 + 用户点击「检查更新」时请求，不做高频轮询。
 */
class InAppUpdater(private val activity: AppCompatActivity) {

    companion object {
        private const val API_LATEST = "https://api.github.com/repos/epiphanyovo-1/bobobei-console/releases/latest"
    }

    data class UpdateInfo(
        val version: String,
        val notes: String,
        val url: String,
        val sha256: String?,
        val size: Long
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val downloading = AtomicBoolean(false)

    @Volatile
    private var pendingFile: File? = null

    private val prefs by lazy {
        activity.getSharedPreferences("in_app_updater", Context.MODE_PRIVATE)
    }

    /** silent=true：启动时静默检查；false：手动检查，失败或已最新会给出提示。 */
    fun checkForUpdate(silent: Boolean = true) {
        activity.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { fetchLatest() }
            if (info == null) {
                if (!silent) toast("检查更新失败，请检查网络后重试")
                return@launch
            }

            val current = currentVersionName()
            if (!isNewer(info.version, current)) {
                if (!silent) toast("已是最新版本 v$current")
                return@launch
            }

            if (silent && prefs.getString("skipped_version", null) == info.version) {
                return@launch
            }

            MaterialAlertDialogBuilder(activity)
                .setTitle("发现新版本 v${info.version}")
                .setMessage(plainNotes(info.notes).ifBlank { "建议更新到最新版本。" })
                .setPositiveButton("立即更新") { _, _ ->
                    startDownload(info)
                }
                .setNegativeButton("稍后") { _, _ ->
                    prefs.edit().putString("skipped_version", info.version).apply()
                }
                .show()
        }
    }

    /** 从系统「安装未知应用」设置页返回后，由 MainActivity.onResume() 调用。 */
    fun retryPendingInstall() {
        val file = pendingFile ?: return
        if (!file.exists()) {
            pendingFile = null
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            return
        }
        pendingFile = null
        launchInstaller(file)
    }

    private fun fetchLatest(): UpdateInfo? {
        return try {
            val request = Request.Builder()
                .url(API_LATEST)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BoboBeiConsole/${currentVersionName()}")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()

            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JSONObject(body)

                if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null

                val version = root.optString("tag_name").removePrefix("v")
                val assets = root.optJSONArray("assets") ?: return null

                var apk: JSONObject? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true) &&
                        name.contains("BoboBei-Console", ignoreCase = true) &&
                        !name.contains("TestTone", ignoreCase = true) &&
                        !name.contains("BleTestToy", ignoreCase = true)
                    ) {
                        apk = a
                        break
                    }
                }
                val asset = apk ?: return null

                val digest = asset.optString("digest")
                    .removePrefix("sha256:")
                    .takeIf { it.length == 64 }

                UpdateInfo(
                    version = version,
                    notes = root.optString("body"),
                    url = asset.optString("browser_download_url"),
                    sha256 = digest,
                    size = asset.optLong("size")
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun startDownload(info: UpdateInfo) {
        if (!downloading.compareAndSet(false, true)) return

        val ctx = activity.applicationContext
        val fileName = "BoboBei-Console-update-${info.version}.apk"
        val file = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()

        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(info.url))
            .setTitle("正在下载 v${info.version}")
            .setDescription("啵啵贝控制台更新包")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, fileName)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)

        val downloadId = dm.enqueue(request)
        Toast.makeText(ctx, "开始下载 v${info.version}…", Toast.LENGTH_SHORT).show()

        activity.lifecycleScope.launch {
            var success = false
            var timedOut = false
            val startedAt = SystemClock.elapsedRealtime()
            try {
                while (true) {
                    delay(600)
                    if (SystemClock.elapsedRealtime() - startedAt > 120_000L) {
                        timedOut = true
                        withContext(Dispatchers.IO) { runCatching { dm.remove(downloadId) } }
                        break
                    }
                    val status = withContext(Dispatchers.IO) {
                        queryDownloadStatus(dm, downloadId)
                    }
                    if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        success = true
                        break
                    }
                    // 等待重试（通常是公共下载源超时/不可达）：及时结束并提示，不让用户干等
                    if (status == DownloadManager.STATUS_PAUSED) {
                        timedOut = true
                        withContext(Dispatchers.IO) { runCatching { dm.remove(downloadId) } }
                        break
                    }
                    if (status == DownloadManager.STATUS_FAILED || status == -1) break
                }
            } finally {
                downloading.set(false)
            }

            if (!success) {
                toast(if (timedOut) "下载超时，请检查网络后重试" else "下载失败，请检查网络后重试")
                return@launch
            }

            val actual = withContext(Dispatchers.IO) { sha256(file) }
            if (!info.sha256.isNullOrBlank() &&
                !actual.equals(info.sha256, ignoreCase = true)
            ) {
                file.delete()
                toast("安装包校验失败，已删除下载文件")
                return@launch
            }

            installApk(file)
        }
    }

    private fun queryDownloadStatus(dm: DownloadManager, id: Long): Int {
        val cursor = dm.query(DownloadManager.Query().setFilterById(id)) ?: return -1
        return cursor.use { c ->
            if (!c.moveToFirst()) return@use -1
            c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
        }
    }

    private fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingFile = file
            toast("请在设置中允许「啵啵贝控制台」安装未知应用")
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
            )
            return
        }
        pendingFile = null
        launchInstaller(file)
    }

    private fun launchInstaller(file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
        } catch (e: Exception) {
            toast("无法启动安装器：${e.message}")
        }
    }

    private fun currentVersionName(): String {
        return try {
            activity.packageManager
                .getPackageInfo(activity.packageName, 0)
                .versionName ?: "0.0.0"
        } catch (e: Exception) {
            "0.0.0"
        }
    }

    private fun isNewer(latest: String, current: String): Boolean {
        fun raw(v: String): List<String> {
            return v.trim().removePrefix("v").substringBefore("-").split(".")
        }
        // 1.2.11 是 1.2.1 的手势修复版，发布顺序在 1.2.2 之前。
        fun parse(v: String): List<Int> {
            val parts = raw(v).map { it.toIntOrNull() ?: 0 }
            return if (parts == listOf(1, 2, 11)) listOf(1, 2, 1, 1) else parts
        }

        val a = parse(latest)
        val b = parse(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        // 数值相等但写法不同（例如 1.2.01 与 1.2.1）：按原始分段字典序决定，避免 1.2.1 被误判为不高于 1.2.01
        val ra = raw(latest)
        val rb = raw(current)
        if (ra.size == rb.size) {
            for (i in ra.indices) {
                if (ra[i] != rb[i]) return ra[i] > rb[i]
            }
        }
        return false
    }

    private fun plainNotes(markdown: String): String {
        return markdown
            .replace(Regex("(?m)^#{1,6}\\s*"), "")
            .replace("**", "")
            .replace("`", "")
            .replace(Regex("(?m)^>\\s?"), "")
            .replace(Regex("(?m)^- "), "• ")
            .trim()
            .take(1500)
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
