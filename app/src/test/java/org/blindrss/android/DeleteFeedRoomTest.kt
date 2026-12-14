package org.blindrss.android

import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.ChapterEntity
import org.blindrss.android.data.DeletedArticleEntity
import org.blindrss.android.data.DownloadEntity
import org.blindrss.android.data.FeedEntity
import org.blindrss.android.data.PlaybackStateEntity
import org.blindrss.android.data.Repository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Deleting a feed must take the feed's trash with it (issue #1 residual):
// tombstone rows in deleted_articles and their label sidecar entries in
// SettingsStore otherwise leak forever, because purgeDeletedArticle is the
// only other path that clears them and it is keyed by article id, which
// nothing can reach once the feed (and its Deleted Articles entries) are
// gone. Another feed's tombstones and labels must be untouched.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteFeedRoomTest {

    private fun article(id: String, feedId: Long, labels: String = "") = ArticleEntity(
        id = id,
        feedId = feedId,
        title = "Title $id",
        url = "https://example.com/$id",
        date = 100L,
        labels = labels
    )

    @Test fun deleteFeedPurgesItsTombstonesLabelsAndKeyedRowsOnly() {
        runBlocking {
            val repo = Repository(RuntimeEnvironment.getApplication())
            val feedA = FeedEntity(id = 9101L, url = "https://example.com/feed-a.xml", title = "Feed A")
            val feedB = FeedEntity(id = 9102L, url = "https://example.com/feed-b.xml", title = "Feed B")
            repo.feeds.insert(feedA)
            repo.feeds.insert(feedB)

            // Feed A: one live article, one trashed article (tombstone plus
            // label sidecar, via the real trash path), and one blank-title
            // permanent-delete marker tombstone.
            val liveA = article("df-live-a", 9101L)
            val trashedA = article("df-trash-a", 9101L, labels = "__archive,__no_notify")
            repo.articles.insertAll(listOf(liveA, trashedA))
            repo.deleteArticle(trashedA)
            repo.misc.insertDeleted(
                DeletedArticleEntity(id = "df-marker-a", feedId = 9101L, title = "", url = "https://example.com/df-marker-a")
            )
            // Rows keyed by the trashed id, as deleteArticle's cleanup
            // pattern removes alongside an article.
            repo.misc.insertChapters(listOf(ChapterEntity(articleId = "df-trash-a", startMs = 0L, title = "Intro")))
            repo.misc.upsertPlayback(PlaybackStateEntity("df-trash-a", positionMs = 5L))
            repo.misc.insertDownload(DownloadEntity("df-trash-a", "/tmp/df-trash-a.mp3", 1L))

            // Feed B: one trashed article with its own sidecar entry and
            // chapters; none of it may be touched.
            val trashedB = article("df-trash-b", 9102L, labels = "someday")
            repo.articles.insertAll(listOf(trashedB))
            repo.deleteArticle(trashedB)
            repo.misc.insertChapters(listOf(ChapterEntity(articleId = "df-trash-b", startMs = 0L, title = "Intro B")))

            // Preconditions: the leak exists before the fix's cleanup runs.
            assertEquals(2, repo.misc.deletedByFeed(9101L).size)
            assertEquals("__archive,__no_notify", repo.settings.deletedLabels("df-trash-a"))
            assertEquals("someday", repo.settings.deletedLabels("df-trash-b"))

            repo.deleteFeed(feedA)

            // Feed and its live articles are gone, as before.
            assertNull(repo.feeds.byId(9101L))
            assertNull(repo.articles.byId("df-live-a"))
            // No tombstones remain for the feed, marker included.
            assertTrue(repo.misc.deletedByFeed(9101L).isEmpty())
            assertNull(repo.misc.deletedById("df-trash-a"))
            assertNull(repo.misc.deletedById("df-marker-a"))
            // No label sidecar entry remains for the trashed article.
            assertEquals("", repo.settings.deletedLabels("df-trash-a"))
            // No chapters/playback/download rows remain keyed by its id.
            assertTrue(repo.misc.chapters("df-trash-a").isEmpty())
            assertNull(repo.misc.playback("df-trash-a"))
            assertNull(repo.misc.download("df-trash-a"))

            // Feed B and its trash are untouched.
            assertNotNull(repo.feeds.byId(9102L))
            assertNotNull(repo.misc.deletedById("df-trash-b"))
            assertEquals("someday", repo.settings.deletedLabels("df-trash-b"))
            assertEquals(1, repo.misc.chapters("df-trash-b").size)
        }
    }
}
