package org.blindrss.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.playback.DownloadPreset

// "Download As" picker: every format this item can produce on this device,
// each row announced by TalkBack with kind, quality and file type. Anything
// the device cannot produce is explained in a note instead of being offered
// and then failing.
@Composable
fun DownloadAsDialog(vm: AppViewModel, article: ArticleEntity, onDismiss: () -> Unit) {
    var options by remember { mutableStateOf<List<DownloadPreset>>(emptyList()) }
    var note by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(article.id) {
        vm.downloadOptions(article) { opts, n -> options = opts; note = n; loaded = true }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download as") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Choose a format for ${article.title}.")
                if (!loaded) Text("Checking which formats this device can download.")
                options.forEach { preset ->
                    val selected = chosen == preset.id
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(role = Role.RadioButton) {
                                chosen = preset.id
                                vm.downloadAs(article, preset.id)
                                onDismiss()
                            }
                            .semantics(mergeDescendants = true) {
                                contentDescription = preset.talkback
                                stateDescription = if (selected) "Selected" else "Not selected"
                                role = Role.RadioButton
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected, { chosen = preset.id; vm.downloadAs(article, preset.id); onDismiss() })
                        Text(preset.label)
                    }
                }
                if (loaded && options.isEmpty())
                    Text("No download format is available for this article on this device.")
                note?.let { Text(it) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
