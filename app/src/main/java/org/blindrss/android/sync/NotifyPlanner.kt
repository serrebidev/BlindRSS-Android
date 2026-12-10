package org.blindrss.android.sync

import org.blindrss.android.data.ArticleEntity

// Actionable individual notifications (issue #10), ported from the
// desktop's per-refresh notification burst. Pure planning lives here so
// eligibility, the burst cap and the overflow summary are fully unit
// testable; Sync.kt is the thin Android layer that posts them.

data class NotifyItem(val id: String, val title: String, val feedTitle: String, val date: Long)

object NotifyPlanner {
    // One eligibility predicate for every origin (direct feed refresh and
    // provider sync): a muted feed never notifies, an article a filter
    // rule marked read or labelled skip_notification arrives read or
    // __no_notify and stays quiet, an article already read on the server
    // stays quiet, and recovered podcast history (__archive, which also
    // carries __no_notify and isRead) never alerts. Labels are stored
    // comma-separated; surrounding spaces are tolerated.
    fun isEligible(labels: String, isRead: Boolean, feedMuted: Boolean): Boolean {
        if (feedMuted || isRead) return false
        val parts = labels.split(",").map { it.trim() }
        return "__no_notify" !in parts && "__archive" !in parts
    }

    fun isEligible(a: ArticleEntity, feedMuted: Boolean): Boolean = isEligible(a.labels, a.isRead, feedMuted)

    fun itemOf(a: ArticleEntity, feedTitle: String): NotifyItem = NotifyItem(a.id, a.title, feedTitle, a.date)

    data class Plan(val individual: List<NotifyItem>, val overflow: Int, val total: Int)

    // Newest first; the first cap eligible articles become individual
    // notifications and the rest collapse into one overflow summary.
    // cap <= 0 means count-only: no individual notifications at all.
    fun plan(items: List<NotifyItem>, cap: Int): Plan {
        val eligible = items.sortedByDescending { it.date }
        val shown = if (cap <= 0) emptyList() else eligible.take(cap)
        return Plan(shown, eligible.size - shown.size, eligible.size)
    }
}
