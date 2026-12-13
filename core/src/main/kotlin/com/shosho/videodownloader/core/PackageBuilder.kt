package com.shosho.videodownloader.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

object PackageBuilder {
    /** Frame rate as it appears in a file name: `15`, `0.5`, `29.97`. */
    fun fpsLabel(fps: Double): String =
        BigDecimal(fps).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    /** Tag added to output names so converted files are recognisable and different settings stay apart. */
    fun c2cSuffix(fps: Double?): String =
        if (fps == null || !fps.isFinite() || fps <= 0) " C2C" else " C2C ${fpsLabel(fps)}fps"

    /** Tag added to ordinary trimmed clip names so they never collide with source filenames. */
    fun trimmedFileName(title: String, trim: TrimRange? = null): String =
        clipFileName(safeName(title), isCustomName = false, trim = trim)

    /**
     * Builds the output `.mp4` file name for a saved clip.
     * When [isCustomName] is true, uses `[baseName].mp4` cleanly without appending `trimmed ...`;
     * otherwise appends the trim range tag so it never collides with the source filename.
     */
    fun clipFileName(baseName: String, isCustomName: Boolean, trim: TrimRange? = null): String {
        if (isCustomName) return "$baseName.mp4"
        val rangeTag = if (trim != null) {
            val s = formatCompactRangeTime(trim.startMs)
            val e = formatCompactRangeTime(trim.endMs)
            " trimmed ${s}-${e}"
        } else {
            " trimmed"
        }
        return "$baseName$rangeTag.mp4"
    }

    /**
     * Sanitizes an optional user-supplied clip/output name (without extension),
     * stripping a redundant media/PDF extension if typed while preserving decimal dots like `Drill 1.5`.
     * Returns null if [raw] is null or blank.
     */
    fun customBaseName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = raw.trim()
            .replace(Regex("(?i)\\.(mp4|mkv|mov|webm|avi|m4v|pdf)$"), "")
        val cleaned = stripped
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
            .trim()
            .trim('.')
            .take(120)
        return cleaned.ifEmpty { null }
    }

    /** Deduplicates an already-sanitized base name without stripping dots inside it. */
    fun uniqueBaseName(baseName: String, used: MutableMap<String, Int>): String {
        val key = baseName.lowercase(Locale.ROOT)
        val n = (used[key] ?: 0) + 1
        used[key] = n
        return if (n == 1) baseName else "$baseName ($n)"
    }

    private fun formatCompactRangeTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.ROOT, "%dm%02ds", m, s)
    }

    /** "name", then "name (2)", "name (3)"... so two videos with the same name don't overwrite each other. */
    fun uniqueTitle(name: String, used: MutableMap<String, Int>): String =
        uniqueBaseName(safeName(name), used)

    /**
     * File name (without extension) for [title], keeping spaces, accents and brackets as they are and only
     * replacing characters Android doesn't allow in a file name.
     */
    fun safeName(title: String): String =
        title.substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
            .trim()
            .trim('.')
            .ifEmpty { "video" }
            .take(120)
}
