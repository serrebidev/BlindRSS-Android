package org.blindrss.android.data

import org.json.JSONArray
import org.json.JSONObject

// Shared condition model for Smart Folders and Filter Rules (issue #3).
//
// A definition is one flat group: a match mode ("all" or "any") over an
// ordered list of conditions. The group is stored as JSON in a single TEXT
// column (conditionsJson) plus the mode in its own column (matchMode), so a
// later backup/export slice can serialize definitions without touching the
// entity shape. Legacy single-condition rows (field/op/value columns) are
// read through groupOrLegacy() as a one-condition "all" group, and the v4->v5
// migration rewrites them into the JSON form.
//
// Evaluation is plain Kotlin contains/equals on literal values: no SQL LIKE is
// built from user text, so '%' and '_' in a value match literally, and case
// folding is full Unicode (SQLite LIKE folds ASCII only).

data class Condition(val field: String = "title", val op: String = "contains", val value: String = "")

data class ConditionGroup(val mode: String = "all", val conditions: List<Condition> = listOf(Condition())) {
    fun describe(): String {
        val body = conditions.joinToString(if (mode == "any") " or " else " and ") { describeCondition(it) }
        return (if (mode == "any") "Match any: " else "Match all: ") + body
    }
}

fun describeCondition(c: Condition): String {
    val field = fieldLabel(c.field)
    val shown = c.value.trim()
    return when {
        c.field in BOOL_FIELDS -> "$field ${if (c.op == "not_equals") "is not" else "is"} ${if (parseBool(c.value) == true) "true" else "false"}"
        c.op == "not_contains" -> "$field does not contain \"$shown\""
        c.op == "equals" -> "$field equals \"$shown\""
        c.op == "starts_with" -> "$field starts with \"$shown\""
        c.op == "ends_with" -> "$field ends with \"$shown\""
        else -> "$field contains \"$shown\""
    }
}

fun fieldLabel(field: String): String = when (field) {
    "title" -> "Title"; "content" -> "Content"; "description" -> "Description"
    "author" -> "Author"; "url" -> "Url"; "feed" -> "Feed"; "label" -> "Label"
    "read" -> "Read"; "favorite" -> "Favorite"; else -> field
}

val TEXT_FIELDS = listOf("title", "content", "description", "author", "url", "feed", "label")
val BOOL_FIELDS = listOf("read", "favorite")
val ALL_FIELDS = TEXT_FIELDS + BOOL_FIELDS
val TEXT_OPS = listOf("contains", "not_contains", "equals", "starts_with", "ends_with")
val BOOL_OPS = listOf("equals", "not_equals")

fun parseBool(value: String): Boolean? = when (value.trim().lowercase()) {
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> null
}

fun opsForField(field: String): List<String> = if (field in BOOL_FIELDS) BOOL_OPS else TEXT_OPS

// Returns a user-facing error, or null when the group is saveable. Editors
// must call this on save; evaluation never silently degrades an unknown
// field or operator.
fun validateGroup(group: ConditionGroup): String? {
    if (group.mode != "all" && group.mode != "any") return "Match mode must be \"all\" or \"any\"."
    if (group.conditions.isEmpty()) return "Add at least one condition."
    for ((i, c) in group.conditions.withIndex()) {
        val n = i + 1
        if (c.field !in ALL_FIELDS) return "Condition $n has an unknown field: ${c.field}."
        if (c.op !in opsForField(c.field)) return "Condition $n (${fieldLabel(c.field)}) has an unknown comparison: ${c.op}."
        if (c.field in BOOL_FIELDS) {
            if (parseBool(c.value) == null) return "Condition $n (${fieldLabel(c.field)}) must be true or false."
        } else if (c.value.isBlank()) return "Condition $n (${fieldLabel(c.field)}) needs text to match."
    }
    return null
}

fun encodeGroup(group: ConditionGroup): String {
    val arr = JSONArray()
    for (c in group.conditions) arr.put(JSONObject().put("field", c.field).put("op", c.op).put("value", c.value))
    return JSONObject().put("mode", group.mode).put("conditions", arr).toString()
}

fun decodeGroup(json: String): ConditionGroup {
    val obj = JSONObject(json)
    val mode = obj.optString("mode", "all")
    if (mode != "all" && mode != "any") throw IllegalArgumentException("Unknown match mode: $mode")
    val arr = obj.optJSONArray("conditions") ?: JSONArray()
    val out = mutableListOf<Condition>()
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val c = Condition(o.optString("field", "title"), o.optString("op", "contains"), o.optString("value", ""))
        if (c.field !in ALL_FIELDS) throw IllegalArgumentException("Unknown condition field: ${c.field}")
        if (c.op !in opsForField(c.field)) throw IllegalArgumentException("Unknown condition op: ${c.op}")
        out += c
    }
    return ConditionGroup(mode, out)
}

// Legacy rows held exactly one field/op/value. Unknown legacy values degrade
// to title/contains deterministically (the old SQL did the same), so a
// migrated row never becomes unmatchable; editors re-validate on save.
fun legacyGroup(field: String, op: String, value: String): ConditionGroup {
    val f = field.trim().lowercase()
    val safeField = if (f in ALL_FIELDS) f else "title"
    val safeOp = if (op.trim().lowercase() in opsForField(safeField)) op.trim().lowercase()
        else if (safeField in BOOL_FIELDS) "equals" else "contains"
    return ConditionGroup("all", listOf(Condition(safeField, safeOp, value)))
}

fun groupOrLegacy(matchMode: String, conditionsJson: String, field: String, op: String, value: String): ConditionGroup {
    if (conditionsJson.isNotBlank()) {
        try { return decodeGroup(conditionsJson) } catch (_: Exception) { /* fall through to legacy columns */ }
    }
    val legacy = legacyGroup(field, op, value)
    return if (matchMode == "any") legacy.copy(mode = "any") else legacy
}

fun SmartFolderEntity.group(): ConditionGroup = groupOrLegacy(matchMode, conditionsJson, field, op, value)
fun FilterRuleEntity.group(): ConditionGroup = groupOrLegacy(matchMode, conditionsJson, field, op, value)

fun fieldValue(field: String, a: ArticleEntity, feedTitle: String?): String = when (field) {
    "title" -> a.title
    "content" -> a.content
    "description" -> a.description
    "author" -> a.author
    "url" -> a.url
    "feed" -> feedTitle ?: ""
    "label" -> listOf(a.labels, a.folder ?: "").joinToString(",")
    "read" -> a.isRead.toString()
    "favorite" -> a.isFavorite.toString()
    else -> a.title
}

fun matchesCondition(c: Condition, a: ArticleEntity, feedTitle: String? = null): Boolean {
    if (c.field in BOOL_FIELDS) {
        val actual = if (c.field == "read") a.isRead else a.isFavorite
        val wanted = parseBool(c.value) ?: return false
        return if (c.op == "not_equals") actual != wanted else actual == wanted
    }
    val hay = fieldValue(c.field, a, feedTitle)
    return when (c.op) {
        "not_contains" -> !hay.contains(c.value, true)
        "equals" -> hay.equals(c.value, true)
        "starts_with" -> hay.startsWith(c.value, true)
        "ends_with" -> hay.endsWith(c.value, true)
        else -> hay.contains(c.value, true) // "contains"; validation rejects anything else on save
    }
}

fun matchesGroup(group: ConditionGroup, a: ArticleEntity, feedTitle: String? = null): Boolean =
    if (group.mode == "any") group.conditions.any { matchesCondition(it, a, feedTitle) }
    else group.conditions.all { matchesCondition(it, a, feedTitle) }

// Filter-rule application, in displayed (position) order. Repository and the
// tests both go through here so the screen order is the application order.
object RuleEngine {
    fun matches(rule: FilterRuleEntity, a: ArticleEntity, feedTitle: String? = null): Boolean =
        matchesGroup(rule.group(), a, feedTitle)

    // Returns null when a delete action fires. A matching rule with stop set
    // ends the pipeline for this article; later rules never see it. Move and
    // label have separate targets (labelTarget, falling back to the legacy
    // shared target); a blank move target is a no-op, never a folder clear.
    fun apply(start: ArticleEntity, rules: List<FilterRuleEntity>, feedTitle: String? = null): ArticleEntity? {
        var a = start
        val ordered = rules.sortedWith(compareBy({ it.position }, { it.id }))
        for (r in ordered) {
            if (!matches(r, a, feedTitle)) continue
            for (act in r.action.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
                when (act) {
                    "mark_read" -> a = a.copy(isRead = true)
                    "mark_favorite" -> a = a.copy(isFavorite = true)
                    "delete" -> return null
                    "move" -> r.target?.takeIf { it.isNotBlank() }?.let { t -> a = a.copy(folder = t) }
                    "label" -> (r.labelTarget ?: r.target)?.takeIf { it.isNotBlank() }?.let { t ->
                        a = a.copy(labels = (a.labels.split(",") + t).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(","))
                    }
                    "skip_notification" -> a = a.copy(labels = (a.labels.split(",") + "__no_notify").filter { it.isNotBlank() }.distinct().joinToString(","))
                }
            }
            if (r.stop) break
        }
        return a
    }
}
