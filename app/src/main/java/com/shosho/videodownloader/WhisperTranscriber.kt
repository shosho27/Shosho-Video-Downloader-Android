package com.shosho.videodownloader

import android.content.Context
import android.net.Uri
import com.shosho.videodownloader.core.CaptionLine
import com.shosho.videodownloader.core.Captions
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Speech models, downloaded once from whisper.cpp's model page and checked by SHA-256 (same files as Video Boss on Mac). */
enum class SpeechModel(val id: String, val label: String, val bytes: Long, val sha256: String) {
    STANDARD("base.en", "Standard · 57 MB", 59_721_011L, "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f"),
    ACCURATE("small.en", "Higher accuracy · 181 MB", 190_098_681L, "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30");

    val fileName get() = "ggml-$id-q5_1.bin"
    fun file(context: Context) = File(context.filesDir, "models/$fileName")
    fun isInstalled(context: Context) = file(context).length() == bytes
}

/** Transcribes audio or video on the phone with Whisper (English). */
object WhisperTranscriber {
    class Result(val lines: List<CaptionLine>, val words: Int)

    fun transcribe(
        context: Context, uri: Uri, model: SpeechModel, cancel: CancellationHandle,
        status: (String, Int) -> Unit, log: (String) -> Unit,
    ): Result {
        val modelFile = ensureModel(context, model, cancel, status, log)
        val work = File(context.cacheDir, "whisper-${System.nanoTime()}").apply { mkdirs() }
        try {
            status("Preparing audio…", -1)
            val pcm = File(work, "audio.f32")
            SpeechDecoder.decode(context, uri, pcm) { if (cancel.isCancelled) throw CancelledException() }
            log("Whisper: decoded ${pcm.length() / 4 / 16000} s of audio; model ${model.id}")
            SpeechNative.reset()
            val watcher = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    if (cancel.isCancelled) SpeechNative.cancel()
                    status("Transcribing on this phone…", SpeechNative.progress())
                    try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
            val out = File(work, "transcript")
            try {
                SpeechNative.transcribe(modelFile.path, pcm.path, out.path)
            } catch (e: IOException) {
                if (cancel.isCancelled) throw CancelledException()
                throw e
            } finally { watcher.interrupt() }
            val lines = Captions.parseVttOrSrt(File(work, "transcript.srt").readText())
            val words = lines.sumOf { l -> l.text.split(Regex("\\s+")).count { it.isNotBlank() } }
            return Result(lines, words)
        } finally {
            work.deleteRecursively()
        }
    }

    private fun ensureModel(
        context: Context, model: SpeechModel, cancel: CancellationHandle,
        status: (String, Int) -> Unit, log: (String) -> Unit,
    ): File {
        val target = model.file(context)
        if (model.isInstalled(context)) return target
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part")
        log("Downloading speech model ${model.fileName} from huggingface.co")
        val conn = URL("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/${model.fileName}").openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000; conn.readTimeout = 60_000; conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode !in 200..299) throw IOException("Model download failed (HTTP ${conn.responseCode}).")
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (cancel.isCancelled) throw CancelledException()
                        val n = input.read(buf); if (n < 0) break
                        output.write(buf, 0, n); digest.update(buf, 0, n); done += n
                        status("Downloading speech model…", (done * 100 / model.bytes).toInt().coerceIn(0, 100))
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (done != model.bytes || hex != model.sha256) throw IOException("The speech model failed verification. Try again.")
            if (!part.renameTo(target)) throw IOException("Couldn't save the speech model.")
            log("Speech model verified and saved")
            return target
        } finally {
            conn.disconnect(); part.delete()
        }
    }
}
