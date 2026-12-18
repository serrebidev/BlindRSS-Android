package org.blindrss.android.sync

import org.blindrss.android.data.ArticleEntity
import java.security.MessageDigest
import java.util.Locale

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

    // ---- Notify about an article title only once (desktop Python
    // PR #160 parity, notify_new_articles_once). ----
    //
    // Off (the default): exactly the pre-feature behaviour, dedup by
    // article id within this one refresh only, nothing persisted, the
    // title ignored entirely. On: dedup by a fingerprint of the
    // normalized title, seeded from the persisted history of titles
    // already notified about, so the same story carried by several
    // feeds, or reported as new again by one feed, notifies once.
    // Normalization matches duplicateTitleKey (PR #159): whitespace
    // collapsed, then lowercased with Locale.ROOT (Python casefolds).
    const val NOTIFIED_HISTORY_CAP = 2000
    private val FINGERPRINT = Regex("[0-9a-f]{16}")

    fun normalizedNotifyTitle(title: String): String =
        title.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString(" ").lowercase(Locale.ROOT)

    private fun fingerprintOf(material: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    // An untitled article falls back to its id. An article with
    // neither a usable title nor an id has no fingerprint and is
    // never silenced: grouping every such entry under one key would
    // hide all but the first.
    fun notifyFingerprint(item: NotifyItem): String? {
        val title = normalizedNotifyTitle(item.title)
        if (title.isNotEmpty()) return fingerprintOf("title:$title")
        val id = item.id.trim()
        return if (id.isEmpty()) null else fingerprintOf("id:$id")
    }

    // Persisted history: comma-joined fingerprints, newest last.
    // Corrupt entries are dropped, never fatal; duplicates keep their
    // oldest position; the cap prunes oldest first.
    fun parseNotifiedHistory(raw: String?): List<String> =
        (raw ?: "").split(Regex("[,\\s]+"))
            .filter { FINGERPRINT.matches(it) }
            .distinct().takeLast(NOTIFIED_HISTORY_CAP)

    fun encodeNotifiedHistory(history: List<String>): String =
        history.filter { FINGERPRINT.matches(it) }
            .distinct().takeLast(NOTIFIED_HISTORY_CAP).joinToString(",")

    data class DedupResult(val items: List<NotifyItem>, val history: List<String>)

    fun dedupeForNotification(
        items: List<NotifyItem>, once: Boolean, history: List<String>
    ): DedupResult {
        if (!once) {
            val seen = HashSet<String>()
            val kept = items.filter { it.id.isBlank() || seen.add(it.id) }
            return DedupResult(kept, history)
        }
        val base = history.filter { FINGERPRINT.matches(it) }
            .distinct().takeLast(NOTIFIED_HISTORY_CAP)
        val seen = base.toHashSet()
        val fresh = sortedSetOf<String>()
        val kept = items.filter { item ->
            val fp = notifyFingerprint(item) ?: return@filter true
            if (seen.add(fp)) { fresh += fp; true } else false
        }
        // New fingerprints append per batch sorted, deduped against
        // the existing history by construction; cap prunes oldest.
        return DedupResult(kept, (base + fresh).takeLast(NOTIFIED_HISTORY_CAP))
    }
}
