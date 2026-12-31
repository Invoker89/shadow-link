package io.github.romanvht.byedpi.utility

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Автообновление APK из GitHub Releases репозитория Invoker89/shadow-link.
 *
 * Проверка идёт через GitHub API (последний release), APK выбирается под ABI
 * устройства, скачивается во внутренний каталог `files/updates`, проверяется по
 * packageName, versionName и подписи (сертификат должен совпадать с установленным
 * приложением). Затем показывается уведомление/диалог и открывается системный
 * установщик Android. Полностью молча установить APK обычное приложение не может —
 * Android требует подтверждение пользователя в системном установщике.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val REPO = "Invoker89/shadow-link"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val LATEST_PAGE_URL = "https://github.com/$REPO/releases/latest"
    private const val CHANNEL_ID = "shadow_link_app_updates"
    private const val NOTIFICATION_ID = 2411
    private const val WORK_NAME = "shadow_link_app_update_periodic"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    const val KEY_AUTO = "app_auto_update_enabled"
    private const val KEY_LAST_CHECK = "app_update_last_check_ms"
    private const val KEY_READY_VERSION = "app_update_ready_version"
    private const val KEY_READY_PATH = "app_update_ready_path"
    private const val KEY_PROMPTED_VERSION = "app_update_prompted_version"

    const val EXTRA_INSTALL_UPDATE = "app_install_ready_update"

    private val busy = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    private data class ReleaseInfo(val version: String, val assetName: String, val url: String)
    private data class DownloadResult(val version: String, val file: File)

    fun isAutoUpdateEnabled(context: Context): Boolean =
        context.getPreferences().getBoolean(KEY_AUTO, true)

    fun setAutoUpdateEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        app.getPreferences().edit { putBoolean(KEY_AUTO, enabled) }
        if (enabled) {
            schedulePeriodic(app)
            checkOnLaunch(app)
        } else {
            runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME) }
        }
    }

    fun schedulePeriodic(context: Context) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<AppUpdateWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }.onFailure { Log.w(TAG, "schedulePeriodic failed", it) }
    }

    /** Вызывается из MainActivity.onCreate: чистит старые APK, показывает готовое обновление и запускает проверку. */
    fun onMainActivityCreated(activity: Activity, intent: Intent?) {
        schedulePeriodic(activity.applicationContext)
        cleanupOldFiles(activity.applicationContext)
        if (handleInstallIntent(activity, intent)) return
        maybePromptReady(activity)
        checkOnLaunch(activity)
    }

    /** Обработка нажатия на уведомление «Установить» (MainActivity.onNewIntent). */
    fun handleInstallIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_INSTALL_UPDATE, false) != true) return false
        intent.removeExtra(EXTRA_INSTALL_UPDATE)
        val prefs = activity.getPreferences()
        val version = prefs.getString(KEY_READY_VERSION, "").orEmpty()
        val path = prefs.getString(KEY_READY_PATH, "").orEmpty()
        val file = File(path)
        if (version.isBlank() || path.isBlank() || !file.isFile || !isNewerVersion(version, BuildConfig.VERSION_NAME)) {
            return false
        }
        installApk(activity, file)
        return true
    }

    fun checkOnLaunch(context: Context) {
        val app = context.applicationContext
        if (!isAutoUpdateEnabled(app)) return
        val prefs = app.getPreferences()
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return
        if (!busy.compareAndSet(false, true)) return
        Thread({
            try {
                runCheck(app, manual = false, activityRef = null)
            } catch (e: Exception) {
                Log.w(TAG, "auto update check failed", e)
            } finally {
                busy.set(false)
            }
        }, "ShadowLinkUpdate").apply { isDaemon = true; start() }
    }

    /** Ручная проверка из настроек. */
    fun checkNow(activity: Activity) {
        val app = activity.applicationContext
        if (!busy.compareAndSet(false, true)) {
            Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show()
        val ref = WeakReference(activity)
        Thread({
            try {
                runCheck(app, manual = true, activityRef = ref)
            } catch (e: Exception) {
                Log.w(TAG, "manual update check failed", e)
                toastOnMain(ref, app.getString(R.string.update_check_failed, e.message ?: ""))
            } finally {
                busy.set(false)
            }
        }, "ShadowLinkUpdate").apply { isDaemon = true; start() }
    }

    /** Вызывается из периодического Worker (фоновый поток). */
    fun runBackgroundCheck(context: Context) {
        val app = context.applicationContext
        if (!isAutoUpdateEnabled(app)) return
        if (!busy.compareAndSet(false, true)) return
        try {
            runCheck(app, manual = false, activityRef = null)
        } catch (e: Exception) {
            Log.w(TAG, "background update check failed", e)
        } finally {
            busy.set(false)
        }
    }

    fun statusSummary(context: Context): String {
        val prefs = context.getPreferences()
        val readyVersion = prefs.getString(KEY_READY_VERSION, "").orEmpty()
        val readyPath = prefs.getString(KEY_READY_PATH, "").orEmpty()
        if (readyVersion.isNotBlank() && isNewerVersion(readyVersion, BuildConfig.VERSION_NAME) &&
            readyPath.isNotBlank() && File(readyPath).isFile
        ) {
            return context.getString(R.string.update_ready_summary, readyVersion)
        }
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (last <= 0L) return context.getString(R.string.update_never_checked)
        val formatted = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(last))
        return context.getString(R.string.update_last_check, formatted)
    }

    // ------------------------------------------------------------------ check / download

    private fun runCheck(app: Context, manual: Boolean, activityRef: WeakReference<Activity>?) {
        val prefs = app.getPreferences()
        prefs.edit { putLong(KEY_LAST_CHECK, System.currentTimeMillis()) }
        val current = BuildConfig.VERSION_NAME
        val release = try {
            fetchLatestRelease(app)
        } catch (e: Exception) {
            Log.w(TAG, "fetchLatestRelease failed", e)
            if (manual) toastOnMain(activityRef, app.getString(R.string.update_check_failed, e.message ?: ""))
            return
        }
        if (release == null || !isNewerVersion(release.version, current)) {
            if (manual) toastOnMain(activityRef, app.getString(R.string.update_latest, current))
            return
        }
        if (manual) toastOnMain(activityRef, app.getString(R.string.update_found, release.version))
        val result = try {
            downloadAndVerify(app, release, notifyProgress = true)
        } catch (e: Exception) {
            Log.w(TAG, "downloadAndVerify failed", e)
            cancelNotification(app)
            prefs.edit { remove(KEY_READY_VERSION); remove(KEY_READY_PATH) }
            if (manual) toastOnMain(activityRef, app.getString(R.string.update_download_failed, e.message ?: ""))
            return
        }
        prefs.edit {
            putString(KEY_READY_VERSION, result.version)
            putString(KEY_READY_PATH, result.file.absolutePath)
            remove(KEY_PROMPTED_VERSION)
        }
        postReadyNotification(app, result.version, result.file)
        val activity = activityRef?.get()
        if (manual && activity != null && !activity.isFinishing && !activity.isDestroyed) {
            main.post {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showInstallDialog(activity, result.version, result.file)
                }
            }
        }
    }

    private fun fetchLatestRelease(context: Context): ReleaseInfo? {
        try {
            val conn = openConnection(API_URL, "application/vnd.github+json")
            try {
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(body)
                    val version = normalizeVersion(json.optString("tag_name"))
                    val assetsJson = json.optJSONArray("assets")
                    if (version.isNotBlank() && assetsJson != null) {
                        val assets = ArrayList<Pair<String, String>>()
                        for (i in 0 until assetsJson.length()) {
                            val item = assetsJson.optJSONObject(i) ?: continue
                            val name = item.optString("name").trim()
                            val url = item.optString("browser_download_url").trim()
                            if (name.isNotEmpty() && url.isNotEmpty()) assets.add(name to url)
                        }
                        pickAsset(assets, version)?.let { (name, url) ->
                            return ReleaseInfo(version, name, url)
                        }
                    }
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "GitHub API unavailable, trying release page", e)
        }
        // Запасной путь, если API GitHub недоступен/упёрлись в лимит: узнаём тег из
        // редиректа страницы /releases/latest и проверяем наличие APK под ABI.
        return runCatching {
            val conn = openConnection(LATEST_PAGE_URL, "text/html")
            val code: Int
            val finalUrl: String
            try {
                code = conn.responseCode
                finalUrl = conn.url.toString()
            } finally {
                runCatching { conn.disconnect() }
            }
            if (code != HttpURLConnection.HTTP_OK) return@runCatching null
            val tag = finalUrl.trimEnd('/').substringAfterLast("/").trim()
            val version = normalizeVersion(tag)
            if (version.isBlank()) return@runCatching null
            val names = abiCandidates().map { "shadow-link-$version-$it.apk" } +
                "shadow-link-$version-universal.apk"
            for (name in names) {
                val url = "https://github.com/$REPO/releases/download/$tag/$name"
                if (headExists(url)) return@runCatching ReleaseInfo(version, name, url)
            }
            null
        }.getOrNull()
    }

    private fun pickAsset(assets: List<Pair<String, String>>, version: String): Pair<String, String>? {
        for (abi in abiCandidates()) {
            assets.firstOrNull { it.first == "shadow-link-$version-$abi.apk" }?.let { return it }
        }
        assets.firstOrNull { it.first == "shadow-link-$version-universal.apk" }?.let { return it }
        for (abi in abiCandidates()) {
            assets.firstOrNull { it.first.startsWith("shadow-link-") && it.first.endsWith("-$abi.apk") }
                ?.let { return it }
        }
        return assets.firstOrNull { it.first.startsWith("shadow-link-") && it.first.endsWith(".apk") }
    }

    private fun abiCandidates(): List<String> {
        val known = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        val result = ArrayList<String>()
        for (abi in Build.SUPPORTED_ABIS) {
            if (abi in known && abi !in result) result.add(abi)
        }
        for (abi in known) if (abi !in result) result.add(abi)
        return result
    }

    private fun downloadAndVerify(context: Context, release: ReleaseInfo, notifyProgress: Boolean): DownloadResult {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val finalFile = File(dir, "shadow-link-${release.version}.apk")
        val partFile = File(dir, "shadow-link-${release.version}.apk.part")
        if (finalFile.isFile) {
            val existingError = validateApk(context, finalFile, release.version)
            if (existingError == null) return DownloadResult(release.version, finalFile)
            runCatching { finalFile.delete() }
        }
        dir.listFiles()?.forEach { f ->
            if (f != finalFile && f != partFile && (f.name.endsWith(".apk") || f.name.endsWith(".part"))) {
                runCatching { f.delete() }
            }
        }
        runCatching { if (partFile.exists()) partFile.delete() }
        var conn: HttpURLConnection? = null
        try {
            conn = openConnection(release.url, "application/octet-stream")
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastNotifyAt = 0L
            if (notifyProgress) postDownloadProgress(context, release.version, -1)
            conn.inputStream.use { input ->
                partFile.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (notifyProgress && now - lastNotifyAt >= 700L) {
                            lastNotifyAt = now
                            val percent = if (total > 0L) ((downloaded * 100L) / total).toInt() else -1
                            postDownloadProgress(context, release.version, percent)
                        }
                    }
                    out.flush()
                }
            }
            if (downloaded <= 0L) throw IllegalStateException("пустой файл")
            val error = validateApk(context, partFile, release.version)
            if (error != null) throw SecurityException(error)
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            return DownloadResult(release.version, finalFile)
        } finally {
            runCatching { conn?.disconnect() }
            runCatching { if (partFile.exists()) partFile.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun validateApk(context: Context, file: File, expectedVersion: String): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive: PackageInfo? = pm.getPackageArchiveInfo(file.absolutePath, flags)
        if (archive == null) return "не удалось прочитать APK"
        if (archive.packageName != context.packageName) return "APK от другого приложения"
        val archiveVersion = archive.versionName.orEmpty()
        if (archiveVersion != expectedVersion) {
            return "версия в APK ($archiveVersion) не совпадает с ожидаемой ($expectedVersion)"
        }
        if (!isNewerVersion(archiveVersion, BuildConfig.VERSION_NAME)) {
            return "версия в APK не новее установленной"
        }
        val installed: PackageInfo? = pm.getPackageInfo(context.packageName, flags)
        val archiveSigners = signerDigests(archive)
        val installedSigners = installed?.let { signerDigests(it) }.orEmpty()
        if (archiveSigners.isEmpty() || installedSigners.isEmpty() || archiveSigners != installedSigners) {
            return "подпись APK не совпадает с установленным приложением"
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }
        return signatures.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.toSet()
    }

    private fun normalizeVersion(raw: String): String {
        val t = raw.trim().removePrefix("v").removePrefix("V")
        return Regex("^(\\d+(?:\\.\\d+){1,3})").find(t)?.groupValues?.get(1).orEmpty()
    }

    private fun isNewerVersion(candidate: String, current: String): Boolean {
        val a = Regex("\\d+").findAll(candidate).map { it.value.toIntOrNull() ?: 0 }.toList()
        val b = Regex("\\d+").findAll(current).map { it.value.toIntOrNull() ?: 0 }.toList()
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    // ------------------------------------------------------------------ notifications / install

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.update_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.update_channel_description)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun postDownloadProgress(context: Context, version: String, percent: Int) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_downloading_title))
            .setContentText(
                if (percent >= 0) context.getString(R.string.update_downloading_text, version, percent)
                else context.getString(R.string.update_downloading, version)
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (percent in 0..100) builder.setProgress(100, percent, false)
        else builder.setProgress(0, 0, true)
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build()) }
    }

    private fun postReadyNotification(context: Context, version: String, file: File) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val pending = buildInstallPendingIntent(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_ready_notification_title, version))
            .setContentText(context.getString(R.string.update_ready_notification_text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pending)
            .addAction(R.drawable.ic_notification, context.getString(R.string.update_install), pending)
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build()) }
    }

    private fun cancelNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun buildInstallPendingIntent(context: Context): PendingIntent {
        val app = context.applicationContext
        val intent = Intent(app, MainActivity::class.java).apply {
            action = "com.shadowlink.action.INSTALL_UPDATE"
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_INSTALL_UPDATE, true)
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(app, 2412, intent, flags)
    }

    private fun maybePromptReady(activity: Activity) {
        val prefs = activity.getPreferences()
        val version = prefs.getString(KEY_READY_VERSION, "").orEmpty()
        val path = prefs.getString(KEY_READY_PATH, "").orEmpty()
        if (version.isBlank() || path.isBlank()) return
        if (!isNewerVersion(version, BuildConfig.VERSION_NAME)) return
        val file = File(path)
        if (!file.isFile) return
        if (prefs.getString(KEY_PROMPTED_VERSION, "") == version) return
        prefs.edit { putString(KEY_PROMPTED_VERSION, version) }
        showInstallDialog(activity, version, file)
    }

    private fun showInstallDialog(activity: Activity, version: String, file: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_ready_dialog_title, version))
                .setMessage(R.string.update_ready_dialog_message)
                .setPositiveButton(R.string.update_install) { _, _ -> installApk(activity, file) }
                .setNegativeButton(R.string.update_later, null)
                .show()
        }
    }

    fun installApk(context: Context, file: File): Boolean {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !app.packageManager.canRequestPackageInstalls()) {
            toastOnMain(null, app.getString(R.string.update_allow_install), app)
            runCatching {
                val settings = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(settings)
            }.onFailure { Log.w(TAG, "cannot open unknown-sources settings", it) }
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            cancelNotification(app)
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot launch installer", e)
            toastOnMain(null, app.getString(R.string.update_install_failed, e.message ?: ""), app)
            false
        }
    }

    private fun cleanupOldFiles(context: Context) {
        val prefs = context.getPreferences()
        val readyVersion = prefs.getString(KEY_READY_VERSION, "").orEmpty()
        val readyPath = prefs.getString(KEY_READY_PATH, "").orEmpty()
        if (readyVersion.isNotBlank() && !isNewerVersion(readyVersion, BuildConfig.VERSION_NAME)) {
            runCatching { File(readyPath).takeIf { it.isFile }?.delete() }
            prefs.edit {
                remove(KEY_READY_VERSION)
                remove(KEY_READY_PATH)
                remove(KEY_PROMPTED_VERSION)
            }
        }
        val dir = File(context.filesDir, "updates")
        if (!dir.isDirectory) return
        val keep = prefs.getString(KEY_READY_PATH, "").orEmpty()
        dir.listFiles()?.forEach { f ->
            if (f.absolutePath != keep && (f.name.endsWith(".apk") || f.name.endsWith(".part"))) {
                runCatching { f.delete() }
            }
        }
    }

    // ------------------------------------------------------------------ network helper

    private fun openConnection(url: String, accept: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "ShadowLink-Android/${BuildConfig.VERSION_NAME}")
        conn.setRequestProperty("Accept", accept)
        return conn
    }

    private fun headExists(url: String): Boolean {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "ShadowLink-Android/${BuildConfig.VERSION_NAME}")
                conn.responseCode in 200..299
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun toastOnMain(activityRef: WeakReference<Activity>?, text: String, appContext: Context? = null) {
        main.post {
            val activity = activityRef?.get()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
            } else if (appContext != null) {
                Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
            }
        }
    }
}
