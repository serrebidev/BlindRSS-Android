package org.blindrss.android

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import org.blindrss.android.sync.NotifyItem
import org.blindrss.android.sync.SUMMARY_NOTIFICATION_ID
import org.blindrss.android.sync.postNewArticleNotifications
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// Issue #10 posting layer on Robolectric: cap + overflow summary counts,
// per-article tags, and distinct tap intents per article.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotifyPostingTest {
    private fun items(n: Int) = (1..n).map { NotifyItem("article-$it", "Title $it", "Feed $it", it.toLong()) }

    @Before fun clear() {
        val nm = RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
        nm.cancelAll()
    }

    private fun posted() =
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java))
            .activeNotifications.toList()

    @Test fun countModePostsSingleSummary() {
        val ctx = RuntimeEnvironment.getApplication()
        postNewArticleNotifications(ctx, items(4), individual = false, cap = 5)
        val posted = posted()
        assertEquals(1, posted.size)
        assertEquals(SUMMARY_NOTIFICATION_ID, posted[0].id)
        assertEquals(null, posted[0].tag)
    }

    @Test fun individualModePostsCappedChildrenPlusOverflowSummary() {
        val ctx = RuntimeEnvironment.getApplication()
        postNewArticleNotifications(ctx, items(5), individual = true, cap = 2)
        val posted = posted()
        // 2 newest individual notifications + 1 overflow group summary.
        assertEquals(3, posted.size)
        assertEquals(setOf("article-5", "article-4"), posted.map { it.tag }.filterNotNull().toSet())
        val summary = posted.first { it.id == SUMMARY_NOTIFICATION_ID }
        // On API 20+ (minSdk 26, test sdk 35) setGroupSummary(true) sets the
        // FLAG_GROUP_SUMMARY flag, not the legacy NotificationCompatExtras
        // extras key (written only below API 20); isGroupSummary is the
        // documented accessor for exactly this value.
        assertTrue(NotificationCompat.isGroupSummary(summary.notification))
        assertEquals("5 new articles: 2 shown, 3 more",
            summary.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test fun individualTitlesCarryFeedNameAndStayPrivate() {
        val ctx = RuntimeEnvironment.getApplication()
        postNewArticleNotifications(ctx, items(1), individual = true, cap = 5)
        val posted = posted()
        // One child, no overflow: no group summary needed.
        assertEquals(1, posted.size)
        val n = posted[0].notification
        assertEquals("Title 1", n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("Feed 1", n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, n.visibility)
    }

    @Test fun eachArticleTapIntentIsDistinct() {
        val ctx = RuntimeEnvironment.getApplication()
        postNewArticleNotifications(ctx, items(3), individual = true, cap = 3)
        val articles = posted()
        // No overflow, so no summary: exactly the 3 individual children.
        assertEquals(3, articles.size)
        assertTrue(articles.none { it.id == SUMMARY_NOTIFICATION_ID })
        val intents = articles.map { shadowOf(it.notification.contentIntent).savedIntent }
        assertEquals(3, intents.map { it.dataString }.toSet().size)
        assertEquals(setOf("article-3", "article-2", "article-1"),
            intents.map { it.getStringExtra(org.blindrss.android.sync.EXTRA_OPEN_ARTICLE) }.toSet())
        val codes = articles.map { shadowOf(it.notification.contentIntent).requestCode }
        assertEquals(3, codes.toSet().size)
        assertNotEquals(codes[0], codes[1])
    }

    @Test fun emptyBurstPostsNothing() {
        val ctx = RuntimeEnvironment.getApplication()
        postNewArticleNotifications(ctx, emptyList(), individual = true, cap = 5)
        assertEquals(0, posted().size)
    }
}
