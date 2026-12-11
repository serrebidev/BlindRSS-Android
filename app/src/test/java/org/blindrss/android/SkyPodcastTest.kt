package org.blindrss.android

import kotlinx.coroutines.runBlocking
import org.blindrss.android.feed.ParsedArticle
import org.blindrss.android.feed.SkyPodcast
import org.blindrss.android.feed.SkyResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

// Issue #9 fixtures mirroring tests/test_sky_podcast.py on desktop, plus
// the Android traps: neighboring episodes, no/ambiguous matches, hostile
// links, an image enclosure on the matched episode, and resolver failure.
class SkyPodcastTest {
    private val articleUrl = "https://news.sky.com/story/is-the-no-wars-president-about-to-start-another-one-13566499"
    private val title = "Is the 'no wars' president about to start another one?"
    private val podfollowUrl = "https://podfollow.com/trump100/view"
    private val feedUrl = "https://feeds.captivate.fm/trump100/"
    private val mp3 = "https://episodes.captivate.fm/episode/sky-test.mp3?tracking=1"

    private fun podfollowHtml() = """<html><script type="application/ld+json">{"@type":"PodcastSeries","webFeed":"pcast://feeds.captivate.fm/trump100/"}</script></html>"""

    private fun episode(t: String, url: String, type: String = "audio/mpeg") =
        "<item><title>$t</title><enclosure url=\"$url\" type=\"$type\" /></item>"

    private fun seriesXml(vararg items: String) =
        """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Trump 100</title>${items.joinToString("")}</channel></rss>"""

    private fun resolver(pages: Map<String, String>, calls: MutableList<String>) =
        SkyResolver { url -> calls += url; pages[url] ?: throw IOException("no fixture for $url") }

    @Test fun followsPodfollowFeedAndPicksMatchingNeighbor() = runBlocking {
        val xml = seriesXml(
            episode("A completely different episode", "https://episodes.captivate.fm/episode/other.mp3"),
            episode(title, mp3),
            episode("Is the 'no wars' president about to start another one? Part two", "https://episodes.captivate.fm/episode/two.mp3")
        )
        val calls = mutableListOf<String>()
        val r = resolver(mapOf(podfollowUrl to podfollowHtml(), feedUrl to xml), calls)
        val got = r.resolve(articleUrl, title, """<a href="$podfollowUrl">Follow</a>""")
        assertEquals(mp3 to "audio/mpeg", got)
        assertEquals(listOf(podfollowUrl, feedUrl), calls)
    }

    @Test fun seriesFeedIsFetchedOncePerResolver() = runBlocking {
        val xml = seriesXml(episode(title, mp3), episode("Second episode", "https://episodes.captivate.fm/episode/2.mp3"))
        val calls = mutableListOf<String>()
        val r = resolver(mapOf(podfollowUrl to podfollowHtml(), feedUrl to xml), calls)
        val hint = """<a href="$podfollowUrl">Follow</a>"""
        assertEquals(mp3 to "audio/mpeg", r.resolve(articleUrl, title, hint))
        assertEquals("https://episodes.captivate.fm/episode/2.mp3" to "audio/mpeg", r.resolve(articleUrl, "Second episode", hint))
        assertEquals(1, calls.count { it == feedUrl })
    }

    @Test fun noMatchAttachesNothing() = runBlocking {
        val xml = seriesXml(episode("Some other episode", "https://episodes.captivate.fm/episode/other.mp3"))
        val r = resolver(mapOf(podfollowUrl to podfollowHtml(), feedUrl to xml), mutableListOf())
        assertNull(r.resolve(articleUrl, title, """<a href="$podfollowUrl">x</a>"""))
    }

    @Test fun ambiguousMatchAttachesNothing() = runBlocking {
        val xml = seriesXml(
            episode(title, "https://episodes.captivate.fm/episode/a.mp3"),
            episode(title.uppercase(), "https://episodes.captivate.fm/episode/b.mp3")
        )
        val r = resolver(mapOf(podfollowUrl to podfollowHtml(), feedUrl to xml), mutableListOf())
        assertNull(r.resolve(articleUrl, title, """<a href="$podfollowUrl">x</a>"""))
    }

    @Test fun imageEnclosureOnMatchedEpisodeAttachesNothing() = runBlocking {
        val xml = seriesXml(episode(title, "https://cdn.example.com/thumb.jpg", "image/jpeg"))
        val r = resolver(mapOf(podfollowUrl to podfollowHtml(), feedUrl to xml), mutableListOf())
        assertNull(r.resolve(articleUrl, title, """<a href="$podfollowUrl">x</a>"""))
    }

    @Test fun nonPodfollowAndHttpLinksAreRejectedWithoutFetchingThem() {
        assertNull(SkyPodcast.podfollowUrl("""<a href="https://evil.example.com/podfollow.com/x">x</a>"""))
        assertNull(SkyPodcast.podfollowUrl("""<a href="http://podfollow.com/trump100/view">x</a>"""))
        assertEquals(podfollowUrl, SkyPodcast.podfollowUrl("""<a href="$podfollowUrl">x</a>"""))
        assertEquals(podfollowUrl, SkyPodcast.podfollowUrl("""<a href="https://podfollow.com/trump100/view?a=1&amp;b=2">x</a>""")?.substringBefore("?"))
    }

    @Test fun nonSkyArticleIsNeverResolved() = runBlocking {
        val calls = mutableListOf<String>()
        val r = resolver(emptyMap(), calls)
        assertNull(r.resolve("https://example.com/story", title, """<a href="$podfollowUrl">x</a>"""))
        assertTrue(calls.isEmpty())
    }

    @Test fun fetchFailureDegradesToNoAudio() = runBlocking {
        val r = resolver(emptyMap(), mutableListOf())
        assertNull(r.resolve(articleUrl, title, """<a href="$podfollowUrl">x</a>"""))
    }

    @Test fun pcastAnchorAndWebFeedBothYieldHttpsFeedUrl() {
        assertEquals(feedUrl, SkyPodcast.podcastFeedUrl(podfollowHtml()))
        assertEquals(feedUrl, SkyPodcast.podcastFeedUrl("""<a href="pcast://feeds.captivate.fm/trump100/">Subscribe</a>"""))
        assertNull(SkyPodcast.podcastFeedUrl("""<a href="https://open.spotify.com/show/x">Listen</a>"""))
        assertNull(SkyPodcast.normaliseFeedUrl("http://feeds.captivate.fm/trump100/"))
    }

    @Test fun titleNormalizationMatchesPython() {
        assertEquals(
            SkyPodcast.normalizeTitle("Is the \u2018no wars\u2019  president?"),
            SkyPodcast.normalizeTitle("is the 'no wars' president?")
        )
        assertEquals("a & b", SkyPodcast.normalizeTitle("A &amp; B"))
    }

    @Test fun matchEpisodeIsExactAfterNormalization() {
        val eps = listOf(
            ParsedArticle("1", "Episode One", "", "", "", 0, "", "https://x.example.com/1.mp3", "audio/mpeg"),
            ParsedArticle("2", title, "", "", "", 0, "", mp3, "audio/mpeg")
        )
        assertEquals(mp3 to "audio/mpeg", SkyPodcast.matchEpisode("is THE 'no wars' president about to start another one?", eps))
        assertNull(SkyPodcast.matchEpisode("Episode One-ish", eps))
    }

    @Test fun desiredMediaDropsImagesAndKeepsRealAudio() {
        assertEquals(null to null, SkyPodcast.desiredMedia("https://cdn.example.com/t.jpg", "image/jpeg", null))
        assertEquals(null to null, SkyPodcast.desiredMedia("https://cdn.example.com/t.jpg", null, null))
        assertEquals("https://x.example.com/a.mp3" to "audio/mpeg",
            SkyPodcast.desiredMedia("https://x.example.com/a.mp3", "audio/mpeg", null))
        assertEquals(mp3 to "audio/mpeg",
            SkyPodcast.desiredMedia("https://cdn.example.com/t.jpg", "image/jpeg", mp3 to "audio/mpeg"))
    }

    // Residual #9: an item whose summary carries no Podfollow link still
    // resolves when its article page links the series.
    @Test fun resolvesViaArticlePageWhenSummaryHasNoPodfollowLink() = runBlocking {
        val xml = seriesXml(episode("Some other episode", "https://episodes.captivate.fm/episode/other.mp3"), episode(title, mp3))
        val calls = mutableListOf<String>()
        val r = resolver(mapOf(articleUrl to """<html><a href="$podfollowUrl">Listen</a></html>""", podfollowUrl to podfollowHtml(), feedUrl to xml), calls)
        assertEquals(mp3 to "audio/mpeg", r.resolve(articleUrl, title, ""))
        assertEquals(listOf(articleUrl, podfollowUrl, feedUrl), calls)
    }

    @Test fun articlePageWithoutPodfollowStaysUnplayable() = runBlocking {
        val calls = mutableListOf<String>()
        val r = resolver(mapOf(articleUrl to "<html><p>Plain story, no podcast link.</p></html>"), calls)
        val resolved = r.resolve(articleUrl, title, "")
        assertNull(resolved)
        assertEquals(listOf(articleUrl), calls)
        // The image enclosure is dropped, never offered as playable media.
        assertEquals(null to null, SkyPodcast.desiredMedia("https://cdn.example.com/t.jpg", "image/jpeg", resolved))
    }

    @Test fun articlePagePodfollowNoTitleMatchStaysUnplayable() = runBlocking {
        val xml = seriesXml(episode("Some other episode", "https://episodes.captivate.fm/episode/other.mp3"))
        val r = resolver(mapOf(articleUrl to """<html><a href="$podfollowUrl">Listen</a></html>""", podfollowUrl to podfollowHtml(), feedUrl to xml), mutableListOf())
        assertNull(r.resolve(articleUrl, title, ""))
    }

    @Test fun articlePageFetchFailureStaysUnplayableWithoutThrowing() = runBlocking {
        val r = resolver(emptyMap(), mutableListOf())
        assertNull(r.resolve(articleUrl, title, ""))
    }

    @Test fun articleFallbackIndexesAreCappedAndPodcastShaped() {
        fun item(i: Int, url: String, desc: String = "Listen to the podcast episode.", media: String? = "https://cdn.example.com/t.jpg", type: String? = "image/jpeg") =
            ParsedArticle("g$i", "T$i", url, "", desc, 0, "", media, type)
        val sky = "https://news.sky.com/story/x"
        val parsed = mutableListOf(
            item(0, sky),                                                            // eligible
            item(1, sky, media = "https://x.example.com/a.mp3", type = "audio/mpeg"), // already audio
            item(2, sky, desc = """<a href="https://podfollow.com/x/view">x</a>"""), // summary link resolves without a page fetch
            item(3, "https://example.com/story/x"),                                  // not Sky
            item(4, sky, media = null, type = null),                                 // no image enclosure
            item(12, sky, desc = "Ordinary news story with a photo.")               // plain news pays no article fetch
        )
        for (i in 5..11) parsed += item(i, sky)
        assertEquals(listOf(0, 6, 7, 8, 9), SkyPodcast.articleFallbackIndexes(parsed))
        assertEquals(listOf(0, 6), SkyPodcast.articleFallbackIndexes(parsed, maxFetches = 2))
        assertEquals(emptyList<Int>(), SkyPodcast.articleFallbackIndexes(parsed, maxFetches = 0))
    }

    @Test fun audioDetectionUsesTypeOrExtension() {
        assertTrue(SkyPodcast.isAudioMedia("https://x.example.com/feed?id=1", "audio/mp4"))
        assertTrue(SkyPodcast.isAudioMedia("https://x.example.com/a.MP3?token=1", null))
        assertTrue(!SkyPodcast.isAudioMedia("https://x.example.com/a.jpg", "image/jpeg"))
        assertTrue(!SkyPodcast.isAudioMedia(null, null))
    }
}
