package org.blindrss.android.feed

// Pure helpers for signed-in YouTube sync (issue #14): the reserved
// recommendations-feed address, channel identity from existing feed URLs,
// subscription import planning, and Innertube renderer text parsing.
// No Android or network types here, so every rule is unit-testable with
// fake Innertube fixtures. Behaviour follows the desktop's
// core/youtube_account.py: known channels are never re-added, and a
// browse result never deletes local feeds.

data class YtSyncResult(
    val recommendationsNew: Int = 0,
    val recommendationsShown: Int = 0,
    val missingChannelIds: Int = 0,
    val subscriptionsFound: Int = 0,
    val subscriptionsAdded: Int = 0,
    val subscriptionsAlreadyPresent: Int = 0,
    val subscriptionsSkippedKnown: Int = 0,
    val unidentifiableExistingFeeds: Int = 0,
    val failedChannels: List<String> = emptyList(),
    val subscriptionError: String? = null,
    val accountId: String = "",
)

object YouTubeAccountSync {
    // Reserved scheme for the account-scoped recommendations feed. It is
    // never fetched over HTTP: refreshFeed, refreshAll, OPML export, feed
    // editing, and provider sync all check it first. The account key in
    // the URL scopes the feed to one signed-in account.
    const val REC_PREFIX = "blindrss-yt-recs://"
    const val REC_TITLE = "YouTube recommendations"

    fun recFeedUrl(accountId: String): String = REC_PREFIX + accountId
    fun isRecFeed(url: String): Boolean = url.startsWith(REC_PREFIX)
    fun recAccountOf(url: String): String? = url.removePrefix(REC_PREFIX).substringBefore("/").takeIf { isRecFeed(url) && it.isNotBlank() }

    fun isVideoId(id: String): Boolean = Regex("^[A-Za-z0-9_-]{11}$").matches(id)
    fun isChannelId(id: String): Boolean = Regex("^UC[A-Za-z0-9_-]{10,}$").matches(id)
    fun videoIdOfWatchUrl(url: String): String? {
        val id = Regex("[?&]v=([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)
            ?: Regex("youtu\\.be/([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)
        return id?.takeIf { isVideoId(it) }
    }
    fun channelFeedUrl(channelId: String): String? =
        if (isChannelId(channelId)) "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId" else null

    // The UC channel id a stored feed URL proves, or null when the URL
    // only names a handle or a listing page and cannot be matched safely.
    fun channelIdOfFeedUrl(url: String): String? {
        Regex("[?&]channel_id=(UC[A-Za-z0-9_-]{10,})").find(url)?.let { return it.groupValues[1] }
        Regex("youtube\\.com/channel/(UC[A-Za-z0-9_-]{10,})").find(url)?.let { return it.groupValues[1] }
        Regex("youtube\\.com/feeds/videos\\.xml\\?[^#]*channel_id=(UC[A-Za-z0-9_-]{10,})").find(url)?.let { return it.groupValues[1] }
        return null
    }
    // A YouTube feed whose channel cannot be identified from its URL
    // (an @handle feed, a user= feed, a channel listing page). Import
    // reports these plainly instead of guessing.
    fun isUnidentifiableYouTubeFeed(url: String): Boolean {
        if (channelIdOfFeedUrl(url) != null) return false
        return Regex("youtube\\.com/(?:@|c/|user/)").containsMatchIn(url) ||
            url.contains("youtube.com/feeds/videos.xml?user=") ||
            url.contains("youtube.com/feeds/videos.xml?playlist_id=")
    }

    data class ImportPlan(
        val toAdd: List<YouTubeAccount.ChannelInfo>,
        val alreadyPresent: Int,
        val skippedKnown: Int,
        val unidentifiableExisting: Int,
    )

    // Plan an import without touching anything. Dedup keys on the UC id
    // extracted from existing feed URLs, so the same channel stored as a
    // channel_id feed or a /channel/ page counts once. Known channels
    // (seen in an earlier sync, including ones the user later deleted)
    // are skipped, as on desktop. Existing feeds are never moved: the
    // chosen category applies only to genuinely new channels.
    fun planImport(
        subscriptions: List<YouTubeAccount.ChannelInfo>,
        existingFeedUrls: List<String>,
        knownChannelIds: Set<String>,
    ): ImportPlan {
        val existingIds = existingFeedUrls.mapNotNull { channelIdOfFeedUrl(it) }.toSet()
        val unidentifiable = existingFeedUrls.count { isUnidentifiableYouTubeFeed(it) }
        val toAdd = mutableListOf<YouTubeAccount.ChannelInfo>(); var already = 0; var skipped = 0
        val seen = mutableSetOf<String>()
        for (sub in subscriptions) {
            if (!isChannelId(sub.id) || !seen.add(sub.id)) continue
            when {
                sub.id in existingIds -> already++
                sub.id in knownChannelIds -> skipped++
                else -> toAdd += sub
            }
        }
        return ImportPlan(toAdd, already, skipped, unidentifiable)
    }

    // "3 days ago", "Streamed 5 hours ago", "2 weeks ago" -> epoch ms.
    // Month = 30 days, year = 365 days (YouTube's own rounding). Returns
    // null for LIVE, premiere, or unrecognized text so callers can use an
    // explicit first-seen date instead of pretending it is a publish date.
    fun parseRelativePublishedMs(text: String, nowMs: Long): Long? {
        val m = Regex("(\\d+)\\s+(second|minute|hour|day|week|month|year)s?\\s+ago", RegexOption.IGNORE_CASE).find(text) ?: return null
        val n = m.groupValues[1].toLongOrNull() ?: return null
        val unitMs = when (m.groupValues[2].lowercase()) {
            "second" -> 1_000L; "minute" -> 60_000L; "hour" -> 3_600_000L
            "day" -> 86_400_000L; "week" -> 604_800_000L; "month" -> 30L * 86_400_000L
            else -> 365L * 86_400_000L
        }
        return nowMs - n * unitMs
    }
    // "12:34" or "1:02:03" -> seconds; 0 when absent or malformed.
    fun parseDurationSec(text: String): Long {
        val t = text.trim(); if (t.isEmpty()) return 0
        val parts = t.split(":"); if (parts.size !in 2..3) return 0
        var total = 0L
        for (p in parts) { val v = p.trim().toLongOrNull() ?: return 0; total = total * 60 + v }
        return total
    }
    // "1,234 views", "1.2M views", "3.4K views" -> approximate count.
    fun parseViewCount(text: String): Long {
        val m = Regex("([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([KMB])?", RegexOption.IGNORE_CASE).find(text) ?: return 0
        val value = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0
        val mult = when (m.groupValues[2].uppercase()) { "K" -> 1_000.0; "M" -> 1_000_000.0; "B" -> 1_000_000_000.0; else -> 1.0 }
        return (value * mult).toLong()
    }
}
