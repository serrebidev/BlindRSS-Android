package org.blindrss.android
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.feed.ArchiveRecovery
import org.blindrss.android.feed.ArchiveRecovery.Existing
import org.blindrss.android.feed.ParsedArticle
import org.blindrss.android.feed.WaybackArchive
import org.blindrss.android.settings.FetchIdentity
import org.junit.Assert.*
import org.junit.Test

// Automatic podcast archive recovery (Forgejo #6): the cursor, dedupe and
// privacy decisions. Retention exemption and quiet labels live in the DAO
// queries and saveArticles, which need a device/Room test, not these.
class ArchiveRecoveryTest {
    private fun ep(guid: String, link: String, media: String?) =
        ParsedArticle(guid, "Episode $guid", link, "", "", 1_000L, "", media, if (media == null) null else "audio/mpeg")

    @Test fun cursorAdvancesPastFirstPage() {
        val snaps = (1..30).map { WaybackArchive.Snapshot("2023%010d".format(it), "https://web.archive.org/web/$it") }
        val first = ArchiveRecovery.batch(snaps, "", 6)
        assertEquals(6, first.size)
        val second = ArchiveRecovery.batch(snaps, first.last().timestamp, 6)
        assertEquals(snaps[6].timestamp, second.first().timestamp)
        assertTrue(second.none { it in first })
        assertTrue(ArchiveRecovery.batch(snaps, snaps.last().timestamp, 6).isEmpty())
    }

    @Test fun snapshotsKeepEveryDistinctRow() {
        val rows = (1..30).joinToString(",") { "[\"2023%010d\",\"https://show.example/feed.xml\"]".format(it) }
        val snaps = WaybackArchive.snapshots("[[\"timestamp\",\"original\"],$rows]")
        assertEquals(30, snaps.size)
        assertEquals(24, WaybackArchive.snapshotUrls("[[\"timestamp\",\"original\"],$rows]").size)
    }

    @Test fun sharedLinkPodcastIsNotDropped() {
        // Every episode links to the show page; one synced episode must not
        // filter the whole back catalog.
        val have = listOf(Existing("id-1", "https://show.example", "https://cdn/1.mp3"))
        val incoming = listOf(
            ep("1", "https://show.example", "https://cdn/1.mp3"),
            ep("2", "https://show.example", "https://cdn/2.mp3"),
            ep("3", "https://show.example", "https://cdn/3.mp3"))
        val fresh = ArchiveRecovery.newEpisodes(incoming, have) { "id-${it.guid}" }
        assertEquals(listOf("2", "3"), fresh.map { it.guid })
    }

    @Test fun enclosureAndUniqueLinkDedupe() {
        val have = listOf(
            Existing("other", "https://show.example/a", "https://cdn/a.mp3"),
            Existing("synced", "https://show.example/b", null))
        val incoming = listOf(
            ep("a", "https://show.example/moved", "https://cdn/a.mp3"), // enclosure known
            ep("b", "https://show.example/b", "https://cdn/b.mp3"),     // unique link known
            ep("c", "https://show.example/c", "https://cdn/c.mp3"),
            ep("c2", "https://show.example/c2", "https://cdn/c.mp3"),   // duplicate in snapshot
            ep("text", "https://show.example/t", null))                  // not playable
        assertEquals(listOf("c"), ArchiveRecovery.newEpisodes(incoming, have) { "id-${it.guid}" }.map { it.guid })
    }

    @Test fun tokenizedFeedsAreNeverScannedAutomatically() {
        assertTrue(ArchiveRecovery.safeForAutomatic("https://feeds.example.com/show.xml"))
        assertTrue(ArchiveRecovery.safeForAutomatic("https://www.youtube.com/feeds/videos.xml?channel_id=UC123"))
        assertFalse(ArchiveRecovery.safeForAutomatic("https://feeds.example.com/show.xml?token=abc"))
        assertFalse(ArchiveRecovery.safeForAutomatic("https://feeds.example.com/show.xml?api_key=abc"))
        assertFalse(ArchiveRecovery.safeForAutomatic("https://user:pass@feeds.example.com/show.xml"))
        assertFalse(ArchiveRecovery.safeForAutomatic("https://feeds.example.com/private/show.xml"))
        assertFalse(ArchiveRecovery.safeForAutomatic("file:///tmp/show.xml"))
    }

    @Test fun dueIntervals() {
        val now = 100L * 86_400_000L
        assertTrue(ArchiveRecovery.due(0L, false, now))
        assertFalse(ArchiveRecovery.due(now - 3_600_000L, false, now))
        assertTrue(ArchiveRecovery.due(now - 7L * 3_600_000L, false, now))
        assertFalse(ArchiveRecovery.due(now - 7L * 86_400_000L, true, now))
        assertTrue(ArchiveRecovery.due(now - 31L * 86_400_000L, true, now))
    }

    // --- Release-gate fixes (Forgejo #6 comment 3208) ---

    @Test fun archiveRequestsNeverCarryStoredCookies() {
        val cookies = "cf_clearance=abc; session=xyz"
        val cdx = FetchIdentity.requestHeaders(WaybackArchive.cdxUrl("https://show.example/feed.xml"), "UA", cookies)
        val snap = FetchIdentity.requestHeaders("https://web.archive.org/web/2023id_/https://show.example/feed.xml", "UA", cookies)
        val lookup = FetchIdentity.requestHeaders("https://archive.org/wayback/available?url=x", "UA", cookies)
        val flagged = FetchIdentity.requestHeaders("https://show.example/odd path", "UA", cookies, archive = true)
        for (h in listOf(cdx, snap, lookup, flagged)) {
            assertEquals(listOf("User-Agent" to "UA"), h)
            assertTrue(h.none { it.first.equals("Cookie", true) || it.first.equals("Authorization", true) })
        }
        assertEquals(listOf("User-Agent" to "UA", "Cookie" to cookies), FetchIdentity.requestHeaders("https://show.example/feed.xml", "UA", cookies))
        assertEquals(listOf("User-Agent" to "UA"), FetchIdentity.requestHeaders("https://show.example/feed.xml", "UA", ""))
        assertFalse(FetchIdentity.isArchiveHost("https://notarchive.org/feed"))
    }

    @Test fun malformedCdxIsAFailureNotNoSnapshots() {
        assertThrows(java.io.IOException::class.java) { WaybackArchive.snapshots("[[\"timestamp\",\"original\"],[\"2023") }
        assertThrows(java.io.IOException::class.java) { WaybackArchive.snapshots("<html>Service unavailable</html>") }
        assertThrows(java.io.IOException::class.java) { WaybackArchive.snapshots("") }
        assertTrue(WaybackArchive.snapshots("[]").isEmpty())
        assertTrue(WaybackArchive.snapshots(" []\n").isEmpty())
        assertTrue(WaybackArchive.snapshots("[[\"timestamp\",\"original\"]]").isEmpty())
        val rows = WaybackArchive.snapshots("[[\"timestamp\",\"original\"],[\"20230202000000\",\"https://s/f\"],[\"20220101000000\",\"https://s/f\"]]")
        assertEquals(listOf("20220101000000", "20230202000000"), rows.map { it.timestamp })
        assertEquals("https://web.archive.org/web/20220101000000id_/https://s/f", rows.first().url)
    }

    @Test fun recoveredRowsAreReadQuietAndArchived() {
        val a = ArticleEntity("id", 1L, "t", "https://s/1", isRead = false, labels = "news")
        val r = ArchiveRecovery.markRecovered(a)
        assertTrue(r.isRead)
        assertEquals("news,__archive,__no_notify", r.labels)
        assertEquals("__archive,__no_notify", ArchiveRecovery.markRecovered(a.copy(labels = "")).labels)
        assertEquals(r, ArchiveRecovery.markRecovered(r))
    }

    private fun row(id: String, link: String, media: String?, labels: String = "", remote: String? = null) =
        ArticleEntity(id, 1L, id, link, mediaUrl = media, remoteId = remote, labels = labels)

    @Test fun syncAdoptionNeverTakesArchiveRowsOrSharedLinks() {
        val show = "https://show.example"
        // Archive row excluded, even with a unique link or the same enclosure.
        assertNull(ArchiveRecovery.adoptionTarget(show, null, listOf(row("arc", show, "https://cdn/1.mp3", "__archive,__no_notify"))))
        assertNull(ArchiveRecovery.adoptionTarget(show, "https://cdn/1.mp3", listOf(row("arc", show, "https://cdn/1.mp3", "__archive"))))
        // Shared link, no media to tell them apart: no adoption.
        val shared = listOf(row("a", show, "https://cdn/a.mp3"), row("b", show, "https://cdn/b.mp3"))
        assertNull(ArchiveRecovery.adoptionTarget(show, null, shared))
        // Enclosure match wins over the shared link.
        assertEquals("b", ArchiveRecovery.adoptionTarget(show, "https://cdn/b.mp3", shared)?.id)
        // Unique link: adopt.
        assertEquals("u", ArchiveRecovery.adoptionTarget("https://s/u", null, listOf(row("u", "https://s/u", null), row("v", "https://s/v", null)))?.id)
        // Unique link, but a different enclosure: a different episode.
        assertNull(ArchiveRecovery.adoptionTarget("https://s/u", "https://cdn/x.mp3", listOf(row("u", "https://s/u", "https://cdn/u.mp3"))))
        // A shared link counts archive rows too; already-synced rows are never local.
        assertNull(ArchiveRecovery.adoptionTarget(show, null, listOf(row("a", show, null), row("arc", show, "https://cdn/old.mp3", "__archive"))))
        assertNull(ArchiveRecovery.adoptionTarget("https://s/r", null, listOf(row("r", "https://s/r", null, remote = "9"))))
        assertNull(ArchiveRecovery.adoptionTarget("", null, listOf(row("e", "", null))))
    }

    @Test fun newFeedUrlLineageParsing() {
        val rss = """<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
            <atom:link href="https://old.example/feed.xml" rel="self" type="application/rss+xml"/>
            <itunes:new-feed-url>https://new.example/feed.xml</itunes:new-feed-url>
            <item><link>https://show.example/1</link></item></channel></rss>"""
        assertEquals(listOf("https://new.example/feed.xml", "https://old.example/feed.xml"), ArchiveRecovery.lineageUrls(rss, "https://cur.example/feed.xml"))
        // Self-reference ignored (trailing slash and case too).
        assertTrue(ArchiveRecovery.lineageUrls(rss, "https://NEW.example/feed.xml/").none { it.contains("new.example") })
        // Absent: nothing.
        assertTrue(ArchiveRecovery.lineageUrls("<rss><channel><link>https://show.example</link></channel></rss>", "https://cur.example/feed.xml").isEmpty())
        // CDATA, relative and tokenized addresses.
        assertEquals(listOf("https://cur.example/moved.xml"), ArchiveRecovery.lineageUrls("<itunes:new-feed-url><![CDATA[ /moved.xml ]]></itunes:new-feed-url>", "https://cur.example/feed.xml"))
        assertTrue(ArchiveRecovery.lineageUrls("<itunes:new-feed-url>https://p.example/feed.xml?token=s3cret</itunes:new-feed-url>", "https://cur.example/feed.xml").isEmpty())
        // rel="alternate" is not lineage.
        assertTrue(ArchiveRecovery.lineageUrls("<link rel=\"alternate\" href=\"https://x.example/\"/>", "https://cur.example/feed.xml").isEmpty())
    }

    @Test fun lineageMergeDedupesGatesAndBounds() {
        val cur = "https://cur.example/feed.xml"
        val merged = ArchiveRecovery.mergeLineage(cur, listOf("https://a.example/f"), listOf("https://A.example/f/", cur, "https://b.example/f", "https://t.example/f?api_key=1", "https://u:p@c.example/f"))
        assertEquals(listOf("https://a.example/f", "https://b.example/f"), merged)
        val many = (1..30).map { "https://h$it.example/f" }
        assertEquals(ArchiveRecovery.MAX_LINEAGE, ArchiveRecovery.mergeLineage(cur, emptyList(), many).size)
        assertEquals(merged, ArchiveRecovery.mergeLineage(cur, merged, merged))
    }

    @Test fun lineageAddressesKeepTheirOwnCursorState() {
        val cur = "https://cur.example/feed.xml"
        assertEquals("archive_7", ArchiveRecovery.stateKey(7L, cur, cur)) // unchanged key for the subscribed address
        val a = ArchiveRecovery.stateKey(7L, cur, "https://a.example/f"); val b = ArchiveRecovery.stateKey(7L, cur, "https://b.example/f")
        assertTrue(a.startsWith("archive_7_")); assertNotEquals(a, b); assertNotEquals("archive_7", a)
        assertEquals(a, ArchiveRecovery.stateKey(7L, cur, "https://a.example/f"))
        assertEquals(16, ArchiveRecovery.addressHash(cur).length)
        // A lineage address's cursor walks to the end and stops, like the subscribed one.
        val snaps = (1..8).map { WaybackArchive.Snapshot("2019%010d".format(it), "u$it") }
        var cursor = ""; var rounds = 0
        while (true) { val batch = ArchiveRecovery.batch(snaps, cursor, 6); if (batch.isEmpty()) break; cursor = batch.last().timestamp; rounds++ }
        assertEquals(2, rounds); assertEquals(snaps.last().timestamp, cursor)
    }
}
