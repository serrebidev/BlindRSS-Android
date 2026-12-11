package org.blindrss.android.feed

// Sky News podcast resolution (issue #9), ported from desktop core/sky.py.
//
// Sky RSS items carry an image enclosure even for podcast articles. The
// feed summary links to a Podfollow series page; the episode audio lives
// in that series' own RSS feed. Resolution follows that link, fetches the
// series feed, and attaches the enclosure of the episode whose title
// matches the article title exactly after Python-style normalization.
// Zero matches, multiple matches, a non-audio enclosure, or any fetch
// failure attaches nothing: the caller then drops the image enclosure so
// no broken Play/Download action is offered for it.

object SkyPodcast {
    private val podfollowRe = Regex("https://(?:www\\.)?podfollow\\.com/[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val webFeedRe = Regex("\"webFeed\"\\s*:\\s*\"([^\"]+)\"")
    private val pcastRe = Regex("pcast://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val audioExts = listOf(".mp3", ".m4a", ".opus", ".ogg", ".wav")

    fun hostOf(url: String): String = try { java.net.URI(url.trim()).host?.lowercase() ?: "" } catch (_: Exception) { "" }

    fun isSkyNewsUrl(url: String): Boolean = hostOf(url) == "news.sky.com"

    fun unescapeHtml(s: String): String {
        var out = s
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { it.groupValues[1].toIntOrNull(16)?.let { c -> c.toChar().toString() } ?: it.value }
        out = Regex("&#(\\d+);").replace(out) { it.groupValues[1].toIntOrNull()?.let { c -> c.toChar().toString() } ?: it.value }
        return out.replace("&amp;", "&").replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
    }

    private fun validHttps(url: String, hosts: Set<String>?): String? {
        val u = url.trim().trimEnd('.', ',', ')', ']', ';')
        return try {
            val uri = java.net.URI(u)
            if (!uri.scheme.equals("https", true)) return null
            val host = uri.host?.lowercase() ?: return null
            if (hosts != null && host !in hosts) return null
            u
        } catch (_: Exception) { null }
    }

    // First Podfollow series link in page/summary HTML. HTTPS on
    // podfollow.com only: the link comes from untrusted feed summaries, so
    // nothing else from the summary is ever fetched by the resolver.
    fun podfollowUrl(html: String): String? {
        val decoded = unescapeHtml(html)
        for (m in podfollowRe.findAll(decoded)) validHttps(m.value, setOf("podfollow.com", "www.podfollow.com"))?.let { return it }
        return null
    }

    fun normaliseFeedUrl(raw: String): String? {
        val u = raw.trim().let { if (it.lowercase().startsWith("pcast://")) "https://" + it.substring(8) else it }
        return validHttps(u, null)
    }

    // The series feed address from a Podfollow page: its JSON-LD webFeed
    // entry first, else the explicit pcast:// podcast-feed link (a
    // Podfollow page carries many other service links that are not feeds).
    fun podcastFeedUrl(podfollowHtml: String): String? {
        webFeedRe.find(podfollowHtml)?.let { normaliseFeedUrl(it.groupValues[1])?.let { url -> return url } }
        pcastRe.find(podfollowHtml)?.let { normaliseFeedUrl(it.value)?.let { url -> return url } }
        return null
    }

    // Python _normalise_title: entities decoded, curly quotes straightened,
    // whitespace collapsed, case-folded.
    fun normalizeTitle(title: String): String {
        val t = unescapeHtml(title)
            .replace('\u2019', '\'').replace('\u2018', '\'')
            .replace('\u201C', '"').replace('\u201D', '"')
        return t.split(Regex("\\s+")).joinToString(" ").trim().lowercase()
    }

    fun pathOf(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return try { java.net.URI(url.trim()).path?.lowercase() ?: "" } catch (_: Exception) { url.substringBefore("?").lowercase() }
    }

    fun isAudioMedia(url: String?, type: String?): Boolean {
        val t = (type ?: "").substringBefore(";").trim().lowercase()
        return t.startsWith("audio/") || audioExts.any { pathOf(url).endsWith(it) }
    }

    fun isImageMedia(url: String?, type: String?): Boolean {
        val t = (type ?: "").substringBefore(";").trim().lowercase()
        if (t.startsWith("image/")) return true
        // Extension-based only when no declared type says otherwise.
        return t.isEmpty() && listOf(".jpg", ".jpeg", ".png", ".gif", ".webp").any { pathOf(url).endsWith(it) }
    }

    // The single episode matching the normalized target title, when its
    // enclosure is audio. No match or an ambiguous match attaches nothing.
    fun matchEpisode(targetTitle: String, episodes: List<ParsedArticle>): Pair<String, String>? {
        val target = normalizeTitle(targetTitle)
        if (target.isEmpty()) return null
        val matches = episodes.filter { normalizeTitle(it.title) == target }
        if (matches.size != 1) return null
        val ep = matches[0]
        if (!isAudioMedia(ep.mediaUrl, ep.mediaType)) return null
        val url = ep.mediaUrl ?: return null
        val type = ep.mediaType?.substringBefore(";")?.trim()?.lowercase()?.takeIf { it.startsWith("audio/") } ?: "audio/mpeg"
        return url to type
    }

    // Cap on article-page fetches per refreshed batch (Repository calls
    // this once per feed save), so the no-summary-link fallback can never
    // fan out to a Sky story page per item.
    const val MAX_ARTICLE_PAGE_FETCHES = 5

    // Indexes into a parsed batch whose article page may be fetched for a
    // Podfollow link when the summary carries none. Ordinary Sky news also
    // carries an image enclosure, and desktop gives it no extra requests,
    // so the item must also say it is a podcast (title, summary, content,
    // or address). Items whose summary already links Podfollow resolve
    // without an article fetch, and non-Sky or already-audio items never
    // qualify. Feed order, capped.
    fun articleFallbackIndexes(parsed: List<ParsedArticle>, maxFetches: Int = MAX_ARTICLE_PAGE_FETCHES): List<Int> {
        if (maxFetches <= 0) return emptyList()
        val out = mutableListOf<Int>()
        for ((idx, p) in parsed.withIndex()) {
            if (out.size >= maxFetches) break
            if (!isSkyNewsUrl(p.url) || isAudioMedia(p.mediaUrl, p.mediaType)) continue
            if (!isImageMedia(p.mediaUrl, p.mediaType)) continue
            if (podfollowUrl(p.content + "\n" + p.description) != null) continue
            if ("podcast" !in (p.title + "\n" + p.description + "\n" + p.content + "\n" + p.url).lowercase()) continue
            out += idx
        }
        return out
    }

    // Desired media for a Sky item after resolution: the resolved audio,
    // else nothing when the current enclosure is an image (a thumbnail is
    // not a playable episode), else the current enclosure unchanged.
    fun desiredMedia(mediaUrl: String?, mediaType: String?, resolved: Pair<String, String>?): Pair<String?, String?> =
        resolved ?: if (isImageMedia(mediaUrl, mediaType)) null to null else mediaUrl to mediaType
}

// Follows Podfollow -> series feed -> matching episode. The fetcher is
// injected (production: a cookie-free, HTTPS-only, size-capped fetch in
// Repository; tests: a fixture map). Series feeds are parsed once per
// series URL for the life of this resolver, so a feed refresh with many
// Sky podcast items fetches each series once. Every failure degrades to
// null; resolution never throws into a refresh.
class SkyResolver(private val fetch: suspend (String) -> String) {
    private val seriesCache = mutableMapOf<String, List<ParsedArticle>>()
    private val podfollowCache = mutableMapOf<String, List<ParsedArticle>>()

    suspend fun resolve(articleUrl: String, title: String, htmlHint: String = ""): Pair<String, String>? {
        if (!SkyPodcast.isSkyNewsUrl(articleUrl)) return null
        var pageHtml = htmlHint
        var podfollow = SkyPodcast.podfollowUrl(pageHtml)
        if (podfollow == null) {
            pageHtml = try { fetch(articleUrl) } catch (_: Exception) { return null }
            podfollow = SkyPodcast.podfollowUrl(pageHtml)
        }
        if (podfollow == null) return null
        val target = title.ifBlank { articleTitle(pageHtml) }
        if (SkyPodcast.normalizeTitle(target).isEmpty()) return null
        val episodes = seriesEpisodes(podfollow) ?: return null
        return SkyPodcast.matchEpisode(target, episodes)
    }

    private suspend fun seriesEpisodes(podfollowUrl: String): List<ParsedArticle>? {
        podfollowCache[podfollowUrl]?.let { return it }
        val page = try { fetch(podfollowUrl) } catch (_: Exception) { return null }
        val feedUrl = SkyPodcast.podcastFeedUrl(page) ?: return null
        seriesCache[feedUrl]?.let { podfollowCache[podfollowUrl] = it; return it }
        val episodes = try {
            val xml = fetch(feedUrl)
            FeedParser.parse(xml, feedUrl).articles
        } catch (_: Exception) { emptyList() }
        seriesCache[feedUrl] = episodes
        podfollowCache[podfollowUrl] = episodes
        return episodes
    }

    // h1 text, else og:title, from an article page fetched as a fallback.
    private fun articleTitle(html: String): String {
        Regex("(?is)<h1[^>]*>(.*?)</h1>").find(html)?.let { m ->
            val text = SkyPodcast.unescapeHtml(m.groupValues[1].replace(Regex("<[^>]+>"), " ")).split(Regex("\\s+")).joinToString(" ").trim()
            if (text.isNotEmpty()) return text
        }
        Regex("(?i)<meta[^>]+property\\s*=\\s*\"og:title\"[^>]+content\\s*=\\s*\"([^\"]*)\"").find(html)?.let { return SkyPodcast.unescapeHtml(it.groupValues[1]).trim() }
        Regex("(?i)<meta[^>]+content\\s*=\\s*\"([^\"]*)\"[^>]+property\\s*=\\s*\"og:title\"").find(html)?.let { return SkyPodcast.unescapeHtml(it.groupValues[1]).trim() }
        return ""
    }
}
