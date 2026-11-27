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
import android.widget.EditText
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
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdateManager {

    private const val REPO = "clusflah/FrostTvIme"
    const val REPO_URL = "https://github.com/$REPO"
    const val RELEASES_URL = "https://github.com/$REPO/releases"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val RELEASES_ATOM_URL = "https://github.com/$REPO/releases.atom"
    private const val EXPECTED_APK_NAME = "frost-tv-ime-release.apk"

    private const val PREFS_NAME = "frost_update_prefs"
    private const val KEY_MIRROR_MODE = "mirror_mode"
    private const val MODE_AUTO = "auto"
    private const val MODE_DIRECT = "direct"

    private val BUILTIN_MIRRORS = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/"
    )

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
        val sha256Hex: String?,
        val preferredMirror: String? = null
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

    fun getMirrorMode(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MIRROR_MODE, MODE_AUTO)
            ?.trim()
            ?.ifEmpty { MODE_AUTO }
            ?: MODE_AUTO
    }

    fun setMirrorMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MIRROR_MODE, mode.trim().ifEmpty { MODE_AUTO })
            .apply()
    }

    fun getMirrorDisplayName(context: Context): String {
        return when (val mode = getMirrorMode(context)) {
            MODE_AUTO -> "自动优选（直连 + 国内镜像）"
            MODE_DIRECT -> "仅 GitHub 官方直连"
            else -> "镜像：${shortHost(mode)}"
        }
    }

    fun showMirrorConfigDialog(activity: Activity, onChanged: (() -> Unit)? = null) {
        if (activity.isFinishing || activity.isDestroyed) return

        val labels = arrayOf(
            "自动优选（直连与国内镜像自动切换）",
            "国内镜像 1（ghfast.top）",
            "国内镜像 2（gh-proxy.com）",
            "国内镜像 3（ghproxy.net）",
            "仅 GitHub 官方直连",
            "自定义加速镜像前缀..."
        )
        val values = arrayOf(
            MODE_AUTO,
            BUILTIN_MIRRORS[0],
            BUILTIN_MIRRORS[1],
            BUILTIN_MIRRORS[2],
            MODE_DIRECT,
            "__custom__"
        )
        val current = getMirrorMode(activity)
        val checkedIdx = values.indexOf(current).let { if (it >= 0) it else 5 }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("更新加速镜像设置")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = values[which]
                dialog.dismiss()
                if (chosen == "__custom__") {
                    showCustomMirrorInputDialog(activity, onChanged)
                } else {
                    setMirrorMode(activity, chosen)
                    Toast.makeText(activity, "已切换为：${getMirrorDisplayName(activity)}", Toast.LENGTH_SHORT).show()
                    onChanged?.invoke()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCustomMirrorInputDialog(activity: Activity, onChanged: (() -> Unit)?) {
        val dp = activity.resources.displayMetrics.density
        val current = getMirrorMode(activity)
        val input = EditText(activity).apply {
            hint = "例如 https://ghfast.top/"
            setText(if (current.startsWith("http")) current else "")
            setSingleLine(true)
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
        }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            addView(TextView(activity).apply {
                text = "输入 GitHub 代理前缀（将自动拼接在 https://github.com/... 之前）："
                textSize = 13f
                setTextColor(Color.parseColor("#B0BEC5"))
                setPadding(0, 0, 0, (10 * dp).toInt())
            })
            addView(input)
        }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("自定义 GitHub 加速镜像")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.startsWith("http://") || raw.startsWith("https://")) {
                    val normalized = if (raw.endsWith("/")) raw else "$raw/"
                    setMirrorMode(activity, normalized)
                    Toast.makeText(activity, "已保存自定义镜像：${shortHost(normalized)}", Toast.LENGTH_SHORT).show()
                    onChanged?.invoke()
                } else {
                    Toast.makeText(activity, "请输入以 https:// 或 http:// 开头的镜像地址", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun checkForUpdate(context: Context, onResult: (CheckResult) -> Unit) {
        val currentVersion = getCurrentVersionName(context)
        val mirrorMode = getMirrorMode(context)

        Thread {
            val result = try {
                val (release, foundVersion) = fetchLatestReleaseWithFallback(currentVersion, mirrorMode)
                if (compareVersions(foundVersion, currentVersion) > 0) {
                    if (release == null || release.downloadUrl.isBlank()) {
                        CheckResult.Error("发现新版本 v$foundVersion，但未找到电视端 APK 附件")
                    } else {
                        CheckResult.UpdateAvailable(release = release, currentVersion = currentVersion)
                    }
                } else {
                    CheckResult.UpToDate(currentVersion, foundVersion)
                }
            } catch (e: Exception) {
                CheckResult.Error(e.message ?: "网络连接失败，请切换加速镜像或手动访问 Releases 页")
            }

            mainHandler.post { onResult(result) }
        }.start()
    }

    private fun fetchLatestReleaseWithFallback(
        currentVersion: String,
        mirrorMode: String
    ): Pair<ReleaseInfo?, String> {
        val errors = mutableListOf<String>()

        if (mirrorMode == MODE_DIRECT || mirrorMode == MODE_AUTO) {
            try {
                val jsonText = fetchText(LATEST_RELEASE_API, currentVersion, accept = "application/vnd.github+json")
                return parseReleaseFromApiJson(jsonText, preferredMirror = null)
            } catch (e: Exception) {
                errors += "直连 API：${e.message}"
                if (mirrorMode == MODE_DIRECT) {
                    throw IllegalStateException(errors.joinToString("；"))
                }
            }
        }

        val mirrorList = when {
            mirrorMode == MODE_AUTO -> BUILTIN_MIRRORS
            mirrorMode.startsWith("http") -> listOf(mirrorMode) + BUILTIN_MIRRORS.filterNot { it == mirrorMode }
            else -> emptyList()
        }

        for (mirror in mirrorList) {
            try {
                val atomUrl = buildMirroredUrl(RELEASES_ATOM_URL, mirror)
                val xml = fetchText(atomUrl, currentVersion, accept = "application/atom+xml,application/xml,text/xml,*/*")
                return parseReleaseFromAtom(xml, mirror)
            } catch (e: Exception) {
                errors += "${shortHost(mirror)}：${e.message}"
            }
        }

        if (mirrorMode != MODE_DIRECT && mirrorMode != MODE_AUTO) {
            try {
                val jsonText = fetchText(LATEST_RELEASE_API, currentVersion, accept = "application/vnd.github+json")
                return parseReleaseFromApiJson(jsonText, preferredMirror = mirrorMode)
            } catch (e: Exception) {
                errors += "直连 API：${e.message}"
            }
        }

        throw IllegalStateException(errors.firstOrNull() ?: "无法连接到 GitHub 及加速镜像")
    }

    private fun parseReleaseFromApiJson(jsonText: String, preferredMirror: String?): Pair<ReleaseInfo?, String> {
        val root = JSONObject(jsonText)
        val tagName = root.optString("tag_name", "").trim()
        if (tagName.isEmpty()) throw IllegalStateException("未找到可用的发布版本")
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

        if (matchedAsset == null) {
            return null to remoteVersion
        }

        val digest = matchedAsset.optString("digest", "").trim()
        val sha256 = if (digest.startsWith("sha256:", ignoreCase = true)) {
            digest.substringAfter(":").trim().lowercase(Locale.US)
        } else {
            null
        }

        val info = ReleaseInfo(
            tagName = tagName,
            versionName = remoteVersion,
            title = root.optString("name", tagName).ifBlank { tagName },
            releaseNotes = root.optString("body", "").trim(),
            htmlUrl = root.optString("html_url", "$RELEASES_URL/tag/$tagName"),
            apkName = matchedAsset.optString("name", EXPECTED_APK_NAME),
            downloadUrl = matchedAsset.optString("browser_download_url", ""),
            apkSizeBytes = matchedAsset.optLong("size", -1L),
            sha256Hex = sha256,
            preferredMirror = preferredMirror
        )
        return info to remoteVersion
    }

    private fun parseReleaseFromAtom(xml: String, mirror: String): Pair<ReleaseInfo, String> {
        val entry = Regex("<entry\\b[^>]*>([\\s\\S]*?)</entry>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.getOrNull(1)
            ?: throw IllegalStateException("镜像返回的发布列表为空")

        val tagFromHref = Regex("releases/tag/([^\"'<\\s]+)", RegexOption.IGNORE_CASE)
            .find(entry)?.groupValues?.getOrNull(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val tagFromTitle = Regex("<title[^>]*>([^<]+)</title>", RegexOption.IGNORE_CASE)
            .find(entry)?.groupValues?.getOrNull(1)?.trim()

        val tagName = (tagFromHref ?: tagFromTitle).orEmpty().trim()
        if (tagName.isEmpty()) throw IllegalStateException("无法解析最新版本号")
        val remoteVersion = normalizeVersion(tagName)

        val info = ReleaseInfo(
            tagName = tagName,
            versionName = remoteVersion,
            title = tagName,
            releaseNotes = "已通过加速镜像（${shortHost(mirror)}）检测到新版本 $tagName。\n点击「立即下载更新」将自动优先通过该加速线路拉取安装包。",
            htmlUrl = "$RELEASES_URL/tag/$tagName",
            apkName = EXPECTED_APK_NAME,
            downloadUrl = "$RELEASES_URL/download/$tagName/$EXPECTED_APK_NAME",
            apkSizeBytes = -1L,
            sha256Hex = null,
            preferredMirror = mirror
        )
        return info to remoteVersion
    }

    fun showUpdateDialog(
        activity: Activity,
        release: ReleaseInfo,
        currentVersion: String,
        onOpenReleases: ((String) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val sizeText = if (release.apkSizeBytes > 0) formatBytes(release.apkSizeBytes) else "自动获取"
        val notes = release.releaseNotes.ifBlank { "常规功能优化与问题修复。" }
        val message = buildString {
            append("当前版本：v$currentVersion\n")
            append("最新版本：${release.tagName}（$sizeText）\n")
            append("下载线路：${getMirrorDisplayName(activity)}\n\n")
            append("更新内容：\n")
            append(notes.take(800))
        }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("发现新版本 ${release.tagName}")
            .setMessage(message)
            .setPositiveButton("立即下载更新") { _, _ ->
                startDownloadAndInstall(activity, release, onOpenReleases)
            }
            .setNeutralButton("手动打开 Releases") { _, _ ->
                if (onOpenReleases != null) {
                    onOpenReleases(release.htmlUrl)
                } else {
                    openUrlInBrowser(activity, release.htmlUrl)
                }
            }
            .setNegativeButton("稍后再说", null)
            .show()
    }

    fun showCheckErrorDialog(
        activity: Activity,
        errorMessage: String,
        onRetryAfterMirrorChange: () -> Unit,
        onOpenReleases: (String) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("检查更新失败")
            .setMessage("当前线路：${getMirrorDisplayName(activity)}\n错误详情：$errorMessage\n\n可切换国内加速镜像后重试，或手动打开 GitHub Releases 页面下载。")
            .setPositiveButton("切换加速镜像") { _, _ ->
                showMirrorConfigDialog(activity) { onRetryAfterMirrorChange() }
            }
            .setNeutralButton("打开 Releases 页") { _, _ ->
                onOpenReleases(RELEASES_URL)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    fun openUrlInBrowser(activity: Activity, url: String) {
        val ok = runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.isSuccess
        if (!ok) {
            Toast.makeText(activity, "未检测到电视浏览器，地址：$url", Toast.LENGTH_LONG).show()
        }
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

    private fun startDownloadAndInstall(
        activity: Activity,
        release: ReleaseInfo,
        onOpenReleases: ((String) -> Unit)?
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val cancelled = AtomicBoolean(false)
        val dp = activity.resources.displayMetrics.density

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (18 * dp).toInt(), (22 * dp).toInt(), (12 * dp).toInt())
        }
        val statusTv = TextView(activity).apply {
            text = "正在准备下载 ${release.tagName}..."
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
        val mirrorMode = getMirrorMode(activity)
        val downloadRoutes = buildDownloadRoutes(release.downloadUrl, mirrorMode, release.preferredMirror)

        Thread {
            val updateDir = File(activity.externalCacheDir ?: activity.cacheDir, "updates").apply { mkdirs() }
            updateDir.listFiles()?.forEach { runCatching { it.delete() } }

            val safeName = "frost-tv-ime-${release.versionName}.apk"
            val tmpFile = File(updateDir, "$safeName.tmp")
            val targetFile = File(updateDir, safeName)

            var lastError: Exception? = null
            var succeeded = false

            for ((routeLabel, routeUrl) in downloadRoutes) {
                if (cancelled.get()) break
                var conn: HttpURLConnection? = null
                try {
                    runCatching { tmpFile.delete() }
                    mainHandler.post {
                        if (dialog.isShowing) {
                            progressBar.isIndeterminate = true
                            statusTv.text = "正在连接 $routeLabel..."
                        }
                    }

                    conn = openFollowingRedirects(routeUrl, currentVersion, accept = "*/*")
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("$routeLabel 返回 HTTP $code")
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
                                if (cancelled.get()) throw InterruptedException("已取消下载")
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
                                            statusTv.text = "[$routeLabel] 已下载 $pct%（${formatBytes(dl)} / ${formatBytes(totalBytes)}）"
                                        } else {
                                            progressBar.isIndeterminate = true
                                            statusTv.text = "[$routeLabel] 已下载 ${formatBytes(dl)}..."
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    if (downloaded <= 0L) throw IllegalStateException("下载文件为空")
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
                    succeeded = true
                    break
                } catch (e: Exception) {
                    lastError = e
                    runCatching { tmpFile.delete() }
                    if (cancelled.get()) break
                } finally {
                    conn?.disconnect()
                }
            }

            mainHandler.post {
                runCatching { dialog.dismiss() }
                if (succeeded) {
                    installApk(activity, targetFile)
                } else if (!cancelled.get() && !activity.isFinishing && !activity.isDestroyed) {
                    AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("下载更新失败")
                        .setMessage("错误详情：${lastError?.message ?: "网络超时"}\n\n可切换加速镜像后重试，或手动打开 Releases 页面下载。")
                        .setPositiveButton("切换镜像并重试") { _, _ ->
                            showMirrorConfigDialog(activity) {
                                startDownloadAndInstall(activity, release, onOpenReleases)
                            }
                        }
                        .setNeutralButton("打开 Releases 页") { _, _ ->
                            if (onOpenReleases != null) {
                                onOpenReleases(release.htmlUrl)
                            } else {
                                openUrlInBrowser(activity, release.htmlUrl)
                            }
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun buildDownloadRoutes(
        rawUrl: String,
        mirrorMode: String,
        preferredMirror: String?
    ): List<Pair<String, String>> {
        val routes = LinkedHashMap<String, Pair<String, String>>()
        fun addMirror(prefix: String) {
            val url = buildMirroredUrl(rawUrl, prefix)
            routes.putIfAbsent(url, "镜像 ${shortHost(prefix)}" to url)
        }
        fun addDirect() {
            routes.putIfAbsent(rawUrl, "GitHub 官方直连" to rawUrl)
        }

        when {
            mirrorMode == MODE_DIRECT -> addDirect()
            mirrorMode.startsWith("http") -> {
                addMirror(mirrorMode)
                BUILTIN_MIRRORS.forEach { addMirror(it) }
                addDirect()
            }
            else -> {
                if (!preferredMirror.isNullOrBlank()) {
                    addMirror(preferredMirror)
                }
                BUILTIN_MIRRORS.forEach { addMirror(it) }
                addDirect()
            }
        }
        return routes.values.toList()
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

    private fun fetchText(urlStr: String, currentVersion: String, accept: String): String {
        val conn = openFollowingRedirects(urlStr, currentVersion, accept = accept)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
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
                connectTimeout = 9_000
                readTimeout = 15_000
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

    private fun buildMirroredUrl(rawUrl: String, mirrorPrefix: String): String {
        val prefix = mirrorPrefix.trim().trimEnd('/')
        if (prefix.isEmpty()) return rawUrl
        return "$prefix/$rawUrl"
    }

    private fun shortHost(url: String): String {
        return runCatching { URL(url).host.ifBlank { url } }.getOrDefault(url)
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
