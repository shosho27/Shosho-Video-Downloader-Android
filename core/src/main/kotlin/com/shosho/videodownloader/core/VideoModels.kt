package com.shosho.videodownloader.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Probed metadata for a video source. [width] and [height] are coded dimensions;
 * [displayWidth] and [displayHeight] account for [rotationDegrees] (90 or 270 swaps them).
 */
data class VideoInfo(
    val width: Int,
    val height: Int,
    val fps: Double,
    val durationSec: Double,
    val rotationDegrees: Int = 0,
    val hasAudio: Boolean = true,
) {
    val durationMs: Long get() = (durationSec * 1000.0).roundToLong().coerceAtLeast(0L)

    val isRotated90Or270: Boolean get() = ((rotationDegrees % 360) + 360) % 360 in setOf(90, 270)

    val displayWidth: Int get() = if (isRotated90Or270) height else width

    val displayHeight: Int get() = if (isRotated90Or270) width else height

    fun summary(): String {
        val dims = if (displayWidth > 0 && displayHeight > 0) "${displayWidth}×${displayHeight}" else "unknown size"
        val fpsPart = if (fps in 1.0..240.0) {
            val rounded = if (abs(fps - fps.roundToLong()) < 0.05) "${fps.roundToLong()}" else String.format(Locale.ROOT, "%.1f", fps)
            " · ${rounded}fps"
        } else {
            ""
        }
        val audioPart = if (hasAudio) "" else " · no audio"
        return "${formatTimeMs(durationMs)} · $dims$fpsPart$audioPart"
    }
}

/**
 * Selected trim interval in milliseconds: [startMs, endMs).
 * End is exclusive; invariant: 0 <= startMs < endMs <= totalDurationMs.
 */
data class TrimRange(val startMs: Long, val endMs: Long) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    val startSec: Double get() = startMs / 1000.0
    val endSec: Double get() = endMs / 1000.0
    val durationSec: Double get() = durationMs / 1000.0

    fun isFullDuration(totalDurationMs: Long, toleranceMs: Long = 100L): Boolean =
        startMs <= toleranceMs && endMs >= (totalDurationMs - toleranceMs).coerceAtLeast(0L)

    fun problem(totalDurationMs: Long? = null, minDurationMs: Long = MIN_DURATION_MS): String? = when {
        startMs < 0L -> "Start time cannot be negative"
        endMs <= startMs -> "End time must be after start time"
        totalDurationMs != null && totalDurationMs > 0L && startMs >= totalDurationMs ->
            "Start time is past the end of the video"
        totalDurationMs != null && totalDurationMs > 0L && endMs > totalDurationMs ->
            "End time cannot exceed video length (${formatTimeMs(totalDurationMs)})"
        durationMs < minDurationMs && (totalDurationMs == null || totalDurationMs >= minDurationMs) ->
            "Selection must be at least ${String.format(Locale.ROOT, "%.1f", minDurationMs / 1000.0)} s"
        else -> null
    }

    fun clampedTo(totalDurationMs: Long, minDurationMs: Long = MIN_DURATION_MS): TrimRange {
        if (totalDurationMs <= 0L) return TrimRange(0L, 0L)
        val effMin = min(minDurationMs, totalDurationMs)
        val s = startMs.coerceIn(0L, (totalDurationMs - effMin).coerceAtLeast(0L))
        val e = endMs.coerceIn(min(totalDurationMs, s + effMin), totalDurationMs)
        return TrimRange(s, e)
    }

    fun withStart(newStartMs: Long, totalDurationMs: Long, minDurationMs: Long = MIN_DURATION_MS): TrimRange {
        if (totalDurationMs <= 0L) return TrimRange(0L, 0L)
        val effMin = min(minDurationMs, totalDurationMs)
        val clampedEnd = endMs.coerceIn(effMin, totalDurationMs)
        val maxStart = (clampedEnd - effMin).coerceAtLeast(0L)
        return TrimRange(newStartMs.coerceIn(0L, maxStart), clampedEnd)
    }

    fun withEnd(newEndMs: Long, totalDurationMs: Long, minDurationMs: Long = MIN_DURATION_MS): TrimRange {
        if (totalDurationMs <= 0L) return TrimRange(0L, 0L)
        val effMin = min(minDurationMs, totalDurationMs)
        val clampedStart = startMs.coerceIn(0L, (totalDurationMs - effMin).coerceAtLeast(0L))
        val minEnd = min(totalDurationMs, clampedStart + effMin)
        return TrimRange(clampedStart, newEndMs.coerceIn(minEnd, totalDurationMs))
    }

    fun nudgeStart(deltaMs: Long, totalDurationMs: Long, minDurationMs: Long = MIN_DURATION_MS): TrimRange =
        withStart(startMs + deltaMs, totalDurationMs, minDurationMs)

    fun nudgeEnd(deltaMs: Long, totalDurationMs: Long, minDurationMs: Long = MIN_DURATION_MS): TrimRange =
        withEnd(endMs + deltaMs, totalDurationMs, minDurationMs)

    companion object {
        const val MIN_DURATION_MS = 500L

        fun full(durationMs: Long): TrimRange = TrimRange(0L, durationMs.coerceAtLeast(0L))
    }
}

/** Formats milliseconds as `MM:SS.t` (or `H:MM:SS.t` if >= 1 hour). */
fun formatTimeMs(ms: Long, includeTenths: Boolean = true): String {
    val safe = max(0L, ms)
    val totalTenths = (safe / 100.0).roundToLong()
    val tenths = (totalTenths % 10L).toInt()
    val totalSec = totalTenths / 10L
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    val base = if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", mins, secs)
    }
    return if (includeTenths) "$base.$tenths" else base
}

/**
 * Parses user-entered time strings into milliseconds.
 * Accepts `SS`, `SS.s`, `MM:SS`, `MM:SS.s`, `HH:MM:SS`, `HH:MM:SS.s`.
 * Returns null if invalid or negative.
 */
fun parseTimeMs(raw: String): Long? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("-")) return null
    val parts = trimmed.split(":")
    if (parts.size !in 1..3) return null
    return try {
        val seconds: Double = when (parts.size) {
            1 -> parts[0].toDouble()
            2 -> {
                val m = parts[0].toLong()
                val s = parts[1].toDouble()
                if (m < 0 || s < 0 || s >= 60.0) return null
                m * 60.0 + s
            }
            else -> {
                val h = parts[0].toLong()
                val m = parts[1].toLong()
                val s = parts[2].toDouble()
                if (h < 0 || m < 0 || m >= 60 || s < 0 || s >= 60.0) return null
                h * 3600.0 + m * 60.0 + s
            }
        }
        if (!seconds.isFinite() || seconds < 0.0) null else (seconds * 1000.0).roundToLong()
    } catch (_: NumberFormatException) {
        null
    }
}

/** Sanitizes potentially sensitive URL query parameters from log lines before display or copying. */
fun sanitizeLogText(text: String): String {
    val urlRegex = Regex("""https?://[^\s"'<>]+""")
    return urlRegex.replace(text) { match ->
        val url = match.value
        val qIdx = url.indexOf('?')
        if (qIdx == -1) {
            url
        } else {
            val base = url.substring(0, qIdx)
            val query = url.substring(qIdx + 1)
            val sensitive = setOf("token", "sig", "signature", "key", "auth", "cookie", "session", "access_token", "api_key", "expires", "policy")
            val cleanedParams = query.split("&").joinToString("&") { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) pair
                else {
                    val name = pair.substring(0, eq).lowercase(Locale.ROOT)
                    if (sensitive.any { name == it || name.contains("token") || name.contains("secret") || name.contains("sig") }) {
                        "${pair.substring(0, eq)}=[REDACTED]"
                    } else {
                        pair
                    }
                }
            }
            "$base?$cleanedParams"
        }
    }
}
