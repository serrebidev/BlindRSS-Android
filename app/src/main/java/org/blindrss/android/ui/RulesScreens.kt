package org.blindrss.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.blindrss.android.R
import org.blindrss.android.data.*

// Compound Smart Folders and ordered filter rules (issue #3). Both editors
// share one condition-group editor and one validated model; filter rules run
// in the displayed (position) order shown here.

private fun opLabel(op: String): String = when (op) {
    "not_contains" -> "Does not contain"
    "equals" -> "Equals"
    "not_equals" -> "Is not"
    "starts_with" -> "Starts with"
    "ends_with" -> "Ends with"
    else -> "Contains"
}

private fun whenFieldChanged(old: Condition, field: String): Condition = when {
    field in BOOL_FIELDS -> old.copy(field = field, op = "equals", value = "true")
    old.field in BOOL_FIELDS -> old.copy(field = field, op = "contains", value = "")
    else -> old.copy(field = field)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConditionGroupEditor(mode: String, onMode: (String) -> Unit, conditions: List<Condition>, onConditions: (List<Condition>) -> Unit) {
    Row {
        FilterChip(mode == "all", { onMode("all") }, { Text("Match all") }, modifier = Modifier.semantics { contentDescription = "Match all conditions" })
        Spacer(Modifier.width(8.dp))
        FilterChip(mode == "any", { onMode("any") }, { Text("Match any") }, modifier = Modifier.semantics { contentDescription = "Match any condition" })
    }
    conditions.forEachIndexed { i, c ->
        Column(Modifier.padding(vertical = 6.dp)) {
            Text("Condition ${i + 1}", style = MaterialTheme.typography.titleSmall)
            LazyRow {
                items(ALL_FIELDS) { f ->
                    FilterChip(c.field == f,
                        { onConditions(conditions.mapIndexed { j, old -> if (j == i) whenFieldChanged(old, f) else old }) },
                        { Text(fieldLabel(f)) },
                        modifier = Modifier.padding(end = 6.dp).semantics { contentDescription = "Condition ${i + 1} field ${fieldLabel(f)}" })
                }
            }
            if (c.field in BOOL_FIELDS) {
                Row {
                    FilterChip(parseBool(c.value) == true,
                        { onConditions(conditions.mapIndexed { j, old -> if (j == i) old.copy(op = "equals", value = "true") else old }) },
                        { Text("Is true") },
                        modifier = Modifier.semantics { contentDescription = "Condition ${i + 1} is true" })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(parseBool(c.value) == false,
                        { onConditions(conditions.mapIndexed { j, old -> if (j == i) old.copy(op = "equals", value = "false") else old }) },
                        { Text("Is false") },
                        modifier = Modifier.semantics { contentDescription = "Condition ${i + 1} is false" })
                }
            } else {
                LazyRow {
                    items(TEXT_OPS) { op ->
                        FilterChip(c.op == op,
                            { onConditions(conditions.mapIndexed { j, old -> if (j == i) old.copy(op = op) else old }) },
                            { Text(opLabel(op)) },
                            modifier = Modifier.padding(end = 6.dp).semantics { contentDescription = "Condition ${i + 1} comparison ${opLabel(op)}" })
                    }
                }
                OutlinedTextField(c.value,
                    { v -> onConditions(conditions.mapIndexed { j, old -> if (j == i) old.copy(value = v) else old }) },
                    label = { Text("${fieldLabel(c.field)} text") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Condition ${i + 1} match text" }, singleLine = true)
            }
            TextButton(onClick = { onConditions(conditions.filterIndexed { j, _ -> j != i }.ifEmpty { listOf(Condition()) }) },
                Modifier.semantics { contentDescription = "Remove condition ${i + 1}" }) { Text("Remove condition") }
        }
    }
    Button(onClick = { onConditions(conditions + Condition()) },
        Modifier.semantics { contentDescription = "Add condition" }) { Text("Add condition") }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartFoldersScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("all") }
    var conditions by remember { mutableStateOf(listOf(Condition())) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val folders by remember { vm.repo.misc.observeSmart() }.collectAsState(emptyList())
    val feeds by vm.feeds.collectAsState()
    var selected by remember { mutableStateOf<SmartFolderEntity?>(null) }
    var matched by remember { mutableStateOf<List<ArticleEntity>>(emptyList()) }
    fun resetForm() { name = ""; mode = "all"; conditions = listOf(Condition()); editingId = null; error = null }
    fun loadFolder(f: SmartFolderEntity) {
        val g = f.group()
        name = f.name; mode = g.mode; conditions = g.conditions.ifEmpty { listOf(Condition()) }
        editingId = f.id; error = null
    }
    LaunchedEffect(selected?.id) {
        val f = selected ?: return@LaunchedEffect
        matched = withContext(Dispatchers.IO) {
            val titles = feeds.associate { it.id to it.title }
            vm.repo.articles.allFull().filter { matchesGroup(f.group(), it, titles[it.feedId]) }
        }
    }
    Scaffold(topBar = { TopAppBar(title = { Text("Smart Folders", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) { LiveAnnouncer(vm)
            OutlinedTextField(name, { name = it }, label = { Text("Folder name") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Smart folder name" })
            ConditionGroupEditor(mode, { mode = it }, conditions, { conditions = it })
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { contentDescription = "Error: ${error!!}" })
            Row {
                Button(onClick = {
                    val group = ConditionGroup(mode, conditions)
                    val problem = when {
                        name.isBlank() -> "Give the smart folder a name."
                        else -> validateGroup(group)
                    }
                    if (problem != null) { error = problem; vm.announce(problem); return@Button }
                    val n = name.trim(); val json = encodeGroup(group)
                    val first = group.conditions.first()
                    val editId = editingId
                    scope.launch(Dispatchers.IO) {
                        try {
                            if (editId != null) {
                                val cur = folders.firstOrNull { it.id == editId } ?: throw java.io.IOException("This smart folder no longer exists")
                                vm.repo.misc.updateSmart(cur.copy(name = n, matchMode = mode, conditionsJson = json, field = first.field, op = first.op, value = first.value))
                            } else vm.repo.misc.insertSmart(SmartFolderEntity(name = n, matchMode = mode, conditionsJson = json, field = first.field, op = first.op, value = first.value, position = folders.size))
                            withContext(Dispatchers.Main) { resetForm(); vm.announce("Smart folder saved: $n") }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { val m = "Could not save smart folder: ${e.message ?: e.javaClass.simpleName}"; error = m; vm.announce(m) }
                        }
                    }
                }, Modifier.semantics { contentDescription = if (editingId != null) "Save smart folder changes" else "Create smart folder" }) { Text(if (editingId != null) "Save changes" else "Create smart folder") }
                if (editingId != null) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { resetForm() }, Modifier.semantics { contentDescription = "Cancel editing smart folder" }) { Text("Cancel edit") }
                }
            }
            LazyColumn { items(folders, key = { it.id }) { f -> ActionListItem(f.name, f.group().describe(), "Smart folder ${f.name}, ${f.group().describe()}. Double tap to show results.", onOpen = { selected = f },
                actions = listOf(
                    "Show results" to { selected = f },
                    "Edit smart folder" to { loadFolder(f) },
                    "Delete smart folder" to { scope.launch(Dispatchers.IO) { try { vm.repo.misc.deleteSmart(f) } catch (_: Exception) {} } }
                )) } }
            selected?.let { f -> Text("Results for ${f.name}", Modifier.semantics { heading() }); ArticleList(matched, feeds, nav, vm, "No matching articles.", scopeKey = "smart:${f.id}") }
        }
    }
}

private val RULE_ACTIONS = listOf("mark_read" to "Mark read", "mark_favorite" to "Favorite", "delete" to "Delete", "move" to "Move", "label" to "Label", "skip_notification" to "Skip notify")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FiltersScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("all") }
    var conditions by remember { mutableStateOf(listOf(Condition())) }
    var actions by remember { mutableStateOf(setOf("mark_read")) }
    var moveTarget by remember { mutableStateOf("") }
    var labelTarget by remember { mutableStateOf("") }
    var stop by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(true) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val rules by remember { vm.repo.misc.observeRules() }.collectAsState(emptyList())
    fun resetForm() {
        name = ""; mode = "all"; conditions = listOf(Condition()); actions = setOf("mark_read")
        moveTarget = ""; labelTarget = ""; stop = false; enabled = true; editingId = null; error = null
    }
    fun loadRule(r: FilterRuleEntity) {
        val g = r.group()
        val acts = r.action.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        name = r.name; mode = g.mode; conditions = g.conditions.ifEmpty { listOf(Condition()) }
        actions = acts.ifEmpty { setOf("mark_read") }
        moveTarget = r.target ?: ""
        labelTarget = r.labelTarget ?: if ("label" in acts) (r.target ?: "") else ""
        stop = r.stop; enabled = r.enabled; editingId = r.id; error = null
    }
    fun moveRule(index: Int, delta: Int) {
        val target = index + delta
        if (target !in rules.indices) return
        val reordered = rules.toMutableList().also { val item = it.removeAt(index); it.add(target, item) }
        val movedName = reordered[target].name
        scope.launch(Dispatchers.IO) {
            try {
                vm.repo.db.withTransaction { reordered.forEachIndexed { i, r -> vm.repo.misc.setRulePosition(r.id, i) } }
                vm.announce("Rule $movedName moved to position ${target + 1} of ${reordered.size}")
            } catch (e: Exception) { vm.announce("Could not reorder rule: ${e.message ?: e.javaClass.simpleName}") }
        }
    }
    Scaffold(topBar = { TopAppBar(title = { Text("Filter Rules", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) { LiveAnnouncer(vm)
            Text("Rules run on new articles as they arrive, in the order shown.", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(name, { name = it }, label = { Text("Rule name") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Rule name" })
            ConditionGroupEditor(mode, { mode = it }, conditions, { conditions = it })
            Row { RULE_ACTIONS.forEach { (v, l) -> FilterChip(v in actions, { actions = if (v in actions) actions - v else actions + v }, { Text(l) }, modifier = Modifier.semantics { contentDescription = "Action $l" }) } }
            if ("move" in actions) OutlinedTextField(moveTarget, { moveTarget = it }, label = { Text("Move to category") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Move to category" })
            if ("label" in actions) OutlinedTextField(labelTarget, { labelTarget = it }, label = { Text("Label name") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Label name" })
            Row(verticalAlignment = Alignment.CenterVertically) { Switch(enabled, { enabled = it }, Modifier.semantics { contentDescription = "Rule enabled" }); Text("Rule enabled") }
            Row(verticalAlignment = Alignment.CenterVertically) { Switch(stop, { stop = it }, Modifier.semantics { contentDescription = "Stop processing further rules" }); Text("Stop processing further rules") }
            if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { contentDescription = "Error: ${error!!}" })
            Row {
                Button(onClick = {
                    val group = ConditionGroup(mode, conditions)
                    val problem = when {
                        name.isBlank() -> "Give the rule a name."
                        actions.isEmpty() -> "Choose at least one action."
                        "move" in actions && moveTarget.isBlank() -> "Move action needs a category."
                        "label" in actions && labelTarget.isBlank() -> "Label action needs a label name."
                        else -> validateGroup(group)
                    }
                    if (problem != null) { error = problem; vm.announce(problem); return@Button }
                    val n = name.trim(); val json = encodeGroup(group); val first = group.conditions.first()
                    val ac = RULE_ACTIONS.map { it.first }.filter { it in actions }.joinToString(",")
                    val mt = moveTarget.trim().ifBlank { null }; val lt = labelTarget.trim().ifBlank { null }
                    val st = stop; val en = enabled; val editId = editingId
                    scope.launch(Dispatchers.IO) {
                        try {
                            if (editId != null) {
                                val cur = rules.firstOrNull { it.id == editId } ?: throw java.io.IOException("This rule no longer exists")
                                vm.repo.misc.updateRule(cur.copy(name = n, matchMode = mode, conditionsJson = json, field = first.field, op = first.op, value = first.value, action = ac, target = mt, labelTarget = lt, enabled = en, stop = st))
                            } else vm.repo.misc.insertRule(FilterRuleEntity(name = n, matchMode = mode, conditionsJson = json, field = first.field, op = first.op, value = first.value, action = ac, target = mt, labelTarget = lt, enabled = en, stop = st, position = rules.size))
                            withContext(Dispatchers.Main) { resetForm(); vm.announce("Rule saved: $n") }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { val m = "Could not save rule: ${e.message ?: e.javaClass.simpleName}"; error = m; vm.announce(m) }
                        }
                    }
                }, Modifier.semantics { contentDescription = if (editingId != null) "Save rule changes" else "Create filter rule" }) { Text(if (editingId != null) "Save changes" else "Create rule") }
                if (editingId != null) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { resetForm() }, Modifier.semantics { contentDescription = "Cancel editing rule" }) { Text("Cancel edit") }
                }
            }
            LazyColumn { itemsIndexed(rules, key = { _, r -> r.id }) { index, r ->
                val summary = "${r.group().describe()} then ${r.action.replace(",", ", ")}" +
                    (if ("move" in r.action && !r.target.isNullOrBlank()) " to ${r.target}" else "") +
                    (if ("label" in r.action) " label ${(r.labelTarget ?: r.target) ?: ""}" else "") +
                    (if (r.stop) ". Stop." else "") + (if (r.enabled) "" else ". Disabled.")
                ActionListItem("${index + 1}. ${r.name}", summary, "Filter rule ${index + 1}, ${r.name}. $summary", onOpen = null,
                    actions = listOf(
                        "Edit rule" to { loadRule(r) },
                        "Move rule up" to { moveRule(index, -1) },
                        "Move rule down" to { moveRule(index, 1) },
                        (if (r.enabled) "Disable rule" else "Enable rule") to {
                            scope.launch(Dispatchers.IO) { try { vm.repo.misc.updateRule(r.copy(enabled = !r.enabled)) } catch (_: Exception) {} }
                        },
                        "Delete rule" to { scope.launch(Dispatchers.IO) { try { vm.repo.misc.deleteRule(r) } catch (_: Exception) {} } }
                    )) } }
        }
    }
}
