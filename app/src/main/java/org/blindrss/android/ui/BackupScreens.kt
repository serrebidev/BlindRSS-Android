package org.blindrss.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import org.blindrss.android.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Settings > Back up and restore (issue #15). Export and import go through
// the Android document picker. The confirmation dialog states the backup
// date and row counts and exactly what is and is not inside a backup;
// nothing is restored until the user confirms it there.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(nav: NavController, vm: AppViewModel) {
    val ctx = LocalContext.current
    val busy by vm.backupBusy.collectAsState()
    val message by vm.backupMessage.collectAsState()
    val summary by vm.backupSummary.collectAsState()
    val scheduled by vm.repo.settings.backupScheduleEnabled.collectAsState(false)
    val lastAuto by vm.repo.settings.backupLastAt.collectAsState(0L)
    val suggestedName = remember {
        "blindrss-backup-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".zip"
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) vm.exportBackupTo(uri) else vm.announce("Export cancelled")
    }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.prepareRestore(uri) else vm.announce("Restore cancelled")
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Back up and restore", Modifier.semantics { heading() }) },
            navigationIcon = {
                IconButton(onClick = { nav.popBackStack() }, Modifier.semantics { contentDescription = ctx.getString(R.string.back) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                }
            })
    }) { pad ->
        Column(Modifier.padding(pad)) {
            LiveAnnouncer(vm)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Text(
                        "A library backup is one file with your feeds, full article text, read and favorite state, deleted articles, folders, smart folders, filter rules, chapters, playback positions and queue, download entries, and settings.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                item {
                    Text(
                        "Not included: passwords, provider tokens and refresh tokens, the Inoreader app key, translation and other API keys, site cookies, and the YouTube sign-in. Those stay on this device. After restoring on another device or after clearing app data, sign in again. Episode download files are not inside the backup either; a download entry is restored only when its file is already on this device.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                item {
                    Button(
                        onClick = { exportPicker.launch(suggestedName) },
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        enabled = !busy) { Text("Export library backup to a file") }
                }
                item {
                    Button(
                        onClick = { importPicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        enabled = !busy) { Text("Restore library from a backup file") }
                }
                item {
                    Text(
                        "Restoring checks the file first and asks you to confirm. Your current library is replaced only after that confirmation. If anything fails, your current library stays as it is.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                item {
                    Text(
                        "Automatic backup",
                        Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                item {
                    ListItem(
                        headlineContent = { Text("Daily automatic backup") },
                        supportingContent = {
                            Text(
                                if (lastAuto > 0L)
                                    "Off unless you turn it on. One backup a day is kept in this app's backups folder on this device, newest 7 copies, older ones deleted. Last automatic backup: " +
                                        SimpleDateFormat("d MMMM yyyy, HH:mm", Locale.getDefault()).format(Date(lastAuto)) + ". Use Export above for a copy in a folder you choose."
                                else
                                    "Off unless you turn it on. One backup a day is kept in this app's backups folder on this device, newest 7 copies, older ones deleted. No automatic backup yet. Use Export above for a copy in a folder you choose.")
                        },
                        trailingContent = { Switch(scheduled, null) },
                        modifier = Modifier.toggleable(scheduled, role = Role.Switch) { vm.setScheduledBackup(it) })
                }
                if (message.isNotEmpty()) item {
                    Text(
                        message,
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (busy) item {
                    Text(
                        "Working. Please wait.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    val pending = summary
    if (pending != null) {
        val dateText = if (pending.createdAtMs > 0L)
            SimpleDateFormat("d MMMM yyyy, HH:mm", Locale.getDefault()).format(Date(pending.createdAtMs))
        else "an unknown date"
        AlertDialog(
            onDismissRequest = { vm.cancelRestore() },
            title = { Text("Restore this backup?") },
            text = {
                Column {
                    Text("Backup from $dateText.")
                    Text(pending.counts.describe() + ".")
                    if (pending.counts.downloads > 0)
                        Text("${pending.downloadsPresentHere} download entries have their episode file on this device and will be restored. ${pending.downloadsMissingHere} have no file here and will be skipped.")
                    if (!pending.providerIdentityMatches)
                        Text("This backup belongs to a different provider account. Provider links in the restored library will be cleared; sign in again and refresh after restoring.")
                    Text("Included: feeds, full article text, read and favorite state, deleted articles, folders, smart folders, filter rules, chapters, playback positions and queue, settings. Not included: passwords, tokens, API keys, cookies, the YouTube sign-in, and episode files themselves.")
                    Text("Your current library will be replaced. Unaccepted provider changes queued on this device will be cleared. If the restore fails, your current library is kept.")
                }
            },
            confirmButton = { TextButton(onClick = { vm.confirmRestore() }) { Text("Restore backup") } },
            dismissButton = { TextButton(onClick = { vm.cancelRestore() }) { Text("Cancel") } })
    }
}
