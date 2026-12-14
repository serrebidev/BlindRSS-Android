package org.blindrss.android.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.blindrss.android.feed.FullText
import org.blindrss.android.settings.SettingsStore
import org.blindrss.android.translation.ArticleTranslator
import org.blindrss.android.translation.ChatTranslationService
import org.blindrss.android.translation.TranslationCache
import org.blindrss.android.translation.TranslationConfigResolver
import org.blindrss.android.translation.TranslationException
import org.blindrss.android.translation.TranslationLanguages
import org.blindrss.android.translation.TranslationProvider
import java.io.File

// Settings > Reading > Article translation. Self-contained on purpose: the
// wiring in SettingsScreens.kt is one list item. Nothing is translated
// automatically; enabling this only makes the reader's Translate action
// available, and each use still asks the service per article on demand.
@Composable
fun TranslationSettingsSection(s: SettingsStore, onStatus: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(false) }
    var providerKey by remember { mutableStateOf("grok") }
    var target by remember { mutableStateOf("en") }
    var model by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var loadedProvider by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            enabled = s.translationEnabled.first()
            providerKey = TranslationProvider.fromKey(s.translationProvider.first()).key
            target = s.translationTarget.first()
        } catch (_: Exception) { }
    }
    LaunchedEffect(providerKey) {
        try {
            apiKey = s.translationApiKey(providerKey)
            model = s.translationModel(providerKey).first()
        } catch (_: Exception) { apiKey = ""; model = "" }
        loadedProvider = providerKey
    }
    var showKey by remember { mutableStateOf(false) }
    Column {
        Text("Article translation", Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Text("When on, the reader offers a Translate action. The article text you choose to translate is sent to the service below with your own API key, and the result is cached on this device. Nothing is sent automatically when an article opens.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ListItem(headlineContent = { Text("Enable article translation") },
            supportingContent = { Text("Off unless you turn it on here.") },
            trailingContent = { Switch(enabled, null) },
            modifier = Modifier.toggleable(enabled, role = Role.Switch, onValueChange = { enabled = it })
                .semantics { contentDescription = "Enable article translation" })
        Text("Translation service", Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Column(Modifier.selectableGroup()) {
            TranslationProvider.entries.forEach { p ->
                ListItem(headlineContent = { Text(p.label) },
                    leadingContent = { RadioButton(p.key == providerKey, null) },
                    modifier = Modifier.selectable(p.key == providerKey, role = Role.RadioButton) { providerKey = p.key }
                        .semantics { contentDescription = "Translation service ${p.label}" })
            }
        }
        // Preset list ported from the desktop edition (an editable
        // ComboBox there): picking a preset fills the field below with
        // its code, and the field stays freely editable, so a custom
        // code or name with no preset still works exactly as before.
        var presetMenu by remember { mutableStateOf(false) }
        val selectedPreset = TranslationLanguages.presetForCode(target)
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            OutlinedButton(onClick = { presetMenu = true },
                Modifier.fillMaxWidth().semantics {
                    contentDescription = selectedPreset?.let { "Target language preset, ${it.displayLabel} selected" }
                        ?: "Choose target language preset"
                }) {
                Text(selectedPreset?.let { "Target language preset: ${it.displayLabel}" } ?: "Choose target language preset")
            }
            DropdownMenu(presetMenu, { presetMenu = false }) {
                TranslationLanguages.presetsForDisplay().forEach { p ->
                    DropdownMenuItem({ Text(p.displayLabel) }, { target = p.code; presetMenu = false })
                }
            }
        }
        OutlinedTextField(target, { target = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = "Target language" },
            label = { Text("Target language") }, singleLine = true)
        Text("Choose a language above or type a code (e.g. en, es, fr, pt-BR). A language code or name, for example es, fr, pt-BR or Spanish.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(model, { model = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = "Translation model, optional" },
            label = { Text("Model (optional)") }, singleLine = true)
        Text("Leave blank to use the service's default translation model.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(apiKey, { apiKey = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = "Translation service API key" },
            label = { Text("API key") }, singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = { IconButton({ showKey = !showKey }) { Icon(if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (showKey) "Hide API key" else "Show API key") } })
        Button(onClick = {
            scope.launch {
                s.saveTranslation(enabled, providerKey, target, model, apiKey.trim())
                onStatus("Translation settings saved")
            }
        }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), enabled = loadedProvider == providerKey) {
            Text("Save translation settings")
        }
    }
}

// Per-article translation state for the reader. Held by the caller so the
// Screens.kt wiring stays a few lines; reset it when the displayed body
// changes (feed text replaced by fetched full text, or fetched again).
class ArticleTranslationState {
    var showingTranslated by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var translatedBlocks by mutableStateOf<List<FullText.Block>?>(null)
    var translatedTitle by mutableStateOf<String?>(null)
    var targetLanguage by mutableStateOf("")
    fun reset() {
        showingTranslated = false
        translatedBlocks = null
        translatedTitle = null
        targetLanguage = ""
    }
    fun spokenText(fallbackTitle: String): String? {
        val blocks = translatedBlocks ?: return null
        return buildString {
            append(translatedTitle?.ifBlank { fallbackTitle } ?: fallbackTitle)
            blocks.forEach { append("\n\n"); append(it.text) }
        }
    }
}

@Composable
fun rememberArticleTranslation(): ArticleTranslationState = remember { ArticleTranslationState() }

// Re-applies the reader's bullet and quote markers to translated blocks at
// render time. Link targets and image alt lines exist only in the styled
// original, so they are absent from the translated view by design: sending
// URLs to the service would corrupt them and poison the cache key.
fun List<FullText.Block>.withPresentation(p: FullText.Presentation): List<FullText.Block> = map { b ->
    if (b.kind == "li" && p.bullets) b.copy(text = "• " + b.text)
    else if (b.kind == "quote" && p.quotes) b.copy(text = "Quote: " + b.text)
    else b
}

// Runs one translation attempt. On any failure the state is untouched, so
// the reader keeps showing the original exactly as the full-text fetch
// failure path does.
suspend fun ArticleTranslationState.translateNow(
    context: Context,
    settings: SettingsStore,
    title: String,
    origBlocks: List<FullText.Block>,
    onError: (String) -> Unit,
) {
    if (busy) return
    busy = true
    try {
        val config = TranslationConfigResolver.resolve(settings)
        if (config == null) {
            onError("Translation is not set up. Turn it on in Settings, Reading, Article translation, and add an API key for the service.")
            return
        }
        val cache = TranslationCache(File(context.filesDir, TranslationCache.ERROR_FREE_DIR_NAME))
        val result = ArticleTranslator(ChatTranslationService(), cache).translate(title, origBlocks, config)
        translatedBlocks = result.blocks
        translatedTitle = result.title
        targetLanguage = config.targetLanguage
        showingTranslated = true
    } catch (e: CancellationException) {
        throw e
    } catch (e: TranslationException) {
        onError("Translation failed. Showing the original. ${e.message}")
    } catch (_: Exception) {
        onError("Translation failed. Showing the original.")
    } finally {
        busy = false
    }
}

// The reader's translation controls: one labeled action (or the original /
// translated switch once a translation exists), never icon-only.
@Composable
fun TranslationControls(
    enabledInSettings: Boolean,
    busy: Boolean,
    showingTranslated: Boolean,
    hasTranslation: Boolean,
    onTranslateNow: () -> Unit,
    onShowTranslatedChange: (Boolean) -> Unit,
    onReadTranslatedAloud: (() -> Unit)? = null,
) {
    Column(Modifier.padding(top = 8.dp)) {
        if (!enabledInSettings) {
            Text("Translation is off. Turn it on in Settings, Reading, Article translation.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { contentDescription = "Translation is off. Turn it on in Settings, Reading, Article translation." })
        } else if (busy) {
            Text("Translating article...", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { contentDescription = "Translating article" })
        } else if (showingTranslated) {
            Row {
                Button(onClick = { onShowTranslatedChange(false) },
                    Modifier.semantics { contentDescription = "Show original article text" }) { Text("Show original") }
                if (onReadTranslatedAloud != null) {
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onReadTranslatedAloud,
                        Modifier.semantics { contentDescription = "Read translated article aloud" }) { Text("Read translated aloud") }
                }
            }
        } else {
            Button(onClick = onTranslateNow,
                Modifier.semantics { contentDescription = "Translate article into the target language" }) {
                Text(if (hasTranslation) "Show translation" else "Translate article")
            }
        }
    }
}
