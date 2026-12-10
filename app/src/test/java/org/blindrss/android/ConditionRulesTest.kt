package org.blindrss.android

import org.blindrss.android.data.*
import org.junit.Assert.*
import org.junit.Test

// Issue #3: compound condition groups, validation, legacy single-condition
// fallback, displayed-order application, and stop-processing semantics.
// Pure JVM: RuleEngine and the condition model need no Android runtime.
class ConditionRulesTest {
    private fun article(
        title: String = "Morning Sport News",
        content: String = "The match ended late",
        description: String = "Scores and analysis",
        author: String = "Ada Reporter",
        url: String = "https://example.com/sport/story",
        isRead: Boolean = false,
        isFavorite: Boolean = false,
        labels: String = "tech,daily",
        folder: String? = "News"
    ) = ArticleEntity(
        id = "a1", feedId = 1L, title = title, url = url, content = content,
        description = description, author = author, isRead = isRead,
        isFavorite = isFavorite, labels = labels, folder = folder
    )

    private fun rule(
        name: String = "r",
        group: ConditionGroup = ConditionGroup("all", listOf(Condition("title", "contains", "sport"))),
        action: String = "mark_read",
        target: String? = null,
        labelTarget: String? = null,
        enabled: Boolean = true,
        stop: Boolean = false,
        position: Int = 0,
        id: Long = 0L
    ) = FilterRuleEntity(
        id = id, name = name, action = action, target = target, labelTarget = labelTarget,
        enabled = enabled, stop = stop, position = position,
        matchMode = group.mode, conditionsJson = encodeGroup(group),
        field = group.conditions.firstOrNull()?.field ?: "title",
        op = group.conditions.firstOrNull()?.op ?: "contains",
        value = group.conditions.firstOrNull()?.value ?: ""
    )

    @Test fun textOpsAcrossFieldsCaseInsensitive() {
        val a = article()
        assertTrue(matchesCondition(Condition("title", "contains", "SPORT"), a))
        assertTrue(matchesCondition(Condition("title", "not_contains", "politics"), a))
        assertFalse(matchesCondition(Condition("title", "not_contains", "sport"), a))
        assertTrue(matchesCondition(Condition("title", "equals", "morning sport news"), a))
        assertTrue(matchesCondition(Condition("author", "starts_with", "ada"), a))
        assertTrue(matchesCondition(Condition("url", "ends_with", "story"), a))
        assertTrue(matchesCondition(Condition("content", "contains", "match ended"), a))
        assertTrue(matchesCondition(Condition("description", "contains", "scores"), a))
        assertTrue(matchesCondition(Condition("feed", "contains", "daily news"), a, feedTitle = "The Daily News"))
        assertFalse(matchesCondition(Condition("feed", "contains", "tech"), a, feedTitle = "The Daily News"))
        assertTrue(matchesCondition(Condition("label", "contains", "tech"), a))
        assertTrue(matchesCondition(Condition("label", "contains", "news"), a)) // folder counts as a label
    }

    @Test fun percentAndUnderscoreAreLiteralNotWildcards() {
        // Evaluation is Kotlin contains, never SQL LIKE: % and _ match literally.
        assertTrue(matchesCondition(Condition("title", "contains", "50%_off"), article(title = "50%_off sale")))
        assertFalse(matchesCondition(Condition("title", "contains", "50%_off"), article(title = "50xyzxoff sale")))
        assertFalse(matchesCondition(Condition("title", "contains", "%"), article(title = "plain title")))
    }

    @Test fun boolFieldsReadAndFavorite() {
        val a = article(isRead = true, isFavorite = false)
        assertTrue(matchesCondition(Condition("read", "equals", "true"), a))
        assertFalse(matchesCondition(Condition("read", "equals", "false"), a))
        assertTrue(matchesCondition(Condition("favorite", "not_equals", "true"), a))
        assertFalse(matchesCondition(Condition("favorite", "equals", "yes"), a))
    }

    @Test fun allAndAnyGroups() {
        val a = article()
        val all = ConditionGroup("all", listOf(Condition("title", "contains", "sport"), Condition("author", "contains", "reporter")))
        val any = ConditionGroup("any", listOf(Condition("title", "contains", "sport"), Condition("author", "contains", "nobody")))
        val allMiss = ConditionGroup("all", listOf(Condition("title", "contains", "sport"), Condition("author", "contains", "nobody")))
        assertTrue(matchesGroup(all, a))
        assertTrue(matchesGroup(any, a))
        assertFalse(matchesGroup(allMiss, a))
    }

    @Test fun validationRejectsUnknownAndBlank() {
        assertNull(validateGroup(ConditionGroup("all", listOf(Condition("title", "contains", "x")))))
        assertNotNull(validateGroup(ConditionGroup("sideways", listOf(Condition()))))
        assertNotNull(validateGroup(ConditionGroup("all", emptyList())))
        assertNotNull(validateGroup(ConditionGroup("all", listOf(Condition("bogus", "contains", "x")))))
        assertNotNull(validateGroup(ConditionGroup("all", listOf(Condition("title", "sounds_like", "x")))))
        assertNotNull(validateGroup(ConditionGroup("all", listOf(Condition("title", "contains", "  ")))))
        assertNotNull(validateGroup(ConditionGroup("all", listOf(Condition("read", "contains", "true")))))
        assertNotNull(validateGroup(ConditionGroup("all", listOf(Condition("read", "equals", "maybe")))))
    }

    @Test fun jsonRoundTripPreservesQuotesAndUnicode() {
        val g = ConditionGroup("any", listOf(
            Condition("title", "contains", "a \"quoted\" \\ path"),
            Condition("read", "equals", "true"),
            Condition("author", "equals", "Zoë — café")
        ))
        assertEquals(g, decodeGroup(encodeGroup(g)))
        assertThrows(IllegalArgumentException::class.java) { decodeGroup("""{"mode":"nope","conditions":[]}""") }
        assertThrows(IllegalArgumentException::class.java) {
            decodeGroup("""{"mode":"all","conditions":[{"field":"bogus","op":"contains","value":"x"}]}""")
        }
    }

    @Test fun legacySingleConditionStillEvaluates() {
        val legacyRule = FilterRuleEntity(name = "old", field = "author", op = "starts_with", value = "ada", action = "mark_read")
        assertEquals(ConditionGroup("all", listOf(Condition("author", "starts_with", "ada"))), legacyRule.group())
        assertTrue(RuleEngine.matches(legacyRule, article()))
        val legacyFolder = SmartFolderEntity(name = "old", field = "title", op = "contains", value = "sport")
        assertTrue(matchesGroup(legacyFolder.group(), article()))
        // Unknown legacy field/op degrade deterministically to title/contains.
        assertEquals(Condition("title", "contains", "x"), legacyGroup("bogus", "bogus", "x").conditions.single())
    }

    @Test fun stopPreventsLaterMatchingRules() {
        val stopRule = rule(name = "stopper", action = "mark_read", stop = true, position = 0, id = 1)
        val killer = rule(name = "killer", action = "delete", position = 1, id = 2)
        val out = RuleEngine.apply(article(), listOf(stopRule, killer))
        assertNotNull(out)
        assertTrue(out!!.isRead)
        // Without stop, the later delete rule fires.
        assertNull(RuleEngine.apply(article(), listOf(stopRule.copy(stop = false), killer)))
    }

    @Test fun applicationOrderIsDisplayedPositionOrder() {
        // Passed in reverse list order; position (the displayed order) wins:
        // the stop rule is displayed first, so the delete never runs.
        val stopRule = rule(name = "first", action = "mark_favorite", stop = true, position = 0, id = 9)
        val killer = rule(name = "second", action = "delete", position = 1, id = 3)
        val out = RuleEngine.apply(article(), listOf(killer, stopRule))
        assertNotNull(out)
        assertTrue(out!!.isFavorite)
        // Swap displayed positions and the delete now wins.
        assertNull(RuleEngine.apply(article(), listOf(stopRule.copy(position = 1), killer.copy(position = 0))))
    }

    @Test fun moveAndLabelHaveSeparateTargetsAndBlankMoveIsNoOp() {
        val a = article(folder = "News", labels = "tech")
        val moveBlank = rule(action = "move", target = "  ")
        assertEquals("News", RuleEngine.apply(a, listOf(moveBlank))!!.folder)
        val both = rule(action = "move,label", target = "Archive", labelTarget = "important")
        val out = RuleEngine.apply(a, listOf(both))!!
        assertEquals("Archive", out.folder)
        assertTrue(out.labels.split(",").contains("important"))
        // Legacy shared target still feeds label when labelTarget is unset.
        val legacy = rule(action = "label", target = "legacy-label")
        assertTrue(RuleEngine.apply(a, listOf(legacy))!!.labels.split(",").contains("legacy-label"))
    }

    @Test fun deleteReturnsNullMidPipelineAndNonMatchingRulesSkip() {
        val miss = rule(name = "miss", group = ConditionGroup("all", listOf(Condition("title", "contains", "politics"))), action = "delete", position = 0, id = 1)
        val hit = rule(name = "hit", action = "mark_favorite,delete,mark_read", position = 1, id = 2)
        assertNull(RuleEngine.apply(article(), listOf(miss, hit)))
        assertNotNull(RuleEngine.apply(article(), listOf(miss)))
        assertTrue(RuleEngine.apply(article(), listOf(miss))!!.isFavorite == false)
    }
}
