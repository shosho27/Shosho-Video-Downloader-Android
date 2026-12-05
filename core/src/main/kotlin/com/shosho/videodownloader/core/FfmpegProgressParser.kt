package com.shosho.videodownloader.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin parser for FFmpeg `-progress pipe:1` output and `ffmpeg -hide_banner -i` stderr probes.
 */
object FfmpegProgressParser {
    data class ProgressUpdate(val outTimeMs: Long?, val ended: Boolean)

    private val DURATION_REGEX = Regex("""Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)""")
    private val VIDEO_STREAM_REGEX = Regex("""Stream #\d+:\d+.*Video:\s*([^,\n]+).*?,\s*(\d{2,5})x(\d{2,5})""")
    private val FPS_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:fps|tbr)""")
    private val ROTATION_REGEX = Regex("""(?:rotate\s*:\s*|displaymatrix: rotation of )(-?\d+(?:\.\d+)?)""")
    private val AUDIO_STREAM_REGEX = Regex("""Stream #\d+:\d+.*Audio:""")

    /** Parses a single line from FFmpeg `-progress pipe:1` output. */
    fun parseProgressLine(line: String): ProgressUpdate? {
        val trimmed = line.trim()
        val eq = trimmed.indexOf('=')
        if (eq <= 0) return null
        val key = trimmed.substring(0, eq).trim()
        val value = trimmed.substring(eq + 1).trim()
        return when (key) {
            "out_time_us" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let { ProgressUpdate(it / 1000L, false) }
            "out_time_ms" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let {
                // Note: FFmpeg's out_time_ms is historically in microseconds despite its name.
                ProgressUpdate(it / 1000L, false)
            }
            "out_time" -> parseClockToMs(value)?.let { ProgressUpdate(it, false) }
            "progress" -> if (value == "end") ProgressUpdate(null, true) else null
            else -> null
        }
    }

    private fun parseClockToMs(clock: String): Long? {
        val parts = clock.split(":")
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val s = parts[2].toDoubleOrNull() ?: return null
        if (h < 0 || m < 0 || s < 0) return null
        return ((h * 3600.0 + m * 60.0 + s) * 1000.0).toLong()
    }

    /** Parses `ffmpeg -hide_banner -i <file>` stderr output into [VideoInfo], or null if unreadable. */
    fun parseProbeOutput(stderr: String): VideoInfo? {
        val durMatch = DURATION_REGEX.find(stderr) ?: return null
        val h = durMatch.groupValues[1].toDoubleOrNull() ?: return null
        val m = durMatch.groupValues[2].toDoubleOrNull() ?: return null
        val s = durMatch.groupValues[3].toDoubleOrNull() ?: return null
        val durationSec = h * 3600.0 + m * 60.0 + s
        if (durationSec <= 0.0) return null

        val videoLine = stderr.lineSequence().firstOrNull { VIDEO_STREAM_REGEX.containsMatchIn(it) }
        val videoMatch = videoLine?.let { VIDEO_STREAM_REGEX.find(it) }
        val width = videoMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val height = videoMatch?.groupValues?.get(3)?.toIntOrNull() ?: 0
        val fps = videoLine?.let { FPS_REGEX.find(it)?.groupValues?.get(1)?.toDoubleOrNull() } ?: 0.0
        val rotRaw = ROTATION_REGEX.find(stderr)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val rotNormalized = (((abs(rotRaw).roundToInt() % 360) + 360) % 360).let { deg ->
            when (deg) {
                in 45..134 -> 90
                in 135..224 -> 180
                in 225..314 -> 270
                else -> 0
            }
        }
        val hasAudio = AUDIO_STREAM_REGEX.containsMatchIn(stderr)

        return VideoInfo(
            width = width,
            height = height,
            fps = fps,
            durationSec = durationSec,
            rotationDegrees = rotNormalized,
            hasAudio = hasAudio,
        )
    }
}
