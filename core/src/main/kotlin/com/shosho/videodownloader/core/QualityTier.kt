package com.shosho.videodownloader.core

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Known-usable compress outputs and the size each needs so H.264 stays clean (AutoPlan's 0.08 bits
 * per pixel per frame). Same tiers and math as Video Boss on Mac (Compress.swift QualityTier).
 */
data class QualityTier(val name: String, val longSide: Int, val fps: Double) {
    fun shortSide(width: Int, height: Int): Int {
        val srcMax = max(width, height); val srcMin = min(width, height)
        val ratio = if (srcMax > 0 && srcMin > 0) srcMin.toDouble() / srcMax else 9.0 / 16.0
        return (longSide * ratio).roundToInt()
    }

    /** The tier's frame rate, but never above the source's. */
    fun effectiveFps(sourceFps: Double) = if (sourceFps > 0) min(fps, sourceFps) else fps

    /** MB target that gives this tier clean quality for a clip, rounded up to 0.1 MB (at least 0.5). */
    fun targetMb(width: Int, height: Int, sourceFps: Double, clipSeconds: Double, includeAudio: Boolean): Double {
        val pixels = longSide.toDouble() * shortSide(width, height)
        val videoBps = pixels * effectiveFps(sourceFps) * AutoPlan.BPP_X264
        val totalBits = (videoBps + if (includeAudio) CompressSettings.AUDIO_BPS.toDouble() else 0.0) * clipSeconds
        val mb = totalBits / 8 / 1_048_576 / CompressSettings.SIZE_HEADROOM
        return max(0.5, ceil(mb * 10 - 1e-9) / 10)
    }

    /** "720p30" style label. */
    fun label(width: Int, height: Int, sourceFps: Double): String {
        val f = effectiveFps(sourceFps)
        val fs = if (f == Math.rint(f)) f.toInt().toString() else String.format(Locale.ROOT, "%.1f", f)
        return "${shortSide(width, height)}p$fs"
    }

    companion object {
        val SMALL = QualityTier("Small", 854, 24.0)
        val GOOD = QualityTier("Good", 1280, 30.0)
        val SHARP = QualityTier("Sharp", 1920, 30.0)

        /** Tiers that fit the source (never upscale). A source smaller than every tier gets one "Original" tier. */
        fun available(width: Int, height: Int, sourceFps: Double): List<QualityTier> {
            val srcMax = max(width, height)
            val all = listOf(SMALL, GOOD, SHARP)
            if (srcMax <= 0) return all
            val fit = all.filter { it.longSide <= srcMax }
            if (fit.isNotEmpty()) return fit
            return listOf(QualityTier("Original", srcMax, if (sourceFps > 0) min(sourceFps, 30.0) else 30.0))
        }
    }
}
