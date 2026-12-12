package com.shosho.videodownloader.core

/** Split points on a video (Video Boss on Mac: Combiner.splitRanges). */
object Markers {
    /**
     * The sections between [markers] inside [range]. Markers outside the range, or closer than
     * [minMs] to the previous cut or to the end, are ignored, so every part is at least [minMs] long.
     */
    fun splitRanges(range: TrimRange, markers: List<Long>, minMs: Long = TrimRange.MIN_DURATION_MS): List<TrimRange> {
        val edges = mutableListOf(range.startMs)
        for (m in markers.sorted()) {
            if (m < range.endMs - minMs && m - edges.last() >= minMs) edges.add(m)
        }
        edges.add(range.endMs)
        return edges.zipWithNext { a, b -> TrimRange(a, b) }
    }
}
