package com.shosho.videodownloader

import android.content.Context
import android.net.Uri
import android.system.Os
import android.util.Log
import org.apache.commons.compress.archivers.zip.ZipFile
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Bundled yt-dlp + Python 3.14 + QuickJS + ffmpeg, extracted from ytdlnis's
 * open-source release builds (github.com/deniscerri/ytdlnis, GPL-3.0).
 */
object Engine {
    private const val TAG = "Engine"
    private const val FILE_MARKER = "SHOSHO_FILE:"
    private const val PROGRESS_MARKER = "SHOSHO_PROGRESS:"
    private const val TITLE_MARKER = "SHOSHO_TITLE:"

    data class Progress(val percent: Int?, val statusLine: String)

    class DownloadResult(
        val savedFileName: String?,
        val savedUri: Uri?,
        val savedSizeBytes: Long,
        val log: String,
        val success: Boolean,
        val cancelled: Boolean = false,
    )

    private fun nativeLibDir(context: Context) = context.applicationInfo.nativeLibraryDir
    private fun pythonHome(context: Context) = File(context.filesDir, "python/usr")
    private fun ffmpegRoot(context: Context) = File(context.filesDir, "ffmpeg/usr")
    private fun siteDir(context: Context) = File(context.filesDir, "site")
    private fun pythonExe(context: Context) = File(nativeLibDir(context), "libpython.so")
    private fun qjsExe(context: Context) = File(nativeLibDir(context), "libqjs.so")
    internal fun ffmpegExe(context: Context) = File(nativeLibDir(context), "libffmpeg.so")

    private fun updatedYtDlp(context: Context) = File(context.filesDir, "yt-dlp-updated.pyz")

    /** One-time extraction of the zipped Python/ffmpeg runtimes and the yt_dlp site packages. */
    @Synchronized
    fun ensureReady(context: Context) {
        val markerFile = File(context.filesDir, "engine_ready_v2")
        if (markerFile.exists()) return

        unzip(File(nativeLibDir(context), "libpython.zip.so"), File(context.filesDir, "python"))
        unzip(File(nativeLibDir(context), "libffmpeg.zip.so"), File(context.filesDir, "ffmpeg"))

        val siteZip = File(context.cacheDir, "site.zip")
        context.assets.open("site.zip").use { input ->
            FileOutputStream(siteZip).use { out -> input.copyTo(out) }
        }
        unzip(siteZip, siteDir(context))
        siteZip.delete()

        markerFile.writeText("ok")
    }

    private fun unzip(zipFile: File, destDir: File) {
        if (!zipFile.exists()) throw IllegalStateException("Missing bundled runtime: ${zipFile.name}")
        destDir.mkdirs()
        ZipFile.builder().setFile(zipFile).get().use { zf ->
            val entries = zf.entries
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val outFile = File(destDir, entry.name)
                when {
                    entry.isDirectory -> outFile.mkdirs()
                    entry.isUnixSymlink -> {
                        outFile.parentFile?.mkdirs()
                        val target = zf.getInputStream(entry).bufferedReader().readText()
                        outFile.delete()
                        try {
                            Os.symlink(target, outFile.absolutePath)
                        } catch (e: Exception) {
                            Log.w(TAG, "symlink failed for ${entry.name} -> $target: ${e.message}")
                        }
                    }
                    else -> {
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            FileOutputStream(outFile).use { out -> input.copyTo(out) }
                        }
                        outFile.setExecutable(true, false)
                        outFile.setReadable(true, false)
                    }
                }
            }
        }
    }

    internal fun env(context: Context): Map<String, String> {
        val nativeDir = nativeLibDir(context)
        return mapOf(
            "LD_LIBRARY_PATH" to "$nativeDir:${pythonHome(context)}/lib:${ffmpegRoot(context)}/lib",
            "PYTHONHOME" to pythonHome(context).absolutePath,
            "PYTHONPATH" to siteDir(context).absolutePath,
            "TMPDIR" to context.cacheDir.absolutePath,
            "HOME" to context.filesDir.absolutePath,
            "SSL_CERT_FILE" to File(siteDir(context), "certifi/cacert.pem").absolutePath,
        )
    }

    private fun buildCommand(
        context: Context,
        url: String,
        heightCap: Int?,
        workDir: File,
        customName: String?,
    ): List<String> {
        val selector = SiteRules.formatSelectorForUrl(url, heightCap)
        return ytDlpInvocation(context) + listOf(
            "--ignore-config", "--no-playlist", "--no-simulate", "--newline",
            "--progress", "--no-colors", "--no-overwrites", "--socket-timeout", "20",
            "--retries", "3", "--windows-filenames",
            "-f", selector,
            "--merge-output-format", "mp4/mkv",
            "-P", workDir.absolutePath,
            "-o", downloadOutputTemplate(customName),
            "--print", "after_move:$FILE_MARKER%(filepath)j",
            "--progress-template", "download:$PROGRESS_MARKER%(progress._percent_str)s",
            "--ffmpeg-location", ffmpegExe(context).absolutePath,
            "--js-runtimes", "quickjs:${qjsExe(context).absolutePath}",
            "--", url,
        )
    }

    /** Python + yt-dlp, preferring a copy installed by Update Downloader over the bundled one. */
    private fun ytDlpInvocation(context: Context): List<String> =
        if (updatedYtDlp(context).exists()) {
            listOf(pythonExe(context).absolutePath, updatedYtDlp(context).absolutePath)
        } else {
            listOf(pythonExe(context).absolutePath, "-m", "yt_dlp")
        }

    class SubtitleResult(val title: String?, val files: List<File>, val exitCode: Int, val log: String)

    /**
     * Writes a video's subtitle files into [workDir] without downloading the
     * video. [langs] is a yt-dlp --sub-langs value. Ask YouTube for exact codes
     * only: a pattern such as "en.*" also matches its machine-translated tracks,
     * which it rate-limits (HTTP 429) after a few.
     */
    fun fetchSubtitles(
        context: Context,
        url: String,
        langs: String,
        workDir: File,
        cancelHandle: CancellationHandle,
        onLog: (String) -> Unit,
    ): SubtitleResult {
        ensureReady(context)
        workDir.mkdirs()
        val command = ytDlpInvocation(context) + listOf(
            "--ignore-config", "--no-playlist", "--no-simulate", "--no-colors", "--no-progress",
            "--socket-timeout", "20", "--retries", "3",
            "--skip-download", "--write-subs", "--write-auto-subs",
            "--sub-langs", langs, "--sub-format", "json3/vtt/srt/best",
            "-P", workDir.absolutePath, "-o", "%(id)s",
            "--print", "$TITLE_MARKER%(title,description,uploader)j",
            "--js-runtimes", "quickjs:${qjsExe(context).absolutePath}",
            "--", url,
        )
        val log = StringBuilder()
        var title: String? = null
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply { environment().putAll(env(context)) }
            .start()
        cancelHandle.attach(process)
        val exit = try {
            process.inputStream.bufferedReader().forEachLine { line ->
                log.appendLine(line)
                if (line.startsWith(TITLE_MARKER)) {
                    val raw = line.removePrefix(TITLE_MARKER).trim()
                    title = runCatching { org.json.JSONArray("[$raw]").getString(0) }.getOrElse { raw.trim('"') }
                } else if (line.isNotBlank()) {
                    onLog(line)
                }
            }
            process.waitFor()
        } finally {
            cancelHandle.detach(process)
        }
        if (cancelHandle.isCancelled) throw CancelledException()
        val files = workDir.listFiles()?.filter { it.isFile }.orEmpty()
        return SubtitleResult(title?.takeIf { it.isNotBlank() && it != "NA" }, files, exit, log.toString())
    }

    class AudioResult(val file: File, val title: String)

    /**
     * Downloads only a link's audio into [workDir] (M4A when offered), for Whisper when a video has no
     * captions. The caller deletes [workDir].
     */
    fun fetchAudio(
        context: Context,
        url: String,
        workDir: File,
        cancelHandle: CancellationHandle,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit,
    ): AudioResult {
        ensureReady(context)
        workDir.mkdirs()
        val command = ytDlpInvocation(context) + listOf(
            "--ignore-config", "--no-playlist", "--no-simulate", "--newline", "--progress", "--no-colors",
            "--socket-timeout", "20", "--retries", "3", "--windows-filenames",
            "-f", "ba[ext=m4a]/ba/b",
            "-P", workDir.absolutePath, "-o", "%(title,id).140B.%(ext)s",
            "--print", "after_move:$FILE_MARKER%(filepath)j",
            "--progress-template", "download:$PROGRESS_MARKER%(progress._percent_str)s",
            "--ffmpeg-location", ffmpegExe(context).absolutePath,
            "--js-runtimes", "quickjs:${qjsExe(context).absolutePath}",
            "--", url,
        )
        val log = StringBuilder()
        var savedPath: String? = null
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply { environment().putAll(env(context)) }
            .start()
        cancelHandle.attach(process)
        val exit = try {
            process.inputStream.bufferedReader().forEachLine { line ->
                log.appendLine(line)
                when {
                    line.startsWith(FILE_MARKER) -> {
                        val raw = line.removePrefix(FILE_MARKER).trim()
                        savedPath = runCatching { org.json.JSONArray("[$raw]").getString(0) }.getOrElse { raw.trim('"') }
                    }
                    line.startsWith(PROGRESS_MARKER) ->
                        Regex("""(\d+(?:\.\d+)?)%""").find(line)?.groupValues?.get(1)?.toFloatOrNull()?.let { onProgress(it.toInt()) }
                    line.isNotBlank() -> onLog(line)
                }
            }
            process.waitFor()
        } finally {
            cancelHandle.detach(process)
        }
        if (cancelHandle.isCancelled) throw CancelledException()
        val file = savedPath?.let(::File)
        if (exit != 0 || file == null || !file.exists()) {
            val err = log.lines().lastOrNull { it.startsWith("ERROR") }?.removePrefix("ERROR:")?.trim()
            throw java.io.IOException(err?.take(220) ?: "yt-dlp couldn't download the audio (exit $exit).")
        }
        return AudioResult(file, file.nameWithoutExtension)
    }

    /** A custom name replaces all source-title/ID fields; only the real extension is appended. */
    internal fun downloadOutputTemplate(customName: String?): String {
        if (customName.isNullOrBlank()) return "%(title,description,uploader).140B [%(id)s].%(ext)s"
        val base = customName.trim()
            .replace(Regex("(?i)\\.(mp4|mkv|mov|webm|avi|m4v)$"), "")
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
            .trim().trim('.').ifBlank { "video" }
        return base.replace("%", "%%") + ".%(ext)s"
    }

    class UpdateResult(val version: String?, val error: String?)

    fun updateYtDlp(context: Context, onProgress: (String) -> Unit): UpdateResult {
        return try {
            onProgress("Checking for updates…")
            val release = JSONObject(httpGetText("https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"))
            val version = release.getString("tag_name")
            if (!Regex("""\d{4}\.\d{2}\.\d{2}(?:\.[\w.-]+)?""").matches(version)) {
                return UpdateResult(null, "The release did not contain a valid version.")
            }
            val root = "https://github.com/yt-dlp/yt-dlp/releases/download/$version/"
            val checksums = httpGetText(root + "SHA2-256SUMS")
            val expected = checksums.lineSequence()
                .map { it.trim().split(Regex("""\s+""")) }
                .firstOrNull { it.size == 2 && it[1].trimStart('*') == "yt-dlp" }
                ?.get(0)?.lowercase()
            if (expected == null || !Regex("[0-9a-f]{64}").matches(expected)) {
                return UpdateResult(null, "The release is missing its verification checksum.")
            }

            onProgress("Downloading yt-dlp $version…")
            val tempFile = File(context.cacheDir, "yt-dlp-update.tmp")
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = URL(root + "yt-dlp").openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { out ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                tempFile.delete()
                return UpdateResult(null, "The downloaded file didn't match its checksum.")
            }

            val target = updatedYtDlp(context)
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
            target.setExecutable(true, false)
            target.setReadable(true, false)
            UpdateResult(version, null)
        } catch (e: Exception) {
            UpdateResult(null, e.message ?: "Update failed.")
        }
    }

    private fun httpGetText(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("User-Agent", "Shosho-Video-Downloader")
        return connection.inputStream.bufferedReader().use { it.readText() }
    }

    /**
     * Runs on a background thread. Uses [cancelHandle] so user cancellation stops both yt-dlp
     * and any subsequent MKV->MP4 FFmpeg conversion cleanly without leaving partial published files.
     */
    fun download(
        context: Context,
        url: String,
        heightCap: Int?,
        customName: String? = null,
        cancelHandle: CancellationHandle = CancellationHandle(),
        onProgress: (Progress) -> Unit,
        onLog: (String) -> Unit,
    ): DownloadResult {
        ensureReady(context)
        val workDir = File(context.cacheDir, "dl_${System.nanoTime()}").apply { mkdirs() }
        val log = StringBuilder()

        try {
            if (cancelHandle.isCancelled) {
                return DownloadResult(null, null, 0L, "", success = false, cancelled = true)
            }
            val command = buildCommand(context, url, heightCap, workDir, customName)
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .apply { environment().putAll(env(context)) }
                .start()
            cancelHandle.attach(process)

            var savedPath: String? = null
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    log.appendLine(line)
                    Log.d(TAG, line)
                    when {
                        line.startsWith(FILE_MARKER) -> {
                            val raw = line.removePrefix(FILE_MARKER).trim()
                            savedPath = try {
                                org.json.JSONArray("[$raw]").getString(0)
                            } catch (_: org.json.JSONException) {
                                raw.trim('"')
                            }
                        }
                        line.startsWith(PROGRESS_MARKER) -> {
                            val pct = Regex("""(\d+(?:\.\d+)?)%""").find(line)?.groupValues?.get(1)?.toFloatOrNull()
                            onProgress(Progress(pct?.toInt(), line.removePrefix(PROGRESS_MARKER)))
                        }
                        line.isNotBlank() -> onLog(line)
                    }
                }
            } finally {
                val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
                cancelHandle.detach(process)
                Log.i(TAG, "yt-dlp exit=$exitCode saved=$savedPath")
                if (cancelHandle.isCancelled) {
                    return DownloadResult(null, null, 0L, log.toString(), success = false, cancelled = true)
                }
                if (exitCode != 0 || savedPath == null) {
                    return DownloadResult(null, null, 0L, log.toString(), success = false)
                }
            }

            val downloadedFile = File(savedPath!!)
            val finalFile = if (downloadedFile.extension.equals("mkv", ignoreCase = true)) {
                onLog("Converting MKV to MP4…")
                val target = File(downloadedFile.parentFile, downloadedFile.nameWithoutExtension + ".mp4")
                val converted = FfmpegProcessor.convertMkvToMp4(context, downloadedFile, target, cancelHandle, onLog)
                if (cancelHandle.isCancelled) {
                    return DownloadResult(null, null, 0L, log.toString(), success = false, cancelled = true)
                }
                if (converted) target else downloadedFile
            } else {
                downloadedFile
            }

            val published = OutputStore.publishToDownloads(
                context = context,
                sourceFile = finalFile,
                desiredName = finalFile.name,
                subFolder = null,
                isCancelled = { cancelHandle.isCancelled },
            )
            return DownloadResult(
                savedFileName = published.displayName,
                savedUri = published.uri,
                savedSizeBytes = published.sizeBytes,
                log = log.toString(),
                success = true,
            )
        } catch (_: CancelledException) {
            return DownloadResult(null, null, 0L, log.toString(), success = false, cancelled = true)
        } catch (_: InterruptedException) {
            return DownloadResult(null, null, 0L, log.toString(), success = false, cancelled = true)
        } finally {
            workDir.deleteRecursively()
        }
    }
}
