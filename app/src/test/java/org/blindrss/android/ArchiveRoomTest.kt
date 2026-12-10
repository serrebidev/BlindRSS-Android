package org.blindrss.android

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.AppDatabase
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.DeletedArticleEntity
import org.blindrss.android.settings.SettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Room-level behaviour for automatic podcast archive recovery (issue #6)
// that the pure-JVM ArchiveRecoveryTest cannot reach: the retention and
// per-feed trim exemptions for __archive rows, quiet (read, unnotified)
// insertion of recovered episodes, and insertAll IGNORE on re-insert.
// Labels are stored comma-separated with no spaces, exactly as
// Repository.saveArticles builds them: "__archive,__no_notify".
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArchiveRoomTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun article(
        id: String,
        feedId: Long = 1L,
        title: String = "Title $id",
        date: Long = 0L,
        isRead: Boolean = false,
        isFavorite: Boolean = false,
        labels: String = ""
    ) = ArticleEntity(
        id = id,
        feedId = feedId,
        title = title,
        url = "https://example.com/$id",
        date = date,
        isRead = isRead,
        isFavorite = isFavorite,
        labels = labels
    )

    @Test fun retentionDeletesOldOrdinaryButKeepsArchiveAndFavorites() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(
                listOf(
                    article("old-ordinary", date = 100L),
                    article("old-archive", date = 100L, labels = "__archive,__no_notify"),
                    article("old-favorite", date = 100L, isFavorite = true),
                    article("new-ordinary", date = 2_000_000L),
                    article("zero-date", date = 0L)
                )
            )
            dao.deleteOlderThan(1_000_000L)
            assertNull(dao.byId("old-ordinary"))
            assertNotNull(dao.byId("old-archive"))
            assertNotNull(dao.byId("old-favorite"))
            assertNotNull(dao.byId("new-ordinary"))
            // The query requires date > 0, so undated rows are never swept.
            assertNotNull(dao.byId("zero-date"))
            assertEquals(4, dao.countByFeed(1L))
        }
    }

    @Test fun trimFeedKeepsNewestOrdinaryAndAllArchiveRows() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(
                listOf(
                    article("o-new", date = 300L),
                    article("o-mid", date = 200L),
                    article("o-old", date = 100L),
                    article("a-new", date = 400L, labels = "__archive,__no_notify"),
                    article("a-old", date = 50L, labels = "__archive,__no_notify"),
                    article("x1", feedId = 2L, date = 10L),
                    article("x2", feedId = 2L, date = 20L),
                    article("x3", feedId = 2L, date = 30L)
                )
            )
            dao.trimFeed(1L, 2)
            assertNotNull(dao.byId("o-new"))
            assertNotNull(dao.byId("o-mid"))
            assertNull(dao.byId("o-old"))
            // Archive rows survive whole and do not count against keep=2:
            // both are still here although they are not the newest rows.
            assertNotNull(dao.byId("a-new"))
            assertNotNull(dao.byId("a-old"))
            assertEquals(4, dao.countByFeed(1L))
            // Other feeds are untouched.
            assertEquals(3, dao.countByFeed(2L))
            assertNotNull(dao.byId("x1"))
            assertNotNull(dao.byId("x2"))
            assertNotNull(dao.byId("x3"))
        }
    }

    @Test fun archiveRowIsReadQuietButStillListedByFeed() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(
                listOf(
                    article("arch-1", date = 100L, isRead = true, labels = "__archive,__no_notify"),
                    article("unread-1", date = 200L)
                )
            )
            val unreadIds = dao.observeUnread().first().map { it.id }
            assertFalse("arch-1" in unreadIds)
            assertTrue("unread-1" in unreadIds)
            assertEquals(1, dao.unreadCount().first())
            assertTrue(dao.listByFeed(1L).map { it.id }.contains("arch-1"))
            assertTrue(dao.byFeed(1L).map { it.id }.contains("arch-1"))
        }
    }

    @Test fun insertAllIgnoreDoesNotDuplicateOrOverwriteRecoveredRow() {
        runBlocking {
            val dao = db.articleDao()
            val first = dao.insertAll(
                listOf(article("rec-1", date = 100L, isRead = true, labels = "__archive,__no_notify"))
            )
            assertEquals(1, first.size)
            assertTrue(first[0] != -1L)
            val second = dao.insertAll(
                listOf(article("rec-1", title = "Changed", date = 999L, isRead = false))
            )
            // OnConflictStrategy.IGNORE reports -1 for the skipped row.
            assertEquals(-1L, second[0])
            val row = dao.byId("rec-1")
            assertNotNull(row)
            assertTrue(row!!.isRead)
            assertEquals("Title rec-1", row.title)
            assertEquals(100L, row.date)
            assertEquals(1, dao.countByFeed(1L))
        }
    }

    @Test fun deletedIdIsRecordedForResurrectionGuard() {
        runBlocking {
            val misc = db.miscDao()
            // deletedIds() is what Repository.saveArticles filters on; the
            // blocking itself is repository logic, not DAO logic.
            misc.insertDeleted(
                DeletedArticleEntity(id = "gone-1", feedId = 1L, title = "Gone", url = "https://example.com/gone-1")
            )
            assertTrue(misc.deletedIds().contains("gone-1"))
            assertNotNull(misc.deletedById("gone-1"))
        }
    }

    // Issue #6 residual (b): trashing a recovered episode and restoring it
    // must preserve its __archive/__no_notify labels, hence its exemption
    // from retention and per-feed trim. The tombstone table has no labels
    // column, so labels ride in the DataStore sidecar keyed by article id.
    @Test fun trashAndRestorePreservesArchiveLabelsAndRetentionExemption() {
        runBlocking {
            val repo = org.blindrss.android.data.Repository(RuntimeEnvironment.getApplication())
            val recovered = article("trash-arch", date = 100L, isRead = true, labels = "__archive,__no_notify,listened")
                .copy(mediaUrl = "https://example.com/trash-arch.mp3", mediaType = "audio/mpeg", content = "body")
            val ordinary = article("trash-plain", date = 100L, labels = "someday")
            repo.articles.insertAll(listOf(recovered, ordinary))
            repo.deleteArticle(recovered)
            repo.deleteArticle(ordinary)
            assertNull(repo.articles.byId("trash-arch"))
            assertNull(repo.articles.byId("trash-plain"))
            assertEquals("__archive,__no_notify,listened", repo.settings.deletedLabels("trash-arch"))
            repo.restoreDeleted("trash-arch")
            repo.restoreDeleted("trash-plain")
            val back = repo.articles.byId("trash-arch")
            assertNotNull(back)
            assertEquals("__archive,__no_notify,listened", back!!.labels)
            assertEquals("", repo.settings.deletedLabels("trash-arch")) // consumed by the restore
            assertEquals("someday", repo.articles.byId("trash-plain")!!.labels)
            // The retention and trim exemptions key off __archive, so they
            // must still hold for the restored row (and only that row).
            repo.articles.deleteOlderThan(1_000_000L)
            assertNotNull(repo.articles.byId("trash-arch"))
            assertNull(repo.articles.byId("trash-plain"))
            repo.articles.trimFeed(1L, 0)
            assertNotNull(repo.articles.byId("trash-arch"))
        }
    }

    @Test fun purgeClearsSavedTrashLabelsAndEncodingRoundTrips() {
        runBlocking {
            val repo = org.blindrss.android.data.Repository(RuntimeEnvironment.getApplication())
            val row = article("trash-purge", date = 5L, labels = "__archive,__no_notify")
            repo.articles.insertAll(listOf(row))
            repo.deleteArticle(row)
            assertEquals("__archive,__no_notify", repo.settings.deletedLabels("trash-purge"))
            repo.purgeDeletedArticle("trash-purge")
            assertEquals("", repo.settings.deletedLabels("trash-purge"))
            assertNull(repo.misc.deletedById("trash-purge"))
        }
        // Separator characters in an id or a label must not corrupt the entry.
        val id = "id\twith\ttabs\\and\nnewline"; val labels = "a,b\tc\\d\ne"
        assertEquals(id to labels, SettingsStore.decodeDeletedLabels(SettingsStore.encodeDeletedLabels(id, labels)))
        assertNull(SettingsStore.decodeDeletedLabels("no-separator"))
    }
}
