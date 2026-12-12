package com.shosho.videodownloader

import com.shosho.videodownloader.core.Feed
import com.shosho.videodownloader.core.FeedItem
import com.shosho.videodownloader.core.Podcast
import com.shosho.videodownloader.core.PodcastEpisode
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * The network half of podcast support (see core Podcast for the parsing), matching Video Boss on Mac:
 * Spotify and Apple Podcasts links, direct audio links, and any podcast web page.
 * Spotify's own audio is DRM-protected, so a Spotify episode is found in the show's public RSS feed.
 */
object PodcastNet {
    private const val UA = "VideoBoss"   // Spotify's page names the show only for a non-browser identity

    /** Android blocks plain http, so every address (and every redirect) is asked for over https. */
    private fun secure(url: String) = if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url

    private fun open(url: String, cancel: CancellationHandle? = null): HttpURLConnection {
        var current = secure(url)
        repeat(8) {
            if (cancel?.isCancelled == true) throw CancelledException()
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", UA)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Redirect with no address")
                c.disconnect()
                current = secure(URL(URL(current), loc).toString())
                return@repeat
            }
            if (code !in 200..299) { c.disconnect(); throw IOException("The server answered $code") }
            return c
        }
        throw IOException("Too many redirects")
    }

    fun getText(url: String, limit: Int = 3_000_000): String {
        val c = open(url)
        try {
            val bytes = c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (out.size() < limit) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                out.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally { c.disconnect() }
    }

    fun feed(url: String): Feed = Podcast.parseFeed(getText(url, 30_000_000)).also {
        if (it.items.isEmpty()) throw IOException("Couldn't read the podcast feed.")
    }

    private fun iso(s: String?) = s?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    /** Spotify or Apple Podcasts episode link, or a direct audio link → the episode's public audio file. */
    fun resolve(link: String, log: (String) -> Unit): PodcastEpisode {
        if (Podcast.isAudioUrl(link)) {
            val name = URL(link).path.substringAfterLast('/').substringBeforeLast('.')
            return PodcastEpisode("", java.net.URLDecoder.decode(name, "UTF-8"), link, null)
        }
        return if (Podcast.isSpotify(link)) spotify(link, log) else apple(link, log)
    }

    private fun spotify(link: String, log: (String) -> Unit): PodcastEpisode {
        val u = URL(link)
        if ("/episode/" !in u.path) throw IOException("That's a show link. Open one episode in Spotify and copy its link.")
        val clean = "https://open.spotify.com" + u.path
        val title = JSONObject(getText("https://open.spotify.com/oembed?url=" + URLEncoder.encode(clean, "UTF-8"))).optString("title")
            .ifEmpty { throw IOException("Spotify didn't say which episode that is.") }
        val page = getText(clean)
        val show = Regex("Listen to this episode from (.+?) on Spotify").find(page)?.groupValues?.get(1)
            ?.let { Podcast.parseFeed("<title>$it</title>").show }
            ?: throw IOException("Couldn't read the show's name from Spotify.")
        val date = Regex("name=\"music:release_date\" content=\"([^\"]+)\"").find(page)?.groupValues?.get(1)?.let(::iso)
        log("Podcast: Spotify episode \"$title\" from $show")
        val feedUrl = feedUrlForShow(show)
            ?: throw IOException("$show has no public feed (it may be a Spotify exclusive), so the episode can't be downloaded.")
        log("Podcast: public feed $feedUrl")
        val item = Podcast.bestMatch(title, date, feed(feedUrl).items)
            ?: throw IOException("Couldn't find \"$title\" in $show's public feed. It may be Spotify-only.")
        return PodcastEpisode(show, item.title, item.audio, item.date)
    }

    /** Apple's podcast directory: the show whose name matches, or the first result. */
    private fun feedUrlForShow(show: String): String? {
        val json = JSONObject(getText("https://itunes.apple.com/search?media=podcast&entity=podcast&limit=10&term=" + URLEncoder.encode(show, "UTF-8")))
        val results = json.optJSONArray("results") ?: return null
        var pick: JSONObject? = null
        for (i in 0 until results.length()) {
            val r = results.getJSONObject(i)
            if (Podcast.norm(r.optString("collectionName")) == Podcast.norm(show)) { pick = r; break }
        }
        return (pick ?: results.optJSONObject(0))?.optString("feedUrl")?.takeIf { it.isNotBlank() }
    }

    private fun apple(link: String, log: (String) -> Unit): PodcastEpisode {
        val u = URL(link)
        val showId = Regex("/id(\\d+)").find(u.path)?.groupValues?.get(1) ?: throw IOException("That Apple Podcasts link has no show ID.")
        val episodeId = u.query.orEmpty().split('&').firstOrNull { it.startsWith("i=") }?.removePrefix("i=")
            ?: throw IOException("That's a show link. Open one episode in Apple Podcasts and copy its link.")
        val results = JSONObject(getText("https://itunes.apple.com/lookup?id=$showId&entity=podcastEpisode&limit=200")).optJSONArray("results")
            ?: throw IOException("Apple Podcasts didn't answer.")
        var show = ""
        var feedUrl: String? = null
        for (i in 0 until results.length()) {
            val r = results.getJSONObject(i)
            if (r.optString("wrapperType") == "track") { show = r.optString("collectionName"); feedUrl = r.optString("feedUrl").takeIf { it.isNotBlank() } }
            if (r.opt("trackId")?.toString() == episodeId && r.optString("episodeUrl").isNotBlank()) {
                log("Podcast: Apple episode \"${r.optString("trackName")}\" from $show")
                return PodcastEpisode(show, r.optString("trackName", "Episode"), r.optString("episodeUrl"), iso(r.optString("releaseDate")))
            }
        }
        // Older episode: find it in the show's feed by the title on the Apple page.
        val feed = feedUrl ?: throw IOException("This show has no public feed.")
        val page = getText(link)
        val title = Podcast.metaTags(page)["og:title"]?.let { Podcast.stripShow(Podcast.pageTitle(page, mapOf("og:title" to it)), "") }
            ?: throw IOException("Couldn't read the episode's title from Apple Podcasts.")
        log("Podcast: Apple episode \"$title\" (searching the feed)")
        val item = Podcast.bestMatch(title, null, feed(feed).items) ?: throw IOException("Couldn't find \"$title\" in the show's feed.")
        return PodcastEpisode(show, item.title, item.audio, item.date)
    }

    /** Any web page: an episode page names its audio, a show page names its RSS feed. */
    fun inspectPage(link: String, log: (String) -> Unit): Podcast.PageResult {
        val html = getText(link)
        val feedHref = Podcast.rssLink(html)?.let { Podcast.resolve(link, it) }
        var feed: Feed? = null
        if (feedHref != null) {
            feed = runCatching { feed(feedHref) }.onFailure { log("Podcast page: feed failed (${it.message})") }.getOrNull()
            log("Podcast page: feed $feedHref (${feed?.items?.size ?: 0} episodes)")
        }
        return Podcast.classifyPage(html, link, feed).also {
            if (it is Podcast.PageResult.Episode) log("Podcast page: episode \"${it.episode.title}\" audio ${it.episode.audio}")
        }
    }

    /** Downloads [audio] to [dest], reporting whole percents when the size is known. */
    fun download(audio: String, dest: File, cancel: CancellationHandle, onProgress: (Int) -> Unit) {
        val c = open(audio, cancel)
        try {
            val total = c.contentLengthLong
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancel.isCancelled) throw CancelledException()
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) { val pct = (done * 100 / total).toInt(); if (pct != lastPct) { lastPct = pct; onProgress(pct) } }
                    }
                }
            }
            if (done == 0L) throw IOException("The podcast server sent an empty file.")
        } finally { c.disconnect() }
    }
}
