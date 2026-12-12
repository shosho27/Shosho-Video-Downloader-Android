package com.shosho.videodownloader

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.StatFs
import android.util.Log
import com.shosho.videodownloader.core.AutoPlan
import com.shosho.videodownloader.core.CompressSettings
import com.shosho.videodownloader.core.FfmpegProgressParser
import com.shosho.videodownloader.core.SamplingSettings
import com.shosho.videodownloader.core.TrimRange
import com.shosho.videodownloader.core.VideoInfo
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Thread-safe cancellation handle that stops both outer loops and the active FFmpeg/yt-dlp subprocess.
 */
class CancellationHandle {
    private val cancelled = AtomicBoolean(false)
    private val activeProcess = AtomicReference<Process?>(null)

    val isCancelled: Boolean get() = cancelled.get()

    fun attach(process: Process) {
        activeProcess.set(process)
        if (cancelled.get()) {
            destroyProcess(process)
        }
    }

    fun detach(process: Process) {
        activeProcess.compareAndSet(process, null)
    }

    fun cancel() {
        cancelled.set(true)
        activeProcess.getAndSet(null)?.let { destroyProcess(it) }
    }

    private fun destroyProcess(process: Process) {
        runCatching { process.destroy() }
        if (process.isAlive) {
            runCatching { process.destroyForcibly() }
        }
    }
}

class CancelledException(message: String = "Cancelled by user") : RuntimeException(message)

/**
 * Single unified video processing adapter backed by the app's bundled FFmpeg 7.0.1 executable
 * (`libffmpeg.so` + `libffmpeg.zip.so`, arm64-v8a, with libx264/aac/mjpeg).
 *
 * Probing uses zero-copy Android MediaMetadataRetriever + MediaExtractor first, falling back to
 * `ffmpeg -hide_banner -i` if Android cannot read the container.
 */
object FfmpegProcessor {
    private const val TAG = "FfmpegProcessor"
    private const val MAX_COMPRESS_ATTEMPTS = 4
    private const val MIN_BITRATE = 100_000L
    private const val MIN_FREE_BYTES = 32L * 1024 * 1024
    private val ATTEMPT_PROGRESS = listOf(0.0 to 0.6, 0.6 to 0.8, 0.8 to 0.9, 0.9 to 1.0)

    /** Our bundled FFmpeg 7.0.1 includes libx264, so AutoPlan uses the higher-efficiency x264 threshold. */
    const val QUALITY_BPP_THRESHOLD: Double = AutoPlan.BPP_X264

    /**
     * Probes a `content://` or `file://` URI without copying it first using Android media APIs.
     * Falls back to FFmpeg probe only if [localFallbackFile] is provided.
     */
    fun probeUri(context: Context, uri: Uri, localFallbackFile: File? = null): VideoInfo? {
        val fromAndroid = runCatching { probeWithAndroidApis(context, uri) }.getOrNull()
        if (fromAndroid != null && fromAndroid.durationSec > 0.0) {
            return fromAndroid
        }
        if (localFallbackFile != null && localFallbackFile.exists()) {
            return probeFileWithFfmpeg(context, localFallbackFile)
        }
        return null
    }

    private fun probeWithAndroidApis(context: Context, uri: Uri): VideoInfo? {
        var durationSec = 0.0
        var width = 0
        var height = 0
        var rotation = 0
        var hasAudio = false
        var fps = 0.0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            durationSec = durMs / 1000.0
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                ?.equals("yes", ignoreCase = true) == true
            fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toDoubleOrNull()?.takeIf { it in 1.0..240.0 } ?: 0.0
        } finally {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (fps <= 0.0 && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                            .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }
                            .getOrDefault(0.0)
                    }
                    if (durationSec <= 0.0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationSec = format.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "MediaExtractor probe note for $uri: ${e.message}")
        } finally {
            runCatching { extractor.release() }
        }

        if (durationSec <= 0.0) return null
        return VideoInfo(
            width = width,
            height = height,
            fps = fps,
            durationSec = durationSec,
            rotationDegrees = rotation,
            hasAudio = hasAudio,
        )
    }

    fun probeFileWithFfmpeg(context: Context, file: File): VideoInfo? {
        Engine.ensureReady(context)
        val cmd = listOf(Engine.ffmpegExe(context).absolutePath, "-hide_banner", "-nostdin", "-i", file.absolutePath)
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .apply { environment().putAll(Engine.env(context)) }
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        return FfmpegProgressParser.parseProbeOutput(output)
    }

    /**
     * Copies a `content://` or `file://` URI into an app-owned temporary file inside [workDir]
     * so FFmpeg can seek reliably without ever modifying or locking the original file.
     */
    fun copyUriToWorkFile(
        context: Context,
        uri: Uri,
        workDir: File,
        fileNameHint: String,
        cancelHandle: CancellationHandle,
    ): File {
        if (cancelHandle.isCancelled) throw CancelledException()
        workDir.mkdirs()
        ensureEnoughDiskSpace(workDir)

        val ext = fileNameHint.substringAfterLast('.', "mp4")
            .replace(Regex("[^a-zA-Z0-9]"), "")
            .ifEmpty { "mp4" }
            .take(8)
        val dest = File(workDir, "src_${System.nanoTime()}.$ext")
        val input = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw IOException("Permission to read this video was revoked or expired. Please pick it again.", e)
        } ?: throw IOException("Could not open video (file may have been moved or deleted).")

        try {
            input.use { src ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelHandle.isCancelled) throw CancelledException()
                        val read = src.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                    }
                }
            }
            if (dest.length() <= 0L) {
                throw IOException("The selected video file is empty or unreadable.")
            }
            return dest
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
    }

    /**
     * Exports [trimRange] from [inputFile] as a separate high-quality MP4, preserving original
     * resolution/orientation/frame rate and audio (when present). Does NOT apply compression presets.
     */
    fun exportTrimmedClip(
        context: Context,
        inputFile: File,
        trimRange: TrimRange,
        info: VideoInfo,
        outFile: File,
        cancelHandle: CancellationHandle,
        onProgress: (Double) -> Unit,
        onLog: (String) -> Unit,
    ): File {
        Engine.ensureReady(context)
        outFile.parentFile?.mkdirs()
        ensureEnoughDiskSpace(outFile.parentFile ?: context.cacheDir)
        outFile.delete()

        val clipSec = trimRange.durationSec.coerceAtLeast(0.1)
        val cmd = mutableListOf(
            Engine.ffmpegExe(context).absolutePath,
            "-hide_banner", "-loglevel", "warning", "-nostdin", "-y",
        )
        if (trimRange.startMs > 0L) {
            cmd += listOf("-ss", String.format(Locale.ROOT, "%.3f", trimRange.startSec))
        }
        cmd += listOf("-i", inputFile.absolutePath)
        cmd += listOf("-t", String.format(Locale.ROOT, "%.3f", clipSec))
        cmd += listOf("-map", "0:v:0")
        if (info.hasAudio) {
            cmd += listOf("-map", "0:a:0?")
        }
        // Keep original dimensions (ensuring even width/height for yuv420p), high visual quality CRF 18.
        cmd += listOf(
            "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
            "-c:v", "libx264", "-preset", "fast", "-crf", "18",
            "-pix_fmt", "yuv420p",
        )
        if (info.hasAudio) {
            cmd += listOf("-c:a", "aac", "-b:a", "192k")
        } else {
            cmd += "-an"
        }
        cmd += listOf("-movflags", "+faststart", "-progress", "pipe:1", outFile.absolutePath)

        val (exitCode, stderrTail) = runFfmpegWithProgress(context, cmd, clipSec, cancelHandle, onProgress, onLog)
        if (cancelHandle.isCancelled) {
            outFile.delete()
            throw CancelledException()
        }
        if (exitCode != 0 || !outFile.exists() || outFile.length() <= 0L) {
            outFile.delete()
            throw IOException("Trim export failed (exit $exitCode): $stderrTail")
        }
        return outFile
    }

    /**
     * Size-targeted MP4 compression directly from [inputFile] over the selected [settings] interval
     * (no lossy intermediate). Tries up to 4 bitrate-adjusted attempts and guarantees the returned
     * file is <= targetMb or throws an explicit error.
     */
    fun compressMp4(
        context: Context,
        inputFile: File,
        videoDurationSec: Double,
        settings: CompressSettings,
        outFile: File,
        cancelHandle: CancellationHandle,
        onProgress: (Double) -> Unit,
        onLog: (String) -> Unit,
    ): File {
        Engine.ensureReady(context)
        val outDir = outFile.parentFile ?: context.cacheDir
        outDir.mkdirs()
        ensureEnoughDiskSpace(outDir)

        val targetBytes = (settings.targetMb * 1024 * 1024).toLong()
        var bitrate = settings.videoBitrate(videoDurationSec)
        val clipSec = settings.clipSeconds(videoDurationSec).coerceAtLeast(0.1)
        var best: File? = null
        var smallest = Long.MAX_VALUE

        try {
            for (attempt in 0 until MAX_COMPRESS_ATTEMPTS) {
                if (cancelHandle.isCancelled) throw CancelledException()
                val candidate = File(outDir, "compress_attempt_${attempt}_${System.nanoTime()}.mp4")
                val (from, to) = ATTEMPT_PROGRESS[attempt]
                onLog("Compression attempt ${attempt + 1}/$MAX_COMPRESS_ATTEMPTS at ${bitrate / 1000} kbps…")

                val cmd = buildCompressCommand(context, inputFile, videoDurationSec, settings, bitrate, candidate)
                val (exitCode, stderrTail) = runFfmpegWithProgress(
                    context = context,
                    command = cmd,
                    expectedDurationSec = clipSec,
                    cancelHandle = cancelHandle,
                    onProgress = { frac -> onProgress(from + (to - from) * frac.coerceIn(0.0, 1.0)) },
                    onLog = onLog,
                )
                if (cancelHandle.isCancelled) {
                    candidate.delete()
                    throw CancelledException()
                }
                if (exitCode != 0 || !candidate.exists() || candidate.length() <= 0L) {
                    candidate.delete()
                    throw IOException("Compression failed (exit $exitCode): $stderrTail")
                }

                val size = candidate.length()
                smallest = min(smallest, size)
                onLog(
                    String.format(
                        Locale.ROOT,
                        "Attempt %d size: %.2f MB (target %.2f MB)",
                        attempt + 1,
                        size / 1_048_576.0,
                        settings.targetMb,
                    ),
                )

                if (size <= targetBytes && size > (best?.length() ?: 0L)) {
                    best?.delete()
                    best = candidate
                } else {
                    candidate.delete()
                }

                if (size <= targetBytes && size >= targetBytes * 0.90) {
                    onProgress(1.0)
                    break
                }
                val scaled = bitrate * targetBytes.toDouble() / size.coerceAtLeast(1L) * 0.97
                bitrate = scaled.toLong().coerceIn(MIN_BITRATE, bitrate * 2)
            }

            if (cancelHandle.isCancelled) throw CancelledException()
            val winner = best ?: throw IOException(
                String.format(
                    Locale.ROOT,
                    "Could not get under %.1f MB (smallest attempt was %.2f MB). Trim more, lower resolution/fps, or raise the target size.",
                    settings.targetMb,
                    smallest / 1_048_576.0,
                ),
            )
            outFile.delete()
            if (!winner.renameTo(outFile)) {
                winner.copyTo(outFile, overwrite = true)
                winner.delete()
            }
            if (outFile.length() > targetBytes) {
                outFile.delete()
                throw IOException("Final compressed file exceeded the %.1f MB budget.".format(Locale.ROOT, settings.targetMb))
            }
            return outFile
        } catch (t: Throwable) {
            best?.delete()
            outFile.delete()
            throw t
        }
    }

    private fun buildCompressCommand(
        context: Context,
        inputFile: File,
        videoDurationSec: Double,
        s: CompressSettings,
        bitrate: Long,
        outFile: File,
    ): List<String> {
        val side = s.maxSide
        val filter = buildString {
            append("scale=w=$side:h=$side:force_original_aspect_ratio=decrease:force_divisible_by=2")
            s.fps?.let {
                // Use the decoder's rate as well: metadata can be absent or approximate.
                val cap = String.format(Locale.ROOT, "%.3f", it)
                append(",fps='if(gt(source_fps,0),min(source_fps,$cap),$cap)'")
            }
        }
        val cmd = mutableListOf(
            Engine.ffmpegExe(context).absolutePath,
            "-hide_banner", "-loglevel", "warning", "-nostdin", "-y",
        )
        if (s.startSec > 0.0) {
            cmd += listOf("-ss", String.format(Locale.ROOT, "%.3f", s.startSec))
        }
        cmd += listOf("-i", inputFile.absolutePath)
        cmd += listOf("-t", String.format(Locale.ROOT, "%.3f", s.clipSeconds(videoDurationSec)))
        cmd += listOf("-map", "0:v:0")
        if (s.includeAudio) {
            cmd += listOf("-map", "0:a:0?")
        }
        cmd += listOf(
            "-vf", filter,
            "-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-pix_fmt", "yuv420p",
            "-b:v", bitrate.toString(),
            "-maxrate", (bitrate * 3 / 2).toString(),
            "-bufsize", (bitrate * 2).toString(),
        )
        if (s.includeAudio) {
            cmd += listOf("-c:a", "aac", "-b:a", "${CompressSettings.AUDIO_BPS / 1000}k", "-ac", "1")
        } else {
            cmd += "-an"
        }
        cmd += listOf("-movflags", "+faststart", "-progress", "pipe:1", outFile.absolutePath)
        return cmd
    }

    /**
     * Extracts sampled JPEG frames strictly within [trimRange] into [outDir].
     * Enforces exclusive end boundary by capping frame count to `settings.expectedFrames(trimRange.durationSec)`.
     */
    fun extractFrames(
        context: Context,
        inputFile: File,
        trimRange: TrimRange,
        settings: SamplingSettings,
        outDir: File,
        cancelHandle: CancellationHandle,
        onProgress: (Double) -> Unit,
        onLog: (String) -> Unit,
        png: Boolean = false,
        fullQuality: Boolean = false,
    ): List<File> {
        Engine.ensureReady(context)
        outDir.deleteRecursively()
        outDir.mkdirs()
        ensureEnoughDiskSpace(outDir)

        val clipSec = trimRange.durationSec.coerceAtLeast(0.1)
        val side = settings.maxSide
        val fpsStr = settings.fps.toBigDecimal().setScale(4, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
        // Full quality keeps the video's own resolution (Max side ignored), as on Video Boss for Mac.
        val filter = if (fullQuality) "fps=$fpsStr"
            else "fps=$fpsStr,scale=w=$side:h=$side:force_original_aspect_ratio=decrease:force_divisible_by=2"
        val ext = if (png) "png" else "jpg"

        val cmd = mutableListOf(
            Engine.ffmpegExe(context).absolutePath,
            "-hide_banner", "-loglevel", "warning", "-nostdin", "-y",
        )
        if (trimRange.startMs > 0L) {
            cmd += listOf("-ss", String.format(Locale.ROOT, "%.3f", trimRange.startSec))
        }
        cmd += listOf("-i", inputFile.absolutePath)
        cmd += listOf("-t", String.format(Locale.ROOT, "%.3f", clipSec))
        cmd += listOf(
            "-vf", filter,
        )
        if (!png) cmd += listOf("-q:v", settings.jpegQuality.toString())
        cmd += listOf(
            "-start_number", "0",
            "-progress", "pipe:1",
            File(outDir, "f_%05d.$ext").absolutePath,
        )

        val (exitCode, stderrTail) = runFfmpegWithProgress(context, cmd, clipSec, cancelHandle, onProgress, onLog)
        if (cancelHandle.isCancelled) {
            outDir.deleteRecursively()
            throw CancelledException()
        }
        if (exitCode != 0) {
            outDir.deleteRecursively()
            throw IOException("Frame extraction failed (exit $exitCode): $stderrTail")
        }

        val allFrames = outDir.listFiles { f -> f.extension.equals(ext, ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.name }
        val maxAllowed = settings.expectedFrames(clipSec)
        if (allFrames.size > maxAllowed) {
            // Trim any boundary frame emitted past the exclusive end time.
            allFrames.drop(maxAllowed).forEach { it.delete() }
        }
        val kept = allFrames.take(maxAllowed)
        if (kept.isEmpty()) {
            throw IOException("FFmpeg produced no frames for the selected interval.")
        }
        return kept
    }

    /**
     * Cancellable MKV -> MP4 conversion used by the downloader (remux copy first, then libx264 fallback).
     */
    fun convertMkvToMp4(
        context: Context,
        source: File,
        target: File,
        cancelHandle: CancellationHandle,
        onLog: (String) -> Unit,
    ): Boolean {
        Engine.ensureReady(context)
        if (runConversionAttempt(context, source, target, copy = true, cancelHandle, onLog)) return true
        if (cancelHandle.isCancelled) {
            target.delete()
            return false
        }
        if (runConversionAttempt(context, source, target, copy = false, cancelHandle, onLog)) return true
        target.delete()
        return false
    }

    private fun runConversionAttempt(
        context: Context,
        source: File,
        target: File,
        copy: Boolean,
        cancelHandle: CancellationHandle,
        onLog: (String) -> Unit,
    ): Boolean {
        val cmd = mutableListOf(
            Engine.ffmpegExe(context).absolutePath,
            "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
            "-i", source.absolutePath, "-map", "0:v:0", "-map", "0:a:0?",
        )
        if (copy) {
            cmd += listOf("-c", "copy")
        } else {
            cmd += listOf(
                "-c:v", "libx264", "-preset", "fast", "-crf", "18",
                "-pix_fmt", "yuv420p", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
                "-c:a", "aac", "-b:a", "192k",
            )
        }
        cmd += listOf("-movflags", "+faststart", target.absolutePath)

        val process = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .apply { environment().putAll(Engine.env(context)) }
            .start()
        cancelHandle.attach(process)
        try {
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (cancelHandle.isCancelled) {
                target.delete()
                return false
            }
            if (exitCode != 0 && output.isNotBlank()) {
                onLog("FFmpeg conversion (copy=$copy): ${output.trim().take(200)}")
            }
            return exitCode == 0 && target.exists() && target.length() > 0L
        } finally {
            cancelHandle.detach(process)
        }
    }

    /** Joins [pieces] (local files) into [outFile] with [com.shosho.videodownloader.core.Combine]. */
    fun combine(
        context: Context,
        pieces: List<com.shosho.videodownloader.core.CombinePiece>,
        outFile: File,
        cancelHandle: CancellationHandle,
        onProgress: (Double) -> Unit,
        onLog: (String) -> Unit,
    ): File {
        Engine.ensureReady(context)
        outFile.delete()
        val cmd = com.shosho.videodownloader.core.Combine.arguments(Engine.ffmpegExe(context).absolutePath, pieces, outFile.absolutePath)
        val total = com.shosho.videodownloader.core.Combine.totalSeconds(pieces)
        val (exitCode, tail) = runFfmpegWithProgress(context, cmd, total, cancelHandle, onProgress, onLog)
        if (cancelHandle.isCancelled) { outFile.delete(); throw CancelledException() }
        if (exitCode != 0 || !outFile.exists() || outFile.length() <= 0L) {
            outFile.delete()
            throw IOException("Combine failed (exit $exitCode): $tail")
        }
        return outFile
    }

    private fun runFfmpegWithProgress(
        context: Context,
        command: List<String>,
        expectedDurationSec: Double,
        cancelHandle: CancellationHandle,
        onProgress: (Double) -> Unit,
        onLog: (String) -> Unit,
    ): Pair<Int, String> {
        if (cancelHandle.isCancelled) throw CancelledException()
        val process = ProcessBuilder(command)
            .apply { environment().putAll(Engine.env(context)) }
            .start()
        cancelHandle.attach(process)

        val stderrLines = ArrayDeque<String>(24)
        val stderrThread = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) {
                        synchronized(stderrLines) {
                            if (stderrLines.size >= 24) stderrLines.removeFirst()
                            stderrLines.addLast(line)
                        }
                        Log.d(TAG, line)
                    }
                }
            }
        }.apply { start() }

        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                val update = FfmpegProgressParser.parseProgressLine(line) ?: return@forEachLine
                val outTimeMs = update.outTimeMs
                if (update.ended) {
                    onProgress(1.0)
                } else if (outTimeMs != null && expectedDurationSec > 0.0) {
                    val frac = (outTimeMs / 1000.0 / expectedDurationSec).coerceIn(0.0, 0.99)
                    onProgress(frac)
                }
            }
            val exitCode = process.waitFor()
            stderrThread.join(2_000)
            val tail = synchronized(stderrLines) {
                stderrLines.takeLast(4).joinToString(" / ")
            }
            if (exitCode != 0 && !cancelHandle.isCancelled && tail.isNotBlank()) {
                onLog("FFmpeg: $tail")
            }
            return exitCode to tail
        } finally {
            cancelHandle.detach(process)
        }
    }

    private fun ensureEnoughDiskSpace(dir: File) {
        val target = if (dir.exists()) dir else (dir.parentFile ?: return)
        val available = runCatching { StatFs(target.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (available < MIN_FREE_BYTES) {
            throw IOException(
                String.format(
                    Locale.ROOT,
                    "Not enough free storage space (%.1f MB free). Free up space and try again.",
                    available / 1_048_576.0,
                ),
            )
        }
    }
}
