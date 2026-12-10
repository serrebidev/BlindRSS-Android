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

    @Test fun hostedSyncLearnsLineageOnlyThroughAutomaticGate() {
        // The document provider sync never sees locally: it names its new
        // address and (Atom) its own earlier address.
        val rss = """<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
            <atom:link href="https://old.example/feed.xml" rel="self" type="application/rss+xml"/>
            <itunes:new-feed-url>https://new.example/feed.xml</itunes:new-feed-url></channel></rss>"""
        // A public subscribed address: hosted sync learns both, exactly as
        // a local refresh would.
        assertEquals(
            listOf("https://new.example/feed.xml", "https://old.example/feed.xml"),
            ArchiveRecovery.hostedLineageUrls(rss, "https://cur.example/feed.xml"))
        // A tokenized, private or credentialed subscribed address learns
        // nothing on a schedule, even though the document names public
        // earlier addresses (the privacy gate is unchanged).
        assertTrue(ArchiveRecovery.hostedLineageUrls(rss, "https://cur.example/feed.xml?token=abc").isEmpty())
        assertTrue(ArchiveRecovery.hostedLineageUrls(rss, "https://cur.example/feed.xml?api_key=abc").isEmpty())
        assertTrue(ArchiveRecovery.hostedLineageUrls(rss, "https://user:pass@cur.example/feed.xml").isEmpty())
        assertTrue(ArchiveRecovery.hostedLineageUrls(rss, "https://192.168.1.5/feed.xml").isEmpty())
        assertTrue(ArchiveRecovery.hostedLineageUrls(rss, "https://podcast.local/feed.xml").isEmpty())
        // And a tokenized target named by a public document is still gated.
        val tokenTarget = "<itunes:new-feed-url>https://new.example/feed.xml?token=x</itunes:new-feed-url>"
        assertTrue(ArchiveRecovery.hostedLineageUrls(tokenTarget, "https://cur.example/feed.xml").isEmpty())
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

    // --- 0.17.1 audit fixes ---

    @Test fun cookieCheckFailsClosedAndStripsArchiveRedirects() {
        val cookies = "cf_clearance=abc"
        // Trailing-dot archive host, unparseable and hostless addresses: no Cookie.
        assertEquals(listOf("User-Agent" to "UA"), FetchIdentity.requestHeaders("https://web.archive.org./web/1id_/https://s/f", "UA", cookies))
        assertEquals(listOf("User-Agent" to "UA"), FetchIdentity.requestHeaders("https://web.archive.org/web/1id_/https://s/a b", "UA", cookies))
        assertEquals(listOf("User-Agent" to "UA"), FetchIdentity.requestHeaders("::not a url::", "UA", cookies))
        assertTrue(FetchIdentity.isArchiveHostName("WEB.Archive.org."))
        assertFalse(FetchIdentity.isArchiveHostName("notarchive.org"))
        // The interceptor, which sees every redirect hop.
        val toArchive = okhttp3.Request.Builder().url("https://web.archive.org/web/1/x").header("Cookie", cookies).header("Authorization", "Bearer t").header("User-Agent", "UA").build()
        val stripped = FetchIdentity.stripArchiveCredentials(toArchive)
        assertNull(stripped.header("Cookie")); assertNull(stripped.header("Authorization")); assertEquals("UA", stripped.header("User-Agent"))
        val site = okhttp3.Request.Builder().url("https://show.example/feed").header("Cookie", cookies).build()
        assertEquals(cookies, FetchIdentity.stripArchiveCredentials(site).header("Cookie"))
    }

    @Test fun providerCredentialsNeverCrossHosts() {
        val origin = okhttp3.Request.Builder().url("https://rss.example/v1/entries").build().url
        val same = okhttp3.Request.Builder().url("https://rss.example/v1/other").header("X-Auth-Token", "k").header("Cookie", "c").build()
        assertEquals("k", FetchIdentity.stripCrossHostCredentials(origin, same).header("X-Auth-Token"))
        assertEquals("c", FetchIdentity.stripCrossHostCredentials(origin, same).header("Cookie"))
        val other = okhttp3.Request.Builder().url("https://evil.example/x").header("X-Auth-Token", "k").header("Cookie", "c").header("Authorization", "a").build()
        val out = FetchIdentity.stripCrossHostCredentials(origin, other)
        assertNull(out.header("X-Auth-Token")); assertNull(out.header("Cookie")); assertNull(out.header("Authorization"))
    }

    @Test fun syncNeverAdoptsOrDuplicatesRecoveredRows() {
        val arc = row("arc", "https://s/1", "https://cdn/1.mp3", "__archive,__no_notify")
        // byId hit on a recovered row: skipped, server state not written.
        assertEquals(ArchiveRecovery.SyncMatch.Skip("arc"), ArchiveRecovery.syncMatch(arc, "https://s/1", "https://cdn/1.mp3", emptyList()))
        val plain = row("p", "https://s/1", "https://cdn/1.mp3")
        assertEquals(ArchiveRecovery.SyncMatch.Adopt(plain), ArchiveRecovery.syncMatch(plain, "", null, emptyList()))
        // Only match is a recovered row (by enclosure, or by unique link): skip, no unread duplicate.
        assertEquals(ArchiveRecovery.SyncMatch.Skip("arc"), ArchiveRecovery.syncMatch(null, "https://other/x", "https://cdn/1.mp3", listOf(arc)))
        assertEquals(ArchiveRecovery.SyncMatch.Skip("arc"), ArchiveRecovery.syncMatch(null, "https://s/1", null, listOf(arc)))
        // Same unique link but a different enclosure: a different episode, insert.
        assertEquals(ArchiveRecovery.SyncMatch.Insert, ArchiveRecovery.syncMatch(null, "https://s/1", "https://cdn/2.mp3", listOf(arc)))
        // A normal local row still wins over the recovered one.
        val local = row("l", "https://s/l", "https://cdn/1.mp3")
        assertEquals(ArchiveRecovery.SyncMatch.Adopt(local), ArchiveRecovery.syncMatch(null, "https://s/l", "https://cdn/1.mp3", listOf(arc, local)))
        assertEquals(ArchiveRecovery.SyncMatch.Insert, ArchiveRecovery.syncMatch(null, "https://s/n", "https://cdn/n.mp3", listOf(arc)))
    }

    @Test fun enclosureAdoptionRequiresAUniqueRow() {
        val dupA = row("a", "https://s/a", "https://cdn/1.mp3"); val dupB = row("b", "https://s/b", "https://cdn/1.mp3")
        assertNull(ArchiveRecovery.adoptionTarget("https://s/x", "https://cdn/1.mp3", listOf(dupA, dupB)))
        assertEquals("b", ArchiveRecovery.adoptionTarget("https://s/b", "https://cdn/1.mp3", listOf(dupA, dupB))?.id)
        assertEquals("a", ArchiveRecovery.adoptionTarget("https://s/x", "https://cdn/1.mp3", listOf(dupA))?.id)
    }

    @Test fun deadSnapshotsAreSkippedTransientOnesPause() {
        assertTrue(ArchiveRecovery.skippableSnapshotFailure(org.blindrss.android.feed.HttpStatusException(404, "gone")))
        assertTrue(ArchiveRecovery.skippableSnapshotFailure(org.blindrss.android.feed.HttpStatusException(410, "gone")))
        assertTrue(ArchiveRecovery.skippableSnapshotFailure(IllegalArgumentException("bad url")))
        assertFalse(ArchiveRecovery.skippableSnapshotFailure(org.blindrss.android.feed.HttpStatusException(503, "busy")))
        assertFalse(ArchiveRecovery.skippableSnapshotFailure(org.blindrss.android.feed.HttpStatusException(429, "slow")))
        assertFalse(ArchiveRecovery.skippableSnapshotFailure(java.net.SocketTimeoutException()))
    }

    @Test fun privateEncodedAndSemicolonAddressesAreNotScannedAutomatically() {
        for (u in listOf("http://192.168.1.5/feed.xml", "http://127.0.0.1/f", "http://169.254.169.254/latest", "http://10.0.0.2/f",
                "http://172.20.0.1/f", "http://[::1]/f", "http://nas.local/f", "http://nas.local./f", "http://localhost/f", "http://intranet/f",
                "http://2130706433/f", "http://0x7f.0.0.1/f",
                "https://s.example/f?%74oken=abc", "https://s.example/f?api%5fkey=1", "https://s.example/f?a=1;token=abc",
                "https://s.example/f?sessionid=1", "https://s.example/f?hmac=1", "https://s.example/f?apiKey=1", "https://s.example/f?X-Amz-Signature=1"))
            assertFalse(u, ArchiveRecovery.safeForAutomatic(u))
        for (u in listOf("https://feeds.example.com/show.xml", "http://93.184.216.34/feed.xml", "https://feeds.example.com./show.xml",
                "https://s.example/monkey/feed.xml", "https://s.example/f?keyword=news", "https://s.example/f?author=me&format=rss",
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC123"))
            assertTrue(u, ArchiveRecovery.safeForAutomatic(u))
    }

    @Test fun sameTimestampSnapshotsCollapseToOne() {
        val rows = WaybackArchive.snapshots("[[\"timestamp\",\"original\"],[\"20230101000000\",\"https://s/a\"],[\"20230101000000\",\"https://s/b\"],[\"20230102000000\",\"https://s/a\"]]")
        assertEquals(listOf("20230101000000", "20230102000000"), rows.map { it.timestamp })
        assertEquals("https://web.archive.org/web/20230101000000id_/https://s/a", rows.first().url)
    }

    @Test fun lineageIsCappedAndAFullListStillLearns() {
        val cur = "https://cur.example/feed.xml"
        val xml = (1..40).joinToString("") { "<itunes:new-feed-url>https://h$it.example/f</itunes:new-feed-url>" }
        assertEquals(ArchiveRecovery.MAX_LINEAGE, ArchiveRecovery.lineageUrls(xml, cur).size)
        val full = (1..ArchiveRecovery.MAX_LINEAGE).map { "https://k$it.example/f" }
        val merged = ArchiveRecovery.mergeLineage(cur, full, listOf("https://better.example/f"))
        assertEquals(ArchiveRecovery.MAX_LINEAGE, merged.size)
        assertEquals("https://better.example/f", merged.last())
        assertEquals(full.dropLast(1), merged.dropLast(1))
        assertEquals(full, ArchiveRecovery.mergeLineage(cur, full, full))
    }
}
