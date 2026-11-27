package com.frost.tvime

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdateManager {

    private const val REPO = "clusflah/FrostTvIme"
    const val REPO_URL = "https://github.com/$REPO"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val EXPECTED_APK_NAME = "frost-tv-ime-release.apk"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingInstallApk: File? = null

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val title: String,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkName: String,
        val downloadUrl: String,
        val apkSizeBytes: Long,
        val sha256Hex: String?
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    fun checkForUpdate(context: Context, onResult: (CheckResult) -> Unit) {
        val currentVersion = getCurrentVersionName(context)
        Thread {
            val result = try {
                val jsonText = fetchText(LATEST_RELEASE_API, currentVersion)
                val root = JSONObject(jsonText)
                val tagName = root.optString("tag_name", "").trim()
                if (tagName.isEmpty()) {
                    CheckResult.Error("未找到可用的发布版本")
                } else {
                    val remoteVersion = normalizeVersion(tagName)
                    val assets = root.optJSONArray("assets")
                    var matchedAsset: JSONObject? = null
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val item = assets.optJSONObject(i) ?: continue
                            val name = item.optString("name", "")
                            if (name.equals(EXPECTED_APK_NAME, ignoreCase = true)) {
                                matchedAsset = item
                                break
                            }
                            if (matchedAsset == null && name.contains("tv-ime", ignoreCase = true) && name.endsWith(".apk", ignoreCase = true)) {
                                matchedAsset = item
                            }
                        }
                    }

                    if (compareVersions(remoteVersion, currentVersion) > 0) {
                        if (matchedAsset == null) {
                            CheckResult.Error("发现新版本 $tagName，但未找到电视端 APK 附件")
                        } else {
                            val digest = matchedAsset.optString("digest", "").trim()
                            val sha256 = if (digest.startsWith("sha256:", ignoreCase = true)) {
                                digest.substringAfter(":").trim().lowercase(Locale.US)
                            } else {
                                null
                            }
                            CheckResult.UpdateAvailable(
                                release = ReleaseInfo(
                                    tagName = tagName,
                                    versionName = remoteVersion,
                                    title = root.optString("name", tagName).ifBlank { tagName },
                                    releaseNotes = root.optString("body", "").trim(),
                                    htmlUrl = root.optString("html_url", "https://github.com/$REPO/releases"),
                                    apkName = matchedAsset.optString("name", EXPECTED_APK_NAME),
                                    downloadUrl = matchedAsset.optString("browser_download_url", ""),
                                    apkSizeBytes = matchedAsset.optLong("size", -1L),
                                    sha256Hex = sha256
                                ),
                                currentVersion = currentVersion
                            )
                        }
                    } else {
                        CheckResult.UpToDate(currentVersion, remoteVersion)
                    }
                }
            } catch (e: Exception) {
                CheckResult.Error(e.message ?: "网络连接失败，请稍后重试")
            }

            mainHandler.post { onResult(result) }
        }.start()
    }

    fun showUpdateDialog(activity: Activity, release: ReleaseInfo, currentVersion: String) {
        if (activity.isFinishing || activity.isDestroyed) return

        val sizeText = if (release.apkSizeBytes > 0) formatBytes(release.apkSizeBytes) else "未知大小"
        val notes = release.releaseNotes.ifBlank { "常规功能优化与问题修复。" }
        val message = buildString {
            append("当前版本：v$currentVersion\n")
            append("最新版本：${release.tagName}（$sizeText）\n\n")
            append("更新内容：\n")
            append(notes.take(800))
        }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("发现新版本 ${release.tagName}")
            .setMessage(message)
            .setPositiveButton("立即下载更新") { _, _ ->
                startDownloadAndInstall(activity, release)
            }
            .setNeutralButton("GitHub 发布页") { _, _ ->
                val ok = runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                }.isSuccess
                if (!ok) {
                    Toast.makeText(activity, "未检测到电视浏览器，地址：${release.htmlUrl}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("稍后再说", null)
            .show()
    }

    fun resumePendingInstallIfPermitted(activity: Activity) {
        val apk = pendingInstallApk ?: return
        if (!apk.exists()) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchApkInstaller(activity, apk)
        }
    }

    private fun startDownloadAndInstall(activity: Activity, release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed) return

        val cancelled = AtomicBoolean(false)
        val dp = activity.resources.displayMetrics.density

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (18 * dp).toInt(), (22 * dp).toInt(), (12 * dp).toInt())
        }
        val statusTv = TextView(activity).apply {
            text = "正在连接服务器下载 ${release.tagName}..."
            textSize = 14f
            setTextColor(Color.parseColor("#ECEFF1"))
            setPadding(0, 0, 0, (12 * dp).toInt())
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(statusTv)
        container.addView(progressBar)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("正在下载更新")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消下载") { _, _ ->
                cancelled.set(true)
            }
            .create()
        dialog.show()

        val currentVersion = getCurrentVersionName(activity)
        Thread {
            val updateDir = File(activity.externalCacheDir ?: activity.cacheDir, "updates").apply { mkdirs() }
            updateDir.listFiles()?.forEach { runCatching { it.delete() } }

            val safeName = "frost-tv-ime-${release.versionName}.apk"
            val tmpFile = File(updateDir, "$safeName.tmp")
            val targetFile = File(updateDir, safeName)

            var conn: HttpURLConnection? = null
            try {
                conn = openFollowingRedirects(release.downloadUrl, currentVersion, accept = "*/*")
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("下载失败（HTTP $code）")
                }

                val headerLength = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
                val totalBytes = if (headerLength > 0) headerLength else release.apkSizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastUiUpdate = 0L

                BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelled.get()) {
                                throw InterruptedException("已取消下载")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate >= 150L || (totalBytes > 0 && downloaded >= totalBytes)) {
                                lastUiUpdate = now
                                val dl = downloaded
                                mainHandler.post {
                                    if (!dialog.isShowing) return@post
                                    if (totalBytes > 0) {
                                        val pct = ((dl * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        progressBar.isIndeterminate = false
                                        progressBar.progress = pct
                                        statusTv.text = "已下载 $pct%（${formatBytes(dl)} / ${formatBytes(totalBytes)}）"
                                    } else {
                                        progressBar.isIndeterminate = true
                                        statusTv.text = "已下载 ${formatBytes(dl)}..."
                                    }
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (downloaded <= 0L) {
                    throw IllegalStateException("下载文件为空")
                }
                if (release.sha256Hex != null) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(release.sha256Hex, ignoreCase = true)) {
                        throw IllegalStateException("安装包校验失败（SHA-256 不匹配）")
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    throw IllegalStateException("无法保存更新安装包")
                }

                mainHandler.post {
                    runCatching { dialog.dismiss() }
                    installApk(activity, targetFile)
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                mainHandler.post {
                    runCatching { dialog.dismiss() }
                    if (!cancelled.get() && !activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(activity, "更新下载失败：${e.message ?: "请检查网络"}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun installApk(activity: Activity, apkFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("需要允许安装更新")
                .setMessage("新版本已下载完成。请在系统设置中允许「白霜TV双模输入法」安装未知来源应用，授权后返回本页将自动继续安装。")
                .setPositiveButton("前往授权") { _, _ ->
                    val opened = runCatching {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    }.isSuccess
                    if (!opened) {
                        pendingInstallApk = null
                        launchApkInstaller(activity, apkFile)
                    }
                }
                .setNeutralButton("直接尝试安装") { _, _ ->
                    pendingInstallApk = null
                    launchApkInstaller(activity, apkFile)
                }
                .setNegativeButton("取消") { _, _ ->
                    pendingInstallApk = null
                }
                .show()
            return
        }

        launchApkInstaller(activity, apkFile)
    }

    private fun launchApkInstaller(activity: Activity, apkFile: File) {
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
        } else {
            apkFile.parentFile?.setExecutable(true, false)
            apkFile.setReadable(true, false)
            Uri.fromFile(apkFile)
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val ok = runCatching { activity.startActivity(intent) }.isSuccess
        if (!ok) {
            Toast.makeText(activity, "未能调起系统安装器，安装包已保存至：${apkFile.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    private fun fetchText(urlStr: String, currentVersion: String): String {
        val conn = openFollowingRedirects(urlStr, currentVersion, accept = "application/vnd.github+json")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API 返回 HTTP $code")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(
        urlStr: String,
        currentVersion: String,
        accept: String
    ): HttpURLConnection {
        var currentUrl = urlStr
        for (hop in 0 until 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 20_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "FrostTvIme/$currentVersion")
                setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("重定向缺少目标地址")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("重定向次数过多")
    }

    private fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    fun compareVersions(remote: String, local: String): Int {
        val rParts = parseVersionParts(remote)
        val lParts = parseVersionParts(local)
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv.compareTo(lv)
        }
        return 0
    }

    private fun parseVersionParts(version: String): List<Int> {
        val core = normalizeVersion(version).substringBefore('-').substringBefore('+')
        return core.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "${bytes}B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
