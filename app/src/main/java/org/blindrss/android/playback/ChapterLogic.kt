package org.blindrss.android.playback

import org.blindrss.android.data.ChapterEntity
import org.blindrss.android.feed.YoutubeText

// Pure chapter list logic shared by the player and its tests: normalize a
// merged source list, find next/previous chapter indexes, and clamp seeks.
object ChapterLogic {
    // nextChapter target for [posMs]: first chapter starting after pos, or -1
    // (stay) when already in/after the last chapter.
    fun nextIndex(startsMs: List<Long>, posMs: Long): Int {
        val i = startsMs.indexOfFirst { it > posMs }
        return i
    }
    // prevChapter target: chapter before pos minus the 3 s grace (restart the
    // current chapter when within 3 s of its start), or the first chapter.
    fun prevIndex(startsMs: List<Long>, posMs: Long): Int {
        val i = startsMs.indexOfLast { it < posMs - 3000 }
        return if (i >= 0) i else 0
    }
    // Filter/sort/dedupe merged (startMs,title) pairs, clamp to duration when
    // known (durationMs <= 0 means unknown: keep all), and title blanks.
    fun normalize(pairs: List<Pair<Long, String>>, durationMs: Long = 0): List<Pair<Long, String>> {
        val kept = if (durationMs > 0) pairs.filter { it.first in 0 until durationMs } else pairs.filter { it.first >= 0 }
        return YoutubeText.normalizeChapterPairs(kept.mapIndexed { i, p ->
            p.first to p.second.trim().ifBlank { "Chapter ${i + 1}" }
        })
    }
    fun clampSeek(targetMs: Long, durationMs: Long): Long =
        if (durationMs > 0) targetMs.coerceIn(0, durationMs) else targetMs.coerceAtLeast(0)
}

// Freshness/negative-cache decisions for chapter sources, without a Room
// schema change: the winning source and check time live in ChapterStore.
object ChapterFreshness {
    const val LINKED_FRESH_MS = 15 * 60 * 1000L
    const val NEGATIVE_MS = 7L * 24 * 3600 * 1000
    // Whether a (re)load is needed. [sourceKey] identifies the attempted
    // source (linked URL, media URL, or YouTube page URL).
    fun shouldLoad(hasRows: Boolean, storedSource: String?, storedKey: String?, checkedAtMs: Long,
                   sourceKey: String, nowMs: Long): Boolean {
        if (storedSource == null) return true
        val sameSource = storedKey == sourceKey
        return if (hasRows) {
            // Fresh cached rows from the same source: keep. Anything else:
            // refresh (a corrected linked JSON or better source may win).
            !(sameSource && nowMs - checkedAtMs < LINKED_FRESH_MS)
        } else {
            // Negative result: retry only after the negative TTL, or at once
            // when the source itself changed.
            !sameSource || nowMs - checkedAtMs >= NEGATIVE_MS
        }
    }
    fun toEntities(articleId: String, pairs: List<Pair<Long, String>>): List<ChapterEntity> =
        pairs.map { ChapterEntity(articleId = articleId, startMs = it.first, title = it.second) }
    fun toPairs(rows: List<ChapterEntity>): List<Pair<Long, String>> = rows.map { it.startMs to it.title }
}
