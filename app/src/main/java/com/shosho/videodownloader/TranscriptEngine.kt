package com.shosho.videodownloader

import android.content.Context
import com.shosho.videodownloader.core.CaptionLine
import com.shosho.videodownloader.core.Captions
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Transcript from a video's captions, without downloading the video.
 *
 * YouTube tries the direct method first (the same request the YouScribe app
 * makes: near-instant, no Python start-up). If that fails for any reason,
 * and for every other site, the bundled yt-dlp writes the subtitle files and
 * they are parsed here. Update Downloader refreshes yt-dlp, which keeps the
 * fallback working when a site changes.
 */
object TranscriptEngine {

    class Result(
        val title: String,
        val language: String,
        /** True for auto-generated captions, false for human-written, null when unknown. */
        val auto: Boolean?,
        val method: String,
        val lines: List<CaptionLine>,
    )

    class NoTranscriptException(message: String) : Exception(message)
    /** The link reads fine but has no captions: the caller falls back to Whisper on the audio. */
    class NoCaptionsException : Exception("This video has no captions.")

    fun fetch(context: Context, url: String, cancel: CancellationHandle, onLog: (String) -> Unit): Result {
        if (SiteRules.isYouTube(url)) {
            try {
                return YouTubeDirect.fetch(url).also { onLog("Transcript: YouTube direct, ${it.lines.size} lines (${it.language})") }
            } catch (e: Exception) {
                onLog("Transcript: YouTube direct failed (${e.message}); trying yt-dlp…")
            }
        }
        if (cancel.isCancelled) throw CancelledException()

        val work = File(context.cacheDir, "subs_${System.nanoTime()}")
        try {
            val first = if (SiteRules.isYouTube(url)) "en,en-orig,en-US,en-GB,-live_chat" else "en.*,eng.*"
            var res = Engine.fetchSubtitles(context, url, first, work, cancel, onLog)
            var pick = Captions.pickSubtitleFile(res.files.map { it.name })
            if (pick == null && !SiteRules.isYouTube(url) && res.exitCode == 0) {
                onLog("Transcript: no English captions; trying any language…")
                res = Engine.fetchSubtitles(context, url, "all,-live_chat", work, cancel, onLog)
                pick = Captions.pickSubtitleFile(res.files.map { it.name })
            }
            if (pick == null) {
                if (res.exitCode != 0) {
                    val err = res.log.lines().lastOrNull { it.startsWith("ERROR") }?.removePrefix("ERROR:")?.trim()
                    throw NoTranscriptException(err?.take(220) ?: "yt-dlp couldn't read this link.")
                }
                throw NoCaptionsException()
            }
            val file = File(work, pick)
            val content = file.readText()
            val lines = if (pick.endsWith(".json3", ignoreCase = true)) parseJson3(content) else Captions.parseVttOrSrt(content)
            if (lines.isEmpty()) throw NoTranscriptException("Found captions, but they were empty.")
            val lang = Captions.languageOf(pick)
            onLog("Transcript: yt-dlp, ${lines.size} lines from $pick")
            return Result(
                title = res.title ?: url,
                language = lang.removeSuffix("-orig"),
                auto = if (lang.endsWith("-orig")) true else null,
                method = "yt-dlp",
                lines = lines,
            )
        } finally {
            work.deleteRecursively()
        }
    }

    /** YouTube's JSON3 caption format: events[].segs[].utf8, start in tStartMs. */
    fun parseJson3(content: String): List<CaptionLine> {
        val events = JSONObject(content).optJSONArray("events") ?: return emptyList()
        val out = ArrayList<CaptionLine>()
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val segs = e.optJSONArray("segs") ?: continue
            val sb = StringBuilder()
            for (j in 0 until segs.length()) sb.append(segs.optJSONObject(j)?.optString("utf8").orEmpty())
            val text = Captions.cleanText(sb.toString())
            if (text.isNotEmpty()) out.add(CaptionLine(e.optLong("tStartMs"), text))
        }
        return out
    }

    /** Ported from YouScribe: the YouTube Android client's player request returns caption tracks. */
    private object YouTubeDirect {
        private const val CLIENT_VERSION = "20.10.38"
        private const val UA = "com.google.android.youtube/$CLIENT_VERSION (Linux; U; Android 14) gzip"

        fun videoId(input: String): String? {
            val s = input.trim()
            Regex("""youtu\.be/([\w-]{11})""").find(s)?.let { return it.groupValues[1] }
            Regex("""[?&]v=([\w-]{11})""").find(s)?.let { return it.groupValues[1] }
            Regex("""/(?:shorts|embed|live|v)/([\w-]{11})""").find(s)?.let { return it.groupValues[1] }
            return null
        }

        fun fetch(url: String, lang: String = "en"): Result {
            val id = videoId(url) ?: throw NoTranscriptException("No video ID in that YouTube link.")
            val body = JSONObject()
                .put("videoId", id)
                .put(
                    "context", JSONObject().put(
                        "client", JSONObject()
                            .put("clientName", "ANDROID")
                            .put("clientVersion", CLIENT_VERSION)
                            .put("androidSdkVersion", 34)
                            .put("hl", "en")
                            .put("gl", "US"),
                    ),
                )
            val data = JSONObject(http("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body.toString()))
            val title = data.optJSONObject("videoDetails")?.optString("title").orEmpty().ifEmpty { id }
            val tracks = data.optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks")
            if (tracks == null || tracks.length() == 0) {
                val why = data.optJSONObject("playabilityStatus")?.optString("reason").orEmpty()
                throw NoTranscriptException(if (why.isNotEmpty()) "YouTube says: $why" else "No caption tracks.")
            }
            val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }
            val track = list.firstOrNull { it.optString("languageCode") == lang && it.optString("kind") != "asr" }
                ?: list.firstOrNull { it.optString("languageCode") == lang }
                ?: list.firstOrNull { it.optString("languageCode").startsWith(lang) }
                ?: list.first()

            val xml = http(track.getString("baseUrl"), null)
            val lines = ArrayList<CaptionLine>()
            for (m in Regex("""<(?:p|text)\b([^>]*)>([\s\S]*?)</(?:p|text)>""").findAll(xml)) {
                val attrs = m.groupValues[1]
                val startMs = Regex("""\bt="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toLongOrNull()
                    ?: Regex("""\bstart="([\d.]+)"""").find(attrs)?.groupValues?.get(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
                    ?: 0L
                val text = Captions.cleanText(m.groupValues[2])
                if (text.isNotEmpty()) lines.add(CaptionLine(startMs, text))
            }
            if (lines.isEmpty()) throw NoTranscriptException("Caption track was empty.")
            return Result(title, track.optString("languageCode"), track.optString("kind") == "asr", "YouTube direct", lines)
        }

        private fun http(url: String, postBody: String?): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.setRequestProperty("User-Agent", UA)
                if (postBody != null) {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(postBody.toByteArray()) }
                }
                val code = conn.responseCode
                if (code !in 200..299) throw NoTranscriptException("YouTube answered $code")
                return conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }
}
