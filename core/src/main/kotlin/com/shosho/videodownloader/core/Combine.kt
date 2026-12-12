package com.shosho.videodownloader.core

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One trimmed piece of a source video, already copied to a local [path]. */
data class CombinePiece(val path: String, val range: TrimRange, val info: VideoInfo)

/**
 * ffmpeg arguments that join pieces end to end (Video Boss on Mac: Combiner). Every piece is scaled
 * to fit the first piece's frame (aspect kept, black bars), so mixed sizes and orientations line up;
 * a piece without audio is silent; each piece's audio is padded or cut to its video length so later
 * pieces stay in sync.
 */
object Combine {
    fun frameSize(first: VideoInfo): Pair<Int, Int> {
        fun even(x: Int) = max(2, (x / 2.0).roundToInt() * 2)
        val w = if (first.displayWidth > 0) first.displayWidth else 1280
        val h = if (first.displayHeight > 0) first.displayHeight else 720
        return even(w) to even(h)
    }

    fun frameRate(pieces: List<CombinePiece>): Int {
        val top = pieces.maxOf { if (it.info.fps.isFinite()) it.info.fps else 0.0 }
        return if (top > 0) min(60.0, max(24.0, top)).roundToInt() else 30
    }

    fun totalSeconds(pieces: List<CombinePiece>) = pieces.sumOf { it.range.durationMs } / 1000.0

    fun arguments(ffmpeg: String, pieces: List<CombinePiece>, output: String): List<String> {
        require(pieces.size >= 2) { "Combine needs at least two videos." }
        val (w, h) = frameSize(pieces[0].info)
        val fps = frameRate(pieces)
        fun sec(ms: Long) = String.format(Locale.ROOT, "%.3f", ms / 1000.0)
        val args = mutableListOf(ffmpeg, "-hide_banner", "-loglevel", "warning", "-nostdin", "-y")
        for (p in pieces) {
            if (p.range.startMs > 0) args += listOf("-ss", sec(p.range.startMs))
            args += listOf("-t", sec(p.range.durationMs), "-i", p.path)
        }
        val filters = mutableListOf<String>()
        val concatInputs = StringBuilder()
        pieces.forEachIndexed { i, p ->
            val d = sec(p.range.durationMs)
            filters += "[$i:v:0]scale=$w:$h:force_original_aspect_ratio=decrease,pad=$w:$h:(ow-iw)/2:(oh-ih)/2:color=black," +
                "setsar=1,fps=$fps,format=yuv420p,trim=duration=$d,setpts=PTS-STARTPTS[v$i]"
            filters += if (p.info.hasAudio) {
                "[$i:a:0]aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,apad,atrim=duration=$d,asetpts=PTS-STARTPTS[a$i]"
            } else {
                "anullsrc=r=48000:cl=stereo,atrim=duration=$d[a$i]"
            }
            concatInputs.append("[v$i][a$i]")
        }
        filters += "${concatInputs}concat=n=${pieces.size}:v=1:a=1[v][a]"
        args += listOf(
            "-filter_complex", filters.joinToString(";"),
            "-map", "[v]", "-map", "[a]",
            "-c:v", "libx264", "-preset", "fast", "-crf", "18", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "192k",
            "-movflags", "+faststart", "-progress", "pipe:1", output,
        )
        return args
    }
}
