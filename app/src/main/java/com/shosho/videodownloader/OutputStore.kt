package com.shosho.videodownloader

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.app.DownloadManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.shosho.videodownloader.core.PackageBuilder
import java.io.File
import java.io.IOException

/**
 * Collision-safe, atomic publication of exported MP4/PDF files to Downloads.
 * - Never overwrites an existing file or source file.
 * - Never publishes a partial file: cleans up pending MediaStore rows or `.part` files on failure/cancel.
 * - Supports both Android 10+ (MediaStore.Downloads) and Android 8-9 (legacy Downloads + FileProvider).
 */
object OutputStore {

    data class PublishedFile(
        val displayName: String,
        val uri: Uri,
        val sizeBytes: Long,
        val mimeType: String,
        val relativeFolder: String,
    )

    fun mimeTypeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    /**
     * Copies [sourceFile] into `Downloads` (or `Downloads/[subFolder]` when non-blank),
     * returning a verified [PublishedFile] only after the entire file is written and finalized.
     * Does NOT delete [sourceFile]; caller owns temporary cleanup.
     */
    fun publishToDownloads(
        context: Context,
        sourceFile: File,
        desiredName: String = sourceFile.name,
        subFolder: String? = null,
        isCancelled: () -> Boolean = { false },
    ): PublishedFile {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IOException("Output file is missing or empty: ${sourceFile.name}")
        }
        if (isCancelled()) throw InterruptedException("Cancelled before publication")

        val sanitizedName = sanitizeFileName(desiredName)
        val mime = mimeTypeFor(sanitizedName)
        val cleanSubFolder = subFolder?.trim('/')?.takeIf { it.isNotEmpty() }
        val relativeFolder = if (cleanSubFolder != null) {
            "${Environment.DIRECTORY_DOWNLOADS}/$cleanSubFolder"
        } else {
            Environment.DIRECTORY_DOWNLOADS
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishViaMediaStore(context, sourceFile, sanitizedName, mime, relativeFolder, isCancelled)
        } else {
            publishLegacy(context, sourceFile, sanitizedName, mime, cleanSubFolder, relativeFolder, isCancelled)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishViaMediaStore(
        context: Context,
        sourceFile: File,
        desiredName: String,
        mimeType: String,
        relativeFolder: String,
        isCancelled: () -> Boolean,
    ): PublishedFile {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, desiredName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativeFolder)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create MediaStore entry for $desiredName")

        try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw IOException("Could not open MediaStore output stream for $desiredName")
            var written = 0L
            outStream.use { out ->
                sourceFile.inputStream().use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) throw InterruptedException("Cancelled while publishing $desiredName")
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        written += read
                    }
                }
            }
            if (isCancelled() || written <= 0L) {
                throw InterruptedException("Publication incomplete or cancelled")
            }
            val finalizeValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, finalizeValues, null, null)

            // Read back the actual display name in case MediaStore deduplicated it (e.g. "clip (1).mp4").
            val actualName = resolver.query(
                uri,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: desiredName

            return PublishedFile(
                displayName = actualName,
                uri = uri,
                sizeBytes = written,
                mimeType = mimeType,
                relativeFolder = relativeFolder,
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(
        context: Context,
        sourceFile: File,
        desiredName: String,
        mimeType: String,
        subFolder: String?,
        relativeFolder: String,
        isCancelled: () -> Boolean,
    ): PublishedFile {
        val downloadsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val destDir = if (subFolder != null) File(downloadsRoot, subFolder) else downloadsRoot
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Cannot create destination folder: ${destDir.absolutePath}")
        }
        val target = nextAvailableFile(destDir, desiredName)
        val partFile = File(destDir, ".${target.name}.${System.nanoTime()}.part")
        try {
            var written = 0L
            partFile.outputStream().use { out ->
                sourceFile.inputStream().use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) throw InterruptedException("Cancelled while saving ${target.name}")
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        written += read
                    }
                }
            }
            if (isCancelled() || written <= 0L) {
                throw InterruptedException("Publication incomplete or cancelled")
            }
            if (!partFile.renameTo(target)) {
                throw IOException("Could not finalize ${target.name}")
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            return PublishedFile(
                displayName = target.name,
                uri = uri,
                sizeBytes = written,
                mimeType = mimeType,
                relativeFolder = relativeFolder,
            )
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    /** Finds a fresh non-colliding file in [dir], never overwriting an existing file. */
    fun nextAvailableFile(dir: File, fileName: String): File {
        val direct = File(dir, fileName)
        if (!direct.exists()) return direct
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 2
        while (counter < 10_000) {
            val candidate = File(dir, "$stem ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(dir, "$stem (${System.currentTimeMillis()})$ext")
    }

    fun sanitizeFileName(name: String): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) PackageBuilder.safeName(name) else PackageBuilder.safeName("$name.tmp")
        val ext = if (dot > 0) name.substring(dot).replace(Regex("[^a-zA-Z0-9.]"), "") else ""
        return "$stem$ext"
    }

    /** Opens the target Downloads subfolder in the Files app, falling back to plain Downloads. */
    fun openFolderIntent(relativeFolder: String?): List<Intent> {
        val intents = mutableListOf<Intent>()
        if (!relativeFolder.isNullOrBlank()) {
            val folderUri = Uri.parse(
                "content://com.android.externalstorage.documents/document/primary%3A" +
                    Uri.encode(relativeFolder.trim('/')),
            )
            intents += Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(folderUri, "vnd.android.document/directory")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        intents += Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intents
    }
}
