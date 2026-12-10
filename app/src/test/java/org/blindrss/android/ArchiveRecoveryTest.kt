package org.blindrss.android
import org.blindrss.android.feed.ArchiveRecovery
import org.blindrss.android.feed.ArchiveRecovery.Existing
import org.blindrss.android.feed.ParsedArticle
import org.blindrss.android.feed.WaybackArchive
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
}
