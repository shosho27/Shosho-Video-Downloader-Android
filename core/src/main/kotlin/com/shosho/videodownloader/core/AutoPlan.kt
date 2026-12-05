package com.shosho.videodownloader.core

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The output picture chosen to make the most of a bitrate budget. */
data class Plan(val maxSide: Int, val fps: Double, val videoBitrate: Long, val meetsQualityTarget: Boolean) {
    fun describe(): String = String.format(
        Locale.ROOT,
        "%d px long side at %s fps, about %.1f Mbps video",
        maxSide,
        if (fps == fps.toInt().toDouble()) fps.toInt().toString() else String.format(Locale.ROOT, "%.1f", fps),
        videoBitrate / 1e6,
    )
}

/**
 * Picks the highest resolution, and the highest frame rate that still leaves it enough bits per pixel,
 * for a given bitrate budget. Sharpness is favoured over smoothness: for a source the budget can't
 * carry at full size, the frame rate is lowered (to as little as 15) before the resolution is.
 */
object AutoPlan {
    /** Long-side sizes tried below the source's own size. */
    private val LADDER = listOf(3840, 2560, 1920, 1280, 960, 854, 640, 480)

    /** Bits per pixel per frame that H.264 (x264) needs to look clean; hardware encoders need more. */
    const val BPP_X264 = 0.08
    const val BPP_OTHER = 0.14

    fun choose(info: VideoInfo, settings: CompressSettings, bppThreshold: Double): Plan {
        val bitrate = settings.videoBitrate(info.durationSec)
        val w = if (info.displayWidth > 0 && info.displayHeight > 0) info.displayWidth else 1280
        val h = if (info.displayWidth > 0 && info.displayHeight > 0) info.displayHeight else 720
        val srcMax = max(w, h)
        val ratio = min(w, h).toDouble() / srcMax

        val top = min(srcMax, LADDER.first())
        val rungs = (LADDER.filter { it < top } + top).sortedDescending()
        val srcFps = if (info.fps in 1.0..120.0) info.fps else 30.0
        val topFps = min(srcFps, 30.0)
        val fpsOptions = listOf(topFps, 24.0, 15.0).filter { it <= topFps + 1e-9 }.distinct()

        for (rung in rungs) {
            val pixels = rung.toDouble() * (rung * ratio).roundToInt()
            for (fps in fpsOptions) {
                if (bitrate / (pixels * fps) >= bppThreshold) return Plan(rung, fps, bitrate, true)
            }
        }
        return Plan(rungs.last(), fpsOptions.last(), bitrate, false)
    }
}
