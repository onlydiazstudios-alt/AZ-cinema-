package com.anotherzone.azcinema

import android.app.Activity
import android.app.PendingIntent
import android.app.ProgressDialog
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

class AppUpdater(private val activity: Activity) {
    fun checkAndInstall() {
        val progress = ProgressDialog(activity).apply {
            setTitle("AZ CINEMA updater")
            setMessage("Connecting to GitHub…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(true)
            setProgress(0)
            setMax(100)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            show()
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val checkStartedAt = android.os.SystemClock.elapsedRealtime()
        var currentMessage = "STEP 1 OF 5 — Connecting to GitHub and searching for the latest AZ CINEMA release…"
        val progressTicker = object : Runnable {
            override fun run() {
                if (activity.isFinishing || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed) || !progress.isShowing) return
                val elapsed = (android.os.SystemClock.elapsedRealtime() - checkStartedAt) / 1000L
                progress.setMessage("$currentMessage\n\nElapsed: ${formatDuration(elapsed)}")
                mainHandler.postDelayed(this, 1000)
            }
        }
        mainHandler.post(progressTicker)

        fun updateProgress(message: String, percent: Int? = null) {
            currentMessage = message
            mainHandler.post {
                if (activity.isFinishing || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@post
                if (!progress.isShowing) return@post
                progress.setMessage("$message\n\nElapsed: ${formatDuration((android.os.SystemClock.elapsedRealtime() - checkStartedAt) / 1000L)}")
                progress.setIndeterminate(percent == null)
                if (percent != null) progress.progress = percent.coerceIn(0, 100)
            }
        }

        fun closeProgress() {
            mainHandler.post {
                mainHandler.removeCallbacks(progressTicker)
                if (progress.isShowing) progress.dismiss()
            }
        }

        Thread({
            var apk: File? = null
            try {
                updateProgress("STEP 1 OF 5 — Connecting to GitHub and searching for the latest AZ CINEMA release…")
                val releaseConnection = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 25000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "AZ-CINEMA-Android")
                }
                val releaseText = try {
                    val code = releaseConnection.responseCode
                    val stream = if (code in 200..299) releaseConnection.inputStream else releaseConnection.errorStream
                    val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (code !in 200..299) throw Exception("GitHub returned HTTP $code: ${body.take(160)}")
                    body
                } finally {
                    releaseConnection.disconnect()
                }

                updateProgress("STEP 2 OF 5 — Release found. Checking the official stable AZ CINEMA release and matching this TV’s CPU architecture…")
                val release = JSONObject(releaseText)
                if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
                    throw Exception("The GitHub release is not marked as a stable release")
                }
                val releaseTag = release.optString("tag_name")
                if (releaseTag != EXPECTED_TAG) throw Exception("Unexpected release tag: $releaseTag")

                val assets = release.optJSONArray("assets") ?: throw Exception("GitHub release has no APK assets")
                val assetNames = Build.SUPPORTED_ABIS.map { "app-" + it + "-debug.apk" } +
                    listOf("app-universal-debug.apk", "app-debug.apk")
                var downloadUrl: String? = null
                var expectedDigest: String? = null
                var selectedAsset = ""
                for (preferred in assetNames) {
                    for (i in 0 until assets.length()) {
                        val item = assets.getJSONObject(i)
                        if (item.optString("name") == preferred) {
                            downloadUrl = item.optString("browser_download_url")
                            expectedDigest = item.optString("digest")
                                .takeIf { it.startsWith("sha256:") }
                                ?.substringAfter("sha256:")
                            selectedAsset = preferred
                            break
                        }
                    }
                    if (!downloadUrl.isNullOrBlank()) break
                }
                if (downloadUrl.isNullOrBlank()) throw Exception("The latest release has no APK compatible with this TV")

                @Suppress("DEPRECATION")
                val currentInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
                val currentCode = if (Build.VERSION.SDK_INT >= 28) currentInfo.longVersionCode else currentInfo.versionCode.toLong()

                updateProgress("STEP 3 OF 5 — Preparing the " + selectedAsset + " build for this TV…")
                apk = File(activity.cacheDir, "az-cinema-update.apk")
                apk.delete()
                val download = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20000
                    readTimeout = 120000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "AZ-CINEMA-Android")
                }
                try {
                    val code = download.responseCode
                    if (code !in 200..299) throw Exception("APK download failed (HTTP $code)")
                    val totalBytes = download.contentLengthLong
                    updateProgress(
                        if (totalBytes > 0) "STEP 3 OF 5 — Downloading AZ CINEMA APK (0% · 0 MB of ${formatMb(totalBytes)} MB)…"
                        else "STEP 3 OF 5 — Downloading AZ CINEMA APK…"
                    , if (totalBytes > 0) 0 else null)

                    var downloaded = 0L
                    val downloadStartedAt = android.os.SystemClock.elapsedRealtime()
                    var lastUiUpdate = 0L
                    download.inputStream.use { input ->
                        apk!!.outputStream().buffered().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloaded += count
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastUiUpdate >= 350) {
                                    lastUiUpdate = now
                                    if (totalBytes > 0) {
                                        val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                        updateProgress("STEP 3 OF 5 — Downloading AZ CINEMA APK ($pct% · ${formatMb(downloaded)} MB of ${formatMb(totalBytes)} MB${estimateRemaining(totalBytes, downloaded, downloadStartedAt)})…", pct)
                                    } else {
                                        updateProgress("STEP 3 OF 5 — Downloading AZ CINEMA APK (${formatMb(downloaded)} MB received)…")
                                    }
                                }
                            }
                        }
                    }
                    if (totalBytes > 0 && downloaded != totalBytes) {
                        throw Exception("Download ended early: received ${formatMb(downloaded)} MB of ${formatMb(totalBytes)} MB")
                    }
                } finally {
                    download.disconnect()
                }

                if (apk!!.length() < 20L * 1024L * 1024L) throw Exception("APK download is incomplete (${formatMb(apk!!.length())} MB)")

                updateProgress("STEP 4 OF 5 — Download complete. Verifying APK checksum and file integrity…", 0)
                if (expectedDigest != null) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    val total = apk!!.length()
                    var checked = 0L
                    val verifyStartedAt = android.os.SystemClock.elapsedRealtime()
                    var lastUiUpdate = 0L
                    apk!!.inputStream().buffered().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            checked += count
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastUiUpdate >= 350) {
                                lastUiUpdate = now
                                val pct = ((checked * 100) / total).toInt().coerceIn(0, 100)
                                updateProgress("STEP 4 OF 5 — Verifying SHA-256 checksum ($pct% · ${formatMb(checked)} MB of ${formatMb(total)} MB${estimateRemaining(total, checked, verifyStartedAt)})…", pct)
                            }
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expectedDigest, ignoreCase = true)) {
                        throw Exception("APK integrity check failed. Nothing was installed.")
                    }
                } else {
                    updateProgress("STEP 4 OF 5 — GitHub did not provide a checksum. Checking APK package integrity…")
                }

                updateProgress("STEP 5 OF 5 — Checking the APK package and version…", 100)
                @Suppress("DEPRECATION")
                val archive = activity.packageManager.getPackageArchiveInfo(apk!!.absolutePath, 0)
                    ?: throw Exception("Downloaded APK is invalid or damaged")
                if (archive.packageName != activity.packageName) throw Exception("Downloaded APK is not AZ CINEMA")

                val newCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
                if (newCode <= currentCode) {
                    apk!!.delete()
                    closeProgress()
                    mainHandler.post {
                        Toast.makeText(
                            activity,
                            "You're up to date. Installed build: $currentCode; GitHub build: $newCode.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@Thread
                }

                updateProgress("Update build $newCode is verified. Opening Android's installation confirmation…", 100)
                mainHandler.post {
                    if (progress.isShowing) progress.dismiss()
                    install(apk!!)
                }
            } catch (e: Exception) {
                apk?.delete()
                closeProgress()
                mainHandler.post {
                    if (!activity.isFinishing) {
                        Toast.makeText(activity, "Update failed: ${e.message ?: "unknown error"}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "AZ-Cinema-Updater").start()
    }

    private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

    private fun formatDuration(seconds: Long): String {
        val minutes = seconds / 60
        val remaining = seconds % 60
        return if (minutes > 0) String.format(Locale.US, "%d min %02d sec", minutes, remaining)
        else String.format(Locale.US, "%d sec", remaining)
    }

    private fun estimateRemaining(totalBytes: Long, completedBytes: Long, startedAt: Long): String {
        if (totalBytes <= 0L || completedBytes <= 0L || completedBytes >= totalBytes) return ""
        val elapsed = ((android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)) / 1000.0
        val rate = completedBytes / elapsed
        if (rate <= 0.0) return ""
        val seconds = ((totalBytes - completedBytes) / rate).toLong()
        return " · about ${formatDuration(seconds)} left"
    }

    private fun install(apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activity.getSharedPreferences("azcinema_updates", Activity.MODE_PRIVATE)
                .edit().putBoolean("awaiting_install_permission", true).apply()
            Toast.makeText(activity, "Allow AZ CINEMA to install apps, return here, then press CHECK FOR UPDATES again.", Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
            return
        }

        val progress = ProgressDialog(activity).apply {
            setTitle("AZ CINEMA updater")
            setMessage("Preparing Android installation…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(false)
            setMax(100)
            setProgress(0)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            show()
        }
        val handler = Handler(Looper.getMainLooper())

        Thread({
            var sessionId = -1
            try {
                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(activity.packageName)
                    setSize(apk.length())
                }
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    val total = apk.length().coerceAtLeast(1L)
                    var copied = 0L
                    val installCopyStartedAt = android.os.SystemClock.elapsedRealtime()
                    var lastUiUpdate = 0L
                    apk.inputStream().buffered().use { input ->
                        session.openWrite("az-cinema-update.apk", 0, apk.length()).use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                copied += count
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastUiUpdate >= 350) {
                                    lastUiUpdate = now
                                    val pct = ((copied * 100) / total).toInt().coerceIn(0, 100)
                                    handler.post {
                                        if (progress.isShowing) {
                                            progress.setMessage("STEP 5 OF 5 — Sending update to Android installer ($pct% · ${formatMb(copied)} MB of ${formatMb(total)} MB${estimateRemaining(total, copied, installCopyStartedAt)})…")
                                            progress.progress = pct
                                        }
                                    }
                                }
                            }
                            session.fsync(output)
                        }
                    }
                    val callback = Intent(activity, UpdateStatusReceiver::class.java)
                        .setAction("com.anotherzone.azcinema.UPDATE_STATUS")
                    val pending = PendingIntent.getBroadcast(
                        activity,
                        sessionId,
                        callback,
                        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_MUTABLE else 0
                    )
                    handler.post {
                        if (progress.isShowing) {
                            progress.setMessage("APK transferred. Waiting for Android's installation confirmation…")
                            progress.progress = 100
                        }
                    }
                    session.commit(pending.intentSender)
                }
                apk.delete()
                handler.post {
                    if (progress.isShowing) progress.dismiss()
                    Toast.makeText(activity, "Update sent to Android. Confirm the installation prompt on your TV.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                if (sessionId >= 0) try { installerAbandon(sessionId) } catch (_: Exception) { }
                handler.post {
                    if (progress.isShowing) progress.dismiss()
                    Toast.makeText(activity, "Could not start installation: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }, "AZ-Cinema-Installer").start()
    }

    private fun installerAbandon(sessionId: Int) {
        activity.packageManager.packageInstaller.abandonSession(sessionId)
    }

    companion object {
        private const val RELEASE_API = "https://api.github.com/repos/onlydiazstudios-alt/AZ-cinema-/releases/tags/az-cinema-latest"
        private const val EXPECTED_TAG = "az-cinema-latest"
    }
}
