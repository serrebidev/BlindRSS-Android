package org.blindrss.android.ui

import org.blindrss.android.data.ArticleEntity
import java.text.Collator
import kotlin.math.sign
import java.util.Locale

// Sort and filter model for article lists (issue #13), plus the pure
// selection/bulk helpers for multi-select (issue #16). Desktop parity:
// sort by date, name, author, description, feed or status, direction
// remembered; read-status and media filters combine. Duration is not
// offered: no episode duration exists on ArticleEntity.
//
// Ordering guarantees, whatever the field:
// - undated articles (date 0) always sort last, in both directions;
// - blank text keys (title/author/description/feed) always sort last;
// - text compares case-insensitively with the default-locale collator;
// - remaining ties break by newest date, then title, then id, so equal
//   dates never reshuffle between emissions.
enum class ArticleSortField(val label: String) {
    DATE("Date"), TITLE("Title"), AUTHOR("Author"),
    DESCRIPTION("Description"), FEED("Feed"), STATUS("Status")
}

enum class SortDirection(val label: String) {
    DESCENDING("Descending"), ASCENDING("Ascending")
}

data class ArticleSortPrefs(
    val field: ArticleSortField = ArticleSortField.DATE,
    val direction: SortDirection = SortDirection.DESCENDING
) {
    fun serialize(): String = "${field.name}|${direction.name}"

    companion object {
        // Unknown stored values (renamed enum, damaged setting) fall back
        // to newest-first dates instead of wedging every list.
        fun parse(raw: String?): ArticleSortPrefs {
            if (raw.isNullOrBlank()) return ArticleSortPrefs()
            val parts = raw.split("|")
            val field = runCatching { ArticleSortField.valueOf(parts.getOrElse(0) { "" }) }
                .getOrDefault(ArticleSortField.DATE)
            val direction = runCatching { SortDirection.valueOf(parts.getOrElse(1) { "" }) }
                .getOrDefault(SortDirection.DESCENDING)
            return ArticleSortPrefs(field, direction)
        }
    }
}

enum class ReadFilter(val label: String) {
    ALL("All articles"), UNREAD("Unread only"), READ("Read only")
}

enum class MediaFilter(val label: String) {
    ALL("All articles"), WITH_MEDIA("Playable media only"), WITHOUT_MEDIA("Without playable media")
}

// SQLite LIKE patterns: escape the escape character itself first, then the
// two wildcards, so a query containing % or _ matches them literally.
fun escapeLike(value: String): String =
    value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

fun applyListQuery(
    articles: List<ArticleEntity>,
    feedTitles: Map<Long, String>,
    sort: ArticleSortPrefs,
    readFilter: ReadFilter,
    mediaFilter: MediaFilter,
    canPlay: (ArticleEntity) -> Boolean,
    locale: Locale = Locale.getDefault(),
    collapseDuplicates: Boolean = false
): List<ArticleEntity> {
    val filtered = articles.filter { a ->
        val readOk = when (readFilter) {
            ReadFilter.ALL -> true
            ReadFilter.UNREAD -> !a.isRead
            ReadFilter.READ -> a.isRead
        }
        val mediaOk = when (mediaFilter) {
            MediaFilter.ALL -> true
            MediaFilter.WITH_MEDIA -> canPlay(a)
            MediaFilter.WITHOUT_MEDIA -> !canPlay(a)
        }
        readOk && mediaOk
    }
    val collator = Collator.getInstance(locale)
    fun textCmp(x: String, y: String): Int {
        val c = collator.compare(x, y)
        if (c != 0) return c.sign
        return x.lowercase(locale).compareTo(y.lowercase(locale)).sign
    }
    fun directed(c: Int): Int = if (sort.direction == SortDirection.DESCENDING) -c.sign else c.sign
    // Blank keys go last in both directions; only real values reverse.
    fun textKeyCmp(x: String, y: String): Int {
        val xBlank = x.isBlank(); val yBlank = y.isBlank()
        return when {
            xBlank && yBlank -> 0
            xBlank -> 1
            yBlank -> -1
            else -> directed(textCmp(x, y))
        }
    }
    fun dateCmp(x: Long, y: Long): Int = when {
        x == 0L && y == 0L -> 0
        x == 0L -> 1
        y == 0L -> -1
        else -> directed(x.compareTo(y))
    }
    val comparator = Comparator<ArticleEntity> { x, y ->
        var c = when (sort.field) {
            ArticleSortField.DATE -> dateCmp(x.date, y.date)
            ArticleSortField.TITLE -> textKeyCmp(x.title, y.title)
            ArticleSortField.AUTHOR -> textKeyCmp(x.author, y.author)
            ArticleSortField.DESCRIPTION -> textKeyCmp(x.description, y.description)
            ArticleSortField.FEED -> textKeyCmp(feedTitles[x.feedId].orEmpty(), feedTitles[y.feedId].orEmpty())
            ArticleSortField.STATUS -> directed(x.isRead.compareTo(y.isRead))
        }
        if (c == 0) {
            // Deterministic tie-breaks: newest first (undated last), then
            // title, then id. Ids are unique, so the order is total.
            c = when {
                x.date == 0L && y.date == 0L -> 0
                x.date == 0L -> 1
                y.date == 0L -> -1
                else -> y.date.compareTo(x.date)
            }
        }
        if (c == 0) c = textCmp(x.title, y.title)
        if (c == 0) c = x.id.compareTo(y.id)
        c
    }
    val collapsed = if (collapseDuplicates) collapseDuplicateTitles(filtered) else filtered
    return collapsed.sortedWith(comparator)
}

// ---- Duplicate-title collapse (desktop Python PR #159 parity). ----

// Normalized title used to group duplicates: case and
// surrounding/repeated whitespace are normalized away, because feeds
// carrying the same story differ in both. A title with no usable text
// keys to "", and "" never groups — collapsing every untitled entry
// into one row would hide them all. Locale.ROOT keeps the fold
// deterministic (Python casefolds); the list's display collator is a
// separate concern.
fun duplicateTitleKey(title: String): String =
    title.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase(Locale.ROOT)

// Collapse articles sharing a title down to one row, newest kept.
// Feeds republish, two subscriptions carry the same story, and some
// providers return one entry under several ids, so the same headline
// can fill consecutive rows. Each title group keeps exactly one row:
// the newest by date, tie-broken by id so the surviving row is the
// same on every emission. Keeping the newest rather than the first
// unread copy is deliberate: a group whose kept row changed as soon
// as the user read it would make the article pop back up later (the
// reappearing-article behavior desktop issues #35 and #106 fixed).
// Input order is preserved for the survivors, and nothing is
// deleted: this is a display-time filter only.
fun collapseDuplicateTitles(articles: List<ArticleEntity>): List<ArticleEntity> {
    if (articles.size <= 1) return articles
    val keys = articles.map { duplicateTitleKey(it.title) }
    val winners = HashMap<String, Int>()
    articles.forEachIndexed { idx, a ->
        val key = keys[idx]
        if (key.isEmpty()) return@forEachIndexed
        val cur = winners[key]
        if (cur == null || a.date > articles[cur].date ||
            (a.date == articles[cur].date && a.id > articles[cur].id)
        ) {
            winners[key] = idx
        }
    }
    val keep = winners.values.toSet()
    return articles.filterIndexed { idx, _ -> keys[idx].isEmpty() || idx in keep }
}

// ---- Multi-select (issue #16): pure helpers, no Android types. ----

// Selection always reflects rows that still exist: refresh, retention
// trimming, filter-rule deletes and rekeying can remove or rename a
// selected row underneath the user, and the announced count must be the
// count a bulk action will actually act on.
fun pruneSelection(selected: Set<String>, presentIds: Set<String>): Set<String> =
    selected.intersect(presentIds)

// SQLite bound-variable limits vary by Android version, and selecting all
// in All Articles can be thousands of ids, so bulk writes go in chunks.
fun chunkIds(ids: Collection<String>, size: Int = 500): List<List<String>> =
    ids.toList().chunked(size.coerceAtLeast(1))

// Bulk actions set an explicit state; rows already in it are skipped so a
// mixed selection is never inverted row by row.
fun idsNeedingReadChange(articles: List<ArticleEntity>, read: Boolean): List<String> =
    articles.filter { it.isRead != read }.map { it.id }

fun idsNeedingFavoriteChange(articles: List<ArticleEntity>, favorite: Boolean): List<String> =
    articles.filter { it.isFavorite != favorite }.map { it.id }

// One outbox edit for a whole bulk change: drop any queued entry for these
// ids of this kind, then add the new target value for each ("R|id|1").
object ArticleOutbox {
    fun apply(box: Set<String>, kind: String, ids: Set<String>, value: Boolean): Set<String> {
        if (ids.isEmpty()) return box
        val kept = box.filterNot { entry -> ids.any { id -> entry.startsWith("$kind|$id|") } }.toSet()
        return kept + ids.map { id -> "$kind|$id|${if (value) 1 else 0}" }
    }
}

// Where focus lands when the row TalkBack was on disappears: the nearest
// surviving neighbour in the previous order (previous row first), else the
// row at the same index, else -1 when nothing survives.
fun nearestSurvivorIndex(
    displayedIds: List<String>,
    previousIds: List<String>,
    previousIndex: Int
): Int {
    if (displayedIds.isEmpty() || previousIds.isEmpty()) return -1
    val present = displayedIds.toSet()
    val start = previousIndex.coerceIn(0, previousIds.lastIndex)
    for (distance in 0..previousIds.lastIndex) {
        val before = start - distance
        if (before >= 0 && previousIds[before] in present) return displayedIds.indexOf(previousIds[before])
        val after = start + distance
        if (after <= previousIds.lastIndex && previousIds[after] in present) return displayedIds.indexOf(previousIds[after])
    }
    return -1
}
