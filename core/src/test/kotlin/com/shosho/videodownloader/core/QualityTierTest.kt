package com.shosho.videodownloader.core

import org.junit.Assert.assertEquals
import org.junit.Test

class QualityTierTest {
    @Test fun tiersFitTheSource() {
        assertEquals(listOf("Small", "Good", "Sharp"), QualityTier.available(3840, 2160, 60.0).map { it.name })
        assertEquals(listOf("Small", "Good"), QualityTier.available(1080, 1920, 30.0).map { it.name }.take(2))
        assertEquals(listOf("Original"), QualityTier.available(640, 360, 25.0).map { it.name })
    }

    @Test fun labelsAndSizes() {
        val good = QualityTier.GOOD
        assertEquals("720p30", good.label(1920, 1080, 59.94))
        assertEquals("480p24", QualityTier.SMALL.label(1920, 1080, 30.0))
        // 1280x720 x 30 fps x 0.08 = 2,211,840 bps; +64k audio; 60 s; / 0.92 headroom -> 17.7 MB
        assertEquals(17.7, good.targetMb(1920, 1080, 30.0, 60.0, true), 1e-9)
        assertEquals(0.5, good.targetMb(1920, 1080, 30.0, 0.5, false), 1e-9)
    }
}
