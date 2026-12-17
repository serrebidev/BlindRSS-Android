package org.blindrss.android

import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.ui.ArticleSortPrefs
import org.blindrss.android.ui.MediaFilter
import org.blindrss.android.ui.ReadFilter
import org.blindrss.android.ui.applyListQuery
import org.blindrss.android.ui.collapseDuplicateTitles
import org.blindrss.android.ui.duplicateTitleKey
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

// Duplicate-title collapse (desktop Python PR #159 parity): an
// opt-in, display-time filter that collapses rows sharing a
// normalized title down to the newest copy. Mirrors the Python
// test cases in tests/test_duplicate_title_collapse.py, adapted
// to epoch-millis dates (0 = undated, treated as oldest).
class TitleCollapseTest {
    private fun art(
        id: String, title: String, date: Long = 0L, isRead: Boolean = false
    ) = ArticleEntity(id, 1L, title, "https://example.com/$id", date = date, isRead = isRead)

    private fun ids(items: List<ArticleEntity>) = items.map { it.id }

    @Test fun keepsNewestOfADuplicateGroup() {
        val out = collapseDuplicateTitles(listOf(
            art("old", "Same Story", 100), art("new", "Same Story", 300), art("mid", "Same Story", 200)))
        assertEquals(listOf("new"), ids(out))
    }

    @Test fun preservesInputOrderOfSurvivors() {
        val out = collapseDuplicateTitles(listOf(
            art("b1", "Beta", 100), art("a1", "Alpha", 100), art("b2", "Beta", 200), art("c1", "Gamma", 100)))
        assertEquals(listOf("a1", "b2", "c1"), ids(out))
    }

    @Test fun titleComparisonIgnoresCaseAndWhitespace() {
        val out = collapseDuplicateTitles(listOf(
            art("a", "  The   Big Story ", 100), art("b", "the big story", 200), art("c", "THE BIG STORY", 300)))
        assertEquals(listOf("c"), ids(out))
        assertEquals("the big story", duplicateTitleKey("  The   Big Story "))
        assertEquals("", duplicateTitleKey(""))
        assertEquals("", duplicateTitleKey("   "))
    }

    @Test fun untitledArticlesAreNeverGrouped() {
        val out = collapseDuplicateTitles(listOf(
            art("a", "", 100), art("b", "", 300), art("c", "   ", 200)))
        assertEquals(listOf("a", "b", "c"), ids(out))
    }

    @Test fun distinctTitlesAreUntouched() {
        val out = collapseDuplicateTitles(listOf(
            art("a", "One", 100), art("b", "Two", 200), art("c", "Three", 300)))
        assertEquals(listOf("a", "b", "c"), ids(out))
    }

    @Test fun equalTimestampsBreakTheTieStably() {
        val forward = collapseDuplicateTitles(listOf(art("a", "Same", 100), art("b", "Same", 100)))
        val reverse = collapseDuplicateTitles(listOf(art("b", "Same", 100), art("a", "Same", 100)))
        assertEquals(listOf("b"), ids(forward))
        assertEquals(listOf("b"), ids(reverse))
    }

    @Test fun readStateDoesNotDecideTheSurvivor() {
        val out = collapseDuplicateTitles(listOf(
            art("old", "Same", 100), art("new", "Same", 300, isRead = true)))
        assertEquals(listOf("new"), ids(out))
    }

    @Test fun missingTimestampIsTreatedAsOldest() {
        val out = collapseDuplicateTitles(listOf(art("nodate", "Same", 0), art("dated", "Same", 100)))
        assertEquals(listOf("dated"), ids(out))
        val bothUndated = collapseDuplicateTitles(listOf(art("a", "Same", 0), art("b", "Same", 0)))
        assertEquals(listOf("b"), ids(bothUndated))
    }

    @Test fun emptyAndSingleItemLists() {
        assertEquals(emptyList<String>(), ids(collapseDuplicateTitles(emptyList())))
        assertEquals(listOf("a"), ids(collapseDuplicateTitles(listOf(art("a", "One")))))
    }

    @Test fun listQueryCollapsesOnlyWhenEnabled() {
        val items = listOf(
            art("x1", "Same Story", 100), art("x2", "Same Story", 300),
            art("x3", "same story", 200), art("y1", "Other", 400))
        val feeds = mapOf(1L to "Feed")
        val canPlay: (ArticleEntity) -> Boolean = { false }
        val off = applyListQuery(items, feeds, ArticleSortPrefs(), ReadFilter.ALL, MediaFilter.ALL,
            collapseDuplicates = false, canPlay = canPlay, locale = Locale.ROOT)
        assertEquals(4, off.size)
        val on = applyListQuery(items, feeds, ArticleSortPrefs(), ReadFilter.ALL, MediaFilter.ALL,
            collapseDuplicates = true, canPlay = canPlay, locale = Locale.ROOT)
        // Newest copy of the group survives; default sort is date descending.
        assertEquals(listOf("y1", "x2"), ids(on))
    }
}
