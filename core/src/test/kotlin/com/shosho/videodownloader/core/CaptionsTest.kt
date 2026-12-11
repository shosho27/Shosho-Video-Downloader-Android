package com.shosho.videodownloader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptionsTest {

    @Test fun parsesVttWithCueSettingsAndMarkup() {
        val vtt = """
            WEBVTT
            Kind: captions
            Language: en

            00:00:01.500 --> 00:00:03.000 align:start position:0%
            Hello <c.colorE5E5E5>there</c>

            NOTE this block is ignored

            00:01:02.000 --> 00:01:04.000
            It&#39;s a &amp; b
            second line
        """.trimIndent()
        assertEquals(
            listOf(CaptionLine(1500, "Hello there"), CaptionLine(62000, "It's a & b second line")),
            Captions.parseVttOrSrt(vtt),
        )
    }

    @Test fun parsesSrt() {
        val srt = "1\r\n00:00:00,000 --> 00:00:02,000\r\nFirst\r\n\r\n2\r\n01:00:05,250 --> 01:00:07,000\r\nSecond\r\n"
        assertEquals(
            listOf(CaptionLine(0, "First"), CaptionLine(3_605_250, "Second")),
            Captions.parseVttOrSrt(srt),
        )
    }

    @Test fun collapsesYouTubeRollingAutoCaptions() {
        val rolling = listOf(
            CaptionLine(0, "so today we"),
            CaptionLine(900, "so today we"),
            CaptionLine(1000, "so today we are going"),
            CaptionLine(2000, "are going"),
            CaptionLine(2100, "to talk"),
        )
        assertEquals(
            listOf(CaptionLine(0, "so today we"), CaptionLine(1000, "are going"), CaptionLine(2100, "to talk")),
            Captions.dedupeRolling(rolling),
        )
    }

    @Test fun formatsPlainAndTimestamped() {
        val lines = listOf(CaptionLine(5_000, "Hi."), CaptionLine(65_000, "Bye."), CaptionLine(3_725_000, "Late."))
        assertEquals("Hi. Bye. Late.", Captions.format(lines, timestamps = false))
        assertEquals("[0:05] Hi.\n[1:05] Bye.\n[1:02:05] Late.", Captions.format(lines, timestamps = true))
    }

    @Test fun picksHumanEnglishThenAutoThenAnything() {
        assertEquals(
            "abc.en.json3",
            Captions.pickSubtitleFile(listOf("abc.en-orig.json3", "abc.en.vtt", "abc.en.json3", "abc.de.json3")),
        )
        assertEquals("abc.en-US.vtt", Captions.pickSubtitleFile(listOf("abc.en-orig.json3", "abc.en-US.vtt")))
        assertEquals("abc.en-orig.json3", Captions.pickSubtitleFile(listOf("abc.fr.vtt", "abc.en-orig.json3")))
        assertEquals("abc.eng-US.srt", Captions.pickSubtitleFile(listOf("abc.eng-US.srt", "abc.fr.vtt")))
        assertEquals("abc.fr.vtt", Captions.pickSubtitleFile(listOf("abc.fr.vtt", "abc.mp4", "abc.info.json")))
        assertNull(Captions.pickSubtitleFile(listOf("abc.live_chat.json", "abc.en.ttml")))
        assertEquals("en-orig", Captions.languageOf("My video [abc].en-orig.json3"))
    }

    @Test fun parsesTimestamps() {
        assertEquals(83_456, Captions.parseTimestamp("01:23.456"))
        assertEquals(3_723_400, Captions.parseTimestamp("1:02:03,4"))
    }
}
