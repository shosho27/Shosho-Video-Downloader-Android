package com.shosho.videodownloader.core

import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

class PdfLimitExceededException(message: String) : IllegalStateException(message)

object PackageBuilder {
    /** Product default per-part byte budget (28 MB). Editable/validated before publication. */
    const val DEFAULT_MAX_BYTES = 28L * 1024 * 1024

    /** Product default per-part page budget (100 pages). */
    const val DEFAULT_MAX_PAGES = 100

    /** Groups consecutive frames so every group fits within [maxBytes] and [maxPages]. */
    fun split(frameSizes: List<Long>, maxBytes: Long, maxPages: Int): List<IntRange> {
        val groups = mutableListOf<IntRange>()
        var start = 0
        var bytes = PdfWriter.DOCUMENT_OVERHEAD_BYTES
        for (i in frameSizes.indices) {
            val cost = frameSizes[i] + PdfWriter.PAGE_OVERHEAD_BYTES
            val pages = i - start
            if (pages > 0 && (bytes + cost > maxBytes || pages >= maxPages)) {
                groups += start until i
                start = i
                bytes = PdfWriter.DOCUMENT_OVERHEAD_BYTES
            }
            bytes += cost
        }
        if (frameSizes.isNotEmpty()) groups += start until frameSizes.size
        return groups
    }

    /**
     * Turns extracted JPEG [frames] (sorted, one every [intervalSec] seconds, starting at [startOffsetSec]
     * on the original source timeline) into one or more PDFs in [outDir]. Returns the PDFs in order.
     *
     * When [strictByteLimit] is true, any single frame or written PDF part that exceeds [maxBytes]
     * throws [PdfLimitExceededException] and cleans up temporary PDF files instead of silently violating the limit.
     */
    fun build(
        frames: List<File>,
        intervalSec: Double,
        title: String,
        outDir: File,
        maxBytes: Long = DEFAULT_MAX_BYTES,
        maxPages: Int = DEFAULT_MAX_PAGES,
        nameSuffix: String = "",
        startOffsetSec: Double = 0.0,
        strictByteLimit: Boolean = true,
        checkCancelled: () -> Unit = {},
    ): List<File> {
        checkCancelled()
        outDir.mkdirs()
        val sized = frames.mapIndexedNotNull { i, f ->
            checkCancelled()
            readJpegSize(f)?.let { Triple(i, f, it) }
        }
        require(sized.isNotEmpty()) { "No readable frames" }

        if (strictByteLimit) {
            val oversized = sized.firstOrNull { (_, file, _) ->
                file.length() + PdfWriter.DOCUMENT_OVERHEAD_BYTES + PdfWriter.PAGE_OVERHEAD_BYTES > maxBytes
            }
            if (oversized != null) {
                val frameMb = oversized.second.length() / 1_048_576.0
                val limitMb = maxBytes / 1_048_576.0
                throw PdfLimitExceededException(
                    String.format(
                        Locale.ROOT,
                        "Frame %d alone is %.2f MB, exceeding the %.1f MB PDF part limit. Lower resolution or increase JPEG quality number.",
                        oversized.first + 1,
                        frameMb,
                        limitMb,
                    ),
                )
            }
        }

        val groups = split(sized.map { it.second.length() }, maxBytes, maxPages)
        val base = safeName(title) + nameSuffix
        val decimals = maxOf(
            timestampDecimals(intervalSec),
            if (startOffsetSec > 0.0 && startOffsetSec != kotlin.math.floor(startOffsetSec)) 1 else 0,
        )
        val written = mutableListOf<File>()
        try {
            groups.forEachIndexed { n, range ->
                checkCancelled()
                val pages = range.map { idx ->
                    val (frameNo, file, size) = sized[idx]
                    val sourceTimeSec = startOffsetSec + frameNo * intervalSec
                    val caption = "$title | ${formatTimestamp(sourceTimeSec, decimals)} | " +
                        "frame ${frameNo + 1} of ${sized.size}"
                    PdfFrame(file, size.width, size.height, caption)
                }
                if (pages.size > maxPages) {
                    throw PdfLimitExceededException("PDF part ${n + 1} has ${pages.size} pages, exceeding the $maxPages page limit.")
                }
                val name = if (groups.size == 1) "$base.pdf" else "${base}_part${n + 1}of${groups.size}.pdf"
                val outFile = File(outDir, name)
                // Track the current part before writing so cancellation also removes it.
                written += outFile
                PdfWriter.write(pages, outFile, checkCancelled)
                if (strictByteLimit && outFile.length() > maxBytes) {
                    val actualMb = outFile.length() / 1_048_576.0
                    val limitMb = maxBytes / 1_048_576.0
                    throw PdfLimitExceededException(
                        String.format(
                            Locale.ROOT,
                            "PDF part %d reached %.2f MB, exceeding the %.1f MB limit. Lower resolution or increase JPEG quality number.",
                            n + 1,
                            actualMb,
                            limitMb,
                        ),
                    )
                }
            }
            return written
        } catch (e: Throwable) {
            written.forEach { it.delete() }
            throw e
        }
    }

    /** Frame rate as it appears in a file name: `15`, `0.5`, `29.97`. */
    fun fpsLabel(fps: Double): String =
        BigDecimal(fps).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    /** Tag added to output names so converted files are recognisable and different settings stay apart. */
    fun c2cSuffix(fps: Double?): String =
        if (fps == null || !fps.isFinite() || fps <= 0) " C2C" else " C2C ${fpsLabel(fps)}fps"

    /** Tag added to ordinary trimmed clip names so they never collide with source filenames. */
    fun trimmedFileName(title: String, trim: TrimRange? = null): String {
        val base = safeName(title)
        val rangeTag = if (trim != null) {
            val s = formatCompactRangeTime(trim.startMs)
            val e = formatCompactRangeTime(trim.endMs)
            " trimmed ${s}-${e}"
        } else {
            " trimmed"
        }
        return "$base$rangeTag.mp4"
    }

    private fun formatCompactRangeTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.ROOT, "%dm%02ds", m, s)
    }

    /** "name", then "name (2)", "name (3)"... so two videos with the same name don't overwrite each other. */
    fun uniqueTitle(name: String, used: MutableMap<String, Int>): String {
        val key = safeName(name).lowercase(Locale.ROOT)
        val n = (used[key] ?: 0) + 1
        used[key] = n
        return if (n == 1) safeName(name) else "${safeName(name)} ($n)"
    }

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
