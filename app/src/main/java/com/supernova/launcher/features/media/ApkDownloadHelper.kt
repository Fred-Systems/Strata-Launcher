package com.supernova.launcher.features.media

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// The two APK actions of a media card, on the two download paths this phone
// is known to honour:
//
// "Download APK" fetches the file over HTTP into the public Downloads
// folder through MediaStore — the same insert-and-copy the chat's Save
// button uses, which works where the system DownloadManager did not.
//
// "Install" checks the unknown-sources right first (sending the user to
// grant it when it is missing), fetches the apk into the app's own cache —
// the FileProvider share staging area the installer can always read, the
// path the update screen has always used — and hands it to Android's
// package installer. A copy already in the cache is reused instead of
// fetched twice.
//
// No DownloadManager: on the phones that reported failed APK downloads the
// enqueue either threw or produced nothing, while these two paths have
// downloaded files on the same devices every day.
class ApkDownloadHelper(private val context: Context) {

    // Action 1: the apk into the public Downloads folder, via MediaStore.
    // Returns the file's display name, or throws when the fetch failed.
    suspend fun downloadToDownloads(apkUrl: String, fileName: String): String =
        withContext(Dispatchers.IO) {
            if (apkUrl.isBlank()) error("No APK address")
            val safeName = if (fileName.endsWith(".apk", ignoreCase = true)) {
                fileName
            } else {
                "$fileName.apk"
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
                }
            }
            val resolver = context.contentResolver
            val inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Downloads folder is not writable")
            runCatching {
                val conn = open(apkUrl)
                try {
                    if (conn.responseCode < HTTP_OK_MIN || conn.responseCode > HTTP_OK_MAX) {
                        error("HTTP ${conn.responseCode}")
                    }
                    resolver.openOutputStream(inserted)?.use { out ->
                        conn.inputStream.use { it.copyTo(out) }
                    } ?: error("Could not open the new file")
                } finally {
                    conn.disconnect()
                }
            }.onFailure {
                // A half-written entry must not linger in Downloads.
                runCatching { resolver.delete(inserted, null, null) }
            }.getOrThrow()
            safeName
        }

    // Whether Strata may install packages right now (Android 8+ asks
    // per app; before that the right is not gated this way).
    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    // The system screen where that right is granted, for this app.
    fun installPermissionIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // Action 2: the unknown-sources right, then the apk into the cache and
    // Android's installer. True when the installer was opened; false when
    // the grant screen was shown instead (the caller re-checks on return
    // and retries — see AiActivity's installApkCard) or the fetch failed.
    @Suppress("ReturnCount")
    suspend fun downloadAndInstall(apkUrl: String, fileName: String): Boolean {
        if (apkUrl.isBlank()) return false
        if (!canInstall()) {
            installPermissionIntent()?.let { intent ->
                runCatching { context.startActivity(intent) }
            }
            return false
        }
        val safeName = if (fileName.endsWith(".apk", ignoreCase = true)) {
            fileName
        } else {
            "$fileName.apk"
        }
        val cached = cacheFile(safeName)
        val file = if (cached.exists() && cached.length() > 0) {
            cached
        } else {
            withContext(Dispatchers.IO) { fetchToCache(apkUrl, safeName) } ?: return false
        }
        withContext(Dispatchers.Main) { installFile(file) }
        return true
    }

    // Hands an apk to Android's package installer through the launcher's
    // FileProvider (the installer cannot read a file:// URI).
    fun installFile(file: File) {
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(installIntent) }
    }

    // A cached apk an earlier Install already fetched, for reuse.
    fun cachedApk(fileName: String): File? {
        val safeName = if (fileName.endsWith(".apk", ignoreCase = true)) {
            fileName
        } else {
            "$fileName.apk"
        }
        val file = cacheFile(safeName)
        return if (file.exists() && file.length() > 0) file else null
    }

    private fun cacheFile(name: String): File = File(File(context.cacheDir, "share"), name)

    private fun fetchToCache(apkUrl: String, fileName: String): File? {
        val target = cacheFile(fileName)
        target.parentFile?.mkdirs()
        return runCatching {
            val conn = open(apkUrl)
            try {
                if (conn.responseCode < HTTP_OK_MIN || conn.responseCode > HTTP_OK_MAX) {
                    return@runCatching null
                }
                target.outputStream().use { out ->
                    conn.inputStream.use { it.copyTo(out) }
                }
                if (target.length() == 0L) null else target
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    // A browser-shaped request: release hosts refuse bare download agents.
    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "*/*")
        }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 120_000
        const val HTTP_OK_MIN = 200
        const val HTTP_OK_MAX = 299
    }
}
