package com.shosho.videodownloader.core

import kotlin.math.max
import kotlin.math.min

/**
 * Settings for shrinking a video to a target file size: trim to [startSec]..[endSec] (null = to the end),
 * fit inside a [maxSide] box, optionally cap the frame rate at [fps] (null = keep the source rate) and
 * optionally keep a mono audio track.
 */
data class CompressSettings(
    val targetMb: Double,
    val startSec: Double,
    val endSec: Double?,
    val maxSide: Int,
    val fps: Double?,
    val includeAudio: Boolean,
) {
    /** Keep a requested FPS cap from increasing a known source frame rate. */
    fun cappedToSourceFps(sourceFps: Double): CompressSettings =
        if (fps != null && sourceFps.isFinite() && sourceFps > 0.0) {
            copy(fps = min(fps, sourceFps))
        } else this

    fun clipSeconds(videoDurationSec: Double): Double =
        (min(endSec ?: videoDurationSec, videoDurationSec) - startSec).coerceAtLeast(0.0)

    /** Video bitrate (bits/s) that should land the whole file at about [targetMb], with some headroom. */
    fun videoBitrate(videoDurationSec: Double): Long {
        val clip = clipSeconds(videoDurationSec)
        if (clip <= 0.0) return MIN_VIDEO_BPS.toLong()
        val totalBits = targetMb * 1024 * 1024 * 8 * SIZE_HEADROOM
        val audioBits = if (includeAudio) AUDIO_BPS else 0L
        val bps = totalBits / clip - audioBits
        return max(MIN_VIDEO_BPS, bps).toLong()
    }

    fun problem(
        videoDurationSec: Double? = null,
        trimRange: TrimRange? = null,
        videoDurationMs: Long? = null,
    ): String? = when {
        !targetMb.isFinite() || targetMb < 0.5 || targetMb > 500 -> "Target size must be between 0.5 and 500 MB"
        !startSec.isFinite() || startSec < 0 -> "Start must be 0 or more seconds"
        endSec != null && (!endSec.isFinite() || endSec <= startSec) -> "End must be after the start"
        maxSide < 240 || maxSide > 4096 -> "Longest side must be between 240 and 4096 px"
        fps != null && (!fps.isFinite() || fps < 1 || fps > 60) -> "Frame rate must be between 1 and 60, or blank to keep it"
        trimRange != null && videoDurationMs != null && trimRange.startMs >= videoDurationMs ->
            "Start is past the end of the video"
        trimRange != null && videoDurationMs != null &&
            (min(trimRange.endMs, videoDurationMs) - trimRange.startMs) < MIN_CLIP_MS ->
            "The clip would be shorter than half a second"
        trimRange == null && videoDurationSec != null && startSec >= videoDurationSec ->
            "Start is past the end of the video"
        trimRange == null && videoDurationSec != null && clipSeconds(videoDurationSec) + DURATION_EPSILON_SEC < MIN_CLIP_SEC ->
            "The clip would be shorter than half a second"
        else -> null
    }

    /** A hint, not an error: the target is so small for this length and size that the picture will look poor. */
    fun qualityWarning(videoDurationSec: Double): String? {
        val pixelsPerSecond = maxSide.toDouble() * (maxSide * 9 / 16.0) * (fps ?: 30.0)
        val bitsPerPixel = videoBitrate(videoDurationSec) / pixelsPerSecond
        return if (bitsPerPixel < 0.03) "Very low bitrate for this size. Trim more, lower the resolution or raise the target." else null
    }

    companion object {
        const val DEFAULT_TARGET_MB = 9.5
        const val AUDIO_BPS = 64_000L
        const val MIN_VIDEO_BPS = 100_000.0
        const val SIZE_HEADROOM = 0.92
        const val MIN_CLIP_MS = TrimRange.MIN_DURATION_MS
        const val MIN_CLIP_SEC = MIN_CLIP_MS / 1000.0
        const val DURATION_EPSILON_SEC = 1e-6
    }
}
