package com.anotherzone.azcinema

import android.app.Activity
import android.graphics.Bitmap
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var transferServer: TransferServer
    private lateinit var telegramManager: TelegramManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Build and display the TV interface before starting background services.
        // A Telegram/TDLib or local-server startup problem must not prevent the cinema UI
        // from opening on the TV.
        telegramManager = TelegramManager.get(this)
        transferServer = TransferServer(this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = true
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.addJavascriptInterface(AZBridge(), "AZCinema")
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        setContentView(web)
        // Always load the local home page so a recreated activity cannot restore
        // an obsolete companion QR/token from an earlier server instance.
        web.loadUrl("file:///android_asset/index.html")
        web.requestFocus()

        // Keep remote control and TV-side command handling alive independently
        // of the Activity and its WebView lifecycle.
        try {
            val remoteIntent = Intent(this, RemoteCompanionService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(remoteIntent) else startService(remoteIntent)
        } catch (t: Throwable) {
            android.util.Log.e("AZCINEMA_STARTUP", "Remote companion service failed to start", t)
        }

        // Keep the existing LAN companion available while the TV interface is open.
        Thread({
            try {
                transferServer.start()
                android.util.Log.i("AZCINEMA_STARTUP", "Local phone companion server listening on port 8765")
            } catch (t: Throwable) {
                android.util.Log.e("AZCINEMA_STARTUP", "Local phone transfer server failed to start", t)
            }
        }, "AZ-Cinema-Transfer-Server").start()

        Thread({
            try {
                telegramManager.start()
            } catch (t: Throwable) {
                android.util.Log.e("AZCINEMA_STARTUP", "Telegram service failed to start", t)
            }
        }, "AZ-Cinema-Telegram").start()
    }

    inner class AZBridge {
        @JavascriptInterface fun getTransferUrl(): String = transferServer.remoteCompanionUrl()
        @JavascriptInterface fun getTransferQrDataUrl(): String = createQrDataUrl(transferServer.remoteCompanionUrl())
        private fun telegramBridge(action: String, call: () -> String): String = try {
            call()
        } catch (t: Throwable) {
            telegramManager.reportBridgeFailure(action, t)
        }
        @JavascriptInterface fun getTelegramStatusJson(): String = telegramBridge("status") { telegramManager.statusJson() }
        @JavascriptInterface fun refreshTelegramStatus(): String = telegramBridge("status refresh") { telegramManager.refreshStatus() }
        @JavascriptInterface fun startTelegramQrLogin(): String = telegramBridge("QR login") { telegramManager.startQrLogin() }
        @JavascriptInterface fun submitTelegramPhone(phone: String): String = telegramBridge("phone login") { telegramManager.submitPhone(phone) }
        @JavascriptInterface fun submitTelegramCode(code: String): String = telegramBridge("code verification") { telegramManager.submitCode(code) }
        @JavascriptInterface fun submitTelegramPassword(password: String): String = telegramBridge("password verification") { telegramManager.submitPassword(password) }
        @JavascriptInterface fun getTelegramQrDataUrl(): String = telegramBridge("QR display") { telegramManager.currentQrLink().takeIf { it.isNotBlank() }?.let { createQrDataUrl(it) }.orEmpty() }
        @JavascriptInterface fun openTelegram() {
            runOnUiThread { startActivity(Intent(this@MainActivity, TelegramActivity::class.java)) }
        }
        @JavascriptInterface fun updateApp() {
            runOnUiThread { AppUpdater(this@MainActivity).checkAndInstall() }
        }
        @JavascriptInterface fun enqueueTelegramDownload(fileId: Int, name: String): String = telegramBridge("movie download") { telegramManager.enqueueDownload(fileId, name) }
        @JavascriptInterface fun startMovieScan(): String {
            return try {
                val intent = Intent(this@MainActivity, BackgroundScanService::class.java).setAction(BackgroundScanService.ACTION_START_SCAN)
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
                BackgroundScanService.statusJson()
            } catch (t: Throwable) {
                JSONObject().put("running", false).put("message", "Could not start background scan: " + (t.message ?: "service error")).toString()
            }
        }
        @JavascriptInterface fun getMovieScanStatus(): String = BackgroundScanService.statusJson()
        @JavascriptInterface fun getMovieScanResults(): String = BackgroundScanService.resultsJson()
        @JavascriptInterface fun getStorageJson(): String {
            // Re-scan the real on-disk library whenever requested; never infer counts
            // from UI rails, cached cards, or Telegram's transient download queue.
            val movies = allLibraryVideos("Movies")
            val episodes = allLibraryVideos("TV Shows")
            val storage = LibraryStorage.storageJson(this@MainActivity)
            storage.put("libraryBytes", movies.sumOf { it.length() } + episodes.sumOf { it.length() })
                .put("movieBytes", movies.sumOf { it.length() })
                .put("episodeBytes", episodes.sumOf { it.length() })
                .put("movieCount", movies.size)
                .put("episodeCount", episodes.size)
                .put("videoCount", movies.size + episodes.size)
            return storage.toString()
        }
        @JavascriptInterface fun getMovieInventoryJson(): String {
            val files = allLibraryVideos("Movies")
            val arr = JSONArray()
            files.forEach { file ->
                arr.put(JSONObject()
                    .put("name", file.name.substringAfter("_", file.name))
                    .put("path", file.absolutePath)
                    .put("sizeLabel", readableSize(file.length()))
                    .put("bytes", file.length())
                    .put("modifiedAt", file.lastModified())
                    .put("isMkv", file.extension.equals("mkv", true)))
            }
            return arr.toString()
        }
        @JavascriptInterface fun getVideosJson(category: String): String {
            val dirs = libraryDirs(category)
            val files = dirs.flatMap { allVideos(it) }.distinctBy { it.absolutePath }
            val arr = JSONArray()
            files.forEach { f ->
                val rootDir = LibraryStorage.rootForFile(this@MainActivity, f) ?: dirs.first()
                val categoryRoot = File(rootDir, if (category == "TV Shows") "TV Shows" else "Movies")
                val relative = f.relativeTo(categoryRoot).invariantSeparatorsPath
                val parts = relative.split("/")
                val show = if (category == "TV Shows" && parts.size >= 3) parts[0] else ""
                val season = if (category == "TV Shows" && parts.size >= 3) parts[1] else ""
                arr.put(JSONObject()
                    .put("name", f.name.substringAfter("_", f.name))
                    .put("path", f.absolutePath)
                    .put("sizeLabel", readableSize(f.length()))
                    .put("bytes", f.length())
                    .put("modifiedAt", f.lastModified())
                    .put("isMkv", f.extension.equals("mkv", true))
                    .put("show", show)
                    .put("season", season))
            }
            return arr.toString()
        }
        @JavascriptInterface fun playUrl(url: String) {
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return
            runOnUiThread { launchPlayer(arrayOf(url), 0, true) }
        }
        @JavascriptInterface fun playCategory(category: String, index: Int) {
            val files = allLibraryVideos(category)
            if (files.isNotEmpty()) runOnUiThread {
                val selected = files[index.coerceIn(0, files.lastIndex)]
                recordRecentlyPlayed(selected)
                launchPlayer(files.map { it.absolutePath }.toTypedArray(), index.coerceIn(0, files.lastIndex), false)
            }
        }
        @JavascriptInterface fun playVideoPath(path: String) {
            try {
                val target = File(path).canonicalFile
                if (!target.isFile || !isVideo(target) || !LibraryStorage.isManagedFile(this@MainActivity, target)) return
                recordRecentlyPlayed(target)
                runOnUiThread { launchPlayer(arrayOf(target.absolutePath), 0, false) }
            } catch (_: Exception) { }
        }
        @JavascriptInterface fun getRecentlyPlayedJson(): String = recentlyPlayedJson()
        @JavascriptInterface fun playFolder(show: String, season: String, index: Int) {
            try {
                val files = libraryDirs("TV Shows").flatMap { baseDir ->
                    val base = baseDir.canonicalFile
                    val safeShow = File(base, show).canonicalFile
                    if (!safeShow.canonicalPath.startsWith(base.canonicalPath + File.separator)) emptyList()
                    else {
                        val safeSeason = File(safeShow, season).canonicalFile
                        if (!safeSeason.canonicalPath.startsWith(safeShow.canonicalPath + File.separator)) emptyList()
                        else safeSeason.listFiles()?.filter { it.isFile && isVideo(it) } ?: emptyList()
                    }
                }.sortedBy { it.name.substringAfter("_").lowercase() }
                if (files.isNotEmpty()) runOnUiThread {
                    val selected = files[index.coerceIn(0, files.lastIndex)]
                    recordRecentlyPlayed(selected)
                    launchPlayer(files.map { it.absolutePath }.toTypedArray(), index.coerceIn(0, files.lastIndex), false)
                }
            } catch (_: Exception) { }
        }
        @JavascriptInterface fun deleteVideo(path: String): Boolean {
            return try {
                val target = File(path).canonicalFile
                target.isFile && LibraryStorage.isManagedFile(this@MainActivity, target) &&
                    target.delete().also { deleted -> if (deleted) removeRecentlyPlayed(target) }
            } catch (_: Exception) { false }
        }
        @JavascriptInterface fun deleteFolder(show: String, season: String): Boolean {
            return try {
                val candidates = libraryDirs("TV Shows").mapNotNull { baseDir ->
                    val base = baseDir.canonicalFile
                    val showDir = File(base, show).canonicalFile
                    if (!showDir.canonicalPath.startsWith(base.canonicalPath + File.separator)) null
                    else {
                        val target = if (season.isBlank()) showDir else File(showDir, season).canonicalFile
                        if (season.isNotBlank() && !target.canonicalPath.startsWith(showDir.canonicalPath + File.separator)) null
                        else target.takeIf { it.isDirectory }?.let { Triple(it, showDir, base) }
                    }
                }
                if (candidates.isEmpty()) return false
                var anyDeleted = false
                candidates.forEach { (target, showDir, _) ->
                    val deleted = target.deleteRecursively()
                    if (deleted) { anyDeleted = true; removeRecentlyPlayed(target) }
                    if (season.isNotBlank() && showDir.exists() && showDir.listFiles().isNullOrEmpty()) showDir.delete()
                }
                anyDeleted
            } catch (_: Exception) { false }
        }
    }

    private fun createQrDataUrl(value: String): String {
        val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 360, 360, hints)
        val bitmap = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
        for (y in 0 until 360) for (x in 0 until 360) {
            bitmap.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        return "data:image/png;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    private fun libraryDir(category: String): File = LibraryStorage.categoryDir(this, category)

    private fun libraryDirs(category: String): List<File> = LibraryStorage.categoryDirs(this, category)

    private fun allLibraryVideos(category: String): List<File> =
        libraryDirs(category).flatMap { allVideos(it) }.distinctBy { it.absolutePath }
            .sortedBy { it.name.substringAfter("_").lowercase() }

    private fun recentPrefs() = getSharedPreferences("azcinema_recently_played", MODE_PRIVATE)

    @Synchronized
    private fun recordRecentlyPlayed(file: File) {
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return
        if (!target.isFile || !LibraryStorage.isManagedFile(this, target)) return
        val old = runCatching { JSONArray(recentPrefs().getString("paths", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val paths = (0 until old.length()).mapNotNull { old.optString(it).takeIf(String::isNotBlank) }
            .filterNot { it == target.absolutePath }
        recentPrefs().edit().putString("paths", JSONArray((listOf(target.absolutePath) + paths).take(30)).toString()).apply()
    }

    @Synchronized
    private fun removeRecentlyPlayed(target: File) {
        val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return
        val old = runCatching { JSONArray(recentPrefs().getString("paths", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val kept = (0 until old.length()).mapNotNull { old.optString(it).takeIf(String::isNotBlank) }
            .filterNot { path ->
                val candidate = runCatching { File(path).canonicalFile }.getOrNull() ?: return@filterNot false
                candidate == canonical || candidate.canonicalPath.startsWith(canonical.canonicalPath + File.separator)
            }
        recentPrefs().edit().putString("paths", JSONArray(kept).toString()).apply()
    }

    private fun recentlyPlayedJson(): String {
        val old = runCatching { JSONArray(recentPrefs().getString("paths", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val result = JSONArray()
        val valid = ArrayList<String>()
        for (i in 0 until old.length()) {
            val file = runCatching { File(old.optString(i)).canonicalFile }.getOrNull() ?: continue
            if (!file.isFile || !isVideo(file) || !LibraryStorage.isManagedFile(this, file)) continue
            valid.add(file.absolutePath)
            val owningRoot = LibraryStorage.rootForFile(this, file) ?: continue
            val category = if (file.canonicalPath.startsWith(File(owningRoot, "TV Shows").canonicalPath + File.separator)) "TV Shows" else "Movies"
            result.put(JSONObject().put("name", file.name.substringAfter("_", file.name))
                .put("path", file.absolutePath).put("category", category)
                .put("sizeLabel", readableSize(file.length())).put("bytes", file.length())
                .put("isMkv", file.extension.equals("mkv", true)))
        }
        if (valid.size != old.length()) recentPrefs().edit().putString("paths", JSONArray(valid).toString()).apply()
        return result.toString()
    }

    private fun allVideos(dir: File): List<File> =
        (dir.listFiles()?.toList() ?: emptyList()).flatMap { f ->
            if (f.isDirectory) allVideos(f) else if (isVideo(f)) listOf(f) else emptyList()
        }.sortedBy { it.name.substringAfter("_").lowercase() }

    private fun isVideo(file: File): Boolean =
        file.extension.lowercase() in setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "mpg", "mpeg")

    private fun launchPlayer(items: Array<String>, index: Int, isUrl: Boolean) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra("items", ArrayList(items.toList()))
            putExtra("index", index)
            putExtra("isUrl", isUrl)
        })
    }

    private fun readableSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) String.format("%.1f GB", mb / 1024) else String.format("%.0f MB", mb)
    }

    override fun onResume() {
        super.onResume()
        promptForUsbStorage()
        val prefs = getSharedPreferences("azcinema_updates", MODE_PRIVATE)
        val allowed = android.os.Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()
        val returningFromSettings = prefs.getBoolean("awaiting_install_permission", false)
        if (returningFromSettings) prefs.edit().putBoolean("awaiting_install_permission", false).apply()
        if (allowed && (returningFromSettings || !prefs.getBoolean("install_permission_notice_shown", false))) {
            prefs.edit().putBoolean("install_permission_notice_shown", true).apply()
            android.widget.Toast.makeText(this, "Install permission is enabled. AZ CINEMA can check for and install GitHub updates. Choose CHECK FOR UPDATES.", android.widget.Toast.LENGTH_LONG).show()
        } else if (returningFromSettings && !allowed) {
            android.widget.Toast.makeText(this, "Install permission is still off. Enable it in Android settings, then return to AZ CINEMA.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun promptForUsbStorage() {
        val usbFiles = LibraryStorage.availableUsbFilesDir(this) ?: return
        val prefs = getSharedPreferences("azcinema_storage", MODE_PRIVATE)
        val path = usbFiles.absolutePath
        if (prefs.getString("last_prompted_usb_path", "") == path) return
        prefs.edit().putString("last_prompted_usb_path", path).apply()
        android.app.AlertDialog.Builder(this)
            .setTitle("External storage detected")
            .setMessage("AZ CINEMA found a USB storage device. Use it for your movie library and newly saved downloads? Existing internal movies will remain untouched.")
            .setPositiveButton("ALLOW STORAGE") { _, _ ->
                LibraryStorage.setUsbEnabled(this, true)
                android.widget.Toast.makeText(this, "USB storage enabled for AZ CINEMA. New completed downloads will be saved there when the drive is available.", android.widget.Toast.LENGTH_LONG).show()
                web.evaluateJavascript("if(window.refreshStorage){window.refreshStorage()}else{location.reload()}", null)
            }
            .setNegativeButton("NOT NOW", null)
            .show()
    }

    override fun onDestroy() {
        try { transferServer.stop() } catch (_: Exception) { }
        web.destroy()
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) { web.saveState(outState); super.onSaveInstanceState(outState) }
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && web.canGoBack()) { web.goBack(); return true }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        fun localIp(): String {
            try {
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                    .filter { it.isUp && !it.isLoopback }
                    .sortedBy { intf ->
                        when (intf.name.lowercase()) {
                            "wlan0", "wifi" -> 0
                            "eth0", "ethernet" -> 1
                            else -> 2
                        }
                    }
                for (intf in interfaces) {
                    val address = Collections.list(intf.inetAddresses).firstOrNull {
                        !it.isLoopbackAddress && !it.isLinkLocalAddress && it.hostAddress?.contains(':') == false
                    }
                    if (address != null) return address.hostAddress!!
                }
            } catch (_: Exception) { }
            return "TV-IP-NOT-FOUND"
        }
    }
}
