package org.blindrss.android.ui
import android.content.Intent
import android.net.Uri
import android.text.Html
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.blindrss.android.R
import org.blindrss.android.data.*
import org.blindrss.android.feed.FullText
import org.blindrss.android.feed.StructuredArticle
import org.blindrss.android.settings.ProviderType
import org.blindrss.android.settings.SettingsStore
import java.io.File
import java.text.DateFormat
import java.util.Date

fun shareText(ctx: android.content.Context, title: String, url: String) {
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$title\n$url"), "Share article"))
}
fun stripHtml(h: String, url: String = "") = FullText.toPlain(FullText.stripNprBoilerplate(h, url))

@Composable
fun LiveAnnouncer(vm: AppViewModel) {
    val msg by vm.announcements.collectAsState()
    Box(Modifier.size(1.dp).semantics { liveRegion = LiveRegionMode.Polite; contentDescription = msg }) {}
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ArticleRow(a: ArticleEntity, feeds: List<FeedEntity>, onOpen: () -> Unit, onReadInApp: () -> Unit = onOpen, vm: AppViewModel, prefs: ListReadingPrefs = ListReadingPrefs(),
    selectionMode: Boolean = false, selected: Boolean = false,
    onToggleSelect: (ArticleEntity) -> Unit = {}, onEnterSelection: (ArticleEntity) -> Unit = {},
    onRowFocused: (ArticleEntity) -> Unit = {}, focusRequester: FocusRequester? = null) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val feedTitle = feeds.firstOrNull { it.id == a.feedId }?.title ?: ""
    val dateStr = DateFormat.getDateInstance().format(Date(a.date))
    val canSave by vm.canSaveToIntegrations.collectAsState()
    // Optional delete confirmation (Settings > Sync > Delete behaviour).
    val confirmDelete by vm.repo.settings.confirmDelete.collectAsState(false)
    var askDelete by remember { mutableStateOf(false) }
    var askFormat by remember { mutableStateOf(false) }
    val doDelete = { if (confirmDelete) askDelete = true else vm.deleteArticle(a) }
    val downloaded = a.id in vm.downloadedIds.collectAsState().value
    val playable = vm.canPlay(a)
    // List rows arrive without content, so the spoken article text is loaded for rows on screen only.
    // With Save full text on, a row whose text is still the feed summary fetches the full article once.
    val full by produceState(a, a, prefs.readText) { if (prefs.readText) { value = try { vm.repo.articles.byId(a.id) } catch (_: Exception) { null } ?: a
        try { vm.repo.rowFullText(a.id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }?.let { value = it } } }
    // Reading order (user-configurable): title, source, info, article text, status.
    val speech = ListReading.articleSpeech(a.title, feedTitle, a.author, dateStr,
        stripHtml(full.description), stripHtml(full.content.ifBlank { full.description }),
        a.isRead, a.isFavorite, a.mediaUrl != null, prefs,
        SpeechStrings(ctx.getString(R.string.speech_read), ctx.getString(R.string.speech_unread),
            ctx.getString(R.string.speech_from), ctx.getString(R.string.speech_by),
            ctx.getString(R.string.speech_favorite), ctx.getString(R.string.speech_has_media),
            ctx.getString(R.string.speech_untitled)))
    val isSelected = selected
    Box(Modifier.fillMaxWidth()) {
        Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { if (it.isFocused) onRowFocused(a) }
            .semantics(mergeDescendants = true) {
            if (selectionMode) {
                // Real selected/toggleable state; read/favorite stay in the spoken text.
                // Double tap toggles, there is no open action in this mode.
                contentDescription = "$speech ${if (isSelected) "Selected." else "Not selected."} Double tap to ${if (isSelected) "remove from selection." else "select."}"
                stateDescription = if (isSelected) "Selected" else "Not selected"
                this.selected = isSelected
                toggleableState = if (isSelected) ToggleableState.On else ToggleableState.Off
                role = Role.Checkbox
                customActions = listOf(
                    CustomAccessibilityAction(if (isSelected) "Remove from selection" else "Select article") { onToggleSelect(a); true }
                )
            } else {
                contentDescription = "$speech Double tap to open. Double tap and hold for actions."
                // No stateDescription: TalkBack would speak read state on every row, ignoring the Read status setting.
                customActions = listOf(
                    CustomAccessibilityAction(if (a.isRead) "Mark unread" else "Mark read") { vm.setRead(a, !a.isRead); true },
                    CustomAccessibilityAction(if (a.isFavorite) "Remove favorite" else "Add favorite") { vm.toggleFavorite(a); true },
                    CustomAccessibilityAction("Open externally") { vm.openInBrowser(ctx, a); true },
                    CustomAccessibilityAction("Read in app") { onReadInApp(); true },
                    CustomAccessibilityAction("Read aloud") { vm.readAloud(a); true },
                    CustomAccessibilityAction("Share") { shareText(ctx, a.title, a.url); true },
                    CustomAccessibilityAction("Select article") { onEnterSelection(a); true },
                ) + listOfNotNull(if (canSave && a.remoteId != null) CustomAccessibilityAction("Save to integrations") { vm.saveToIntegrations(a); true } else null) + listOf(
                    CustomAccessibilityAction("Delete") { doDelete(); true }
                ) + (if (playable) listOf(
                    CustomAccessibilityAction("Play") { vm.play(a); true },
                    CustomAccessibilityAction("Play next") { vm.playNext(a); true },
                    CustomAccessibilityAction("Add to Up next") { vm.enqueue(a); true },
                    if (downloaded) CustomAccessibilityAction("Delete download") { vm.deleteDownload(a); true } else CustomAccessibilityAction("Download episode") { vm.download(a); true },
                CustomAccessibilityAction("Download as") { askFormat = true; true }
                ) else emptyList())
            }
        }.combinedClickable(onClick = { if (selectionMode) onToggleSelect(a) else onOpen() }, onLongClick = { if (selectionMode) onToggleSelect(a) else menu = true })) {
            Column(Modifier.padding(12.dp)) {
                if (selectionMode) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(selected, { onToggleSelect(a) }, Modifier.semantics { contentDescription = if (selected) "Selected" else "Not selected" })
                    Text(if (selected) "Selected" else "Not selected", style = MaterialTheme.typography.labelLarge)
                }
                Text(a.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                if (feedTitle.isNotEmpty()) Text(feedTitle, style = MaterialTheme.typography.labelMedium)
                Text(dateStr, style = MaterialTheme.typography.labelSmall)
                if (a.description.isNotBlank()) Text(stripHtml(a.description).take(160), style = MaterialTheme.typography.bodySmall, maxLines = 2)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem({ Text(if (a.isRead) "Mark unread" else "Mark read") }, { menu = false; vm.setRead(a, !a.isRead) })
            DropdownMenuItem({ Text(if (a.isFavorite) "Remove favorite" else "Add favorite") }, { menu = false; vm.toggleFavorite(a) })
            if (playable) {
                DropdownMenuItem({ Text("Play") }, { menu = false; vm.play(a) })
                DropdownMenuItem({ Text("Play next") }, { menu = false; vm.playNext(a) })
                DropdownMenuItem({ Text("Add to Up next") }, { menu = false; vm.enqueue(a) })
                if (downloaded) DropdownMenuItem({ Text("Delete download") }, { menu = false; vm.deleteDownload(a) })
                else DropdownMenuItem({ Text("Download episode") }, { menu = false; vm.download(a) })
                DropdownMenuItem({ Text("Download as...") }, { menu = false; askFormat = true })
            }
            DropdownMenuItem({ Text("Open externally") }, { menu = false; vm.openInBrowser(ctx, a) })
            DropdownMenuItem({ Text("Read in app") }, { menu = false; onReadInApp() })
            DropdownMenuItem({ Text("Read aloud") }, { menu = false; vm.readAloud(a) })
            DropdownMenuItem({ Text("Share") }, { menu = false; shareText(ctx, a.title, a.url) })
            DropdownMenuItem({ Text("Select article") }, { menu = false; onEnterSelection(a) })
            if (canSave && a.remoteId != null) DropdownMenuItem({ Text("Save to integrations") }, { menu = false; vm.saveToIntegrations(a) })
            DropdownMenuItem({ Text("Delete") }, { menu = false; doDelete() })
        }
    }
    if (askDelete) AlertDialog(onDismissRequest = { askDelete = false }, title = { Text("Delete this article?") }, text = { Text(a.title) },
        confirmButton = { TextButton({ askDelete = false; vm.deleteArticle(a) }) { Text("Delete") } },
        dismissButton = { TextButton({ askDelete = false }) { Text("Cancel") } })
    if (askFormat) DownloadAsDialog(vm, a) { askFormat = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArticleList(articles: List<ArticleEntity>, feeds: List<FeedEntity>, nav: NavController, vm: AppViewModel, emptyText: String,
    scopeKey: String = "all", lockedRead: ReadFilter? = null, lockMedia: Boolean = false) {
    val ctx = LocalContext.current
    val prefs by vm.repo.settings.listPrefs.collectAsState(ListReadingPrefs())
    val collapseTitles by vm.repo.settings.flag("collapse_duplicate_titles", false).collectAsState(false)
    val sortPrefs by vm.repo.settings.articleSort.collectAsState(ArticleSortPrefs())
    val scope = rememberCoroutineScope()
    // Per-view filter state, saved across rotation and reset when the scope
    // (mode, feed, search query, smart folder, category) changes. Mode views
    // lock the dimension that defines them: a persisted "read only" filter
    // must never silently empty the Unread view, nor re-filter Podcasts.
    var showControls by rememberSaveable(scopeKey) { mutableStateOf(false) }
    var readFilterName by rememberSaveable(scopeKey) { mutableStateOf(ReadFilter.ALL.name) }
    var mediaFilterName by rememberSaveable(scopeKey) { mutableStateOf(MediaFilter.ALL.name) }
    val readFilter = lockedRead ?: runCatching { ReadFilter.valueOf(readFilterName) }.getOrDefault(ReadFilter.ALL)
    val mediaFilter = if (lockMedia) MediaFilter.ALL else runCatching { MediaFilter.valueOf(mediaFilterName) }.getOrDefault(MediaFilter.ALL)
    val feedTitles = remember(feeds) { feeds.associate { it.id to it.title } }
    // Sort/filter runs off the main thread; the whole library is in memory.
    val displayed by produceState(initialValue = articles, articles, sortPrefs, readFilter, mediaFilter, feedTitles, collapseTitles) {
        value = withContext(Dispatchers.Default) { applyListQuery(articles, feedTitles, sortPrefs, readFilter, mediaFilter, { vm.canPlay(it) }, collapseDuplicates = collapseTitles) }
    }
    var pendingCountAnnounce by remember { mutableStateOf(false) }
    LaunchedEffect(displayed) { if (pendingCountAnnounce) { pendingCountAnnounce = false; vm.announce("${displayed.size} articles shown.") } }
    // Selection state is scoped and saved; ids that leave the underlying
    // list are pruned, and the count acted on is always the selection
    // intersected with what is currently displayed.
    var selecting by rememberSaveable(scopeKey) { mutableStateOf(false) }
    var selectedIdsList by rememberSaveable(scopeKey) { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(articles) {
        val present = articles.map { it.id }.toSet()
        val pruned = selectedIdsList.filter { it in present }.toSet()
        if (pruned != selectedIdsList) selectedIdsList = pruned
    }
    val selectedIds = selectedIdsList.toSet()
    val effectiveSelected = remember(displayed, selectedIdsList) { displayed.filter { it.id in selectedIds } }
    fun toggleSelect(a: ArticleEntity) {
        val now = if (a.id in selectedIds) selectedIdsList - a.id else selectedIdsList + a.id
        selectedIdsList = now
        val shown = displayed.count { it.id in now }
        vm.announce("${if (a.id in now) "Selected" else "Removed from selection"}: ${a.title}. $shown selected.")
    }
    // Focus anchor: remember the row TalkBack was on; when it disappears
    // (mark read in Unread, delete, filter change) move focus to the nearest
    // surviving row and scroll it into view. Rows are keyed by id, so a
    // surviving row keeps its node across reshuffles.
    val listState = rememberLazyListState()
    val focusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    var anchorId by rememberSaveable(scopeKey) { mutableStateOf("") }
    var anchorIndex by rememberSaveable(scopeKey) { mutableStateOf(0) }
    var previousIds by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(displayed) {
        val ids = displayed.map { it.id }
        if (ids.isNotEmpty() && anchorId.isNotEmpty() && anchorId !in ids && previousIds.isNotEmpty()) {
            val target = nearestSurvivorIndex(ids, previousIds, anchorIndex)
            if (target >= 0) {
                listState.scrollToItem(target)
                anchorId = ids[target]; anchorIndex = target
                try { focusRequesters[ids[target]]?.requestFocus() } catch (_: Exception) {}
            }
        } else if (anchorId.isNotEmpty() && anchorId in ids) {
            anchorIndex = ids.indexOf(anchorId)
        }
        previousIds = ids
    }
    BackHandler(enabled = selecting) {
        selecting = false; selectedIdsList = emptySet()
        vm.announce("Selection mode exited. No articles selected.")
    }
    val deleteBehaviour by vm.repo.settings.deleteBehaviour.collectAsState("TOMBSTONE")
    val deleteTarget by vm.repo.settings.deleteMoveTarget.collectAsState("Uncategorized")
    var askBulkDelete by remember { mutableStateOf(false) }
    if (askBulkDelete) AlertDialog(onDismissRequest = { askBulkDelete = false },
        title = { Text("Delete selected articles?") },
        text = { Text("${effectiveSelected.size} selected articles. " + when (deleteBehaviour) {
            "PERMANENT" -> "They will be permanently deleted and cannot be undone."
            "MOVE" -> "They will be moved to $deleteTarget."
            else -> "They will be moved to Deleted Articles, where they can be restored." }) },
        confirmButton = { TextButton({ askBulkDelete = false; val items = effectiveSelected; selectedIdsList = emptySet(); selecting = false; vm.bulkDelete(items) }) { Text("Delete") } },
        dismissButton = { TextButton({ askBulkDelete = false }) { Text("Cancel") } })
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showControls = !showControls }, Modifier.semantics { contentDescription = if (showControls) "Hide sort and filter controls" else "Show sort and filter controls" }) { Text(if (showControls) "Hide sort and filter" else "Sort and filter") }
            if (!selecting) OutlinedButton(onClick = { selecting = true; vm.announce("Selection mode. Double tap articles to select them. ${effectiveSelected.size} selected.") }, Modifier.semantics { contentDescription = "Select articles for bulk actions" }) { Text("Select articles") }
        }
        if (showControls) Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text("Sort by", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(ArticleSortField.values().toList()) { f ->
                    FilterChip(sortPrefs.field == f, { pendingCountAnnounce = true; scope.launch { vm.repo.settings.setArticleSort(sortPrefs.copy(field = f)) }; vm.announce("Sorted by ${f.label}") },
                        { Text(f.label) }, modifier = Modifier.semantics { contentDescription = "Sort by ${f.label}" })
                }
            }
            val otherDirection = if (sortPrefs.direction == SortDirection.DESCENDING) SortDirection.ASCENDING else SortDirection.DESCENDING
            TextButton(onClick = { pendingCountAnnounce = true; scope.launch { vm.repo.settings.setArticleSort(sortPrefs.copy(direction = otherDirection)) }; vm.announce("Sort ${otherDirection.label.lowercase()}") },
                Modifier.semantics { contentDescription = "Sort direction ${sortPrefs.direction.label}. Activate to switch to ${otherDirection.label.lowercase()}" }) { Text("Direction: ${sortPrefs.direction.label} — switch to ${otherDirection.label.lowercase()}") }
            if (lockedRead == null) {
                Text("Read filter", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ReadFilter.values().toList()) { r ->
                        FilterChip(readFilter == r, { readFilterName = r.name; pendingCountAnnounce = true },
                            { Text(r.label) }, modifier = Modifier.semantics { contentDescription = "Read filter ${r.label}" })
                    }
                }
            }
            if (!lockMedia) {
                Text("Media filter", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(MediaFilter.values().toList()) { m ->
                        FilterChip(mediaFilter == m, { mediaFilterName = m.name; pendingCountAnnounce = true },
                            { Text(m.label) }, modifier = Modifier.semantics { contentDescription = "Media filter ${m.label}" })
                    }
                }
            }
        }
        if (selecting) Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text("${effectiveSelected.size} selected", Modifier.semantics { heading(); contentDescription = "${effectiveSelected.size} articles selected" }, style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { selectedIdsList = displayed.map { it.id }.toSet(); vm.announce("${displayed.size} articles selected.") },
                Modifier.semantics { contentDescription = "Select all ${displayed.size} articles in this list" }) { Text("Select all in list") }
            OutlinedButton(onClick = { selectedIdsList = emptySet(); vm.announce("Selection cleared.") },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Clear selection" }) { Text("Clear selection") }
            Button(onClick = { val items = effectiveSelected; selectedIdsList = emptySet(); vm.bulkSetRead(items, true) },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Mark ${effectiveSelected.size} selected articles read" }) { Text("Mark selected read") }
            Button(onClick = { val items = effectiveSelected; selectedIdsList = emptySet(); vm.bulkSetRead(items, false) },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Mark ${effectiveSelected.size} selected articles unread" }) { Text("Mark selected unread") }
            Button(onClick = { val items = effectiveSelected; selectedIdsList = emptySet(); vm.bulkSetFavorite(items, true) },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Favorite ${effectiveSelected.size} selected articles" }) { Text("Favorite selected") }
            Button(onClick = { val items = effectiveSelected; selectedIdsList = emptySet(); vm.bulkSetFavorite(items, false) },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Remove favorite from ${effectiveSelected.size} selected articles" }) { Text("Remove favorite from selected") }
            Button(onClick = { askBulkDelete = true },
                enabled = effectiveSelected.isNotEmpty(), modifier = Modifier.semantics { contentDescription = "Delete ${effectiveSelected.size} selected articles" }) { Text("Delete selected") }
            OutlinedButton(onClick = { selecting = false; selectedIdsList = emptySet(); vm.announce("Selection mode exited. No articles selected.") },
                Modifier.semantics { contentDescription = "Exit selection mode" }) { Text("Exit selection mode") }
        }
        if (articles.isEmpty()) {
            Text(emptyText, Modifier.padding(16.dp).semantics { contentDescription = emptyText })
        } else if (displayed.isEmpty()) {
            Text("No articles match the current filters. The filters hid every article in this list.", Modifier.padding(16.dp).semantics { contentDescription = "No articles match the current filters. The filters hid every article in this list." })
            OutlinedButton(onClick = { if (lockedRead == null) readFilterName = ReadFilter.ALL.name; if (!lockMedia) mediaFilterName = MediaFilter.ALL.name; pendingCountAnnounce = true },
                Modifier.padding(horizontal = 16.dp).semantics { contentDescription = "Clear read and media filters" }) { Text("Clear filters") }
        } else {
            LazyColumn(state = listState) {
                items(displayed, key = { it.id }) { a ->
                    ArticleRow(a, feeds, onOpen = { vm.openArticle(ctx, a, nav) }, onReadInApp = { nav.navigate("reader/${Uri.encode(a.id)}") }, vm = vm, prefs = prefs,
                        selectionMode = selecting, selected = a.id in selectedIds,
                        onToggleSelect = { toggleSelect(it) },
                        onEnterSelection = { selecting = true; selectedIdsList = setOf(it.id); vm.announce("Selection mode. Selected: ${it.title}. 1 selected.") },
                        onRowFocused = { anchorId = it.id; anchorIndex = displayed.indexOfFirst { row -> row.id == it.id }.coerceAtLeast(0) },
                        focusRequester = focusRequesters.getOrPut(a.id) { FocusRequester() })
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun FeedRow(f: FeedEntity, cat: String, nav: NavController, vm: AppViewModel) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        ListItem(headlineContent = { Text(f.title) }, supportingContent = { Text(f.url) },
            modifier = Modifier.combinedClickable(onClick = { nav.navigate("articles/feed/${f.id}") }, onLongClick = { menu = true })
                .semantics(mergeDescendants = true) {
                    contentDescription = "Feed ${f.title}, category $cat.${if (f.muted) " Notifications muted." else ""} ${f.lastError?.let { "Error: $it. " } ?: ""}Double tap to open. Double tap and hold for actions."
                    role = Role.Button
                    customActions = listOf(
                        CustomAccessibilityAction("Edit feed") { nav.navigate("feed/edit/${f.id}"); true },
                        CustomAccessibilityAction(if (f.muted) "Unmute notifications" else "Mute notifications") { vm.toggleMute(f); true },
                        CustomAccessibilityAction("Mark feed read") { vm.markFeedRead(f); true },
                        CustomAccessibilityAction("Delete feed") { vm.deleteFeed(f); true }
                    )
                })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem({ Text("Edit feed") }, { menu = false; nav.navigate("feed/edit/${f.id}") })
            DropdownMenuItem({ Text(if (f.muted) "Unmute notifications" else "Mute notifications") }, { menu = false; vm.toggleMute(f) })
            DropdownMenuItem({ Text("Mark feed read") }, { menu = false; vm.markFeedRead(f) })
            DropdownMenuItem({ Text("Delete feed") }, { menu = false; vm.deleteFeed(f) })
        }
    }
}

// One TalkBack stop per folder node (issue #8). `cat` is the encoded path
// identity and `feeds` the whole branch; the spoken text gives the leaf name,
// tree level, parent folder and branch/direct counts so duplicate leaf names
// under different parents are distinguishable. Double tap opens the branch's
// articles (descendants included); expand, play and download are actions.
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun CategoryRow(cat: String, feeds: List<FeedEntity>, open: Boolean, nav: NavController, vm: AppViewModel, onToggle: () -> Unit, level: Int = 1, directCount: Int = feeds.size) {
    var menu by remember { mutableStateOf(false) }
    val canDownload by vm.repo.settings.categoryDownloads.collectAsState(false)
    val leaf = FolderPath.leafOf(cat)
    val parentSegs = FolderPath.decode(cat).dropLast(1)
    val actions = listOf((if (open) "Collapse" else "Expand") to onToggle, "Play category" to { vm.playCategory(FolderPath.display(cat), feeds) }) +
        (if (canDownload) listOf("Download category" to { vm.downloadCategory(FolderPath.display(cat), feeds) }) else emptyList())
    val branchCount = if (feeds.size == 1) "1 feed in branch" else "${feeds.size} feeds in branch"
    val directText = if (directCount != feeds.size) ", $directCount directly here" else ""
    val where = if (parentSegs.isEmpty()) "top level" else "in ${FolderPath.display(parentSegs)}"
    Box(Modifier.fillMaxWidth().padding(start = ((level - 1) * 16).dp)) {
        ListItem(headlineContent = { Text(leaf) }, supportingContent = { Text("$branchCount$directText") }, leadingContent = { Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null) },
            modifier = Modifier.combinedClickable(onClick = { nav.navigate("categories/${Uri.encode(cat)}") }, onLongClick = { menu = true })
                .semantics(mergeDescendants = true) {
                    contentDescription = "Folder $leaf, level $level, $where, $branchCount$directText. Double tap to open. Double tap and hold for actions."
                    stateDescription = if (open) "Expanded" else "Collapsed"
                    role = Role.Button
                    customActions = actions.map { (label, act) -> CustomAccessibilityAction(label) { act(); true } }
                })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(nav: NavController, vm: AppViewModel) {
    val feeds by vm.feeds.collectAsState(); val unread by vm.unreadCount.collectAsState()
    val categoryRows by vm.folders.collectAsState()
    val pendingUpdate by vm.appUpdate.collectAsState()
    var menu by remember { mutableStateOf(false) }
    // Open by URL dialogs (desktop Open Article / Open Media by URL).
    var openUrlKind by remember { mutableStateOf<String?>(null) }; var openUrlText by remember { mutableStateOf("") }
    // Categories start collapsed; expanding is a row action.
    var expanded by rememberSaveable { mutableStateOf(setOf<String>()) }
    Scaffold(topBar = { TopAppBar(title = { Text("BlindRSS", Modifier.semantics { heading() }) }, actions = {
        IconButton(onClick = { vm.refreshAll() }, Modifier.semantics { contentDescription = "Refresh all feeds" }) { Icon(Icons.Filled.Refresh, null) }
        Box { IconButton(onClick = { menu = true }, Modifier.semantics { contentDescription = "More options menu" }) { Icon(Icons.Filled.MoreVert, null) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.add_feed)) }, { menu = false; nav.navigate("addfeed") })
                DropdownMenuItem({ Text(stringResource(R.string.search)) }, { menu = false; nav.navigate("search") })
                DropdownMenuItem({ Text(stringResource(R.string.video_search_title)) }, { menu = false; nav.navigate("videosearch") })
                DropdownMenuItem({ Text("Open article by URL") }, { menu = false; openUrlText = ""; openUrlKind = "article" })
                DropdownMenuItem({ Text("Open media by URL") }, { menu = false; openUrlText = ""; openUrlKind = "media" })
                DropdownMenuItem({ Text("Mark all read") }, { menu = false; vm.markAllRead() })
                DropdownMenuItem({ Text("User guide") }, { menu = false; nav.navigate("help") })
                DropdownMenuItem({ Text("Settings") }, { menu = false; nav.navigate("settings") })
            } }
    }) }) { pad ->
        Column(Modifier.padding(pad)) {
            LiveAnnouncer(vm)
            pendingUpdate?.let { AppUpdateDialog(vm, it) }
            Text(stringResource(R.string.unread_articles, unread), Modifier.padding(16.dp).semantics { contentDescription = "$unread unread articles" })
            val views = listOf(Triple(stringResource(R.string.all_articles), "articles/all", Icons.AutoMirrored.Filled.List), Triple(stringResource(R.string.unread), "articles/unread", Icons.Filled.MarkEmailUnread), Triple(stringResource(R.string.read_articles), "articles/read", Icons.Filled.MarkEmailRead), Triple(stringResource(R.string.favorites), "articles/favorites", Icons.Filled.Star), Triple(stringResource(R.string.categories_and_labels), "categories", Icons.AutoMirrored.Filled.Label), Triple(stringResource(R.string.discover_sources), "discover", Icons.Filled.Explore), Triple(stringResource(R.string.video_search_title), "videosearch", Icons.Filled.OndemandVideo), Triple("YouTube home", "ythome", Icons.Filled.PlayCircle), Triple(stringResource(R.string.deleted_articles), "deleted", Icons.Filled.Delete), Triple(stringResource(R.string.feeds_with_errors), "errors", Icons.Filled.Error), Triple(stringResource(R.string.smart_folders), "smart", Icons.Filled.Folder), Triple(stringResource(R.string.filter_rules), "filters", Icons.Filled.FilterList), Triple(stringResource(R.string.podcast_episodes), "articles/podcasts", Icons.Filled.Podcasts), Triple(stringResource(R.string.player_title), "player", Icons.Filled.PlayCircle))
            val folderTree = remember(feeds, categoryRows) { FolderTree.build(feeds, vm.repo.folders.pathsFromRows(categoryRows)) }
            val visibleRows = remember(folderTree, expanded) { FolderTree.flattenVisible(folderTree, expanded) }
            LazyColumn {
                items(views) { (label, route, icon) ->
                    ListItem(headlineContent = { Text(label) }, leadingContent = { Icon(icon, null) }, modifier = Modifier.clickable { nav.navigate(route) }.semantics { contentDescription = "Open $label"; role = Role.Button })
                    HorizontalDivider()
                }
                items(visibleRows, key = { row -> if (row is FolderNode) "folder-${row.encoded}" else "feed-${(row as FeedEntity).id}" }) { row ->
                    if (row is FolderNode) {
                        val open = row.encoded in expanded
                        CategoryRow(row.encoded, row.branchFeeds, open, nav, vm, onToggle = { expanded = if (open) expanded - row.encoded else expanded + row.encoded }, level = row.level, directCount = row.directFeeds.size)
                    } else {
                        val f = row as FeedEntity
                        FeedRow(f, FolderPath.display(f.category), nav, vm)
                    }
                }
            }
        }
    }
    openUrlKind?.let { kind -> AlertDialog(onDismissRequest = { openUrlKind = null },
        title = { Text(if (kind == "media") "Open media by URL" else "Open article by URL") },
        text = { OutlinedTextField(openUrlText, { openUrlText = it }, label = { Text("URL") }, singleLine = true, modifier = Modifier.semantics { contentDescription = "URL to open" }) },
        confirmButton = { TextButton({ val u = openUrlText.trim(); openUrlKind = null
            if (u.isNotEmpty()) { if (kind == "media") { vm.openMediaUrl(u); nav.navigate("player") } else nav.navigate("openarticle/${Uri.encode(u)}") } }) { Text("Open") } },
        dismissButton = { TextButton({ openUrlKind = null }) { Text("Cancel") } }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArticlesScreen(nav: NavController, vm: AppViewModel, mode: String) {
    val ctx = LocalContext.current
    val feeds by vm.feeds.collectAsState()
    val flow = remember(mode) { when (mode) { "unread" -> vm.repo.articles.observeUnread(); "read" -> vm.repo.articles.observeRead(); "favorites" -> vm.repo.articles.observeFavorites(); "podcasts" -> vm.repo.articles.observePodcasts(); else -> vm.repo.articles.observeAll() } }
    val articles by flow.collectAsState(emptyList())
    val title = when (mode) { "unread" -> "Unread"; "read" -> "Read"; "favorites" -> "Favorites"; "podcasts" -> "Podcast Episodes"; else -> "All Articles" }
    Scaffold(topBar = { TopAppBar(title = { Text(title, Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }, actions = { IconButton(onClick = { vm.markAllRead() }, Modifier.semantics { contentDescription = "Mark all read" }) { Icon(Icons.Filled.DoneAll, null) } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm); ArticleList(articles, feeds, nav, vm, "No articles. Add a feed or refresh.", scopeKey = "mode:$mode", lockedRead = when (mode) { "unread" -> ReadFilter.UNREAD; "read" -> ReadFilter.READ; else -> null }, lockMedia = mode == "podcasts") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedArticlesScreen(nav: NavController, vm: AppViewModel, feedId: Long) {
    val ctx = LocalContext.current
    val feeds by vm.feeds.collectAsState()
    val articles by remember(feedId) { vm.repo.articles.observeByFeed(feedId) }.collectAsState(emptyList())
    val feed = feeds.firstOrNull { it.id == feedId }
    // Per-feed refresh lives here, one deliberate step in from Home, so it is never hit by accident while flicking through Home rows.
    Scaffold(topBar = { TopAppBar(title = { Text(feed?.title ?: "Feed", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }, actions = { feed?.let { f -> IconButton(onClick = { vm.refreshFeed(f) }, Modifier.semantics { contentDescription = "Refresh feed" }) { Icon(Icons.Filled.Refresh, null) }
        IconButton(onClick = { vm.recoverArchive(f) }, Modifier.semantics { contentDescription = "Recover podcast archive from the Wayback Machine" }) { Icon(Icons.Filled.History, null) } } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm)
            // The feed's own published description, when it provides one.
            feed?.description?.takeIf { it.isNotBlank() }?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
            // Podcast archive status, retry and batch download, in reading
            // order for TalkBack. Recovered episodes themselves are ordinary
            // rows in the list below; this is only the status surface.
            feed?.let { f ->
                val archive by remember(f.id, f.url) { vm.repo.settings.archiveStateFlow(f.id, f.url) }.collectAsState(SettingsStore.ArchiveState())
                if (archive.status.isNotBlank()) {
                    Text(archive.status, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.padding(horizontal = 16.dp)) {
                        TextButton(onClick = { vm.recoverArchive(f) }) { Text("Retry archive recovery") }
                        if (articles.any { "__archive" in it.labels.split(",") })
                            TextButton(onClick = { vm.downloadArchive(f) }) { Text("Download recovered episodes") }
                    }
                }
            }
            ArticleList(articles, feeds, nav, vm, "No articles in this feed yet. Use Refresh feed at the top to check for new articles.", scopeKey = "feed:$feedId") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(nav: NavController, vm: AppViewModel, articleId: String) {
    val article by remember(articleId) { vm.repo.articles.observeById(articleId) }.collectAsState(null)
    val ctx = LocalContext.current
    var fullText by remember(articleId) { mutableStateOf<String?>(null) }
    var loadingFull by remember(articleId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.article), Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }, actions = {
        article?.let { a ->
            IconButton(onClick = { vm.readAloud(a) }, Modifier.semantics { contentDescription = ctx.getString(R.string.read_aloud) }) { Icon(Icons.Filled.RecordVoiceOver, null) }
            IconButton(onClick = { shareText(ctx, a.title, a.url) }, Modifier.semantics { contentDescription = ctx.getString(R.string.share_article) }) { Icon(Icons.Filled.Share, null) }
            if (vm.canSaveToIntegrations.collectAsState().value && a.remoteId != null) IconButton(onClick = { vm.saveToIntegrations(a) }, Modifier.semantics { contentDescription = "Save to integrations" }) { Icon(Icons.Filled.BookmarkAdd, null) }
            IconButton(onClick = { vm.openInBrowser(ctx, a) }, Modifier.semantics { contentDescription = "Open original article externally" }) { Icon(Icons.Filled.OpenInBrowser, null) }
        }
    }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            LiveAnnouncer(vm)
            val a = article
            if (a == null) { Text("Loading article") } else {
                LaunchedEffect(a.id) { if (!a.isRead) vm.setRead(a, true)
                    if (vm.repo.settings.articleOpenMode.first() == "FULL_TEXT" && fullText == null) { loadingFull = true; vm.loadFullText(a) { t -> if (t != null && stripHtml(t, a.url).length > stripHtml(a.content.ifBlank { a.description }, a.url).length) fullText = t; loadingFull = false } } }
                val rawBody = fullText ?: a.content.ifBlank { a.description }
                val bodyHtml = remember(rawBody, a.url) { FullText.stripNprBoilerplate(rawBody, a.url) }
                // Reader presentation toggles (Settings > Reading; off by default).
                val rBullets by vm.repo.settings.readerBullets.collectAsState(false)
                val rQuotes by vm.repo.settings.readerQuotes.collectAsState(false)
                val rLinks by vm.repo.settings.readerLinkTargets.collectAsState(false)
                val rAlt by vm.repo.settings.readerImageAlt.collectAsState(false)
                // Boolean? with null initial: while DataStore has not
                // emitted, the stored value is unknown. Assuming true here
                // flashed the structured reader (and its parse) for users
                // who stored it off.
                val rStructured by vm.repo.settings.readerStructured.map { it as Boolean? }.collectAsState(null)
                val presentation = remember(rBullets, rQuotes, rLinks, rAlt) { FullText.Presentation(rBullets, rQuotes, rLinks, rAlt) }
                // Structured parse off the main thread. null state = still
                // parsing; a null parts list = fell back to the plain reader.
                // produceState keeps its previous value while a reparse runs
                // after a key change, so the settled state is only the one
                // whose key matches the current inputs; a mismatched state
                // is still-parsing and its stale parts are never shown.
                val parseKey = StructuredParseKey(bodyHtml, a.url, rStructured == true, presentation)
                val structuredState by produceState<StructuredParse?>(null, parseKey) {
                    value = if (!parseKey.structured) StructuredParse(parseKey, null)
                        else StructuredParse(parseKey, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { StructuredArticle.parse(bodyHtml, a.url, presentation) })
                }
                val settledState = structuredState?.takeIf { it.key == parseKey }
                val structuredParts = if (rStructured == true) settledState?.parts?.takeIf { it.isNotEmpty() } else null
                val useStructured = rStructured == true && structuredParts != null
                // Settling while the stored flag is unknown or the parse for
                // the current inputs has not landed: emit no body row at
                // all (no stale parts, no "Preparing" stop that vanishes,
                // no wrong "No article text" stop for a non-empty article).
                val settling = rStructured == null || (rStructured == true && settledState == null)
                val wantPlain = !useStructured && !settling
                val styledBlocks = remember(bodyHtml, presentation, wantPlain) { if (!wantPlain) emptyList() else FullText.blocksStyled(bodyHtml, presentation) }
                // Translation (Settings > Reading) works on the unstyled blocks and is
                // only ever offered per article on demand, never automatic on open.
                // Deliberate integration choice: a shown translation renders as plain
                // paragraph blocks in BOTH reader modes, so translated headings stay
                // heading stops and no list/table semantics are half-translated. The
                // original structured view is untouched underneath and returns in one
                // toggle via the Show original control in the fetch item below.
                val origBlocks = remember(bodyHtml) { FullText.blocks(bodyHtml) }
                val trState = rememberArticleTranslation()
                LaunchedEffect(bodyHtml) { trState.reset() }
                val showingTranslated = trState.showingTranslated && trState.translatedBlocks != null
                val translatedShown = remember(trState.translatedBlocks, rBullets, rQuotes) {
                    trState.translatedBlocks?.withPresentation(FullText.Presentation(rBullets, rQuotes)) ?: emptyList()
                }
                val blocks = if (showingTranslated) translatedShown else styledBlocks
                val rowCount = if (useStructured && !showingTranslated) structuredParts!!.size else blocks.size
                // Reading position, the desktop status bar's "Line X of Y" as
                // an Android readout: the three fixed rows (title, buttons,
                // fetch) precede the body rows in the list. The unit is the
                // structured row (a whole table is one row) in structured
                // mode, the paragraph block in plain mode.
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                val firstVisible by remember { derivedStateOf { listState.firstVisibleItemIndex } }
                val readingPos = (firstVisible - 2).coerceIn(1, maxOf(1, rowCount))
                LazyColumn(state = listState) {
                    item { Text(if (showingTranslated && !trState.translatedTitle.isNullOrBlank()) trState.translatedTitle!! else a.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() }); Text(DateFormat.getDateTimeInstance().format(Date(a.date)), style = MaterialTheme.typography.labelMedium); if (a.author.isNotBlank()) Text("By ${a.author}", style = MaterialTheme.typography.labelMedium); if (rowCount > 1) Text(if (useStructured && !showingTranslated) stringResource(R.string.reading_position_part, readingPos, rowCount) else stringResource(R.string.reading_position, readingPos, rowCount), style = MaterialTheme.typography.labelMedium, modifier = Modifier.semantics { contentDescription = "Reading position: ${if (useStructured && !showingTranslated) "part" else "paragraph"} $readingPos of $rowCount" }) }
                    item { Row { Button(onClick = { vm.toggleFavorite(a) }, Modifier.semantics { contentDescription = if (a.isFavorite) "Remove favorite" else "Add favorite" }) { Text(if (a.isFavorite) stringResource(R.string.unfavorite) else stringResource(R.string.favorite)) }; Spacer(Modifier.width(8.dp)); Button(onClick = { vm.setRead(a, !a.isRead) }, Modifier.semantics { contentDescription = if (a.isRead) ctx.getString(R.string.mark_unread) else ctx.getString(R.string.mark_read) }) { Text(if (a.isRead) stringResource(R.string.mark_unread) else stringResource(R.string.mark_read)) }; if (a.mediaUrl != null) { Spacer(Modifier.width(8.dp)); Button(onClick = { vm.play(a); nav.navigate("player") }, Modifier.semantics { contentDescription = "Play media" }) { Text(stringResource(R.string.play)) } } } }
                    item { Column { Button(onClick = { loadingFull = true; vm.loadFullText(a, fresh = true) { t -> if (t != null) fullText = t; loadingFull = false } }, Modifier.semantics { contentDescription = "Fetch full article text" }) { Text(if (loadingFull) "Fetching full text..." else if (fullText != null) "Full text shown. Fetch again" else stringResource(R.string.fetch_full_text)) }
                        val trEnabled by vm.repo.settings.translationEnabled.collectAsState(false)
                        TranslationControls(enabledInSettings = trEnabled, busy = trState.busy, showingTranslated = trState.showingTranslated, hasTranslation = trState.translatedBlocks != null,
                            onTranslateNow = { if (trState.translatedBlocks != null) { trState.showingTranslated = true; vm.announce("Showing translation") } else scope.launch { trState.translateNow(ctx, vm.repo.settings, a.title, origBlocks) { vm.announce(it) } } },
                            onShowTranslatedChange = { trState.showingTranslated = it; vm.announce(if (it) "Showing translation" else "Showing original") },
                            onReadTranslatedAloud = if (trState.showingTranslated) ({ trState.spokenText(a.title)?.let { vm.readAloudTranslated(a, it, trState.targetLanguage) } }) else null) } }
                    // Each body row is its own TalkBack stop with its real text.
                    // Do NOT set contentDescription here (outside the spoken
                    // table-cell fallback): it would replace the text TalkBack
                    // reads (the old "Article body" bug). While a translation is
                    // shown, rows are the plain translated blocks above; Show
                    // original restores the structured rows below in one toggle.
                    // String keys: the three header items above are unkeyed
                    // and take Int keys 0, 1, 2, so an Int index key here
                    // would collide with them across the whole LazyColumn.
                    if (!showingTranslated && useStructured) {
                        val sp = structuredParts!!
                        items(sp.size, key = { "body-$it" }) { i -> StructuredPart(sp[i], presentation) }
                    } else if (!showingTranslated && settling) {
                        // Still settling (stored flag unknown or parse of the
                        // current inputs pending): emit no body row. A
                        // "Preparing article" stop would vanish under focus,
                        // and the empty-text message would be a wrong stop.
                    } else if (blocks.isEmpty()) {
                        item { Text("No article text available. Use Open externally to read in your browser.", style = MaterialTheme.typography.bodyLarge) }
                    } else {
                        items(blocks.size, key = { "body-$it" }) { i ->
                            val b = blocks[i]
                            if (b.heading) Text(b.text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() })
                            else Text(b.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(bottom = 10.dp))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    var q by remember { mutableStateOf("") }
    val feeds by vm.feeds.collectAsState()
    // Search scope (Settings > Reading): titles only, or titles and text.
    val titlesOnly by vm.repo.settings.searchTitlesOnly.collectAsState(false)
    val results by remember(q, titlesOnly) { if (q.isBlank()) kotlinx.coroutines.flow.flowOf(emptyList()) else if (titlesOnly) vm.repo.articles.searchTitles(escapeLike(q)) else vm.repo.articles.search(escapeLike(q)) }.collectAsState(emptyList())
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.search), Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            OutlinedTextField(q, { q = it }, label = { Text(stringResource(R.string.search_articles)) }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search articles edit field" }, singleLine = true)
            ArticleList(results, feeds, nav, vm, if (q.isBlank()) "Type to search titles and content." else "No results for $q", scopeKey = "search:$q")
        }
    }
}

// One TalkBack stop per row. No trailing buttons: actions live in TalkBack
// custom actions and in the double-tap-and-hold (long press) menu.
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ActionListItem(title: String, supporting: String, description: String, onOpen: (() -> Unit)?, actions: List<Pair<String, () -> Unit>>) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        ListItem(headlineContent = { Text(title) }, supportingContent = { Text(supporting) },
            modifier = Modifier.combinedClickable(onClick = { if (onOpen != null) onOpen() else menu = true }, onLongClick = { menu = true })
                .semantics(mergeDescendants = true) {
                    contentDescription = "$description Double tap and hold for actions."
                    role = Role.Button
                    customActions = actions.map { (label, act) -> CustomAccessibilityAction(label) { act(); true } }
                })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            actions.forEach { (label, act) -> DropdownMenuItem({ Text(label) }, { menu = false; act() }) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeletedScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val deleted by remember { vm.repo.misc.observeDeleted() }.collectAsState(emptyList())
    Scaffold(topBar = { TopAppBar(title = { Text("Deleted Articles", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }, actions = { IconButton(onClick = { vm.purgeAllDeleted() }, Modifier.semantics { contentDescription = "Purge all deleted articles" }) { Icon(Icons.Filled.DeleteForever, null) } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm)
            if (deleted.isEmpty()) Text("No deleted articles.", Modifier.padding(16.dp))
            LazyColumn { items(deleted, key = { it.id }) { d ->
                ActionListItem(d.title, "Deleted ${DateFormat.getDateInstance().format(Date(d.deletedAt))}", "Deleted article ${d.title}. Double tap to restore.", onOpen = { vm.restoreDeleted(d.id) },
                    actions = listOf("Restore" to { vm.restoreDeleted(d.id) }, "Delete forever" to { vm.purgeDeleted(d.id) }))
                HorizontalDivider() } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ErrorsScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val errs by vm.errorFeeds.collectAsState()
    Scaffold(topBar = { TopAppBar(title = { Text("Feeds with Errors", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm)
            if (errs.isEmpty()) Text("No feeds with errors.", Modifier.padding(16.dp))
            LazyColumn { items(errs, key = { it.id }) { f ->
                ActionListItem(f.title, "${f.lastError}\n${f.url}\nFailures: ${f.consecutiveFailures}", "Feed ${f.title} error ${f.lastError}. Double tap to retry.", onOpen = { vm.refreshFeed(f) },
                    actions = listOf("Retry feed" to { vm.refreshFeed(f) }, "Open feed" to { nav.navigate("articles/feed/${f.id}") }, "Edit feed" to { nav.navigate("feed/edit/${f.id}") }, "Delete feed" to { vm.deleteFeed(f) }))
                HorizontalDivider() } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddFeedScreen(nav: NavController, vm: AppViewModel) {
    var url by remember { mutableStateOf("") }; var cat by remember { mutableStateOf("Uncategorized") }
    val ctx = LocalContext.current
    val opmlLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) try { val xml = ctx.contentResolver.openInputStream(uri)?.use { org.blindrss.android.feed.OpmlTree.readImport(it) } ?: throw IllegalStateException("could not open the file"); vm.importOpml(xml) } catch (e: Exception) { vm.announce("OPML import failed: ${e.message}") }
    }
    val takeoutLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) { val bytes = ctx.contentResolver.openInputStream(uri)?.readBytes() ?: byteArrayOf(); vm.importTakeout(bytes) }
    }
    val scope = rememberCoroutineScope()
    var exportMsg by remember { mutableStateOf("") }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.add_feed), Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { LiveAnnouncer(vm)
            Text("Paste a feed URL, website URL, YouTube channel or playlist, Reddit community, Lemmy or PieFed community, Mastodon or Bluesky profile, or GitHub repository URL. Discovery finds the feed automatically.", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(url, { url = it }, label = { Text(stringResource(R.string.feed_url_label)) }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Feed or website URL edit field" }, singleLine = true)
            OutlinedTextField(cat, { cat = it }, label = { Text(stringResource(R.string.category)) }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Category edit field" }, singleLine = true)
            Button(onClick = { vm.addFeed(url, cat); nav.popBackStack() }, Modifier.fillMaxWidth().semantics { contentDescription = "Subscribe to feed" }) { Text(stringResource(R.string.subscribe)) }
            HorizontalDivider()
            Text("OPML", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Button(onClick = { opmlLauncher.launch(org.blindrss.android.feed.OpmlTree.PICKER_MIME_TYPE) }, Modifier.fillMaxWidth().semantics { contentDescription = "Import OPML file" }) { Text(stringResource(R.string.import_opml)) }
            Button(onClick = { takeoutLauncher.launch("application/zip") }, Modifier.fillMaxWidth().semantics { contentDescription = "Import YouTube Takeout ZIP" }) { Text("Import YouTube Takeout") }
            Text("Subscriptions, playlists and watched channels from a Google Takeout ZIP become feeds in the YouTube category.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { scope.launch { val opml = vm.repo.exportOpml(); val f = File(ctx.getExternalFilesDir(null), "blindrss-export.opml"); f.writeText(opml); exportMsg = "Exported to ${f.absolutePath}"; shareText(ctx, "BlindRSS OPML", opml.take(500)) } }, Modifier.fillMaxWidth().semantics { contentDescription = "Export OPML file" }) { Text(stringResource(R.string.export_opml)) }
            if (exportMsg.isNotEmpty()) Text(exportMsg)
            HorizontalDivider()
            Text("Search podcast directories", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            var dq by remember { mutableStateOf("") }; var hits by remember { mutableStateOf<List<org.blindrss.android.feed.SearchHit>>(emptyList()) }; var searching by remember { mutableStateOf(false) }
            OutlinedTextField(dq, { dq = it }, label = { Text("Search Apple Podcasts, gPodder, Feedsearch, fyyd, Podverse, Feedly, NewsBlur, Reddit, Lemmy, Mastodon, Bluesky, PieFed, Groups.io, Feedspot, SoundCloud and Mixcloud") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search podcast directories" }, singleLine = true)
            Button(onClick = { searching = true; vm.searchDirectory(dq) { hits = it; searching = false } }, Modifier.fillMaxWidth().semantics { contentDescription = "Search directories" }) { Text(if (searching) "Searching..." else "Search") }
            hits.forEach { h -> ActionListItem(h.title, "${h.source}: ${h.feedUrl}", "Podcast ${h.title} from ${h.source}. Double tap to subscribe.", onOpen = { vm.addFeed(h.feedUrl, cat) },
                actions = listOf("Subscribe" to { vm.addFeed(h.feedUrl, cat) })) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoriesScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val feeds by vm.feeds.collectAsState()
    val all by remember { vm.repo.articles.observeAll() }.collectAsState(emptyList())
    val categoryRows by vm.folders.collectAsState()
    val feedCat = feeds.associate { it.id to it.category }
    // Folder branches first (empty folders included, descendant article
    // counts), then labels. Rename/move/delete apply to branches.
    val nodes = remember(feeds, categoryRows) { FolderTree.flattenAll(FolderTree.build(feeds, vm.repo.folders.pathsFromRows(categoryRows))) }
    val labelCounts = remember(all) { val counts = mutableMapOf<String, Int>()
        for (a in all) for (l in a.labels.split(",").map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("__") })
            counts["Label: $l"] = (counts["Label: $l"] ?: 0) + 1
        counts.entries.sortedBy { it.key } }
    val branchCounts = remember(all, feeds, nodes) {
        val eff = all.map { a -> a.folder?.takeIf { it.isNotBlank() }?.let { FolderPath.decode(it) } ?: FolderPath.decode(feedCat[a.feedId] ?: "Uncategorized") }
        nodes.associate { node -> node to eff.count { FolderPath.isAtOrUnder(it, node.segments) } } }
    var renaming by remember { mutableStateOf<String?>(null) }; var renameText by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }; var createText by remember { mutableStateOf("") }; var createParent by remember { mutableStateOf("") }
    Scaffold(topBar = { TopAppBar(title = { Text("Categories and Labels", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm)
            Button(onClick = { createText = ""; createParent = ""; creating = true }, Modifier.fillMaxWidth().padding(16.dp).semantics { contentDescription = "New folder" }) { Text("New folder") }
            if (nodes.isEmpty() && labelCounts.isEmpty()) Text("No folders or articles yet. Use New folder to create one.", Modifier.padding(16.dp))
            LazyColumn {
                items(nodes, key = { it.encoded }) { node ->
                    val count = branchCounts[node] ?: 0
                    val parentSegs = node.segments.dropLast(1)
                    val where = if (parentSegs.isEmpty()) "top level" else "in ${FolderPath.display(parentSegs)}"
                    ActionListItem(FolderPath.display(node.segments), "$count articles in branch",
                        "Folder ${node.title}, level ${node.level}, $where, $count articles in branch. Double tap to open.",
                        onOpen = { nav.navigate("categories/${Uri.encode(node.encoded)}") },
                        actions = listOf("Open" to { nav.navigate("categories/${Uri.encode(node.encoded)}") }) +
                            if (!node.isRootBucket) listOf(
                                "Rename folder" to { renameText = node.title; renaming = node.encoded },
                                "Move folder" to { moving = node.encoded },
                                "Delete folder" to { deleting = node.encoded }) else emptyList())
                    HorizontalDivider() }
                items(labelCounts) { (name, count) ->
                    ActionListItem(name, "$count articles", "Label category $name, $count articles", onOpen = { nav.navigate("categories/${Uri.encode(name)}") },
                        actions = listOf("Open" to { nav.navigate("categories/${Uri.encode(name)}") }))
                    HorizontalDivider() }
            }
        }
    }
    if (creating) AlertDialog(onDismissRequest = { creating = false }, title = { Text("New folder") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(createText, { createText = it }, label = { Text("Folder name") }, singleLine = true, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "New folder name" })
            Text("Parent folder", Modifier.padding(top = 12.dp).semantics { heading() })
            TextButton(onClick = { createParent = "" }, Modifier.semantics { contentDescription = "Parent folder Top level" }) { Text("Top level" + if (createParent.isEmpty()) " (selected)" else "") }
            nodes.filter { !it.isRootBucket }.forEach { p ->
                TextButton(onClick = { createParent = p.encoded }, Modifier.semantics { contentDescription = "Parent folder ${FolderPath.display(p.segments)}" }) { Text(FolderPath.display(p.segments) + if (createParent == p.encoded) " (selected)" else "") } } } },
        confirmButton = { TextButton({ val n = createText.trim(); creating = false; if (n.isNotEmpty()) vm.createFolder(createParent, n) }) { Text("Create") } },
        dismissButton = { TextButton({ creating = false }) { Text("Cancel") } })
    renaming?.let { old -> AlertDialog(onDismissRequest = { renaming = null }, title = { Text("Rename folder") },
        text = { OutlinedTextField(renameText, { renameText = it }, label = { Text("New name") }, modifier = Modifier.semantics { contentDescription = "New folder name" }) },
        confirmButton = { TextButton({ val n = renameText.trim(); renaming = null; if (n.isNotEmpty() && n != FolderPath.leafOf(old)) vm.renameCategory(old, n) }) { Text("Rename") } },
        dismissButton = { TextButton({ renaming = null }) { Text("Cancel") } }) }
    moving?.let { oldEnc ->
        val oldSegs = FolderPath.decode(oldEnc)
        AlertDialog(onDismissRequest = { moving = null }, title = { Text("Move folder ${FolderPath.display(oldSegs)}") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Choose the new parent folder.", Modifier.semantics { contentDescription = "Choose the new parent folder for ${FolderPath.display(oldSegs)}" })
                TextButton(onClick = { moving = null; vm.moveFolder(oldEnc, "") }, Modifier.semantics { contentDescription = "Move to Top level" }) { Text("Top level") }
                nodes.filter { !it.isRootBucket && !FolderPath.isAtOrUnder(it.segments, oldSegs) }.forEach { p ->
                    TextButton(onClick = { moving = null; vm.moveFolder(oldEnc, p.encoded) }, Modifier.semantics { contentDescription = "Move to ${FolderPath.display(p.segments)}" }) { Text(FolderPath.display(p.segments)) } } } },
            confirmButton = { },
            dismissButton = { TextButton({ moving = null }) { Text("Cancel") } }) }
    deleting?.let { name -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete folder ${FolderPath.display(name)}?") },
        text = { Text("Feeds directly in this folder move to Uncategorized. Subfolders move up one level with their feeds and articles. Articles are kept.") },
        confirmButton = { TextButton({ deleting = null; vm.deleteCategory(name) }) { Text("Delete") } },
        dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryArticlesScreen(nav: NavController, vm: AppViewModel, name: String) {
    val ctx = LocalContext.current
    val feeds by vm.feeds.collectAsState()
    val all by remember { vm.repo.articles.observeAll() }.collectAsState(emptyList())
    val feedCat = feeds.associate { it.id to it.category }
    // A folder opens its whole branch: the article's effective folder (its
    // filter-rule override, else its feed's category) must be at or under
    // the opened path. Labels keep matching per article.
    val isLabel = name.startsWith("Label: ")
    val matched = remember(all, name, feeds) { all.filter { a ->
        if (isLabel) name.removePrefix("Label: ") in a.labels.split(",").map { it.trim() }
        else {
            val eff = a.folder?.takeIf { it.isNotBlank() }?.let { FolderPath.decode(it) } ?: FolderPath.decode(feedCat[a.feedId] ?: "Uncategorized")
            FolderPath.isAtOrUnder(eff, FolderPath.decode(name))
        } } }
    val title = if (isLabel) name else FolderPath.display(name)
    Scaffold(topBar = { TopAppBar(title = { Text(title, Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad)) { LiveAnnouncer(vm); ArticleList(matched, feeds, nav, vm, "No articles in $title", scopeKey = "category:$name") }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun DiscoverRow(s: org.blindrss.android.discovery.DiscoveredSource, selected: Boolean, vm: AppViewModel) {
    var menu by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    Box(Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text(s.name) },
            supportingContent = { Text(buildString { append(s.provider); if (s.category.isNotBlank()) append(" · ").append(s.category); append(if (s.subscribed) " · Already subscribed" else " · Not subscribed"); if (selected) append(" · Selected"); if (s.isGoogleNews) append(" · Search feed, not a single publisher"); if (s.feedUrl != null && !s.verified) append(" · Feed not yet verified") }) },
            modifier = Modifier.combinedClickable(onClick = { vm.previewDiscover(s) }, onLongClick = { menu = true })
                .semantics(mergeDescendants = true) {
                    contentDescription = s.describe() + (if (selected) " Selected." else "") + " Double tap to preview. Double tap and hold for actions."
                    role = Role.Button
                    stateDescription = when { s.subscribed -> "Subscribed"; selected -> "Selected"; else -> "Not subscribed" }
                    customActions = listOf(
                        CustomAccessibilityAction("Preview") { vm.previewDiscover(s); true },
                        CustomAccessibilityAction(if (s.subscribed) "Unsubscribe" else "Subscribe") { vm.toggleSubscribeDiscover(s); true },
                        CustomAccessibilityAction(if (selected) "Remove from selection" else "Select for batch subscribe") { vm.toggleDiscoverSelect(s); true }
                    ) + if (s.homepage.isNotBlank()) listOf(CustomAccessibilityAction("Open website") { vm.launchBrowser(ctx, s.homepage); true }) else emptyList()
                })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem({ Text("Preview") }, { menu = false; vm.previewDiscover(s) })
            DropdownMenuItem({ Text(if (s.subscribed) "Unsubscribe" else "Subscribe") }, { menu = false; vm.toggleSubscribeDiscover(s) })
            DropdownMenuItem({ Text(if (selected) "Remove from selection" else "Select for batch subscribe") }, { menu = false; vm.toggleDiscoverSelect(s) })
            if (s.homepage.isNotBlank()) DropdownMenuItem({ Text("Open website") }, { menu = false; vm.launchBrowser(ctx, s.homepage) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Canada") }
    var country by remember { mutableStateOf("CA") }; var language by remember { mutableStateOf("en") }
    var city by remember { mutableStateOf("") }; var region by remember { mutableStateOf("") }
    val results by vm.discoverResults.collectAsState(); val loading by vm.discoverLoading.collectAsState()
    val selected by vm.discoverSelected.collectAsState(); val preview by vm.discoverPreview.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { try { country = vm.repo.settings.discoveryCountry.first(); language = vm.repo.settings.discoveryLanguage.first(); city = vm.repo.settings.discoveryCity.first(); region = vm.repo.settings.discoveryRegion.first() } catch (_: Exception) {}; vm.loadCatalogue(); vm.browseDiscover(category) }
    val categories = listOf("General news", "World", "Canada", "Local news", "Politics", "Business", "Technology", "Science", "Health", "Entertainment", "Sports", "Gaming")
    Scaffold(topBar = { TopAppBar(title = { Text("Discover News Sources", Modifier.semantics { heading() }) }, navigationIcon = { IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LiveAnnouncer(vm)
            OutlinedTextField(query, { query = it }, label = { Text("Publisher name, topic, or website URL") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search publishers by name, topic, or website URL" }, singleLine = true)
            Button(onClick = { vm.searchDiscover(query) }, Modifier.fillMaxWidth().semantics { contentDescription = "Search discovery sources" }) { Text(if (loading) "Searching..." else "Search") }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Searching" })
            Text("Categories", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(categories) { c -> FilterChip(category == c, { category = c; vm.browseDiscover(c) }, { Text(c) }, modifier = Modifier.semantics { contentDescription = "Browse category $c" }) } }
            Text("Country and language", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(listOf("CA" to "Canada", "US" to "USA", "GB" to "UK", "AU" to "Australia", "FR" to "France", "DE" to "Germany")) { (code, label) -> FilterChip(country == code, { country = code; scope.launch { vm.repo.settings.setDiscoveryLocale(code, language, city, region) }; vm.browseDiscover(category) }, { Text(label) }, modifier = Modifier.semantics { contentDescription = "Country $label" }) } }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(listOf("en" to "English", "fr" to "Français", "es" to "Español", "de" to "Deutsch")) { (code, label) -> FilterChip(language == code, { language = code; scope.launch { vm.repo.settings.setDiscoveryLocale(country, code, city, region) }; vm.browseDiscover(category) }, { Text(label) }, modifier = Modifier.semantics { contentDescription = "Language $label" }) } }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(city, { city = it }, label = { Text("City (for local news)") }, modifier = Modifier.weight(1f).semantics { contentDescription = "City for local news, for example Maple Ridge" }, singleLine = true)
                OutlinedTextField(region, { region = it }, label = { Text("Region") }, modifier = Modifier.weight(1f).semantics { contentDescription = "Region or province for local news, for example BC" }, singleLine = true)
            }
            Button(onClick = { scope.launch { vm.repo.settings.setDiscoveryLocale(country, language, city, region) }; category = "Local news"; vm.browseDiscover("Local news") }, Modifier.fillMaxWidth().semantics { contentDescription = "Save location and show local news" }) { Text("Save location and show local news") }
            if (selected.isNotEmpty()) Button(onClick = { vm.subscribeDiscover(results.filter { it.feedUrl in selected }) }, Modifier.fillMaxWidth().semantics { contentDescription = "Subscribe to ${selected.size} selected sources" }) { Text("Subscribe to ${selected.size} selected") }
            preview?.let { (src, titles) ->
                Card(Modifier.fillMaxWidth().semantics { contentDescription = "Preview of ${src.name}" }) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(src.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    if (src.description.isNotBlank()) Text(src.description, style = MaterialTheme.typography.bodySmall)
                    Text(if (src.verified) "Verified feed: ${src.feedUrl}" else "Feed: ${src.feedUrl}", style = MaterialTheme.typography.bodySmall)
                    titles.forEach { t -> Text("• $t", style = MaterialTheme.typography.bodyMedium) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.toggleSubscribeDiscover(src) }, Modifier.semantics { contentDescription = if (src.subscribed) "Unsubscribe from ${src.name}" else "Subscribe to ${src.name}" }) { Text(if (src.subscribed) "Unsubscribe" else "Subscribe") }
                        Button(onClick = { vm.discoverPreview.value = null }, Modifier.semantics { contentDescription = "Close preview" }) { Text("Close preview") }
                    }
                } }
            }
            Text("${results.size} sources", style = MaterialTheme.typography.labelMedium, modifier = Modifier.semantics { contentDescription = "${results.size} sources found" })
            LazyColumn { items(results, key = { (it.feedUrl ?: it.name) + it.provider }) { s -> DiscoverRow(s, s.feedUrl != null && s.feedUrl in selected, vm); HorizontalDivider() } }
        }
    }
}
