package org.blindrss.android

import kotlinx.coroutines.runBlocking
import org.blindrss.android.feed.YouTubeAccount
import org.blindrss.android.feed.YouTubeAccountSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

// Fake Innertube fixtures only: no network. A real signed-in account is
// device-only (see the issue report for the exact Brandon step).
class YouTubeAccountSyncTest {
    private val now = 1_760_000_000_000L
    private val UC1 = "UC" + "a".repeat(22)
    private val UC2 = "UC" + "b".repeat(22)
    private val UC3 = "UC" + "c".repeat(22)

    private fun videoPage(extraRenderer: String = "", continuation: String = ""): String {
        val cont = if (continuation.isEmpty()) "" else
            ""","onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItemRenderer":{"trigger":{"continuationCommand":{"token":"$continuation"}}}}}]"""
        val extra = if (extraRenderer.isEmpty()) "" else ", $extraRenderer"
        return """{"responseContext":{"visitorData":"x"},"contents":{"items":[
            {"videoRenderer":{"videoId":"dQw4w9WgXcQ","title":{"runs":[{"text":"Never Gonna"}]},
                "publishedTimeText":{"simpleText":"3 days ago"},"lengthText":{"simpleText":"12:34"},"viewCountText":{"simpleText":"1.2M views"},
                "shortBylineText":{"runs":[{"text":" • "},{"text":"Channel One","navigationEndpoint":{"browseEndpoint":{"browseId":"$UC1"}}}]}}} $extra
            ]} $cont }"""
    }

    @Test fun browseReadsChannelIdFromLaterBylineRunAndMetadata() {
        val page = YouTubeAccount.parseBrowseDetailed(videoPage(), now)
        assertEquals(1, page.videos.size)
        val v = page.videos[0]
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", v.url)
        assertEquals("https://www.youtube.com/channel/$UC1", v.channelUrl)
        assertEquals(now - 3 * 86_400_000L, v.uploadDateMs)
        assertEquals(754L, v.durationSec)
        assertEquals(1_200_000L, v.viewCount)
        assertEquals(0, page.missingChannelIds)
    }

    @Test fun browseCountsMissingChannelIdsInsteadOfHidingThem() {
        val tile = """{"tileRenderer":{"contentType":"TILE_CONTENT_TYPE_VIDEO","contentId":"abcdefghijk",
            "metadata":{"tileMetadataRenderer":{"title":{"simpleText":"Tile video"},
            "lines":[{"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"simpleText":"Tile Author"}}}]}}]}}}}"""
        val page = YouTubeAccount.parseBrowseDetailed(videoPage(tile), now)
        assertEquals(2, page.videos.size)
        assertEquals(1, page.missingChannelIds)
        val tiled = page.videos.first { it.title == "Tile video" }
        assertEquals("Tile Author", tiled.uploader)
        assertEquals("", tiled.channelUrl)
    }

    @Test fun browseFailsLoudlyOnMalformedErrorAndUnknownShapes() {
        assertThrows(IOException::class.java) { YouTubeAccount.parseBrowse("{not json") }
        assertThrows(IOException::class.java) { YouTubeAccount.parseBrowse("""{"error":{"code":401,"message":"sign-in expired"}}""") }
        assertThrows(IOException::class.java) { YouTubeAccount.parseBrowse("""{"somethingElse":true}""") }
        assertThrows(IOException::class.java) { YouTubeAccount.parseBrowse("""{"playabilityStatus":{"status":"LOGIN_REQUIRED"},"contents":{}}""") }
        // A recognizable but empty page is a real empty answer, not an error.
        assertEquals(0, YouTubeAccount.parseBrowse("""{"responseContext":{},"contents":{}}""").size)
    }

    @Test fun browseExtractsContinuationToken() {
        val page = YouTubeAccount.parseBrowseDetailed(videoPage(continuation = "TOKEN2"), now)
        assertEquals("TOKEN2", page.nextContinuation)
        assertNull(YouTubeAccount.parseBrowseDetailed(videoPage(), now).nextContinuation)
    }

    private fun channelPage(tileId: String, cont: String = ""): String {
        val contJson = if (cont.isEmpty()) "" else
            ""","onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItemRenderer":{"trigger":{"continuationCommand":{"token":"$cont"}}}}}]"""
        return """{"responseContext":{},"contents":{"items":[
            {"tileRenderer":{"contentType":"TILE_CONTENT_TYPE_CHANNEL","contentId":"$tileId",
              "metadata":{"tileMetadataRenderer":{"title":{"simpleText":"Chan $tileId"}}}}}
            ]} $contJson }"""
    }

    @Test fun channelEnumerationPaginatesAndDedupes() = runBlocking {
        val rendererDup = """{"channelRenderer":{"channelId":"$UC1","title":{"runs":[{"text":"Chan $UC1"}]}}}"""
        val page2 = """{"responseContext":{},"contents":{"sectionListRenderer":{"contents":[
            {"itemSectionRenderer":{"contents":[$rendererDup,
             {"tileRenderer":{"contentType":"TILE_CONTENT_TYPE_CHANNEL","contentId":"$UC2",
              "metadata":{"tileMetadataRenderer":{"title":{"simpleText":"Second"}}}}}]}}]}}}"""
        val result = YouTubeAccount.enumerateChannels {
            when (it) { null -> channelPage(UC1, "PAGE2"); "PAGE2" -> page2; else -> channelPage(UC3) }
        }
        assertEquals(2, result.pages)
        assertEquals(listOf(UC1, UC2), result.channels.map { c -> c.id }.sorted())
        assertEquals(1, result.channels.count { c -> c.id == UC1 })
    }

    @Test fun emptyFirstChannelPageIsFailureNotEmptyAccount() {
        assertThrows(IOException::class.java) { YouTubeAccount.parseChannelsPage("{broken") }
    }

    @Test fun emptyFirstChannelEnumerationThrows() = runBlocking {
        var threw = false
        try { YouTubeAccount.enumerateChannels { """{"responseContext":{},"contents":{}}""" } }
        catch (e: IOException) { threw = true }
        assertTrue(threw)
    }

    @Test fun importPlanDedupesByChannelIdAndSkipsKnown() {
        val subs = listOf(
            YouTubeAccount.ChannelInfo(UC1, "One"), YouTubeAccount.ChannelInfo(UC2, "Two"),
            YouTubeAccount.ChannelInfo(UC3, "Three"), YouTubeAccount.ChannelInfo(UC3, "Three again"))
        val existing = listOf(
            "https://www.youtube.com/feeds/videos.xml?channel_id=$UC1",
            "https://www.youtube.com/feeds/videos.xml?user=somehandle",
            "https://example.com/feed.xml")
        val plan = YouTubeAccountSync.planImport(subs, existing, setOf(UC2))
        assertEquals(listOf(UC3), plan.toAdd.map { it.id })
        assertEquals(1, plan.alreadyPresent)
        assertEquals(1, plan.skippedKnown)
        assertEquals(1, plan.unidentifiableExisting)
    }

    @Test fun channelIdentityFromExistingFeedUrls() {
        assertEquals(UC1, YouTubeAccountSync.channelIdOfFeedUrl("https://www.youtube.com/feeds/videos.xml?channel_id=$UC1"))
        assertEquals(UC1, YouTubeAccountSync.channelIdOfFeedUrl("https://www.youtube.com/channel/$UC1/videos"))
        assertNull(YouTubeAccountSync.channelIdOfFeedUrl("https://www.youtube.com/feeds/videos.xml?user=handle"))
        assertNull(YouTubeAccountSync.channelIdOfFeedUrl("https://www.youtube.com/@handle"))
        assertTrue(YouTubeAccountSync.isUnidentifiableYouTubeFeed("https://www.youtube.com/feeds/videos.xml?user=handle"))
        assertEquals("https://www.youtube.com/feeds/videos.xml?channel_id=$UC1", YouTubeAccountSync.channelFeedUrl(UC1))
        assertNull(YouTubeAccountSync.channelFeedUrl("UCshort"))
        assertNull(YouTubeAccountSync.channelFeedUrl("not-a-channel"))
    }

    @Test fun recommendationsFeedUrlIsReservedAndAccountScoped() {
        val url = YouTubeAccountSync.recFeedUrl("acct123")
        assertTrue(YouTubeAccountSync.isRecFeed(url))
        assertEquals("acct123", YouTubeAccountSync.recAccountOf(url))
        assertTrue(!YouTubeAccountSync.isRecFeed("https://www.youtube.com/feeds/videos.xml?channel_id=$UC1"))
    }

    @Test fun relativePublishedDurationAndViewsText() {
        assertEquals(now - 5 * 3_600_000L, YouTubeAccountSync.parseRelativePublishedMs("Streamed 5 hours ago", now))
        assertEquals(now - 2 * 604_800_000L, YouTubeAccountSync.parseRelativePublishedMs("2 weeks ago", now))
        assertNull(YouTubeAccountSync.parseRelativePublishedMs("LIVE", now))
        assertNull(YouTubeAccountSync.parseRelativePublishedMs("Premiered yesterday", now))
        assertEquals(3_723L, YouTubeAccountSync.parseDurationSec("1:02:03"))
        assertEquals(0L, YouTubeAccountSync.parseDurationSec(""))
        assertEquals(3_400L, YouTubeAccountSync.parseViewCount("3.4K views"))
        assertEquals(1_234L, YouTubeAccountSync.parseViewCount("1,234 views"))
    }
}
