package com.supernova.launcher.features.media

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.supernova.launcher.features.AiEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

// The two APK actions of a media card, in one place:
//
// "Download APK" saves the .apk into the public Downloads folder and stops
// there — nothing is installed, the file is the user's.
//
// "Install" checks the unknown-sources right first (sending the user to
// grant it when it is missing), downloads the apk into Downloads — the
// download this helper started is the one watched for completion — and
// hands it to Android's package installer through the launcher's
// FileProvider. Android 10's scoped storage keeps an app from reading a
// public-Downloads file back by path on some phones, so when the downloaded
// file is not readable the apk is re-fetched into the app's own cache — the
// FileProvider share staging area the installer can always read — and
// installed from there. Only downloads this helper started are watched.
@Suppress("ReturnCount")
class ApkDownloadHelper(private val context: Context) {

    private val downloadManager =
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val pendingInstallIds = mutableSetOf<Long>()

    // What each watched download was for, so the cache fallback can re-fetch
    // it: id -> (source url, file name).
    private val pendingInstallSources = mutableMapOf<Long, Pair<String, String>>()

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id != -1L && pendingInstallIds.remove(id)) {
                val source = pendingInstallSources.remove(id)
                launchPackageInstaller(id, source)
            }
        }
    }

    fun register() {
        ContextCompat.registerReceiver(
            context,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    fun unregister() {
        runCatching { context.unregisterReceiver(downloadReceiver) }
        pendingInstallIds.clear()
        pendingInstallSources.clear()
    }

    // Action 1: saves the APK to the public Downloads folder without
    // installing. Returns the download id (or -1 when it could not start).
    fun downloadOnly(apkUrl: String, fileName: String): Long {
        val safeName = if (fileName.endsWith(".apk")) fileName else "$fileName.apk"
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle(safeName)
            .setDescription("Downloading APK…")
            .setMimeType("application/vnd.android.package-archive")
            // Release hosts (GitHub included) refuse bare download agents.
            .addRequestHeader(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
            )
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
        return runCatching { downloadManager.enqueue(request) }.getOrDefault(-1L)
    }

    // Action 2: checks the install right, downloads the APK, and opens
    // Android's installer when the download finishes. True when the flow
    // started; false when the URL was empty or the right screen was shown
    // instead (the user taps Install again after granting).
    fun downloadAndInstall(apkUrl: String, fileName: String): Boolean {
        if (apkUrl.isBlank()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settingsIntent) }
            return false
        }
        val downloadId = downloadOnly(apkUrl, fileName)
        if (downloadId != -1L) {
            pendingInstallIds.add(downloadId)
            pendingInstallSources[downloadId] = apkUrl to fileName
        }
        return downloadId != -1L
    }

    // A file already in the public Downloads folder for this name, when an
    // earlier tap saved it and this phone lets the app read it back.
    fun existingDownload(fileName: String): File? {
        val safeName = if (fileName.endsWith(".apk")) fileName else "$fileName.apk"
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(dir, safeName)
        return if (file.exists() && file.canRead() && file.length() > 0) file else null
    }

    private fun launchPackageInstaller(downloadId: Long, source: Pair<String, String>?) {
        val localFile = queryDownloadedFile(downloadId)
        if (localFile != null && localFile.canRead() && localFile.length() > 0) {
            installFile(localFile)
            return
        }
        // Scoped storage kept the public file out of reach: re-fetch the apk
        // into the app's own cache (the FileProvider's share staging area)
        // and install from there.
        if (source == null) return
        val (url, name) = source
        val safeName = if (name.endsWith(".apk")) name else "$name.apk"
        AiEngine.appScope.launch {
            val cached = withContext(Dispatchers.IO) { downloadToCache(url, safeName) }
            if (cached != null) {
                withContext(Dispatchers.Main) { installFile(cached) }
            }
        }
    }

    private fun queryDownloadedFile(downloadId: Long): File? {
        val query = DownloadManager.Query().setFilterById(downloadId)
        return downloadManager.query(query)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            if (cursor.getInt(statusIdx) != DownloadManager.STATUS_SUCCESSFUL) return@use null
            val localUriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
            val fileUri = Uri.parse(cursor.getString(localUriIdx))
            File(fileUri.path ?: return@use null)
        }
    }

    // The apk into the app's own cache staging area, so the installer can
    // read it whatever scoped storage does to the public copy. Null when
    // the fetch failed.
    private fun downloadToCache(apkUrl: String, fileName: String): File? = runCatching {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val file = File(dir, fileName)
        val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Strata-Launcher")
        }
        try {
            if (conn.responseCode < HTTP_OK_MIN || conn.responseCode > HTTP_OK_MAX) {
                return@runCatching null
            }
            FileOutputStream(file).use { out ->
                conn.inputStream.use { input -> input.copyTo(out) }
            }
            if (file.length() == 0L) null else file
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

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

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 120_000
        const val HTTP_OK_MIN = 200
        const val HTTP_OK_MAX = 299
    }
}
