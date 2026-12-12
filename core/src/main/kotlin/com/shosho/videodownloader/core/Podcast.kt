package com.shosho.videodownloader.core

import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One episode in a podcast feed. [date] is epoch milliseconds, or null when the feed gives none. */
data class FeedItem(val title: String, val audio: String, val date: Long?)

data class PodcastEpisode(val show: String, val title: String, val audio: String, val date: Long?)

data class Feed(val show: String, val items: List<FeedItem>)

/**
 * The network-free half of podcast support, shared with Video Boss on Mac (Podcast.swift):
 * which links are podcasts, reading RSS feeds, finding an episode's audio in a web page,
 * and matching an episode title against a feed.
 */
object Podcast {
    val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac")

    private fun uri(s: String): URI? = runCatching { URI(s.trim()) }.getOrNull()

    fun extension(url: String): String =
        uri(url)?.path.orEmpty().substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    fun isAudioUrl(url: String) = extension(url) in audioExtensions

    fun isSpotify(url: String) = uri(url)?.host?.lowercase(Locale.ROOT) == "open.spotify.com"
    fun isApple(url: String) = uri(url)?.host?.lowercase(Locale.ROOT) == "podcasts.apple.com"

    /** Spotify and Apple Podcasts links, and direct links to an audio file. */
    fun isPodcastLink(url: String): Boolean {
        val u = uri(url) ?: return false
        val host = u.host?.lowercase(Locale.ROOT) ?: return false
        if (host == "open.spotify.com") return u.path.orEmpty().let { "/episode/" in it || "/show/" in it }
        if (host == "podcasts.apple.com") return true
        return isAudioUrl(url)
    }

    // ---- RSS ----

    private val itemRe = Regex("(?is)<item[\\s>](.*?)</item>")
    private val cdataRe = Regex("(?s)<!\\[CDATA\\[(.*?)]]>")

    private fun tagText(xml: String, tag: String): String? {
        val m = Regex("(?is)<$tag(?:\\s[^>]*)?>(.*?)</$tag>").find(xml) ?: return null
        val raw = cdataRe.replace(m.groupValues[1]) { it.groupValues[1] }
        return cleanEntities(raw).trim()
    }

    /** The show's name and its episodes that have audio, in feed order. */
    fun parseFeed(xml: String): Feed {
        val firstItem = Regex("(?i)<item[\\s>]").find(xml)?.range?.first ?: xml.length
        val show = tagText(xml.substring(0, firstItem), "title").orEmpty()
        val items = itemRe.findAll(xml).mapNotNull { m ->
            val body = m.groupValues[1]
            val enclosure = Regex("(?is)<enclosure\\s[^>]*>").find(body)?.value ?: return@mapNotNull null
            val audio = attributes(enclosure)["url"]?.let(::cleanEntities)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            FeedItem(tagText(body, "title").orEmpty(), audio, tagText(body, "pubDate")?.let(::parseDate))
        }.toList()
        return Feed(show, items)
    }

    fun parseDate(s: String): Long? = runCatching {
        // Feeds often get the weekday wrong, so it is dropped before parsing.
        val t = s.trim().replace(Regex("\\s+"), " ").replace(Regex("^[A-Za-z]{3,9}, ?"), "")
        ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.recoverCatching {
        ZonedDateTime.parse(s.trim()).toInstant().toEpochMilli()
    }.getOrNull()

    // ---- Web pages ----

    sealed class PageResult {
        data class Episode(val episode: PodcastEpisode) : PageResult()
        data class Show(val name: String, val items: List<FeedItem>) : PageResult()
        object Nothing : PageResult()
    }

    /** Every <meta> tag's property/name → content, lowercased keys, first one wins. */
    fun metaTags(html: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        Regex("(?is)<meta\\s[^>]*>").findAll(html).forEach { m ->
            val a = attributes(m.value)
            val key = (a["property"] ?: a["name"])?.lowercase(Locale.ROOT) ?: return@forEach
            val content = a["content"] ?: return@forEach
            out.putIfAbsent(key, content)
        }
        return out
    }

    fun attributes(tag: String): Map<String, String> {
        val a = HashMap<String, String>()
        Regex("([a-zA-Z:_-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')").findAll(tag).forEach { m ->
            a[m.groupValues[1].lowercase(Locale.ROOT)] = m.groups[2]?.value ?: m.groups[3]?.value ?: ""
        }
        return a
    }

    /** <link rel="alternate" type="application/rss+xml" href="…"> */
    fun rssLink(html: String): String? = Regex("(?is)<link\\s[^>]*>").findAll(html)
        .map { attributes(it.value) }
        .firstOrNull { it["type"].orEmpty().lowercase(Locale.ROOT).contains("rss+xml") && it["href"] != null }
        ?.get("href")

    fun resolve(base: String, href: String): String? = runCatching {
        val u = URI(base).resolve(URI(cleanEntities(href).trim().replace(" ", "%20")))
        u.toString().takeIf { u.scheme?.startsWith("http") == true }
    }.getOrNull()

    /** The episode's audio: share tags first, then the page's own player, then any link to an audio file. */
    fun pageAudio(html: String, tags: Map<String, String>, base: String): String? {
        fun url(s: String?) = s?.takeIf { it.isNotBlank() }?.let { resolve(base, it) }
        url(tags["twitter:player:stream"])?.let { u ->
            if (isAudioUrl(u) || tags["twitter:player:stream:content_type"].orEmpty().lowercase(Locale.ROOT).startsWith("audio")) return u
        }
        for (key in listOf("og:audio:secure_url", "og:audio:url", "og:audio")) url(tags[key])?.let { return it }
        Regex("(?is)<(?:audio|source)\\s[^>]*>").findAll(html).forEach { m ->
            url(attributes(m.value)["src"])?.takeIf(::isAudioUrl)?.let { return it }
        }
        return Regex("(?i)https?://[^\\s\"'<>]+\\.(?:mp3|m4a|aac)(?:\\?[^\\s\"'<>]*)?").find(html)?.value?.let(::url)
    }

    fun pageTitle(html: String, tags: Map<String, String>): String =
        tags["og:title"]?.let(::cleanEntities)?.takeIf { it.isNotBlank() }
            ?: Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)?.let(::cleanEntities)?.trim()
            ?: ""

    /** "Show: Episode" or "Episode | Show" titles: keep just the episode. */
    fun stripShow(title: String, show: String): String {
        var t = title
        if (show.isNotEmpty()) for (sep in listOf(": ", " | ", " - ", " – ")) {
            if (t.startsWith(show + sep)) t = t.substring(show.length + sep.length)
            if (t.endsWith(sep + show)) t = t.substring(0, t.length - show.length - sep.length)
        }
        return t.trim()
    }

    /**
     * Decides what a fetched page is. [feed] is the page's RSS feed when it names one (already fetched).
     * An episode page names its audio file; a show page only names its feed.
     */
    fun classifyPage(html: String, base: String, feed: Feed?): PageResult {
        val tags = metaTags(html)
        val site = tags["og:site_name"]?.let(::cleanEntities)?.takeIf { it.isNotBlank() }
        val show = feed?.show?.takeIf { it.isNotEmpty() } ?: site.orEmpty()
        val title = stripShow(pageTitle(html, tags), show)
        val isShowPage = title.isEmpty() || norm(title) == norm(show)
        if (!isShowPage) {
            pageAudio(html, tags, base)?.let { audio ->
                val date = feed?.let { bestMatch(title, null, it.items) }?.date
                return PageResult.Episode(PodcastEpisode(show, title, audio, date))
            }
        }
        if (feed == null || feed.items.isEmpty()) return PageResult.Nothing
        if (!isShowPage) feed.items.firstOrNull { norm(it.title) == norm(title) }?.let {
            return PageResult.Episode(PodcastEpisode(show, it.title, it.audio, it.date))
        }
        val name = show.ifEmpty { uri(base)?.host ?: "Podcast" }
        return PageResult.Show(name, feed.items)
    }

    // ---- Matching ----

    fun norm(s: String): String =
        s.lowercase(Locale.ROOT).map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
            .split(' ').filter { it.isNotEmpty() }.joinToString(" ")

    /** Exact title first, then one title containing the other; ties go to the episode nearest [date]. */
    fun bestMatch(title: String, date: Long?, items: List<FeedItem>): FeedItem? {
        val t = norm(title)
        var pool = items.filter { norm(it.title) == t }
        if (pool.isEmpty()) pool = items.filter { val n = norm(it.title); n.isNotEmpty() && (t in n || n in t) }
        if (date == null) return pool.firstOrNull()
        return pool.minByOrNull { kotlin.math.abs((it.date ?: 0L) - date) }
    }

    /** A file name for a saved episode: "Show - Episode.ext". */
    fun fileName(ep: PodcastEpisode): String {
        val ext = extension(ep.audio).takeIf { it in audioExtensions } ?: "mp3"
        val base = (if (ep.show.isEmpty()) ep.title else "${ep.show} - ${ep.title}")
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().take(150)
        return "${base.ifEmpty { "Episode" }}.$ext"
    }

    private fun cleanEntities(s: String) = Captions.cleanText(
        s.replace(Regex("&#[xX]([0-9a-fA-F]+);")) { m -> m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value },
    )
}
