package com.shosho.videodownloader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastTest {
    private val feedXml = """<?xml version="1.0"?><rss><channel><title>All-In with Friends</title>
        <item><title><![CDATA[E300: Anthropic Captures Washington]]></title><pubDate>Fri, 12 Dec 2026 10:00:00 +0000</pubDate>
          <enclosure url="https://traffic.libsyn.com/allin/ALLIN-E300.mp3?dest-id=1&amp;x=2" type="audio/mpeg" length="1"/></item>
        <item><title>No audio here</title></item>
        <item><title>Older &amp; wiser</title><enclosure url='https://x.test/old.m4a'/></item>
        </channel></rss>"""

    @Test fun podcastLinks() {
        assertTrue(Podcast.isPodcastLink("https://open.spotify.com/episode/abc?si=1"))
        assertTrue(Podcast.isPodcastLink("https://podcasts.apple.com/us/podcast/x/id123?i=456"))
        assertTrue(Podcast.isPodcastLink("https://cdn.test/show/ep1.mp3?x=1"))
        assertFalse(Podcast.isPodcastLink("https://www.youtube.com/watch?v=abc"))
        assertFalse(Podcast.isPodcastLink("https://allinchamathjason.libsyn.com/website"))
    }

    @Test fun parsesFeed() {
        val f = Podcast.parseFeed(feedXml)
        assertEquals("All-In with Friends", f.show)
        assertEquals(2, f.items.size)
        assertEquals("E300: Anthropic Captures Washington", f.items[0].title)
        assertEquals("https://traffic.libsyn.com/allin/ALLIN-E300.mp3?dest-id=1&x=2", f.items[0].audio)
        assertEquals(1797069600000L, f.items[0].date)
        assertEquals("Older & wiser", f.items[1].title)
    }

    @Test fun episodePageFindsAudioAndStripsShow() {
        val html = """<html><head><meta property="og:title" content="All-In with Friends: E300: Anthropic Captures Washington">
            <meta name="twitter:player:stream" content="https://traffic.libsyn.com/allin/ALLIN-E300.mp3"></head></html>"""
        val r = Podcast.classifyPage(html, "https://allin.libsyn.com/website/e300", Podcast.parseFeed(feedXml))
        r as Podcast.PageResult.Episode
        assertEquals("E300: Anthropic Captures Washington", r.episode.title)
        assertEquals("https://traffic.libsyn.com/allin/ALLIN-E300.mp3", r.episode.audio)
        assertEquals(1797069600000L, r.episode.date)
    }

    @Test fun showPageListsEpisodes() {
        val html = """<title>All-In with Friends</title><link rel="alternate" type="application/rss+xml" href="/rss">
            <audio src="https://traffic.libsyn.com/allin/latest.mp3"></audio>"""
        assertEquals("/rss", Podcast.rssLink(html))
        val r = Podcast.classifyPage(html, "https://allin.libsyn.com/website", Podcast.parseFeed(feedXml))
        r as Podcast.PageResult.Show
        assertEquals(2, r.items.size)
    }

    @Test fun plainPageIsNothing() {
        assertEquals(Podcast.PageResult.Nothing, Podcast.classifyPage("<title>Hello</title>", "https://example.com", null))
    }

    @Test fun matchesAndNames() {
        val items = Podcast.parseFeed(feedXml).items
        assertEquals(items[0], Podcast.bestMatch("Anthropic Captures Washington", null, items))
        assertEquals("All-In - E300 Anthropic Captures Washington.mp3",
            Podcast.fileName(PodcastEpisode("All-In", "E300: Anthropic Captures Washington", items[0].audio, null)))
    }
}
