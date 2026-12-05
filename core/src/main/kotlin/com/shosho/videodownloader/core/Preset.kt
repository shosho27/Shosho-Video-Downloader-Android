package com.shosho.videodownloader.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * What to extract: [fps] frames per second (fractions allowed, 0.5 = one frame every 2 s), each frame
 * fitted inside a [maxSide] x [maxSide] box, JPEG-compressed at FFmpeg's -q:v [jpegQuality]
 * (2 = best, 31 = worst).
 */
data class SamplingSettings(val fps: Double, val maxSide: Int, val jpegQuality: Int) {
    val intervalSec: Double get() = 1.0 / fps

    fun expectedFrames(durationSec: Double): Int =
        ceil(durationSec * fps - 1e-9).toInt().coerceAtLeast(1)

    /** Number of PDFs needed at best, ignoring the byte limit. */
    fun expectedParts(durationSec: Double, maxPages: Int = PackageBuilder.DEFAULT_MAX_PAGES): Int =
        ceil(expectedFrames(durationSec).toDouble() / maxPages).toInt()

    /** A message describing the first problem with these settings, or null if they are usable. */
    fun problem(durationSec: Double? = null): String? = when {
        !fps.isFinite() || fps < MIN_FPS || fps > MAX_FPS -> "Frames per second must be between $MIN_FPS and ${MAX_FPS.toInt()}"
        maxSide < MIN_SIDE || maxSide > MAX_SIDE -> "Resolution must be between $MIN_SIDE and $MAX_SIDE px"
        jpegQuality < 2 || jpegQuality > 31 -> "JPEG quality must be between 2 (best) and 31 (smallest)"
        durationSec != null && expectedFrames(durationSec) > MAX_FRAMES ->
            "That would be ${expectedFrames(durationSec)} frames; the limit is $MAX_FRAMES. Lower the frames per second."
        else -> null
    }

    companion object {
        const val MIN_FPS = 0.05
        const val MAX_FPS = 30.0
        const val MIN_SIDE = 320
        const val MAX_SIDE = 4096
        const val MAX_FRAMES = 5000
    }
}

/** Quick-fill values for the settings fields. */
enum class Preset(val label: String, val settings: SamplingSettings) {
    TINY("Tiny", SamplingSettings(0.2, 960, 8)),
    BALANCED("Balanced", SamplingSettings(0.5, 1280, 5)),
    DETAILED("Detailed", SamplingSettings(1.0, 1600, 3)),
    MOTION("Motion", SamplingSettings(2.0, 1280, 5)),
}

/** How many decimals a caption needs so consecutive frames [intervalSec] apart never look identical. */
fun timestampDecimals(intervalSec: Double): Int = when {
    abs(intervalSec - intervalSec.roundToInt()) < 1e-6 -> 0
    intervalSec >= 0.1 -> 1
    else -> 2
}

/** hh:mm:ss, followed by [decimals] fractional digits when requested. */
fun formatTimestamp(seconds: Double, decimals: Int = 0): String {
    val safeSec = seconds.coerceAtLeast(0.0)
    val scale = Math.pow(10.0, decimals.toDouble()).toLong()
    var whole = floor(safeSec + 1e-9).toLong()
    var frac = ((safeSec - whole) * scale).roundToInt().toLong().coerceAtLeast(0)
    if (frac >= scale) {
        whole += 1
        frac = 0
    }
    val base = String.format(Locale.ROOT, "%02d:%02d:%02d", whole / 3600, (whole % 3600) / 60, whole % 60)
    return if (decimals > 0) base + "." + frac.toString().padStart(decimals, '0') else base
}
