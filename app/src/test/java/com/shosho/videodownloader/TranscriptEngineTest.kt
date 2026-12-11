package com.shosho.videodownloader

import com.shosho.videodownloader.core.CaptionLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptEngineTest {

    @Test fun parsesJson3SkippingEmptyAndNewlineEvents() {
        val json3 = """
            {"wireMagic":"pb3","events":[
              {"tStartMs":0,"dDurationMs":5000,"id":1,"wpWinPosId":1,"wsWinStyleId":1},
              {"tStartMs":1360,"dDurationMs":2000,"segs":[{"utf8":"a few years ago"},{"utf8":" I","tOffsetMs":400}]},
              {"tStartMs":3000,"aAppend":1,"segs":[{"utf8":"\n"}]},
              {"tStartMs":3100,"segs":[{"utf8":"it&#39;s &amp; done"}]}
            ]}
        """.trimIndent()
        assertEquals(
            listOf(CaptionLine(1360, "a few years ago I"), CaptionLine(3100, "it's & done")),
            TranscriptEngine.parseJson3(json3),
        )
    }

    @Test fun recognizesYouTubeHostsOnly() {
        assertTrue(SiteRules.isYouTube("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(SiteRules.isYouTube("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(SiteRules.isYouTube("https://www.youtube.com/shorts/abcdefghijk"))
        assertFalse(SiteRules.isYouTube("https://www.tiktok.com/@a/video/1"))
        assertFalse(SiteRules.isYouTube("https://notyoutube.com/watch?v=x"))
    }
}
