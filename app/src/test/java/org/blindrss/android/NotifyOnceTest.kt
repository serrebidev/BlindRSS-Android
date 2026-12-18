package org.blindrss.android

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.settings.SettingsStore
import org.blindrss.android.sync.NotifyItem
import org.blindrss.android.sync.NotifyPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Notify about an article title only once (desktop Python PR #160
// parity): opt-in, off by default. On, notification dedup is keyed by
// a fingerprint of the normalized title, seeded from the persisted
// history; off, it is the pre-feature id-keyed per-refresh dedup.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotifyOnceTest {
    private fun item(id: String, title: String, feed: String = "Feed") =
        NotifyItem(id, title, feed, 0L)

    private fun ids(items: List<NotifyItem>) = items.map { it.id }

    @Test fun sameTitleFromTwoFeedsNotifiesOnce() {
        val out = NotifyPlanner.dedupeForNotification(listOf(
            item("a1", "Same Story", "Feed A"), item("b1", "Same Story", "Feed B"),
            item("c1", "Other Story", "Feed A")), once = true, history = emptyList())
        assertEquals(listOf("a1", "c1"), ids(out.items))
        assertEquals(2, out.history.size)
    }

    @Test fun titleComparisonIgnoresCaseAndWhitespace() {
        val out = NotifyPlanner.dedupeForNotification(listOf(
            item("a", "  The   Big Story "), item("b", "the big story"),
            item("c", "THE\tBIG\nSTORY")), once = true, history = emptyList())
        assertEquals(listOf("a"), ids(out.items))
        assertEquals("the big story", NotifyPlanner.normalizedNotifyTitle("  The   Big Story "))
        // Fingerprint format matches Python: first 16 hex chars of
        // sha256("title:" + normalized).
        assertEquals("dd637bb589a7cb5a",
            NotifyPlanner.notifyFingerprint(item("x", "The Big Story")))
    }

    @Test fun untitledFallsBackToId() {
        val out = NotifyPlanner.dedupeForNotification(listOf(
            item("a1", ""), item("a1", "   "), item("a2", "")), once = true, history = emptyList())
        assertEquals(listOf("a1", "a2"), ids(out.items))
        assertEquals("285512eec0c42c4e", NotifyPlanner.notifyFingerprint(item(" a1 ", "")))
        // A later refresh reporting the same untitled id stays quiet.
        val again = NotifyPlanner.dedupeForNotification(
            listOf(item("a1", "")), once = true, history = out.history)
        assertTrue(again.items.isEmpty())
    }

    @Test fun neitherTitleNorIdIsNeverSilenced() {
        val items = listOf(item("", ""), item("  ", "  "), item("", ""))
        val out = NotifyPlanner.dedupeForNotification(items, once = true, history = emptyList())
        assertEquals(3, out.items.size)
        assertTrue(out.history.isEmpty())
        assertNull(NotifyPlanner.notifyFingerprint(item("", "")))
        val again = NotifyPlanner.dedupeForNotification(items, once = true, history = out.history)
        assertEquals(3, again.items.size)
    }

    @Test fun offIsIdKeyedAndIgnoresTitle() {
        val out = NotifyPlanner.dedupeForNotification(listOf(
            item("a1", "Same Story"), item("b1", "Same Story"),
            item("a1", "Different Title")), once = false, history = emptyList())
        assertEquals(listOf("a1", "b1"), ids(out.items))
        // Nothing is recorded while off: the next refresh notifies again.
        assertTrue(out.history.isEmpty())
        val again = NotifyPlanner.dedupeForNotification(
            listOf(item("a1", "Same Story")), once = false, history = out.history)
        assertEquals(listOf("a1"), ids(again.items))
    }

    @Test fun seededHistorySilencesKnownTitles() {
        val first = NotifyPlanner.dedupeForNotification(
            listOf(item("a1", "Same Story")), once = true, history = emptyList())
        // Same story, new id from another feed, next refresh.
        val second = NotifyPlanner.dedupeForNotification(listOf(
            item("b9", "same story"), item("c1", "Fresh Story")),
            once = true, history = first.history)
        assertEquals(listOf("c1"), ids(second.items))
        assertEquals(first.history.size + 1, second.history.size)
        // History survives an encode/parse round trip unchanged.
        assertEquals(second.history,
            NotifyPlanner.parseNotifiedHistory(NotifyPlanner.encodeNotifiedHistory(second.history)))
    }

    @Test fun newFingerprintsAppendSortedPerBatch() {
        val items = (1..8).map { item("id$it", "Story $it") }
        val out = NotifyPlanner.dedupeForNotification(items, once = true, history = emptyList())
        assertEquals(out.history.sorted(), out.history)
        assertEquals(items.map { NotifyPlanner.notifyFingerprint(it) }.toSet(),
            out.history.toSet())
    }

    @Test fun historyCapPrunesOldestFirst() {
        val cap = NotifyPlanner.NOTIFIED_HISTORY_CAP
        assertEquals(2000, cap)
        val seeded = (0 until cap).map { "%016x".format(it) }
        val out = NotifyPlanner.dedupeForNotification(
            listOf(item("new", "Brand New Story")), once = true, history = seeded)
        assertEquals(cap, out.history.size)
        assertFalse(out.history.contains(seeded.first()))
        assertTrue(out.history.contains(seeded[1]))
        assertEquals(NotifyPlanner.notifyFingerprint(item("new", "Brand New Story")),
            out.history.last())
        // An over-cap persisted history is pruned on parse too.
        val over = (0..cap).map { "%016x".format(it) }
        assertEquals(over.drop(1), NotifyPlanner.parseNotifiedHistory(over.joinToString(",")))
    }

    @Test fun corruptHistoryIsTolerated() {
        assertEquals(emptyList<String>(), NotifyPlanner.parseNotifiedHistory(null))
        assertEquals(emptyList<String>(), NotifyPlanner.parseNotifiedHistory(""))
        assertEquals(emptyList<String>(), NotifyPlanner.parseNotifiedHistory("not,a,history!!"))
        val good = NotifyPlanner.notifyFingerprint(item("a1", "Same Story"))!!
        val parsed = NotifyPlanner.parseNotifiedHistory("junk,$good,zzzz,$good,,")
        assertEquals(listOf(good), parsed)
        // Corrupt entries passed straight to dedupe do not silence or crash.
        val out = NotifyPlanner.dedupeForNotification(
            listOf(item("a1", "Same Story")), once = true, history = listOf("junk", ""))
        assertEquals(listOf("a1"), ids(out.items))
        assertEquals(listOf(good), out.history)
    }

    @Test fun settingDefaultsOffAndHistoryPersists() = runBlocking {
        val settings = SettingsStore(RuntimeEnvironment.getApplication())
        assertFalse(settings.notifyNewArticlesOnce.first())
        val good = NotifyPlanner.notifyFingerprint(item("a1", "Same Story"))!!
        settings.saveNotifiedHistoryRaw(NotifyPlanner.encodeNotifiedHistory(listOf(good)))
        assertEquals(listOf(good),
            NotifyPlanner.parseNotifiedHistory(settings.notifiedHistoryRaw()))
        // The setting is a plain flag; the history key stays out of backups.
        assertTrue(settings.isExportableBackupKey("notify_new_articles_once"))
        assertFalse(settings.isExportableBackupKey("notified_title_history"))
    }
}
