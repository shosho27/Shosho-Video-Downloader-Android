package com.shosho.videodownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class SiteRulesTest {
    @Test fun prefersH264AndAac() {
        assertEquals("bv*[vcodec^=avc1]+ba[acodec^=mp4a]/bv*+ba/b/b", SiteRules.formatSelectorForUrl("https://youtu.be/x", null))
        assertEquals("bv*[vcodec^=avc1][height<=720]+ba[acodec^=mp4a]/bv*[height<=720]+ba/b[height<=720]/b",
            SiteRules.formatSelectorForUrl("https://youtu.be/x", 720))
    }
}
