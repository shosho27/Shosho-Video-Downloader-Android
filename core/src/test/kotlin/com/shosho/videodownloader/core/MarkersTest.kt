package com.shosho.videodownloader.core

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkersTest {
    @Test fun splitsInsideTheTrim() {
        val parts = Markers.splitRanges(TrimRange(1_000, 10_000), listOf(5_000, 3_000))
        assertEquals(listOf(TrimRange(1_000, 3_000), TrimRange(3_000, 5_000), TrimRange(5_000, 10_000)), parts)
    }

    @Test fun ignoresMarkersOutsideOrTooClose() {
        val parts = Markers.splitRanges(TrimRange(1_000, 10_000), listOf(500, 1_200, 4_000, 4_100, 9_800, 12_000), minMs = 500)
        assertEquals(listOf(TrimRange(1_000, 4_000), TrimRange(4_000, 10_000)), parts)
    }

    @Test fun noMarkersIsOnePart() {
        assertEquals(1, Markers.splitRanges(TrimRange(0, 5_000), emptyList()).size)
    }
}
