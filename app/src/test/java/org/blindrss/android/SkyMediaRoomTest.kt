package org.blindrss.android

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.AppDatabase
import org.blindrss.android.data.ArticleEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Issue #9 backfill storage: the media-only update that heals a stored
// Sky article in place (image enclosure replaced by resolved audio, or
// dropped when unresolved) without touching read/favorite/labels, and
// the survivor check the notification path runs after a trim.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkyMediaRoomTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() { if (::db.isInitialized) db.close() }

    private fun sky(id: String) = ArticleEntity(
        id = id, feedId = 1, title = "Sky episode", url = "https://news.sky.com/story/$id",
        date = 100L, isRead = true, isFavorite = true, labels = "keepme",
        mediaUrl = "https://cdn.example.com/thumb.jpg", mediaType = "image/jpeg"
    )

    @Test fun setMediaHealsImageInPlacePreservingState() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(listOf(sky("sky-1")))
            dao.setMedia("sky-1", "https://episodes.example.com/ep.mp3", "audio/mpeg")
            val row = dao.byId("sky-1")
            assertNotNull(row)
            assertEquals("https://episodes.example.com/ep.mp3", row!!.mediaUrl)
            assertEquals("audio/mpeg", row.mediaType)
            assertTrue(row.isRead)
            assertTrue(row.isFavorite)
            assertEquals("keepme", row.labels)
            assertEquals("Sky episode", row.title)
        }
    }

    @Test fun setMediaCanDropImageEnclosureEntirely() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(listOf(sky("sky-2")))
            dao.setMedia("sky-2", null, null)
            val row = dao.byId("sky-2")
            assertNull(row!!.mediaUrl)
            assertNull(row.mediaType)
            // And it no longer shows up as a playable podcast episode.
            assertTrue(dao.observePodcasts().first().none { a -> a.id == "sky-2" })
        }
    }

    @Test fun existingIdsReportsSurvivorsOnly() {
        runBlocking {
            val dao = db.articleDao()
            dao.insertAll(listOf(sky("sky-3"), sky("sky-4")))
            dao.deleteById("sky-4")
            assertEquals(listOf("sky-3"), dao.existingIds(listOf("sky-3", "sky-4", "gone")))
        }
    }
}
