package com.shosho.videodownloader.core

/** One caption cue: when it starts and what is said. */
data class CaptionLine(val startMs: Long, val text: String)

/**
 * Pure-Kotlin caption helpers for the Transcript feature: parsing the
 * subtitle files yt-dlp writes (WebVTT, SRT), choosing which file to use,
 * and turning cues into copyable text. JSON3 (YouTube's own format) is parsed
 * in the app module, which has org.json.
 */
object Captions {

    private val TIMING = Regex("""^\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val TAG = Regex("<[^>]+>")

    /** Parses WebVTT or SRT; both are "timing line, then text lines, blank line". */
    fun parseVttOrSrt(content: String): List<CaptionLine> {
        val out = ArrayList<CaptionLine>()
        val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var i = 0
        while (i < lines.size) {
            val m = TIMING.find(lines[i])
            if (m == null) { i++; continue }
            val start = parseTimestamp(m.groupValues[1])
            i++
            val text = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank() && TIMING.find(lines[i]) == null) {
                if (text.isNotEmpty()) text.append(' ')
                text.append(lines[i])
                i++
            }
            val clean = cleanText(text.toString())
            if (clean.isNotEmpty()) out.add(CaptionLine(start, clean))
        }
        return dedupeRolling(out)
    }

    /** "1:02:03.456", "02:03.456" or "00:02:03,456" to milliseconds. */
    fun parseTimestamp(s: String): Long {
        val parts = s.trim().replace(',', '.').split(':')
        var total = 0.0
        for (p in parts) total = total * 60 + (p.toDoubleOrNull() ?: 0.0)
        return Math.round(total * 1000)
    }

    /** Strips markup and HTML entities, collapses whitespace. */
    fun cleanText(raw: String): String {
        var s = TAG.replace(raw, "")
        repeat(2) { // caption text is sometimes double-encoded (&amp;#39;)
            s = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
                .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value }
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * YouTube's auto-generated WebVTT repeats each line as the next one rolls
     * in ("hello" / "hello there" / "there how are you"). Drop cues that are
     * identical to, or wholly contained in, the cue before; trim a leading
     * overlap so each word appears once.
     */
    fun dedupeRolling(lines: List<CaptionLine>): List<CaptionLine> {
        val out = ArrayList<CaptionLine>()
        for (line in lines) {
            val prev = out.lastOrNull()
            if (prev == null) { out.add(line); continue }
            if (line.text == prev.text || prev.text.endsWith(line.text)) continue
            if (line.text.startsWith(prev.text)) {
                val rest = line.text.removePrefix(prev.text).trim()
                if (rest.isNotEmpty()) out.add(CaptionLine(line.startMs, rest))
                continue
            }
            out.add(line)
        }
        return out
    }

    /** Joins cues into one paragraph, or one "[m:ss] text" line per cue. */
    fun format(lines: List<CaptionLine>, timestamps: Boolean): String =
        if (timestamps) lines.joinToString("\n") { "[${stamp(it.startMs)}] ${it.text}" }
        else lines.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim()

    fun stamp(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val ss = (s % 60).toString().padStart(2, '0')
        return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$ss" else "$m:$ss"
    }

    /** Subtitle formats the app can read, by file extension. */
    val READABLE_EXTENSIONS = setOf("json3", "vtt", "srt")

    /**
     * Chooses among the subtitle files yt-dlp wrote, named "<id>.<lang>.<ext>".
     * Human-written English first (en, en-US, en-GB, then other en-*), then
     * YouTube's auto-generated original (en-orig), then anything readable.
     * Within a language, JSON3 beats VTT beats SRT.
     */
    fun pickSubtitleFile(names: List<String>): String? {
        val readable = names.filter { it.substringAfterLast('.', "").lowercase() in READABLE_EXTENSIONS }
        fun lang(n: String) = n.substringBeforeLast('.').substringAfterLast('.').lowercase()
        fun langRank(n: String): Int = when (val l = lang(n)) {
            "en" -> 0
            "en-us" -> 1
            "en-gb" -> 2
            "en-orig" -> 4
            else -> when {
                l.startsWith("en") || l.startsWith("eng") -> 3
                else -> 5
            }
        }
        fun formatRank(n: String) = when (n.substringAfterLast('.').lowercase()) {
            "json3" -> 0
            "vtt" -> 1
            else -> 2
        }
        return readable.minWithOrNull(compareBy<String>({ langRank(it) }, { formatRank(it) }, { it }))
    }

    /** Language code from a "<id>.<lang>.<ext>" subtitle file name. */
    fun languageOf(fileName: String): String = fileName.substringBeforeLast('.').substringAfterLast('.')
}
