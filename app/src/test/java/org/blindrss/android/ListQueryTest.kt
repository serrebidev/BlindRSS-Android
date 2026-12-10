package org.blindrss.android

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.AppDatabase
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.PlaybackStateEntity
import org.blindrss.android.ui.ArticleOutbox
import org.blindrss.android.ui.ArticleSortField
import org.blindrss.android.ui.ArticleSortPrefs
import org.blindrss.android.ui.MediaFilter
import org.blindrss.android.ui.ReadFilter
import org.blindrss.android.ui.SortDirection
import org.blindrss.android.ui.applyListQuery
import org.blindrss.android.ui.chunkIds
import org.blindrss.android.ui.escapeLike
import org.blindrss.android.ui.idsNeedingFavoriteChange
import org.blindrss.android.ui.idsNeedingReadChange
import org.blindrss.android.ui.nearestSurvivorIndex
import org.blindrss.android.ui.pruneSelection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

// Issue #13 (sorting + combinable read/media filters) and #16 (bulk
// selection) pure logic, plus Room-level bulk writes in the same file so
// the runner exercises one fixture set. Playability is injected here the
// same way ArticleList injects AppViewModel.canPlay.
class ListQueryTest {
    private fun art(
        id: String, title: String = id, date: Long = 0L, author: String = "",
        feedId: Long = 1L, isRead: Boolean = false, isFavorite: Boolean = false,
        mediaUrl: String? = null, url: String = "https://example.com/$id", description: String = ""
    ) = ArticleEntity(id, feedId, title, url, description = description, date = date, author = author,
        isRead = isRead, isFavorite = isFavorite, mediaUrl = mediaUrl)

    private val feeds = mapOf(1L to "Zoo News", 2L to "apple blog")
    private val canPlay: (ArticleEntity) -> Boolean =
        { !it.mediaUrl.isNullOrBlank() || it.url.contains("youtube") }

    private fun runQuery(
        items: List<ArticleEntity>, field: ArticleSortField = ArticleSortField.DATE,
        dir: SortDirection = SortDirection.DESCENDING, read: ReadFilter = ReadFilter.ALL,
        media: MediaFilter = MediaFilter.ALL
    ) = applyListQuery(items, feeds, ArticleSortPrefs(field, dir), read, media, canPlay, Locale.ROOT).map { it.id }

    @Test fun dateDescTieBreaksByIdAndUndatedLast() {
        val items = listOf(art("b", date = 100), art("a", date = 100), art("c", date = 300), art("u", date = 0))
        assertEquals(listOf("c", "a", "b", "u"), runQuery(items))
    }

    @Test fun dateAscUndatedStillLast() {
        val items = listOf(art("b", date = 100), art("a", date = 100), art("c", date = 300), art("u", date = 0))
        assertEquals(listOf("a", "b", "c", "u"), runQuery(items, dir = SortDirection.ASCENDING))
    }

    @Test fun titleMixedCaseAndBlankLastBothDirections() {
        val items = listOf(art("1", title = "banana"), art("2", title = "Apple"), art("3", title = "cherry"), art("4", title = ""))
        assertEquals(listOf("2", "1", "3", "4"), runQuery(items, ArticleSortField.TITLE, SortDirection.ASCENDING))
        assertEquals(listOf("3", "1", "2", "4"), runQuery(items, ArticleSortField.TITLE, SortDirection.DESCENDING))
    }

    @Test fun authorBlankLast() {
        val items = listOf(art("1", author = "Zed"), art("2", author = ""), art("3", author = "amy"))
        assertEquals(listOf("3", "1", "2"), runQuery(items, ArticleSortField.AUTHOR, SortDirection.ASCENDING))
    }

    @Test fun feedSortUsesFeedTitleAndMissingFeedLast() {
        val items = listOf(art("1", feedId = 1), art("2", feedId = 2), art("3", feedId = 99))
        assertEquals(listOf("2", "1", "3"), runQuery(items, ArticleSortField.FEED, SortDirection.ASCENDING))
        assertEquals(listOf("1", "2", "3"), runQuery(items, ArticleSortField.FEED, SortDirection.DESCENDING))
    }

    @Test fun statusAscendingUnreadFirstThenNewest() {
        val items = listOf(art("r", isRead = true, date = 500), art("u1", date = 100), art("u2", date = 900))
        assertEquals(listOf("u2", "u1", "r"), runQuery(items, ArticleSortField.STATUS, SortDirection.ASCENDING))
    }

    @Test fun readAndMediaFiltersCombineIncludingYouTubeWithoutMediaUrl() {
        val items = listOf(
            art("mp3-unread", mediaUrl = "https://x/e.mp3"),
            art("mp3-read", mediaUrl = "https://x/e.mp3", isRead = true),
            art("yt-unread", url = "https://youtube.com/watch?v=1"),
            art("plain-unread"),
            art("blank-media", mediaUrl = "")
        )
        assertEquals(listOf("mp3-unread", "yt-unread"),
            runQuery(items, read = ReadFilter.UNREAD, media = MediaFilter.WITH_MEDIA).sorted())
        assertEquals(listOf("blank-media", "plain-unread"),
            runQuery(items, read = ReadFilter.UNREAD, media = MediaFilter.WITHOUT_MEDIA).sorted())
        assertEquals(listOf("mp3-read"), runQuery(items, read = ReadFilter.READ, media = MediaFilter.WITH_MEDIA))
    }

    @Test fun persistedSortRoundTripsAndUnknownFallsBack() {
        assertEquals(ArticleSortPrefs(ArticleSortField.TITLE, SortDirection.ASCENDING),
            ArticleSortPrefs.parse("TITLE|ASCENDING"))
        assertEquals(ArticleSortPrefs(), ArticleSortPrefs.parse("NOPE|sideways"))
        assertEquals(ArticleSortPrefs(), ArticleSortPrefs.parse(null))
        assertEquals(ArticleSortPrefs(), ArticleSortPrefs.parse(""))
        assertEquals(ArticleSortPrefs(ArticleSortField.FEED, SortDirection.DESCENDING),
            ArticleSortPrefs.parse(ArticleSortPrefs(ArticleSortField.FEED, SortDirection.DESCENDING).serialize()))
    }

    @Test fun likeWildcardsAreEscapedLiterally() {
        assertEquals("100\\%\\_\\\\sure", escapeLike("100%_\\sure"))
        assertEquals("plain", escapeLike("plain"))
    }

    @Test fun selectionPruningChunkingAndSetBasedNeeds() {
        assertEquals(setOf("a", "c"), pruneSelection(setOf("a", "b", "c"), setOf("a", "c")))
        assertEquals(listOf(listOf("1", "2"), listOf("3")), chunkIds(listOf("1", "2", "3"), 2))
        val mixed = listOf(art("r1", isRead = true, isFavorite = true), art("u1"), art("u2", isFavorite = true))
        assertEquals(listOf("u1", "u2"), idsNeedingReadChange(mixed, true))
        assertEquals(listOf("r1", "u2"), idsNeedingFavoriteChange(mixed, false))
        assertTrue(idsNeedingReadChange(emptyList(), true).isEmpty())
    }

    @Test fun outboxApplyReplacesKindForIdsOnly() {
        val box = setOf("R|a|0", "R|b|1", "F|a|1")
        assertEquals(setOf("R|b|1", "F|a|1", "R|a|1"), ArticleOutbox.apply(box, "R", setOf("a"), true))
        assertEquals(box, ArticleOutbox.apply(box, "R", emptySet(), true))
    }

    @Test fun nearestSurvivorAfterFocusedRowRemoved() {
        val prev = listOf("a", "b", "c", "d")
        assertEquals(0, nearestSurvivorIndex(listOf("a", "c", "d"), prev, 1)) // b gone -> previous row a
        assertEquals(-1, nearestSurvivorIndex(listOf("x", "y"), prev, 2)) // no previous neighbour survives
        assertEquals(-1, nearestSurvivorIndex(emptyList(), prev, 0))
        assertEquals(2, nearestSurvivorIndex(listOf("a", "b", "c"), listOf("a", "b", "c"), 2))
    }
}

// Room-level bulk writes (issue #16) and literal LIKE matching (#13):
// chunked set-state with affected counts, playback cleanup row, and
// escaped search/smart-match matching % and _ literally.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BulkDaoTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() { if (::db.isInitialized) db.close() }

    private fun art(id: String, title: String = id) =
        ArticleEntity(id, 1L, title, "https://example.com/$id", date = 100L)

    @Test fun bulkSetReadAndFavoriteReportAffectedRows() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(listOf(art("a"), art("b"), art("c")))
            assertEquals(2, dao.setReadBulk(listOf("a", "b"), true))
            assertEquals(1, dao.setFavoriteBulk(listOf("c"), true))
            assertTrue(dao.byId("a")!!.isRead)
            assertTrue(dao.byId("c")!!.isFavorite)
            assertEquals(2, dao.setReadBulk(listOf("a", "b", "missing"), false))
        }
    }

    @Test fun escapedSearchMatchesPercentUnderscoreLiterally() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(listOf(art("pct", "100% sure"), art("any", "1000 sure"), art("und", "a_b"), art("axb", "axb")))
            val pct = dao.search(escapeLike("100%")).first()
            assertEquals(listOf("pct"), pct.map { it.id })
            val und = dao.searchTitles(escapeLike("a_b")).first()
            assertEquals(listOf("und"), und.map { it.id })
            // Smart Folders no longer use a SQL LIKE (rules3): the same
            // literal-% assertion now runs against the Kotlin group
            // evaluation over allFull rows, which is what the screen does.
            val group = org.blindrss.android.data.ConditionGroup(conditions = listOf(org.blindrss.android.data.Condition("title", "contains", "100%")))
            val smart = dao.allFull().filter { org.blindrss.android.data.matchesGroup(group, it) }
            assertEquals(listOf("pct"), smart.map { it.id })
        }
    }

    @Test fun deletePlaybackRemovesOnlyThatRow() {
        runBlocking {
            val misc = db.miscDao()
            misc.upsertPlayback(PlaybackStateEntity("a", 10L))
            misc.upsertPlayback(PlaybackStateEntity("b", 20L))
            misc.deletePlayback("a")
            assertNull(misc.playback("a"))
            assertEquals(20L, misc.playback("b")!!.positionMs)
        }
    }
}
