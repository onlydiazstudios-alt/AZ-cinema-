package com.anotherzone.azcinema

import android.content.Context
import android.os.Build
import android.util.Base64
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Local Telegram client hosted by the TV. The iPhone companion talks to this
 * manager through the token-protected LAN endpoints in TransferServer.
 */
class TelegramManager private constructor(context: Context) {
    private val app = context.applicationContext
    // Run independent Telegram file transfers in parallel. The previous single-thread executor
    // serialized every selected movie, leaving the TV's network and storage underused.
    // Five workers provide useful throughput without flooding TDLib or low-memory TV devices.
    private val executor = Executors.newFixedThreadPool(5)
    private val downloadStates = ConcurrentHashMap<Int, String>()
    private val downloadNames = ConcurrentHashMap<Int, String>()
    @Volatile private var client: Client? = null
    @Volatile private var state = "Starting Telegram…"
    @Volatile private var qrLink = ""
    @Volatile private var ready = false
    @Volatile private var lastError = ""
    @Volatile private var waitingForPhone = false
    @Volatile private var cachedChatsJson = "[]"
    @Volatile private var cachedChatsAt = 0L
    private val earlyUpdates = ConcurrentLinkedQueue<TdApi.Object>()
    private val initLock = Any()

    @Synchronized
    fun start() {
        if (client != null) return
        if (BuildConfig.TELEGRAM_API_ID <= 0 || BuildConfig.TELEGRAM_API_HASH.isBlank()) {
            state = "Telegram API credentials are not configured in this build"
            return
        }
        try {
            state = "Loading Telegram native engine…"
            // Client.java in the pinned TDLib AAR declares native methods but does
            // not load its JNI library itself. Load it before the first Client call.
            System.loadLibrary("tdjni")
            state = "Connecting to Telegram…"
            val created = Client.create(Client.ResultHandler { update ->
                try {
                    synchronized(initLock) { if (client == null) earlyUpdates.add(update) else handleUpdate(update) }
                } catch (t: Throwable) {
                    lastError = "${t.javaClass.name}: ${t.message ?: "no error message"}"
                    state = "Telegram update processing failed"
                    android.util.Log.e("AZCINEMA_TELEGRAM", "TDLib update handler failed", t)
                }
            }, null, null)
            synchronized(initLock) {
                client = created
                while (true) { val pending = earlyUpdates.poll() ?: break; handleUpdate(pending) }
            }
        } catch (t: Throwable) {
            ready = false
            client = null
            state = "Telegram native client failed to start"
            lastError = "${t.javaClass.name}: ${t.message ?: "no error message"}"
            android.util.Log.e("AZCINEMA_TELEGRAM", "TDLib startup failed", t)
        }
    }

    private fun handleUpdate(update: TdApi.Object) {
        when (update.javaClass.simpleName) {
            "UpdateAuthorizationState" -> {
                val auth = field(update, "authorizationState") ?: return
                when (auth.javaClass.simpleName) {
                    "AuthorizationStateWaitTdlibParameters" -> {
                        state = "Preparing secure Telegram database…"
                        sendAsync("SetTdlibParameters", mapOf(
                            "useTestDc" to false,
                            "databaseDirectory" to File(app.filesDir, "telegram/database").apply { mkdirs() }.absolutePath,
                            "filesDirectory" to File(app.filesDir, "telegram/files").apply { mkdirs() }.absolutePath,
                            "databaseEncryptionKey" to databaseKey(),
                            "useFileDatabase" to true,
                            "useChatInfoDatabase" to true,
                            "useMessageDatabase" to true,
                            "useSecretChats" to false,
                            "apiId" to BuildConfig.TELEGRAM_API_ID,
                            "apiHash" to BuildConfig.TELEGRAM_API_HASH,
                            "systemLanguageCode" to "en",
                            "deviceModel" to "Android TV",
                            "systemVersion" to Build.VERSION.RELEASE,
                            "applicationVersion" to "AZ CINEMA 1.9"
                        ))
                    }
                    "AuthorizationStateWaitPhoneNumber" -> {
                        qrLink = ""
                        waitingForPhone = true
                        lastError = ""
                        state = "Choose QR login or enter your Telegram phone number"
                    }
                    "AuthorizationStateWaitOtherDeviceConfirmation" -> {
                        waitingForPhone = false
                        qrLink = field(auth, "link")?.toString().orEmpty()
                        lastError = ""
                        state = "Scan the QR code using Telegram on your phone"
                    }
                    "AuthorizationStateWaitCode" -> {
                        waitingForPhone = false
                        qrLink = ""
                        state = "Telegram sent a login code"
                    }
                    "AuthorizationStateWaitPassword" -> {
                        waitingForPhone = false
                        qrLink = ""
                        state = "Telegram two-step verification required"
                    }
                    "AuthorizationStateWaitEmailAddress" -> {
                        qrLink = ""
                        state = "Telegram email verification required"
                    }
                    "AuthorizationStateWaitEmailCode" -> {
                        qrLink = ""
                        state = "Telegram email code required"
                    }
                    "AuthorizationStateWaitRegistration" -> {
                        qrLink = ""
                        state = "Telegram account registration is required"
                    }
                    "AuthorizationStateReady" -> {
                        ready = true
                        qrLink = ""
                        state = "Connected to Telegram"
                        lastError = ""
                    }
                    "AuthorizationStateLoggingOut" -> { ready = false; state = "Logging out of Telegram…" }
                    "AuthorizationStateClosing" -> { ready = false; state = "Closing Telegram…" }
                    "AuthorizationStateClosed" -> { ready = false; state = "Telegram disconnected"; client = null }
                }
            }
            "UpdateFile" -> {
                val file = field(update, "file") ?: return
                val fileId = (field(file, "id") as? Number)?.toInt() ?: return
                val current = downloadStates[fileId] ?: return
                if (current == "Queued" || current.startsWith("Downloading")) {
                    val local = field(file, "local")
                    val complete = field(local, "isDownloadingCompleted") as? Boolean ?: false
                    val active = field(local, "isDownloadingActive") as? Boolean ?: false
                    val downloaded = (field(local, "downloadedSize") as? Number)?.toLong() ?: 0L
                    val total = (field(file, "size") as? Number)?.toLong() ?: 0L
                    downloadStates[fileId] = when {
                        complete -> "Downloaded; saving to library"
                        active && total > 0L -> "Downloading " + (((downloaded * 100L) / total).coerceIn(0L, 100L)) + "%"
                        active -> "Downloading"
                        else -> current
                    }
                }
            }
        }
    }

    /** Force a fresh read of TDLib's current authorization state for the TV UI. */
    fun refreshStatus(): String {
        val active = client
        if (active == null) {
            if (BuildConfig.TELEGRAM_API_ID <= 0 || BuildConfig.TELEGRAM_API_HASH.isBlank()) state = "Telegram API credentials are not configured in this build"
            else if (state == "Starting Telegram…") state = "Telegram client is still starting"
            return statusJson()
        }
        state = "Refreshing Telegram status…"
        lastError = ""
        try {
            active.send(newFunction("GetAuthorizationState"), Client.ResultHandler { result ->
                if (result.javaClass.simpleName == "Error") {
                    lastError = field(result, "message")?.toString() ?: "Could not refresh Telegram status"
                    state = "Could not refresh Telegram status"
                } else {
                    when (result.javaClass.simpleName) {
                        "AuthorizationStateWaitPhoneNumber" -> { ready = false; waitingForPhone = true; qrLink = ""; state = "Choose QR login or enter your Telegram phone number" }
                        "AuthorizationStateWaitOtherDeviceConfirmation" -> { ready = false; waitingForPhone = false; qrLink = field(result, "link")?.toString().orEmpty(); state = "Scan the QR code using Telegram on your phone" }
                        "AuthorizationStateWaitCode" -> { ready = false; waitingForPhone = false; qrLink = ""; state = "Telegram sent a login code" }
                        "AuthorizationStateWaitPassword" -> { ready = false; waitingForPhone = false; qrLink = ""; state = "Telegram two-step verification required" }
                        "AuthorizationStateWaitEmailAddress" -> { ready = false; qrLink = ""; state = "Telegram email verification required" }
                        "AuthorizationStateWaitEmailCode" -> { ready = false; qrLink = ""; state = "Telegram email code required" }
                        "AuthorizationStateWaitRegistration" -> { ready = false; qrLink = ""; state = "Telegram account registration is required" }
                        "AuthorizationStateReady" -> { ready = true; waitingForPhone = false; qrLink = ""; state = "Connected to Telegram"; lastError = "" }
                        "AuthorizationStateLoggingOut" -> { ready = false; state = "Logging out of Telegram…" }
                        "AuthorizationStateClosing" -> { ready = false; state = "Closing Telegram…" }
                        "AuthorizationStateClosed" -> { ready = false; state = "Telegram disconnected"; qrLink = "" }
                    }
                }
            })
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            state = "Could not refresh Telegram status"
        }
        return statusJson()
    }
    private fun databaseKey(): ByteArray {
        val prefs = app.getSharedPreferences("az_telegram", Context.MODE_PRIVATE)
        var encoded = prefs.getString("database_key", null)
        if (encoded.isNullOrBlank()) {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
            prefs.edit().putString("database_key", encoded).apply()
        }
        return Base64.decode(encoded, Base64.NO_WRAP)
    }

    private fun newFunction(name: String, values: Map<String, Any?> = emptyMap()): TdApi.Function<*> {
        val type = Class.forName("org.drinkless.tdlib.TdApi\$${name}")
        val instance = type.getDeclaredConstructor().newInstance()
        values.forEach { (key, value) -> type.getField(key).set(instance, value) }
        @Suppress("UNCHECKED_CAST")
        return instance as TdApi.Function<*>
    }

    private fun sendAsync(name: String, values: Map<String, Any?> = emptyMap()) {
        val active = client ?: return
        try {
            active.send(newFunction(name, values), Client.ResultHandler { result ->
                if (result.javaClass.simpleName == "Error") {
                    lastError = "${field(result, "message") ?: "Telegram request failed"}"
                    if (!ready) {
                        when (name) {
                            "RequestQrCodeAuthentication" -> {
                                waitingForPhone = true
                                state = "QR login could not start; enter your phone number instead"
                            }
                            "SetAuthenticationPhoneNumber" -> {
                                waitingForPhone = true
                                state = "Phone login failed; check the number and try again"
                            }
                            "CheckAuthenticationCode" -> state = "Telegram login code was rejected; try again"
                            "CheckAuthenticationPassword" -> state = "Telegram two-step verification required"
                            else -> state = "Telegram login request failed"
                        }
                    }
                }
            })
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
        }
    }

    private fun request(name: String, values: Map<String, Any?> = emptyMap(), timeoutSeconds: Long = 20): TdApi.Object {
        val active = client ?: throw IllegalStateException("Telegram is not initialized")
        val result = AtomicReference<TdApi.Object?>()
        val latch = CountDownLatch(1)
        active.send(newFunction(name, values), Client.ResultHandler { value ->
            result.set(value)
            latch.countDown()
        })
        if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) throw IllegalStateException("Telegram request timed out")
        val value = result.get() ?: throw IllegalStateException("Telegram returned no response")
        if (value.javaClass.simpleName == "Error") {
            throw IllegalStateException("${field(value, "message") ?: "Telegram request failed"}")
        }
        return value
    }

    private fun field(value: Any?, name: String): Any? = try {
        value?.javaClass?.getField(name)?.get(value)
    } catch (_: Exception) { null }

    fun reportBridgeFailure(action: String, failure: Throwable): String {
        lastError = "${failure.javaClass.name}: ${failure.message ?: "no error message"}"
        state = "Telegram $action failed"
        android.util.Log.e("AZCINEMA_TELEGRAM", "Telegram bridge action failed: $action", failure)
        return statusJson()
    }

    fun currentQrLink(): String = qrLink

    fun statusJson(): String = JSONObject()
        .put("configured", BuildConfig.TELEGRAM_API_ID > 0 && BuildConfig.TELEGRAM_API_HASH.isNotBlank())
        .put("connected", ready)
        .put("state", state)
        .put("qrLink", qrLink)
        .put("error", lastError)
        .put("downloads", downloadsJsonArray())
        .toString()

    fun startQrLogin(): String {
        // Never let a stale UI state throw through the WebView JavaScript bridge.
        // The authorization update can arrive shortly after the page/button loads.
        if (ready) {
            state = "Telegram is already connected"
            return statusJson()
        }
        var active = client
        if (active == null) {
            start()
            active = client
        }
        if (active == null) {
            state = "Telegram is still starting; refresh login status in a moment"
            lastError = "Telegram client has not initialized yet"
            return statusJson()
        }
        if (!waitingForPhone) {
            state = "Checking Telegram authorization state before QR login…"
            lastError = ""
            try {
                active.send(newFunction("GetAuthorizationState"), Client.ResultHandler { auth ->
                    when (auth.javaClass.simpleName) {
                        "AuthorizationStateWaitPhoneNumber" -> {
                            waitingForPhone = true
                            requestQrLogin()
                        }
                        "AuthorizationStateWaitOtherDeviceConfirmation" -> {
                            waitingForPhone = false
                            qrLink = field(auth, "link")?.toString().orEmpty()
                            state = "Scan the QR code using Telegram on your phone"
                        }
                        "AuthorizationStateReady" -> {
                            ready = true
                            waitingForPhone = false
                            state = "Connected to Telegram"
                        }
                        else -> {
                            state = "Telegram is not ready for QR login yet: ${auth.javaClass.simpleName}"
                            lastError = "Wait for Telegram initialization, then refresh status"
                        }
                    }
                })
            } catch (t: Throwable) {
                state = "Could not check Telegram authorization state"
                lastError = t.message ?: t.javaClass.simpleName
                android.util.Log.e("AZCINEMA_TELEGRAM", "QR login authorization check failed", t)
            }
            return statusJson()
        }
        requestQrLogin()
        return statusJson()
    }

    private fun requestQrLogin() {
        waitingForPhone = false
        qrLink = ""
        state = "Preparing Telegram QR login…"
        lastError = ""
        sendAsync("RequestQrCodeAuthentication", mapOf("otherUserIds" to longArrayOf()))
    }

    fun submitPhone(phone: String): String {
        require(waitingForPhone) { "Choose phone login before starting QR login, or finish the current Telegram login step." }
        require(phone.matches(Regex("^\\+[0-9]{7,15}$"))) { "Enter the phone number in international format, for example +234…" }
        waitingForPhone = false
        state = "Requesting Telegram login code…"
        lastError = ""
        sendAsync("SetAuthenticationPhoneNumber", mapOf("phoneNumber" to phone))
        return statusJson()
    }

    fun submitCode(code: String): String {
        require(code.matches(Regex("^[0-9]{4,8}$"))) { "Enter the Telegram login code" }
        state = "Checking Telegram login code…"
        lastError = ""
        sendAsync("CheckAuthenticationCode", mapOf("code" to code))
        return statusJson()
    }

    fun submitPassword(password: String): String {
        require(password.isNotBlank()) { "Enter your Telegram two-step verification password" }
        state = "Checking Telegram password…"
        lastError = ""
        sendAsync("CheckAuthenticationPassword", mapOf("password" to password))
        return statusJson()
    }

    @Synchronized
    fun chatsJson(): String {
        if (!ready) return JSONArray().toString()
        val now = System.currentTimeMillis()
        if (now - cachedChatsAt < 30000L && cachedChatsJson != "[]") return cachedChatsJson
        val ids = LinkedHashSet<Long>()
        listOf("ChatListMain", "ChatListArchive").forEach { listName ->
            try {
                val chatList = Class.forName("org.drinkless.tdlib.TdApi\$" + listName).getDeclaredConstructor().newInstance()
                // GetChats only returns chats already loaded by TDLib. Load successive
                // batches first so older chats and bot conversations are discoverable.
                var exhausted = false
                repeat(20) {
                    if (!exhausted) {
                        try {
                            request("LoadChats", mapOf("chatList" to chatList, "limit" to 100), 10)
                        } catch (e: Exception) {
                            val message = e.message.orEmpty()
                            if (message.contains("404") || message.contains("Not found", ignoreCase = true)) exhausted = true
                            else throw e
                        }
                    }
                }
                val response = request("GetChats", mapOf("chatList" to chatList, "limit" to 1000), 30)
                when (val chatIds = field(response, "chatIds")) {
                    is LongArray -> chatIds.forEach { ids.add(it) }
                    is Array<*> -> chatIds.mapNotNull { (it as? Number)?.toLong() }.forEach { ids.add(it) }
                }
            } catch (e: Exception) {
                lastError = "Could not load " + listName + ": " + (e.message ?: "Telegram error")
            }
        }
        val list = JSONArray()
        ids.forEach { id ->
            try {
                val chat = request("GetChat", mapOf("chatId" to id), 10)
                val type = field(chat, "type")
                val typeName = type?.javaClass?.simpleName.orEmpty()
                val kind = when (typeName) {
                    "ChatTypePrivate" -> {
                        val userId = (field(type, "userId") as? Number)?.toLong() ?: 0L
                        val isBot = if (userId > 0L) {
                            try {
                                val user = request("GetUser", mapOf("userId" to userId), 5)
                                field(user, "type")?.javaClass?.simpleName == "UserTypeBot"
                            } catch (_: Exception) { false }
                        } else false
                        if (isBot) "Bot" else "Private"
                    }
                    "ChatTypeBasicGroup" -> "Group"
                    "ChatTypeSupergroup" -> if (field(type, "isChannel") as? Boolean == true) "Channel" else "Group"
                    else -> "Other"
                }
                list.put(JSONObject()
                    .put("id", id)
                    .put("title", field(chat, "title")?.toString().orEmpty())
                    .put("type", typeName)
                    .put("kind", kind)
                    .put("isBot", kind == "Bot"))
            } catch (_: Exception) { }
        }
        cachedChatsJson = list.toString()
        cachedChatsAt = System.currentTimeMillis()
        return cachedChatsJson
    }
    fun previewMessagesJson(chatId: Long): String {
        require(ready) { "Connect Telegram first" }
        val response = request("GetChatHistory", mapOf("chatId" to chatId, "fromMessageId" to 0L, "offset" to 0, "limit" to 30, "onlyLocal" to false))
        val messages = field(response, "messages") as? Array<*> ?: emptyArray<Any>()
        val list = JSONArray()
        messages.forEach { item ->
            if (item == null) return@forEach
            val content = field(item, "content")
            val textObj = content?.let { field(it, "text") }
            val textValue = textObj?.let { field(it, "text") }?.toString().orEmpty()
            val media = content?.let { extractMedia(it) }
            list.put(JSONObject().put("id", (field(item, "id") as? Number)?.toLong() ?: 0L)
                .put("date", (field(item, "date") as? Number)?.toLong() ?: 0L)
                .put("text", textValue).put("media", media != null).put("fileName", media?.second ?: ""))
        }
        return JSONObject().put("messages", list).toString()
    }
    fun messagesJson(chatId: Long, fromMessageId: Long = 0): String {
        require(ready) { "Connect Telegram first" }
        val response = request("GetChatHistory", mapOf(
            "chatId" to chatId,
            "fromMessageId" to fromMessageId,
            "offset" to if (fromMessageId == 0L) 0 else -1,
            "limit" to 100,
            "onlyLocal" to false
        ))
        val messages = field(response, "messages") as? Array<*> ?: emptyArray<Any>()
        val list = JSONArray()
        var nextFromMessageId = 0L
        messages.forEach { item ->
            if (item == null) return@forEach
            val messageId = (field(item, "id") as? Number)?.toLong() ?: 0L
            if (messageId > 0L) nextFromMessageId = messageId
            val content = field(item, "content") ?: return@forEach
            val extracted = extractMedia(content) ?: return@forEach
            val file = extracted.first
            val name = extracted.second.ifBlank { "telegram-video-$messageId.mp4" }
            val fileId = (field(file, "id") as? Number)?.toInt() ?: return@forEach
            val size = (field(file, "size") as? Number)?.toLong() ?: 0L
            list.put(JSONObject()
                .put("messageId", messageId)
                .put("fileId", fileId)
                .put("name", name)
                .put("size", size)
                .put("date", (field(item, "date") as? Number)?.toLong() ?: 0L))
        }
        return JSONObject()
            .put("items", list)
            .put("nextFromMessageId", nextFromMessageId)
            .put("hasMore", messages.size >= 100)
            .toString()
    }

    private fun extractMedia(content: Any): Pair<Any, String>? {
        return when (content.javaClass.simpleName) {
            "MessageVideo" -> {
                val video = field(content, "video") ?: return null
                val file = field(video, "video") ?: return null
                file to (field(video, "fileName")?.toString() ?: "video.mp4")
            }
            "MessageDocument" -> {
                val document = field(content, "document") ?: return null
                val file = field(document, "document") ?: return null
                val name = field(document, "fileName")?.toString() ?: "video"
                val mime = field(document, "mimeType")?.toString().orEmpty()
                if (mime.startsWith("video/") || name.substringAfterLast('.', "").lowercase() in setOf("mkv", "mp4", "avi", "mov", "webm", "m4v", "ts", "mpeg", "mpg")) file to name else null
            }
            "MessageAnimation" -> {
                val animation = field(content, "animation") ?: return null
                val file = field(animation, "animation") ?: return null
                file to (field(animation, "fileName")?.toString() ?: "animation.mp4")
            }
            else -> null
        }
    }

    fun enqueueDownload(fileId: Int, originalName: String): String {
        require(ready) { "Connect Telegram first" }
        require(fileId > 0) { "Invalid Telegram file" }
        val existing = downloadStates[fileId]
        if (existing == "Queued" || existing == "Downloading" || existing?.startsWith("Downloading ") == true ||
            existing == "Downloaded; saving to library" || existing == "Saved") return "Already queued"
        downloadNames[fileId] = safeName(originalName)
        downloadStates[fileId] = "Queued"
        executor.execute {
            try {
                downloadStates[fileId] = "Downloading"
                // TDLib stages incoming media in app.filesDir/telegram/files.
                // Check that this temporary transfer can fit before starting it.
                val initialFile = request("GetFile", mapOf("fileId" to fileId), 30)
                val expectedInitialSize = (field(initialFile, "size") as? Number)?.toLong() ?: 0L
                if (!LibraryStorage.hasInternalTransferSpace(app, expectedInitialSize)) {
                    throw IllegalStateException("Not enough safe internal space for Telegram's temporary download cache. Free space on the TV first; the final library can still be saved to USB.")
                }
                request("DownloadFile", mapOf(
                    "fileId" to fileId,
                    "priority" to 32,
                    "offset" to 0L,
                    "limit" to 0L,
                    "synchronous" to false
                ))
                var localPath = ""
                var completed = false
                var expectedSize = 0L
                val deadline = System.currentTimeMillis() + 30L * 60L * 1000L
                while (System.currentTimeMillis() < deadline) {
                    val file = request("GetFile", mapOf("fileId" to fileId), 30)
                    val local = field(file, "local")
                    completed = field(local, "isDownloadingCompleted") as? Boolean ?: false
                    localPath = field(local, "path")?.toString().orEmpty()
                    expectedSize = (field(file, "size") as? Number)?.toLong() ?: 0L
                    if (completed && localPath.isNotBlank() && File(localPath).isFile) break
                    Thread.sleep(1200)
                }
                val source = File(localPath)
                if (!completed || !source.isFile || source.length() <= 0L ||
                    (expectedSize > 0L && source.length() < expectedSize)) {
                    throw IllegalStateException("Telegram download did not complete; incomplete file was not saved")
                }
                val clean = safeName(originalName)
                val match = Regex("(?i)^(.+?)[ ._-]+S(\\d{1,2})E(\\d{1,3})").find(clean)
                val libraryRoot = LibraryStorage.activeRoot(app)
                val destinationDir = if (match != null) {
                    val show = match.groupValues[1].replace(Regex("[._]+"), " ").trim().take(70).ifBlank { "Telegram Shows" }
                    File(libraryRoot, "TV Shows/$show/Season ${match.groupValues[2].toInt()}").apply { mkdirs() }
                } else File(libraryRoot, "Movies").apply { mkdirs() }
                if (!destinationDir.canWrite()) throw IllegalStateException("Selected storage is not writable. Reconnect the USB drive or choose internal storage.")
                val finalFree = LibraryStorage.freeBytes(destinationDir)
                if (finalFree < source.length() + 256L * 1024L * 1024L) {
                    throw IllegalStateException("Not enough free space on the selected library storage to save this video safely.")
                }
                val stem = clean.substringBeforeLast('.', clean)
                val ext = clean.substringAfterLast('.', "").takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
                var destination = File(destinationDir, "${System.currentTimeMillis()}_$clean")
                var suffix = 1
                while (destination.exists()) {
                    destination = File(destinationDir, "${System.currentTimeMillis()}_${stem}_$suffix$ext")
                    suffix++
                }
                val partial = File(destinationDir, destination.name + ".part")
                try {
                    FileInputStream(source).use { input -> FileOutputStream(partial, false).use { output -> input.copyTo(output) } }
                    if (partial.length() != source.length()) throw IllegalStateException("Saved file size verification failed")
                    if (!partial.renameTo(destination)) throw IllegalStateException("Could not finalise downloaded file")
                } finally {
                    if (partial.exists()) partial.delete()
                }
                // The verified AZLibrary copy is now the permanent TV copy. Ask TDLib to
                // release its temporary media cache so every movie is not stored twice.
                try { request("DeleteFile", mapOf("fileId" to fileId), 10) } catch (_: Exception) { source.delete() }
                downloadStates[fileId] = "Saved"
            } catch (e: Exception) {
                downloadStates[fileId] = "Failed: ${e.message ?: "unknown error"}"
            }
        }
        return "Queued"
    }

    private fun safeName(value: String): String =
        value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "telegram-video.mp4" }

    private fun downloadsJsonArray(): JSONArray {
        val array = JSONArray()
        downloadStates.entries.sortedBy { it.key }.forEach { (id, status) ->
            array.put(JSONObject().put("fileId", id).put("name", downloadNames[id] ?: "Telegram video").put("status", status))
        }
        return array
    }

    companion object {
        @Volatile private var instance: TelegramManager? = null
        fun get(context: Context): TelegramManager = instance ?: synchronized(this) {
            instance ?: TelegramManager(context).also { instance = it }
        }
    }
}
