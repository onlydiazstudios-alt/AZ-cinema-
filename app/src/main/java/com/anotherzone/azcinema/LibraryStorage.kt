package com.anotherzone.azcinema

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

/**
 * Keeps the permanent media library on the selected writable volume.
 * USB access is app-scoped (Android/obb-style app files area); no broad storage
 * permission is requested and the app never deletes user files outside AZLibrary.
 */
object LibraryStorage {
    private const val PREFS = "azcinema_storage"
    private const val KEY_USE_USB = "use_usb"
    private const val INTERNAL_RESERVE_BYTES = 512L * 1024L * 1024L

    fun internalFilesDir(context: Context): File = context.filesDir
    fun internalRoot(context: Context): File = File(context.filesDir, "AZLibrary")

    fun availableUsbFilesDir(context: Context): File? {
        return try {
            context.getExternalFilesDirs(null)
                .filterNotNull()
                .firstOrNull { dir ->
                    Environment.isExternalStorageRemovable(dir) &&
                        Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED &&
                        dir.exists() && dir.canWrite()
                }
        } catch (_: Exception) { null }
    }

    fun usbRoot(context: Context): File? {
        val filesDir = availableUsbFilesDir(context) ?: return null
        val root = File(filesDir, "AZLibrary")
        return try {
            if ((!root.exists() && !root.mkdirs()) || !root.isDirectory || !root.canWrite()) null else root
        } catch (_: Exception) { null }
    }

    fun usbEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_USE_USB, false)

    fun setUsbEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USE_USB, enabled).apply()
    }

    fun activeRoot(context: Context): File {
        if (usbEnabled(context)) usbRoot(context)?.let { return it }
        return internalRoot(context).apply { mkdirs() }
    }

    fun allRoots(context: Context): List<File> {
        val roots = mutableListOf(internalRoot(context))
        usbRoot(context)?.let { if (roots.none { root -> root.absolutePath == it.absolutePath }) roots.add(it) }
        return roots
    }

    fun categoryDir(context: Context, category: String): File {
        val safe = if (category == "TV Shows") "TV Shows" else "Movies"
        return File(activeRoot(context), safe).apply { mkdirs() }
    }

    fun categoryDirs(context: Context, category: String): List<File> =
        allRoots(context).map { File(it, if (category == "TV Shows") "TV Shows" else "Movies") }

    fun isManagedFile(context: Context, file: File): Boolean {
        val target = try { file.canonicalFile } catch (_: Exception) { return false }
        return allRoots(context).any { root ->
            val canonicalRoot = try { root.canonicalFile } catch (_: Exception) { return@any false }
            target.canonicalPath.startsWith(canonicalRoot.canonicalPath + File.separator)
        }
    }

    fun rootForFile(context: Context, file: File): File? {
        val target = try { file.canonicalFile } catch (_: Exception) { return null }
        return allRoots(context).firstOrNull { root ->
            val canonicalRoot = try { root.canonicalFile } catch (_: Exception) { return@firstOrNull false }
            target.canonicalPath.startsWith(canonicalRoot.canonicalPath + File.separator)
        }
    }

    fun freeBytes(path: File): Long = try {
        StatFs(path.absolutePath).availableBytes
    } catch (_: Exception) { 0L }

    /** TDLib currently stages incoming bytes in filesDir before AZ CINEMA can save them. */
    fun hasInternalTransferSpace(context: Context, expectedBytes: Long): Boolean {
        val available = freeBytes(context.filesDir)
        val required = if (expectedBytes > 0L) expectedBytes + INTERNAL_RESERVE_BYTES
                       else 700L * 1024L * 1024L
        return available > required
    }

    fun storageJson(context: Context): org.json.JSONObject {
        val internalFree = freeBytes(context.filesDir)
        val usbFiles = availableUsbFilesDir(context)
        val usbRoot = usbRoot(context)
        val usbFree = if (usbFiles != null) freeBytes(usbFiles) else 0L
        val selectedUsb = usbEnabled(context) && usbRoot != null
        val activeFree = if (selectedUsb) usbFree else internalFree
        return org.json.JSONObject()
            .put("internalFreeBytes", internalFree)
            .put("externalAvailable", usbRoot != null)
            .put("usbEnabled", selectedUsb)
            .put("usbFreeBytes", usbFree)
            .put("storageMode", if (selectedUsb) "USB" else "Internal")
            .put("freeBytes", activeFree)
            .put("totalBytes", if (selectedUsb) StatFs(usbFiles!!.absolutePath).totalBytes else StatFs(context.filesDir.absolutePath).totalBytes)
    }
}
