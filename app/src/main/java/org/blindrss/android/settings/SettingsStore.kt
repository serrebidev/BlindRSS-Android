package org.blindrss.android.settings
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.blindrss.android.translation.TranslationLanguages
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The corruption handler matters (0.13.1): if the settings file is
// damaged (classic case: power loss mid-write), DataStore throws a
// CorruptionException from EVERY read. Several launch and composition
// reads are unwrapped, so one damaged file crash-looped the app on
// every launch until its data was cleared. Now a damaged file resets
// settings to defaults and the app runs.
private val Context.ds by preferencesDataStore("blindrss_settings",
    corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { emptyPreferences() })

enum class ProviderType(val label: String) {
    LOCAL("This device"), MINIFLUX("Miniflux"), INOREADER("Inoreader"), THEOLDREADER("The Old Reader"), BAZQUX("BazQux"), FEEDBIN("Feedbin"),
    GREADER("FreshRSS (Google Reader API)"), FEVER("Fever API"), NEWSBLUR("NewsBlur")
}

class SettingsStore(private val ctx: Context) {
    companion object {
        val PROVIDER = stringPreferencesKey("provider")
        val SERVER_URL = stringPreferencesKey("server_url")
        val USERNAME = stringPreferencesKey("username")
        val SECRET = stringPreferencesKey("secret_enc")
        val APP_ID = stringPreferencesKey("app_id")
        val APP_KEY = stringPreferencesKey("app_key")
        val REFRESH_TOKEN = stringPreferencesKey("refresh_token_enc")
        val PLAYBACK_SPEED = floatPreferencesKey("playback_speed")
        val SYNC_INTERVAL_MIN = intPreferencesKey("sync_interval_min")
        val NOTIFY_NEW = booleanPreferencesKey("notify_new")
        // One trashed article's labels as a single set entry: escaped id,
        // a real tab, escaped labels. Escaping keeps tabs, newlines and
        // backslashes inside either field from corrupting the entry.
        fun encodeDeletedLabels(id: String, labels: String): String {
            fun esc(s: String) = buildString { for (c in s) when (c) { '\\' -> append("\\\\"); '\t' -> append("\\t"); '\n' -> append("\\n"); '\r' -> append("\\r"); else -> append(c) } }
            return esc(id) + "\t" + esc(labels)
        }
        fun decodeDeletedLabels(entry: String): Pair<String, String>? {
            val id = StringBuilder(); val labels = StringBuilder(); var inLabels = false; var i = 0
            while (i < entry.length) {
                val c = entry[i]
                if (c == '\\' && i + 1 < entry.length) {
                    val out = if (inLabels) labels else id
                    when (entry[i + 1]) { 't' -> out.append('\t'); 'n' -> out.append('\n'); 'r' -> out.append('\r'); else -> out.append(entry[i + 1]) }
                    i += 2; continue
                }
                if (c == '\t' && !inLabels) { inLabels = true; i++; continue }
                (if (inLabels) labels else id).append(c); i++
            }
            return if (inLabels) id.toString() to labels.toString() else null
        }
    }
    val provider: Flow<ProviderType> = ctx.ds.data.map { runCatching { ProviderType.valueOf(it[PROVIDER] ?: "LOCAL") }.getOrDefault(ProviderType.LOCAL) }
    val serverUrl: Flow<String> = ctx.ds.data.map { it[SERVER_URL] ?: "" }
    val username: Flow<String> = ctx.ds.data.map { it[USERNAME] ?: "" }
    val playbackSpeed: Flow<Float> = ctx.ds.data.map { it[PLAYBACK_SPEED] ?: 1f }
    val syncInterval: Flow<Int> = ctx.ds.data.map { it[SYNC_INTERVAL_MIN] ?: 60 }
    val notifyNew: Flow<Boolean> = ctx.ds.data.map { it[NOTIFY_NEW] ?: true }
    // New-article notification style: COUNT (default, one summary, no titles
    // on the lock screen) or INDIVIDUAL (optional per-article title+source,
    // capped per refresh with an overflow summary).
    val notifyMode: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("notify_mode")] ?: "COUNT" }
    suspend fun setNotifyMode(v: String) { ctx.ds.edit { it[stringPreferencesKey("notify_mode")] = if (v == "INDIVIDUAL") "INDIVIDUAL" else "COUNT" } }
    val notifyCap: Flow<Int> = ctx.ds.data.map { it[intPreferencesKey("notify_cap")] ?: 5 }
    suspend fun setNotifyCap(v: Int) { ctx.ds.edit { it[intPreferencesKey("notify_cap")] = v.coerceIn(1, 50) } }
    // Notify about an article title only once (desktop Python PR #160
    // parity), off by default. The persisted fingerprint history lives
    // beside it as one comma-joined string, newest last; it is device
    // notification state, so it stays out of library backups.
    val notifyNewArticlesOnce = flag("notify_new_articles_once", false)
    suspend fun notifiedHistoryRaw(): String =
        ctx.ds.data.first()[stringPreferencesKey("notified_title_history")] ?: ""
    suspend fun saveNotifiedHistoryRaw(v: String) {
        ctx.ds.edit { it[stringPreferencesKey("notified_title_history")] = v } }
    suspend fun secret(): String = ctx.ds.data.map { it[SECRET] ?: "" }.first().let { if (it.isEmpty()) "" else decrypt(it) }
    suspend fun refreshToken(): String = ctx.ds.data.map { it[REFRESH_TOKEN] ?: "" }.first().let { if (it.isEmpty()) "" else decrypt(it) }
    suspend fun appId(): String = ctx.ds.data.map { it[APP_ID] ?: "" }.first()
    suspend fun appKey(): String = ctx.ds.data.map { it[APP_KEY] ?: "" }.first()
    suspend fun saveProvider(p: ProviderType, url: String, user: String, secret: String, appId: String = "", appKey: String = "", refresh: String = "") {
        ctx.ds.edit { it[PROVIDER] = p.name; it[SERVER_URL] = url.trimEnd('/'); it[USERNAME] = user; it[SECRET] = if (secret.isEmpty()) "" else encrypt(secret); it[APP_ID] = appId; it[APP_KEY] = appKey; it[REFRESH_TOKEN] = if (refresh.isEmpty()) "" else encrypt(refresh) }
    }
    suspend fun setActive(p: ProviderType) { ctx.ds.edit { it[PROVIDER] = p.name } }
    fun flag(name: String, default: Boolean): Flow<Boolean> = ctx.ds.data.map { it[booleanPreferencesKey(name)] ?: default }
    suspend fun setFlag(name: String, v: Boolean) { ctx.ds.edit { it[booleanPreferencesKey(name)] = v } }
    val wifiOnly = flag("sync_wifi_only", false)
    val refreshOnStart = flag("refresh_on_start", false)
    val saveFullText = flag("save_full_text", false)
    // Off by default so a stray gesture cannot start dozens of downloads.
    val categoryDownloads = flag("category_downloads", false)
    // Articles kept per feed; 0 keeps everything.
    val maxPerFeed: Flow<Int> = ctx.ds.data.map { it[intPreferencesKey("max_per_feed")] ?: 0 }
    suspend fun setMaxPerFeed(v: Int) { ctx.ds.edit { it[intPreferencesKey("max_per_feed")] = v } }
    // Read/favorite changes not yet accepted by the provider: "R|articleId|1", "F|articleId|0".
    private val OUTBOX = stringSetPreferencesKey("outbox")
    val outbox: Flow<Set<String>> = ctx.ds.data.map { it[OUTBOX] ?: emptySet() }
    suspend fun editOutbox(f: (Set<String>) -> Set<String>) { ctx.ds.edit { it[OUTBOX] = f(it[OUTBOX] ?: emptySet()) } }
    // Up next queue (article ids) and the current position in it, restored at launch.
    suspend fun saveQueue(ids: List<String>, index: Int) { ctx.ds.edit { it[stringPreferencesKey("queue")] = ids.joinToString(","); it[intPreferencesKey("queue_index")] = index } }
    suspend fun savedQueue(): Pair<List<String>, Int> { val p = ctx.ds.data.first(); return (p[stringPreferencesKey("queue")] ?: "").split(",").filter { it.isNotBlank() } to (p[intPreferencesKey("queue_index")] ?: 0) }
    // Self-update: check GitHub releases on start (throttled), toggleable.
    val autoUpdateCheck = flag("auto_update_check", true)
    val updateLastCheck: Flow<Long> = ctx.ds.data.map { it[longPreferencesKey("update_last_check")] ?: 0L }
    suspend fun setUpdateLastCheck(v: Long) { ctx.ds.edit { it[longPreferencesKey("update_last_check")] = v } }
    val minifluxCursor: Flow<Long> = ctx.ds.data.map { it[longPreferencesKey("miniflux_cursor")] ?: 0L }
    suspend fun setMinifluxCursor(v: Long) { ctx.ds.edit { it[longPreferencesKey("miniflux_cursor")] = v } }
    // Podcast archive recovery, per feed: when it last scanned, the Wayback
    // snapshot cursor it reached, how many episodes it recovered, whether the
    // catalog is finished, and a listener-readable status. Keyed by feed id
    // and checked against a hash of the feed address, so a moved or reused
    // feed never inherits another show's cursor. No Room schema change.
    data class ArchiveState(val lastScanAt: Long = 0L, val cursor: String = "", val recovered: Int = 0, val complete: Boolean = false, val status: String = "")
    // Earlier addresses of the same feed (lineage) each keep their own state
    // under ArchiveRecovery.stateKey; the subscribed address keeps archive_<id>.
    private fun archiveHash(url: String) = org.blindrss.android.feed.ArchiveRecovery.addressHash(url)
    private fun parseArchive(raw: String?, url: String): ArchiveState {
        val parts = (raw ?: "").split("|", limit = 6)
        if (parts.size < 6 || parts[0] != archiveHash(url)) return ArchiveState()
        return ArchiveState(parts[1].toLongOrNull() ?: 0L, parts[2], parts[3].toIntOrNull() ?: 0, parts[4] == "1", parts[5])
    }
    private fun archiveKey(feedId: Long, url: String, address: String) = stringPreferencesKey(org.blindrss.android.feed.ArchiveRecovery.stateKey(feedId, url, address))
    suspend fun archiveState(feedId: Long, url: String, address: String = url): ArchiveState = parseArchive(ctx.ds.data.first()[archiveKey(feedId, url, address)], address)
    fun archiveStateFlow(feedId: Long, url: String): Flow<ArchiveState> = ctx.ds.data.map { parseArchive(it[stringPreferencesKey("archive_$feedId")], url) }
    suspend fun saveArchiveState(feedId: Long, url: String, st: ArchiveState, address: String = url) { ctx.ds.edit {
        it[archiveKey(feedId, url, address)] = listOf(archiveHash(address), st.lastScanAt.toString(), st.cursor, st.recovered.toString(), if (st.complete) "1" else "0", st.status.replace("|", "/")).joinToString("|") } }
    // Lineage addresses found for a feed, checked against the feed address
    // hash like the scan state, so a reused feed id inherits nothing.
    suspend fun archiveLineage(feedId: Long, url: String): List<String> {
        val parts = (ctx.ds.data.first()[stringPreferencesKey("archive_lineage_$feedId")] ?: "").split("\n")
        return if (parts.size < 2 || parts[0] != archiveHash(url)) emptyList() else parts.drop(1).filter { it.isNotBlank() }
    }
    suspend fun saveArchiveLineage(feedId: Long, url: String, lineage: List<String>) { ctx.ds.edit {
        it[stringPreferencesKey("archive_lineage_$feedId")] = (listOf(archiveHash(url)) + lineage).joinToString("\n") } }
    // Labels of trashed articles. The tombstone table has no labels column,
    // so the labels live beside it here, keyed by article id: trashing a
    // recovered episode and restoring it must bring back __archive and
    // __no_notify (and any listener labels), or the restored row quietly
    // loses its retention exemption and becomes an ordinary unread row.
    private val DELETED_LABELS = stringSetPreferencesKey("deleted_article_labels")
    suspend fun saveDeletedLabels(id: String, labels: String) { ctx.ds.edit { p ->
        val kept = (p[DELETED_LABELS] ?: emptySet()).filter { decodeDeletedLabels(it)?.first != id }.toMutableSet()
        if (labels.isNotBlank()) kept += encodeDeletedLabels(id, labels)
        p[DELETED_LABELS] = kept } }
    suspend fun deletedLabels(id: String): String =
        ctx.ds.data.first()[DELETED_LABELS]?.firstNotNullOfOrNull { decodeDeletedLabels(it)?.takeIf { d -> d.first == id }?.second } ?: ""
    suspend fun clearDeletedLabels(id: String) { ctx.ds.edit { p ->
        p[DELETED_LABELS] = (p[DELETED_LABELS] ?: emptySet()).filter { decodeDeletedLabels(it)?.first != id }.toSet() } }
    suspend fun clearAllDeletedLabels() { ctx.ds.edit { it.remove(DELETED_LABELS) } }
    suspend fun moveDeletedLabels(from: String, to: String) {
        if (from == to) return
        val labels = deletedLabels(from); if (labels.isBlank()) return
        clearDeletedLabels(from); saveDeletedLabels(to, labels) }
    suspend fun setSpeed(v: Float) { ctx.ds.edit { it[PLAYBACK_SPEED] = v } }
    // User-configurable seek step in milliseconds (the Back/Forward buttons
    // and headset seek buttons); the fixed 60-second step is separate.
    val seekIntervalMs: Flow<Long> = ctx.ds.data.map { it[longPreferencesKey("seek_interval_ms")] ?: 10_000L }
    suspend fun setSeekIntervalMs(v: Long) { ctx.ds.edit { it[longPreferencesKey("seek_interval_ms")] = v.coerceIn(1_000L, 600_000L) } }
    suspend fun setSyncInterval(v: Int) { ctx.ds.edit { it[SYNC_INTERVAL_MIN] = v } }
    suspend fun setNotify(v: Boolean) { ctx.ds.edit { it[NOTIFY_NEW] = v } }
    // Per-provider saved accounts, so switching providers keeps each login.
    data class Account(val url: String = "", val user: String = "", val secret: String = "", val appId: String = "", val appKey: String = "", val refresh: String = "") {
        override fun toString(): String = "Account(url=$url, user=$user, secret=[REDACTED], appId=$appId, appKey=[REDACTED], refresh=[REDACTED])"
    }
    private fun acctKey(t: ProviderType, f: String) = stringPreferencesKey("acct_${t.name}_$f")
    suspend fun account(t: ProviderType): Account { val p = ctx.ds.data.first()
        fun dec(k: String): String { val v = p[acctKey(t, k)] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
        return Account(p[acctKey(t, "url")] ?: "", p[acctKey(t, "user")] ?: "", dec("secret"), p[acctKey(t, "appid")] ?: "", p[acctKey(t, "appkey")] ?: "", dec("refresh")) }
    suspend fun saveAccount(t: ProviderType, a: Account) { ctx.ds.edit { it[acctKey(t, "url")] = a.url.trimEnd('/'); it[acctKey(t, "user")] = a.user
        it[acctKey(t, "secret")] = if (a.secret.isEmpty()) "" else encrypt(a.secret); it[acctKey(t, "appid")] = a.appId; it[acctKey(t, "appkey")] = a.appKey
        it[acctKey(t, "refresh")] = if (a.refresh.isEmpty()) "" else encrypt(a.refresh) } }
    // How articles open on tap. Browser is the default.
    val articleOpenMode: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("article_open_mode")] ?: "BROWSER" }
    suspend fun setArticleOpenMode(v: String) { ctx.ds.edit { it[stringPreferencesKey("article_open_mode")] = v } }
    // Where YouTube links open: YOUTUBE_APP, SMARTTUBE, BROWSER, IN_APP.
    val youtubeOpenMode: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("youtube_open_mode")] ?: "YOUTUBE_APP" }
    suspend fun setYoutubeOpenMode(v: String) { ctx.ds.edit { it[stringPreferencesKey("youtube_open_mode")] = v } }
    // Discovery preferences and optional directory API keys (keys encrypted).
    val discoveryCountry: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("discovery_country")] ?: "CA" }
    val discoveryLanguage: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("discovery_language")] ?: "en" }
    val discoveryCity: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("discovery_city")] ?: "" }
    val discoveryRegion: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("discovery_region")] ?: "" }
    suspend fun setDiscoveryLocale(country: String, language: String, city: String, region: String) { ctx.ds.edit { it[stringPreferencesKey("discovery_country")] = country; it[stringPreferencesKey("discovery_language")] = language; it[stringPreferencesKey("discovery_city")] = city; it[stringPreferencesKey("discovery_region")] = region } }
    suspend fun newsApiKey(): String { val v = ctx.ds.data.first()[stringPreferencesKey("newsapi_key_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    suspend fun theNewsApiKey(): String { val v = ctx.ds.data.first()[stringPreferencesKey("thenewsapi_key_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    suspend fun setApiKeys(newsApi: String, theNewsApi: String) { ctx.ds.edit { it[stringPreferencesKey("newsapi_key_enc")] = if (newsApi.isEmpty()) "" else encrypt(newsApi); it[stringPreferencesKey("thenewsapi_key_enc")] = if (theNewsApi.isEmpty()) "" else encrypt(theNewsApi) } }
    // How article lists are read (Settings > Reading).
    val listPrefs: Flow<org.blindrss.android.ui.ListReadingPrefs> = ctx.ds.data.map { p ->
        org.blindrss.android.ui.ListReadingPrefs(
            readSource = p[booleanPreferencesKey("list_read_source")] ?: true,
            readAuthor = p[booleanPreferencesKey("list_read_author")] ?: true,
            readDate = p[booleanPreferencesKey("list_read_date")] ?: true,
            readText = p[booleanPreferencesKey("list_read_text")] ?: true,
            textAmount = p[stringPreferencesKey("list_text_amount")] ?: "FULL",
            readFlags = p[booleanPreferencesKey("list_read_flags")] ?: true,
            statusPosition = p[stringPreferencesKey("list_status_position")] ?: "END") }
    suspend fun setListPrefs(prefs: org.blindrss.android.ui.ListReadingPrefs) { ctx.ds.edit { it[booleanPreferencesKey("list_read_source")] = prefs.readSource; it[booleanPreferencesKey("list_read_author")] = prefs.readAuthor; it[booleanPreferencesKey("list_read_date")] = prefs.readDate; it[booleanPreferencesKey("list_read_text")] = prefs.readText; it[stringPreferencesKey("list_text_amount")] = prefs.textAmount; it[booleanPreferencesKey("list_read_flags")] = prefs.readFlags; it[stringPreferencesKey("list_status_position")] = prefs.statusPosition } }
    // Article list sort (field + direction), applied to every view in memory.
    // Parsed through ArticleSortPrefs so an unknown stored value falls back
    // to newest-first dates instead of wedging the lists.
    val articleSort: Flow<org.blindrss.android.ui.ArticleSortPrefs> = ctx.ds.data.map { org.blindrss.android.ui.ArticleSortPrefs.parse(it[stringPreferencesKey("article_sort")]) }
    suspend fun setArticleSort(prefs: org.blindrss.android.ui.ArticleSortPrefs) { ctx.ds.edit { it[stringPreferencesKey("article_sort")] = prefs.serialize() } }
    // Fetch identity for bot-protected feeds/pages (Settings > Sync and notifications > Fetching).
    val feedUaPreset: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("feed_ua_preset")] ?: "BLINDRSS" }
    suspend fun setFeedUaPreset(v: String) { ctx.ds.edit { it[stringPreferencesKey("feed_ua_preset")] = v } }
    suspend fun siteCookies(): String { val v = ctx.ds.data.first()[stringPreferencesKey("site_cookies_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    suspend fun setSiteCookies(raw: String) { val clean = FetchIdentity.sanitizeCookies(raw); ctx.ds.edit { it[stringPreferencesKey("site_cookies_enc")] = if (clean.isEmpty()) "" else encrypt(clean) } }
    val refreshChime = flag("refresh_chime", true)
    // Article retention by age in days; 0 keeps everything (desktop retention).
    val retentionDays: Flow<Int> = ctx.ds.data.map { it[intPreferencesKey("retention_days")] ?: 0 }
    suspend fun setRetentionDays(v: Int) { ctx.ds.edit { it[intPreferencesKey("retention_days")] = v } }
    // Delete behaviour: TOMBSTONE (Deleted Articles, default), PERMANENT, or
    // MOVE to a category; optional confirmation prompt before deleting.
    val deleteBehaviour: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("delete_behaviour")] ?: "TOMBSTONE" }
    val deleteMoveTarget: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("delete_move_target")] ?: "Uncategorized" }
    val confirmDelete = flag("confirm_delete", false)
    suspend fun setDeleteBehaviour(v: String, target: String) { ctx.ds.edit { it[stringPreferencesKey("delete_behaviour")] = v; it[stringPreferencesKey("delete_move_target")] = target } }
    // Search scope: titles only, or titles and text (default).
    val searchTitlesOnly = flag("search_titles_only", false)
    // Reader presentation toggles (desktop/iOS; all off by default).
    val readerBullets = flag("reader_bullets", false)
    val readerQuotes = flag("reader_quotes", false)
    val readerLinkTargets = flag("reader_link_targets", false)
    val readerImageAlt = flag("reader_image_alt", false)
    // Structured reader (headings, lists, tables, links): on by default.
    val readerStructured = flag("reader_structured", true)
    // Groups.io API key (Settings > Sync), encrypted like the other keys:
    // unlocks member-only group archives in ForumText via api.groups.io.
    suspend fun groupsioApiKey(): String { val v = ctx.ds.data.first()[stringPreferencesKey("groupsio_key_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    suspend fun setGroupsioApiKey(v: String) { ctx.ds.edit { it[stringPreferencesKey("groupsio_key_enc")] = if (v.isEmpty()) "" else encrypt(v) } }
    // Article translation (Settings > Reading): opt-in, off by default. The
    // per-provider API key is encrypted like every other secret here; an empty
    // decrypt reads as "not configured" to the resolver.
    val translationEnabled = flag("translation_enabled", false)
    val translationProvider: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("translation_provider")] ?: "grok" }
    val translationTarget: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("translation_target_language")] ?: "en" }
    suspend fun translationApiKey(provider: String): String { val v = ctx.ds.data.first()[stringPreferencesKey("translation_key_${provider}_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    fun translationModel(provider: String): Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("translation_model_$provider")] ?: "" }
    suspend fun saveTranslation(enabled: Boolean, provider: String, target: String, model: String, apiKey: String) { ctx.ds.edit {
        it[booleanPreferencesKey("translation_enabled")] = enabled; it[stringPreferencesKey("translation_provider")] = provider
        // Stored format unchanged: still the language code string under the
        // same key. A preset name/display label picked or typed in the UI
        // is normalised to its code here, exactly as the desktop dialog's
        // _translation_language_code_from_ui does on save; a free-text
        // value with no preset is stored as typed.
        it[stringPreferencesKey("translation_target_language")] = TranslationLanguages.codeFromUiText(target)
        it[stringPreferencesKey("translation_model_$provider")] = model.trim()
        it[stringPreferencesKey("translation_key_${provider}_enc")] = if (apiKey.isEmpty()) "" else encrypt(apiKey) } }
    // YouTube account (SmartTube-style device-code sign-in): the refresh
    // token and the scraped TV client constants, all encrypted.
    suspend fun youtubeRefreshToken(): String { val v = ctx.ds.data.first()[stringPreferencesKey("yt_refresh_enc")] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
    suspend fun youtubeClientConstants(): Pair<String, String> { val p = ctx.ds.data.first()
        fun dec(k: String): String { val v = p[stringPreferencesKey(k)] ?: ""; return if (v.isEmpty()) "" else decrypt(v) }
        return dec("yt_client_id_enc") to dec("yt_client_secret_enc") }
    val youtubeAccountName: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("yt_account_name")] ?: "" }
    suspend fun saveYoutubeSession(refreshToken: String, clientId: String, clientSecret: String, accountName: String, accountId: String = "") { ctx.ds.edit {
        it[stringPreferencesKey("yt_refresh_enc")] = if (refreshToken.isEmpty()) "" else encrypt(refreshToken)
        it[stringPreferencesKey("yt_client_id_enc")] = if (clientId.isEmpty()) "" else encrypt(clientId)
        it[stringPreferencesKey("yt_client_secret_enc")] = if (clientSecret.isEmpty()) "" else encrypt(clientSecret)
        it[stringPreferencesKey("yt_account_name")] = accountName
        // accountId is a hash, not a secret; a blank value (token rotation
        // re-saves) keeps the stored one so the account scope survives.
        if (accountId.isNotEmpty()) it[stringPreferencesKey("yt_account_id")] = accountId } }
    suspend fun clearYoutubeSession() { ctx.ds.edit { it.remove(stringPreferencesKey("yt_refresh_enc")); it.remove(stringPreferencesKey("yt_client_id_enc")); it.remove(stringPreferencesKey("yt_client_secret_enc")); it.remove(stringPreferencesKey("yt_account_name")); it.remove(stringPreferencesKey("yt_account_id")) } }
    // Stable per-account scope for the recommendations feed and import
    // state (issue #14), derived from the refresh token at sign-in and
    // kept across token rotations. No Room schema change.
    val youtubeAccountId: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("yt_account_id")] ?: "" }
    suspend fun saveYoutubeAccountId(id: String) { ctx.ds.edit { it[stringPreferencesKey("yt_account_id")] = id } }
    // Opt-in subscription import and periodic YouTube refresh (both off by
    // default), the category new channels land in, and last-sync markers.
    val ytImportEnabled = flag("yt_import_enabled", false)
    val ytPeriodicSync = flag("yt_periodic_sync", false)
    val ytAddToProvider = flag("yt_add_to_provider", false)
    val ytImportCategory: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("yt_import_category")]?.takeIf { c -> c.isNotBlank() } ?: "YouTube" }
    suspend fun setYtImportCategory(v: String) { ctx.ds.edit { it[stringPreferencesKey("yt_import_category")] = v.trim().ifEmpty { "YouTube" } } }
    val ytLastSync: Flow<Long> = ctx.ds.data.map { it[longPreferencesKey("yt_last_sync")] ?: 0L }
    val ytLastStatus: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("yt_last_status")] ?: "" }
    suspend fun setYtSyncState(at: Long, status: String) { ctx.ds.edit { it[longPreferencesKey("yt_last_sync")] = at; it[stringPreferencesKey("yt_last_status")] = status } }
    // Every channel id an earlier enumeration saw and handled, so a feed
    // the user deleted is not re-added by the next sync (desktop parity).
    private val YT_KNOWN = stringSetPreferencesKey("yt_known_channels")
    val ytKnownChannels: Flow<Set<String>> = ctx.ds.data.map { it[YT_KNOWN] ?: emptySet() }
    suspend fun saveYtKnownChannels(ids: Set<String>) { ctx.ds.edit { it[YT_KNOWN] = ids } }
    // Sign-out removal choice: drop account feed + import markers.
    suspend fun clearYoutubeAccountData() { ctx.ds.edit {
        it.remove(YT_KNOWN); it.remove(stringPreferencesKey("yt_last_status")); it.remove(longPreferencesKey("yt_last_sync"))
        it.remove(booleanPreferencesKey("yt_expired_notified")) } }
    // Last content route, restored at launch (desktop remember-last-feed).
    val restoreLastView = flag("restore_last_view", true)
    val lastRoute: Flow<String> = ctx.ds.data.map { it[stringPreferencesKey("last_route")] ?: "" }
    suspend fun setLastRoute(v: String) { ctx.ds.edit { it[stringPreferencesKey("last_route")] = v } }
    val skipSilence: Flow<Boolean> = ctx.ds.data.map { it[booleanPreferencesKey("skip_silence")] ?: true }
    val sponsorBlock: Flow<Boolean> = ctx.ds.data.map { it[booleanPreferencesKey("sponsorblock")] ?: true }
    val eqEnabled: Flow<Boolean> = ctx.ds.data.map { it[booleanPreferencesKey("eq_enabled")] ?: false }
    val eqBands: Flow<List<Int>> = ctx.ds.data.map { p -> (p[stringPreferencesKey("eq_bands")] ?: "").split(",").mapNotNull { it.toIntOrNull() } }
    suspend fun setSkipSilence(v: Boolean) { ctx.ds.edit { it[booleanPreferencesKey("skip_silence")] = v } }
    suspend fun setSponsorBlock(v: Boolean) { ctx.ds.edit { it[booleanPreferencesKey("sponsorblock")] = v } }
    suspend fun setEq(enabled: Boolean, bands: List<Int>) { ctx.ds.edit { it[booleanPreferencesKey("eq_enabled")] = enabled; it[stringPreferencesKey("eq_bands")] = bands.joinToString(",") } }
    // ---- Library backup (issue #15) ----
    // Allow-list, not deny-list: a new key added later is excluded until it
    // is named here. Every device-bound secret stays out: provider secrets
    // and refresh tokens, per-account secrets/app keys, translation and
    // discovery API keys, Groups.io key, site cookies and the YouTube
    // session. Those keys are recognisable ("*_enc", "*_secret", app_key,
    // acct_*_appkey/refresh) but the allow-list below is the real gate.
    // Inoreader app_id and provider urls/usernames are plaintext metadata,
    // not credentials, and are included so a restored library keeps its
    // provider choice; the user signs in again on the new device.
    private val BACKUP_EXACT_KEYS = setOf(
        "provider", "server_url", "username", "app_id",
        "playback_speed", "sync_interval_min", "notify_new", "notify_mode", "notify_cap",
        "notify_new_articles_once",
        "sync_wifi_only", "refresh_on_start", "save_full_text", "category_downloads",
        "max_per_feed", "auto_update_check", "feed_ua_preset", "retention_days",
        "delete_behaviour", "delete_move_target", "confirm_delete", "search_titles_only",
        "translation_enabled", "translation_provider", "translation_target_language",
        "discovery_country", "discovery_language", "discovery_city", "discovery_region",
        "article_open_mode", "youtube_open_mode", "article_sort",
        "queue", "queue_index", "deleted_article_labels",
        "yt_import_enabled", "yt_periodic_sync", "yt_add_to_provider", "yt_import_category",
        "yt_last_sync", "yt_last_status", "yt_known_channels", "yt_account_name", "yt_account_id",
        "restore_last_view", "last_route", "skip_silence", "sponsorblock",
        "eq_enabled", "eq_bands", "seek_interval_ms", "refresh_chime",
        "backup_schedule_enabled")
    fun isExportableBackupKey(key: String): Boolean {
        if (key.contains("_enc")) return false
        if (key in BACKUP_EXACT_KEYS) return true
        if (key.startsWith("list_")) return true
        if (key.startsWith("reader_")) return true
        if (key.startsWith("translation_model_")) return true
        // Per-archive-recovery state, keyed by preserved feed id.
        if (key.startsWith("archive_")) return true
        if (key.startsWith("acct_")) {
            val field = key.substringAfterLast('_')
            return field == "url" || field == "user" || field == "appid"
        }
        return false
    }
    // Typed JSON snapshot of the exportable settings only:
    // {"key":{"t":"s|b|i|l|f|ss","v":...}}. Never contains a credential.
    suspend fun backupSettingsJson(): org.json.JSONObject {
        val out = org.json.JSONObject()
        for ((key, value) in ctx.ds.data.first().asMap()) {
            if (!isExportableBackupKey(key.name)) continue
            val enc = org.json.JSONObject()
            when (value) {
                is String -> { enc.put("t", "s"); enc.put("v", value) }
                is Boolean -> { enc.put("t", "b"); enc.put("v", value) }
                is Int -> { enc.put("t", "i"); enc.put("v", value) }
                is Long -> { enc.put("t", "l"); enc.put("v", value) }
                is Float -> { enc.put("t", "f"); enc.put("v", value.toDouble()) }
                is Set<*> -> { enc.put("t", "ss"); val arr = org.json.JSONArray(); value.filterIsInstance<String>().forEach { arr.put(it) }; enc.put("v", arr) }
                else -> continue
            }
            out.put(key.name, enc)
        }
        return out
    }
    // Applies a validated backup snapshot. Credential keys on this device
    // are never touched (the snapshot cannot contain them). The sync
    // outbox is always cleared: unaccepted changes replaying months later
    // or onto another account are worse than losing them. The Miniflux
    // cursor is cleared only when the provider identity differs.
    // Queue ids and deleted-label entries are filtered to articles and
    // tombstones that exist after the Room restore; archive state is
    // filtered to restored feed ids. Callers pass identityMatches=false
    // when backup provider/url/user differ from this device's.
    suspend fun applyBackupSettingsJson(snapshot: org.json.JSONObject, validArticleIds: Set<String>, validDeletedIds: Set<String>, validFeedIds: Set<Long>, identityMatches: Boolean) {
        ctx.ds.edit { prefs ->
            // Drop every exportable key first: keys the backup lacks reset
            // to defaults instead of keeping this device's values.
            val present = prefs.asMap().keys.map { it.name }
            for (name in present) if (isExportableBackupKey(name)) {
                when (name) {
                    "queue" -> prefs.remove(stringPreferencesKey(name))
                    "queue_index" -> prefs.remove(intPreferencesKey(name))
                    "deleted_article_labels" -> prefs.remove(stringSetPreferencesKey(name))
                    else -> removeExportable(prefs, name)
                }
            }
            prefs.remove(stringPreferencesKey("outbox"))
            if (!identityMatches) prefs.remove(longPreferencesKey("miniflux_cursor"))
            val keys = snapshot.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                if (!isExportableBackupKey(name)) continue
                if (name.startsWith("archive_")) {
                    val feedId = name.removePrefix("archive_lineage_").removePrefix("archive_").toLongOrNull()
                    if (feedId == null || feedId !in validFeedIds) continue
                }
                val enc = snapshot.optJSONObject(name) ?: continue
                val t = enc.optString("t")
                when (t) {
                    "s" -> { var v = enc.optString("v")
                        if (name == "queue") v = v.split(",").filter { it in validArticleIds }.joinToString(",")
                        prefs[stringPreferencesKey(name)] = v }
                    "b" -> prefs[booleanPreferencesKey(name)] = enc.optBoolean("v")
                    "i" -> prefs[intPreferencesKey(name)] = enc.optInt("v")
                    "l" -> prefs[longPreferencesKey(name)] = enc.optLong("v")
                    "f" -> prefs[floatPreferencesKey(name)] = enc.optDouble("v", 1.0).toFloat()
                    "ss" -> { val arr = enc.optJSONArray("v") ?: org.json.JSONArray()
                        val items = (0 until arr.length()).map { arr.optString(it) }
                        val kept = if (name == "deleted_article_labels")
                            items.filter { decodeDeletedLabels(it)?.let { d -> d.first in validDeletedIds } ?: false } else items
                        prefs[stringSetPreferencesKey(name)] = kept.toSet() }
                }
            }
            // Clamp the queue index against the filtered queue.
            val queueIds = (prefs[stringPreferencesKey("queue")] ?: "").split(",").filter { it.isNotBlank() }
            val idx = prefs[intPreferencesKey("queue_index")] ?: 0
            prefs[intPreferencesKey("queue_index")] = if (queueIds.isEmpty()) 0 else idx.coerceIn(0, queueIds.size - 1)
        }
    }
    // Type of an existing exportable entry is unknown through the public
    // removal API, so try the types this store actually writes for the
    // given key; MutablePreferences.remove of a differently-typed key is
    // a no-op in practice because keys are matched by name+type, and the
    // typed put below overwrites by name on edit regardless. To be safe
    // we remove under every scalar type.
    private fun removeExportable(prefs: MutablePreferences, name: String) {
        prefs.remove(stringPreferencesKey(name)); prefs.remove(booleanPreferencesKey(name))
        prefs.remove(intPreferencesKey(name)); prefs.remove(longPreferencesKey(name))
        prefs.remove(floatPreferencesKey(name)); prefs.remove(stringSetPreferencesKey(name))
    }
    // Automatic backup (opt-in): enable flag shares the flag() helpers.
    val backupScheduleEnabled = flag("backup_schedule_enabled", false)
    val backupLastAt: Flow<Long> = ctx.ds.data.map { it[longPreferencesKey("backup_last_at")] ?: 0L }
    suspend fun setBackupLastAt(v: Long) { ctx.ds.edit { it[longPreferencesKey("backup_last_at")] = v } }
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("blindrss_key", null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("blindrss_key", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(c.iv + ct)
    }
    private fun decrypt(b64: String): String = try {
        val raw = Base64.getDecoder().decode(b64); val iv = raw.copyOfRange(0, 12); val ct = raw.copyOfRange(12, raw.size)
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct), Charsets.UTF_8)
    } catch (_: Exception) { "" }
}
