package org.blindrss.android

import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.sync.NotifyItem
import org.blindrss.android.sync.NotifyPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Issue #10: eligibility (muted, __no_notify, __archive, already-read),
// burst cap and overflow arithmetic. Posting itself is NotifyPostingTest.
class NotifyPlannerTest {
    private fun item(id: String, date: Long = 0L) = NotifyItem(id, "Title $id", "Feed $id", date)

    @Test fun mutedFeedNeverNotifies() {
        assertFalse(NotifyPlanner.isEligible("", false, feedMuted = true))
    }

    @Test fun suppressedAndRecoveredLabelsNeverNotify() {
        assertFalse(NotifyPlanner.isEligible("__no_notify", false, false))
        assertFalse(NotifyPlanner.isEligible("__archive", false, false))
        // Recovered rows as stored by ArchiveRecovery.markRecovered (0.17.1).
        assertFalse(NotifyPlanner.isEligible("__archive,__no_notify", true, false))
        assertFalse(NotifyPlanner.isEligible("__archive,__no_notify", false, false))
    }

    @Test fun alreadyReadNeverNotifies() {
        // Covers mark_read filter rules and provider items read on the server.
        assertFalse(NotifyPlanner.isEligible("", true, false))
    }

    @Test fun ordinaryUnreadNotifies() {
        assertTrue(NotifyPlanner.isEligible("", false, false))
        assertTrue(NotifyPlanner.isEligible("__fulltext", false, false))
    }

    @Test fun articleEntityEligibilityUsesStoredLabels() {
        val recovered = ArticleEntity(id = "r1", feedId = 1, title = "Old episode", url = "https://x.example.com/r1",
            isRead = true, labels = "__archive,__no_notify")
        assertFalse(NotifyPlanner.isEligible(recovered, feedMuted = false))
        val fresh = ArticleEntity(id = "n1", feedId = 1, title = "New", url = "https://x.example.com/n1")
        assertTrue(NotifyPlanner.isEligible(fresh, feedMuted = false))
        assertFalse(NotifyPlanner.isEligible(fresh, feedMuted = true))
        assertEquals(NotifyItem("n1", "New", "Sky News", 0L), NotifyPlanner.itemOf(fresh, "Sky News"))
    }

    @Test fun capAndOverflowArithmetic() {
        val items = (1..5).map { item("id$it", date = it.toLong()) }
        val plan = NotifyPlanner.plan(items, cap = 2)
        assertEquals(5, plan.total)
        assertEquals(2, plan.individual.size)
        assertEquals(3, plan.overflow)
        // Newest first.
        assertEquals(listOf("id5", "id4"), plan.individual.map { it.id })
    }

    @Test fun countOnlyPlanShowsNothingIndividually() {
        val plan = NotifyPlanner.plan(listOf(item("a"), item("b")), cap = 0)
        assertEquals(2, plan.total)
        assertEquals(0, plan.individual.size)
        assertEquals(2, plan.overflow)
    }

    @Test fun capAboveTotalShowsAllWithNoOverflow() {
        val plan = NotifyPlanner.plan(listOf(item("a", 1), item("b", 2)), cap = 20)
        assertEquals(2, plan.individual.size)
        assertEquals(0, plan.overflow)
    }

    @Test fun emptyPlanIsEmpty() {
        val plan = NotifyPlanner.plan(emptyList(), cap = 5)
        assertEquals(0, plan.total)
        assertEquals(0, plan.overflow)
    }
}
