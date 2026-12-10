package org.blindrss.android.data

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.blindrss.android.settings.SettingsStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// Whole-library backup (issue #15), the Android counterpart of the desktop
// core/backup.py. One ZIP with a manifest and one JSON-lines entry per Room
// table plus the allow-listed settings snapshot. It is deliberately NOT a
// raw database copy: the format is app-defined and versioned, so a restore
// validates everything (version, per-entry SHA-256, row counts, duplicate
// keys, orphan references, URL schemes, size caps) before touching current
// data, then swaps tables inside one Room transaction. Settings ride along
// typed but credential-free (see SettingsStore.backupSettingsJson); a
// pre-restore snapshot of the current library is kept in memory so a
// settings failure after the Room commit rolls the library back too.
// Download episode files themselves are not archived (they are large and
// mostly re-downloadable): only metadata, remapped by file name onto this
// device's episodes folder, and rows whose file is absent are dropped and
// counted rather than restored pointing nowhere.
class BackupException(message: String) : Exception(message)

data class BackupCounts(
    val feeds: Int = 0, val articles: Int = 0, val chapters: Int = 0,
    val deleted: Int = 0, val categories: Int = 0, val smartFolders: Int = 0,
    val rules: Int = 0, val downloads: Int = 0, val playback: Int = 0,
    val settingsKeys: Int = 0
) {
    fun describe(): String =
        "$feeds feeds, $articles articles, $chapters chapters, $deleted deleted articles, " +
            "$categories categories, $smartFolders smart folders, $rules filter rules, " +
            "$downloads downloads, $playback playback positions, $settingsKeys settings"
}

data class BackupSummary(
    val createdAtMs: Long,
    val formatVersion: Int,
    val counts: BackupCounts,
    val downloadsPresentHere: Int,
    val downloadsMissingHere: Int,
    val providerIdentityMatches: Boolean = true
)

data class RestoreResult(
    val counts: BackupCounts,
    val downloadsDroppedMissingFile: Int,
    val providerIdentityMatched: Boolean
)

data class LibraryData(
    val feeds: List<FeedEntity>,
    val articles: List<ArticleEntity>,
    val chapters: List<ChapterEntity>,
    val deleted: List<DeletedArticleEntity>,
    val categories: List<CategoryEntity>,
    val smartFolders: List<SmartFolderEntity>,
    val rules: List<FilterRuleEntity>,
    val downloads: List<DownloadEntity>,
    val playback: List<PlaybackStateEntity>,
    val settings: JSONObject
) {
    fun counts() = BackupCounts(
        feeds.size, articles.size, chapters.size, deleted.size, categories.size,
        smartFolders.size, rules.size, downloads.size, playback.size, settings.length())
}

class ParsedBackup(
    val createdAtMs: Long,
    val formatVersion: Int,
    val appVersion: String,
    val data: LibraryData
) {
    fun summary(downloadsKeptHere: Int, downloadsDropped: Int, identityMatches: Boolean = true) = BackupSummary(
        createdAtMs, formatVersion, data.counts(), downloadsKeptHere, downloadsDropped, identityMatches)
}

class LibraryBackup(
    private val db: AppDatabase,
    private val settings: SettingsStore,
    private val episodesDir: () -> File,
    private val appVersion: String = "",
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val FORMAT_VERSION = 1
        const val ROOM_VERSION = 5
        const val MANIFEST = "manifest.json"
        const val SETTINGS_ENTRY = "settings.json"
        val TABLE_ENTRIES = listOf(
            "feeds.jsonl", "articles.jsonl", "chapters.jsonl", "deleted.jsonl",
            "categories.jsonl", "smart_folders.jsonl", "filter_rules.jsonl",
            "downloads.jsonl", "playback_state.jsonl")
        val ALL_ENTRIES = TABLE_ENTRIES + SETTINGS_ENTRY + MANIFEST
        const val MAX_ARCHIVE_BYTES = 256L * 1024 * 1024
        const val MAX_ENTRY_BYTES = 128L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
        const val MAX_FEEDS = 10_000
        const val MAX_ARTICLES = 100_000
        const val MAX_CHAPTERS = 200_000
        const val MAX_DELETED = 100_000
        const val MAX_CATEGORIES = 10_000
        const val MAX_SMART = 10_000
        const val MAX_RULES = 10_000
        const val MAX_DOWNLOADS = 100_000
        const val MAX_PLAYBACK = 100_000
        const val MAX_SETTINGS_KEYS = 5_000
        const val AUTO_PREFIX = "BlindRSS-auto-backup-"
        const val AUTO_KEEP = 7

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        // writes one auto-backup file into dir and rotates: keeps the newest
        // AUTO_KEEP files carrying our prefix, deletes only those.
        suspend fun writeAutoBackup(backup: LibraryBackup, dir: File): File {
            dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dest = File(dir, "$AUTO_PREFIX$stamp.zip")
            FileOutputStream(dest).use { backup.exportTo(it) }
            val mine = dir.listFiles()?.filter {
                it.isFile && it.name.startsWith(AUTO_PREFIX) && it.name.endsWith(".zip")
            }?.sortedBy { it.name }.orEmpty()
            if (mine.size > AUTO_KEEP) mine.take(mine.size - AUTO_KEEP).forEach { it.delete() }
            return dest
        }
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count = 0L
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) { count += n; if (count > MAX_ARCHIVE_BYTES) throw BackupException("Backup file is too large.") }
            return n
        }
        override fun read(): Int {
            val n = super.read()
            if (n >= 0) { count++; if (count > MAX_ARCHIVE_BYTES) throw BackupException("Backup file is too large.") }
            return n
        }
    }

    // ---------- export ----------

    private suspend fun readRows(): LibraryData = withContext(Dispatchers.IO) {
        LibraryData(
            feeds = db.feedDao().all(),
            articles = db.articleDao().allFull(),
            chapters = db.miscDao().allChapters(),
            deleted = db.miscDao().allDeleted(),
            categories = db.miscDao().allCategories(),
            smartFolders = db.miscDao().allSmart(),
            rules = db.miscDao().allRules(),
            downloads = db.miscDao().allDownloads(),
            playback = db.miscDao().allPlayback(),
            settings = settings.backupSettingsJson())
    }

    suspend fun exportTo(out: OutputStream) {
        val data = readRows()
        val c = data.counts()
        if (c.feeds > MAX_FEEDS || c.articles > MAX_ARTICLES || c.chapters > MAX_CHAPTERS ||
            c.deleted > MAX_DELETED || c.categories > MAX_CATEGORIES || c.smartFolders > MAX_SMART ||
            c.rules > MAX_RULES || c.downloads > MAX_DOWNLOADS || c.playback > MAX_PLAYBACK ||
            c.settingsKeys > MAX_SETTINGS_KEYS)
            throw BackupException("Library is too large to back up in one file.")
        withContext(Dispatchers.IO) {
            val hashes = LinkedHashMap<String, String>()
            ZipOutputStream(BufferedOutputStream(out)).use { zip ->
                fun entry(name: String, lines: List<String>) {
                    val md = MessageDigest.getInstance("SHA-256")
                    zip.putNextEntry(ZipEntry(name))
                    val digest = java.security.DigestOutputStream(zip, md)
                    for (line in lines) digest.write((line + "\n").toByteArray(Charsets.UTF_8))
                    digest.flush()
                    zip.closeEntry()
                    hashes[name] = md.digest().joinToString("") { "%02x".format(it) }
                }
                entry("feeds.jsonl", data.feeds.map { feedJson(it).toString() })
                entry("articles.jsonl", data.articles.map { articleJson(it).toString() })
                entry("chapters.jsonl", data.chapters.map { chapterJson(it).toString() })
                entry("deleted.jsonl", data.deleted.map { deletedJson(it).toString() })
                entry("categories.jsonl", data.categories.map { categoryJson(it).toString() })
                entry("smart_folders.jsonl", data.smartFolders.map { smartJson(it).toString() })
                entry("filter_rules.jsonl", data.rules.map { ruleJson(it).toString() })
                entry("downloads.jsonl", data.downloads.map { downloadJson(it).toString() })
                entry("playback_state.jsonl", data.playback.map { playbackJson(it).toString() })
                entry(SETTINGS_ENTRY, listOf(data.settings.toString()))
                val manifest = JSONObject()
                manifest.put("formatVersion", FORMAT_VERSION)
                manifest.put("roomVersion", ROOM_VERSION)
                manifest.put("appVersion", appVersion)
                manifest.put("createdAtMs", nowMs())
                val countsObj = JSONObject()
                countsObj.put("feeds", c.feeds); countsObj.put("articles", c.articles)
                countsObj.put("chapters", c.chapters); countsObj.put("deleted", c.deleted)
                countsObj.put("categories", c.categories); countsObj.put("smartFolders", c.smartFolders)
                countsObj.put("rules", c.rules); countsObj.put("downloads", c.downloads)
                countsObj.put("playback", c.playback); countsObj.put("settingsKeys", c.settingsKeys)
                manifest.put("counts", countsObj)
                val hashObj = JSONObject()
                for ((k, v) in hashes) hashObj.put(k, v)
                manifest.put("sha256", hashObj)
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    // ---------- validate / parse (touches nothing) ----------

    suspend fun readAndValidate(input: InputStream): ParsedBackup = withContext(Dispatchers.IO) {
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        try {
            ZipInputStream(BufferedInputStream(CountingInputStream(input))).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    // Flat allow-listed names only: no directories, no "..",
                    // no absolute or nested paths can ever be written out.
                    if (name !in ALL_ENTRIES) throw BackupException("This file is not a BlindRSS library backup.")
                    if (entries.containsKey(name)) throw BackupException("Backup has a duplicate entry: $name")
                    val buf = ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    var read = zip.read(chunk)
                    while (read >= 0) {
                        buf.write(chunk, 0, read)
                        if (buf.size().toLong() > MAX_ENTRY_BYTES)
                            throw BackupException("Backup entry $name is too large.")
                        read = zip.read(chunk)
                    }
                    total += buf.size()
                    if (total > MAX_TOTAL_BYTES) throw BackupException("Backup contents are too large.")
                    entries[name] = buf.toByteArray()
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } catch (e: BackupException) { throw e }
        catch (e: Exception) { throw BackupException("This file is not a readable BlindRSS backup. It may be damaged.") }
        if (entries.keys.sorted() != ALL_ENTRIES.sorted())
            throw BackupException("This file is not a complete BlindRSS library backup.")
        val manifest = try { JSONObject(String(entries.getValue(MANIFEST), Charsets.UTF_8)) }
            catch (e: Exception) { throw BackupException("Backup manifest is damaged.") }
        val version = manifest.optInt("formatVersion", -1)
        if (version > FORMAT_VERSION)
            throw BackupException("This backup was made by a newer BlindRSS (format $version). Update BlindRSS first.")
        if (version != FORMAT_VERSION)
            throw BackupException("This backup has an unsupported format version.")
        val hashObj = manifest.optJSONObject("sha256")
            ?: throw BackupException("Backup manifest has no checksums.")
        for (name in ALL_ENTRIES - MANIFEST) {
            val expected = hashObj.optString(name, "")
            if (expected.isEmpty() || expected != sha256Hex(entries.getValue(name)))
                throw BackupException("Backup entry $name failed its checksum. The file is damaged.")
        }
        val data = parseData(entries)
        val countsObj = manifest.optJSONObject("counts")
            ?: throw BackupException("Backup manifest has no row counts.")
        val actual = data.counts()
        fun check(key: String, n: Int) {
            if (!countsObj.has(key) || countsObj.optInt(key, -1) != n)
                throw BackupException("Backup row counts do not match its contents.")
        }
        check("feeds", actual.feeds); check("articles", actual.articles)
        check("chapters", actual.chapters); check("deleted", actual.deleted)
        check("categories", actual.categories); check("smartFolders", actual.smartFolders)
        check("rules", actual.rules); check("downloads", actual.downloads)
        check("playback", actual.playback); check("settingsKeys", actual.settingsKeys)
        ParsedBackup(
            createdAtMs = manifest.optLong("createdAtMs", 0L),
            formatVersion = version,
            appVersion = manifest.optString("appVersion", ""),
            data = data)
    }

    // ---------- restore ----------

    // How many download rows point at a file present in this device's
    // episodes folder (by file name), for the confirmation dialog.
    fun downloadsPresentHere(downloads: List<DownloadEntity>): Pair<Int, Int> {
        val dir = episodesDir()
        var kept = 0
        for (d in downloads) {
            val base = File(d.filePath).name
            if (base.isNotBlank() && base != ".." && File(dir, base).isFile) kept++
        }
        return kept to (downloads.size - kept)
    }

    private fun remapDownloads(downloads: List<DownloadEntity>): Pair<List<DownloadEntity>, Int> {
        val dir = episodesDir()
        val kept = mutableListOf<DownloadEntity>()
        for (d in downloads) {
            val base = File(d.filePath).name
            if (base.isBlank() || base == "..") continue
            val target = File(dir, base)
            if (target.isFile) kept += d.copy(filePath = target.absolutePath)
        }
        return kept to (downloads.size - kept.size)
    }

    suspend fun providerIdentityMatches(other: JSONObject): Boolean =
        settingsIdentity(other) == settingsIdentity(settings.backupSettingsJson())

    private fun settingsIdentity(snapshot: JSONObject): Triple<String, String, String> {
        fun v(key: String): String {
            val enc = snapshot.optJSONObject(key) ?: return ""
            return if (enc.optString("t") == "s") enc.optString("v") else ""
        }
        return Triple(v("provider"), v("server_url"), v("username"))
    }

    // Confirmed restore. The current library is snapshotted in memory first;
    // the Room swap is one transaction (any failure rolls it back), and if
    // the settings write then fails, the snapshot is swapped back in a
    // second transaction plus its settings. Current credentials on this
    // device are never part of a backup, so they survive untouched.
    suspend fun restore(parsed: ParsedBackup, hook: (() -> Unit)? = null): RestoreResult = withContext(Dispatchers.IO) {
        val current = readRows()
        val identityMatches = settingsIdentity(parsed.data.settings) == settingsIdentity(current.settings)
        val (downloads, dropped) = remapDownloads(parsed.data.downloads)
        val incoming = parsed.data.copy(
            downloads = downloads,
            feeds = if (identityMatches) parsed.data.feeds else parsed.data.feeds.map { it.copy(remoteId = null) },
            articles = if (identityMatches) parsed.data.articles else parsed.data.articles.map { it.copy(remoteId = null) })
        applyData(incoming, identityMatches, hook, current)
        RestoreResult(parsed.data.counts(), dropped, identityMatches)
    }

    private suspend fun applyData(data: LibraryData, identityMatches: Boolean, hook: (() -> Unit)?, snapshotBefore: LibraryData) {
        val feeds = db.feedDao(); val articles = db.articleDao(); val misc = db.miscDao()
        try {
            db.withTransaction {
                misc.clearAllPlayback(); misc.clearAllChapters(); misc.clearAllDownloads()
                misc.clearAllDeleted(); articles.clearAll(); misc.clearAllSmart()
                misc.clearAllRules(); misc.clearAllCategories(); feeds.clearAll()
                for (f in data.feeds) feeds.insert(f)
                for (c in data.categories) misc.insertCategory(c)
                if (data.articles.isNotEmpty()) {
                    val results = articles.insertAll(data.articles)
                    if (results.any { it == -1L })
                        throw BackupException("Backup articles conflict with each other.")
                }
                for (d in data.deleted) misc.insertDeleted(d)
                if (data.chapters.isNotEmpty()) misc.insertChapters(data.chapters)
                for (s in data.smartFolders) misc.insertSmart(s)
                for (r in data.rules) misc.insertRule(r)
                for (p in data.playback) misc.upsertPlayback(p)
                for (d in data.downloads) misc.insertDownload(d)
                hook?.invoke()
            }
            settings.applyBackupSettingsJson(
                data.settings,
                validArticleIds = data.articles.map { it.id }.toSet(),
                validDeletedIds = data.deleted.map { it.id }.toSet(),
                validFeedIds = data.feeds.map { it.id }.toSet(),
                identityMatches = identityMatches)
        } catch (e: Exception) {
            // Room transaction failed (it rolled itself back), or settings
            // failed after the Room commit: swap the pre-restore snapshot
            // back in before reporting the original failure.
            try {
                db.withTransaction {
                    misc.clearAllPlayback(); misc.clearAllChapters(); misc.clearAllDownloads()
                    misc.clearAllDeleted(); articles.clearAll(); misc.clearAllSmart()
                    misc.clearAllRules(); misc.clearAllCategories(); feeds.clearAll()
                    for (f in snapshotBefore.feeds) feeds.insert(f)
                    for (c in snapshotBefore.categories) misc.insertCategory(c)
                    if (snapshotBefore.articles.isNotEmpty()) articles.insertAll(snapshotBefore.articles)
                    for (d in snapshotBefore.deleted) misc.insertDeleted(d)
                    if (snapshotBefore.chapters.isNotEmpty()) misc.insertChapters(snapshotBefore.chapters)
                    for (s in snapshotBefore.smartFolders) misc.insertSmart(s)
                    for (r in snapshotBefore.rules) misc.insertRule(r)
                    for (p in snapshotBefore.playback) misc.upsertPlayback(p)
                    for (d in snapshotBefore.downloads) misc.insertDownload(d)
                }
                settings.applyBackupSettingsJson(
                    snapshotBefore.settings,
                    validArticleIds = snapshotBefore.articles.map { it.id }.toSet(),
                    validDeletedIds = snapshotBefore.deleted.map { it.id }.toSet(),
                    validFeedIds = snapshotBefore.feeds.map { it.id }.toSet(),
                    identityMatches = true)
            } catch (_: Exception) { /* original error is the useful one */ }
            throw e
        }
    }

    // ---------- parsing and validation ----------

    private fun linesOf(bytes: ByteArray, entry: String): List<String> {
        val out = mutableListOf<String>()
        ByteArrayInputStream(bytes).bufferedReader(Charsets.UTF_8).forEachLine { line ->
            if (line.isNotBlank()) out.add(line)
        }
        if (out.size > MAX_ARTICLES * 4) throw BackupException("Backup entry $entry has too many rows.")
        return out
    }

    private fun parseLines(bytes: ByteArray, entry: String, cap: Int): List<JSONObject> {
        val lines = linesOf(bytes, entry)
        if (lines.size > cap) throw BackupException("Backup entry $entry has too many rows.")
        return lines.map { line ->
            try { JSONObject(line) } catch (e: Exception) {
                throw BackupException("Backup entry $entry is damaged.")
            }
        }
    }

    private fun parseData(entries: Map<String, ByteArray>): LibraryData {
        val settingsObj = try { JSONObject(String(entries.getValue(SETTINGS_ENTRY), Charsets.UTF_8)) }
            catch (e: Exception) { throw BackupException("Backup settings are damaged.") }
        val skeys = settingsObj.keys()
        var settingsCount = 0
        while (skeys.hasNext()) {
            val key = skeys.next(); settingsCount++
            if (!settings.isExportableBackupKey(key))
                throw BackupException("Backup settings contain a key BlindRSS does not export.")
        }
        if (settingsCount > MAX_SETTINGS_KEYS) throw BackupException("Backup has too many settings.")
        val feeds = parseLines(entries.getValue("feeds.jsonl"), "feeds", MAX_FEEDS).map { feedFromJson(it) }
        val articles = parseLines(entries.getValue("articles.jsonl"), "articles", MAX_ARTICLES).map { articleFromJson(it) }
        val chapters = parseLines(entries.getValue("chapters.jsonl"), "chapters", MAX_CHAPTERS).map { chapterFromJson(it) }
        val deleted = parseLines(entries.getValue("deleted.jsonl"), "deleted", MAX_DELETED).map { deletedFromJson(it) }
        val categories = parseLines(entries.getValue("categories.jsonl"), "categories", MAX_CATEGORIES).map { categoryFromJson(it) }
        val smart = parseLines(entries.getValue("smart_folders.jsonl"), "smart folders", MAX_SMART).map { smartFromJson(it) }
        val rules = parseLines(entries.getValue("filter_rules.jsonl"), "filter rules", MAX_RULES).map { ruleFromJson(it) }
        val downloads = parseLines(entries.getValue("downloads.jsonl"), "downloads", MAX_DOWNLOADS).map { downloadFromJson(it) }
        val playback = parseLines(entries.getValue("playback_state.jsonl"), "playback", MAX_PLAYBACK).map { playbackFromJson(it) }
        // Duplicate primary keys.
        fun <T> dup(items: List<T>, key: (T) -> Any, what: String) {
            if (items.map(key).toSet().size != items.size) throw BackupException("Backup has duplicate $what.")
        }
        dup(feeds, { it.id }, "feeds"); dup(articles, { it.id }, "articles")
        dup(chapters, { it.id }, "chapters"); dup(deleted, { it.id }, "deleted articles")
        dup(categories, { it.id }, "categories"); dup(smart, { it.id }, "smart folders")
        dup(rules, { it.id }, "filter rules"); dup(downloads, { it.articleId }, "downloads")
        dup(playback, { it.articleId }, "playback rows")
        // Orphan references: restore preserves ids, so dangling links mean
        // the file is not a faithful library snapshot.
        val feedIds = feeds.map { it.id }.toSet()
        if (articles.any { it.feedId !in feedIds }) throw BackupException("Backup has an article with no feed.")
        if (deleted.any { it.feedId !in feedIds }) throw BackupException("Backup has a deleted article with no feed.")
        val articleIds = articles.map { it.id }.toSet()
        if (chapters.any { it.articleId !in articleIds }) throw BackupException("Backup has chapters for an unknown article.")
        if (playback.any { it.articleId !in articleIds }) throw BackupException("Backup has playback for an unknown article.")
        if (downloads.any { it.articleId !in articleIds }) throw BackupException("Backup has a download for an unknown article.")
        val catIds = categories.map { it.id }.toSet()
        if (categories.any { it.parentId?.let { p -> p !in catIds } == true })
            throw BackupException("Backup has a category with an unknown parent.")
        // Category parent cycles would wedge the folder tree.
        val parentOf = categories.associate { it.id to it.parentId }
        for (c in categories) {
            var cur: Long? = c.parentId; val seen = mutableSetOf<Long>()
            while (cur != null) {
                if (!seen.add(cur)) throw BackupException("Backup categories form a cycle.")
                cur = parentOf[cur]
            }
        }
        return LibraryData(feeds, articles, chapters, deleted, categories, smart, rules, downloads, playback, settingsObj)
    }

    private fun checkWebUrl(value: String?, what: String, allowBlank: Boolean = true, allowRecs: Boolean = false) {
        if (value.isNullOrBlank()) {
            if (!allowBlank) throw BackupException("Backup has a $what with no address.")
            return
        }
        val lower = value.lowercase()
        if (allowRecs && lower.startsWith("blindrss-yt-recs://")) return
        if (!lower.startsWith("https://") && !lower.startsWith("http://"))
            throw BackupException("Backup has a $what with an unsupported address.")
    }

    private fun reqStr(o: JSONObject, k: String): String =
        if (o.has(k) && !o.isNull(k)) o.optString(k) else throw BackupException("Backup row is missing $k.")
    private fun optStr(o: JSONObject, k: String): String? =
        if (o.has(k) && !o.isNull(k)) o.optString(k) else null
    private fun reqLong(o: JSONObject, k: String): Long =
        if (o.has(k) && !o.isNull(k)) o.optLong(k) else throw BackupException("Backup row is missing $k.")
    private fun optLong(o: JSONObject, k: String): Long? =
        if (o.has(k) && !o.isNull(k)) o.optLong(k) else null
    private fun reqInt(o: JSONObject, k: String): Int =
        if (o.has(k) && !o.isNull(k)) o.optInt(k) else throw BackupException("Backup row is missing $k.")
    private fun reqBool(o: JSONObject, k: String): Boolean =
        if (o.has(k) && !o.isNull(k)) o.optBoolean(k) else throw BackupException("Backup row is missing $k.")

    private fun putOpt(o: JSONObject, k: String, v: String?) { if (v == null) o.put(k, JSONObject.NULL) else o.put(k, v) }
    private fun putOptLong(o: JSONObject, k: String, v: Long?) { if (v == null) o.put(k, JSONObject.NULL) else o.put(k, v) }

    private fun feedJson(f: FeedEntity): JSONObject { val o = JSONObject()
        o.put("id", f.id); o.put("url", f.url); o.put("title", f.title); o.put("category", f.category)
        putOpt(o, "iconUrl", f.iconUrl); putOpt(o, "lastError", f.lastError)
        putOptLong(o, "lastErrorAt", f.lastErrorAt); putOptLong(o, "lastSuccessAt", f.lastSuccessAt)
        o.put("consecutiveFailures", f.consecutiveFailures); o.put("muted", f.muted)
        putOpt(o, "remoteId", f.remoteId); o.put("description", f.description); o.put("siteTitle", f.siteTitle)
        return o }
    private fun feedFromJson(o: JSONObject): FeedEntity {
        val url = reqStr(o, "url"); checkWebUrl(url, "feed", allowBlank = false, allowRecs = true)
        checkWebUrl(optStr(o, "iconUrl"), "feed icon")
        return FeedEntity(reqLong(o, "id"), url, reqStr(o, "title"), o.optString("category", "Uncategorized"),
            optStr(o, "iconUrl"), optStr(o, "lastError"), optLong(o, "lastErrorAt"), optLong(o, "lastSuccessAt"),
            o.optInt("consecutiveFailures", 0), o.optBoolean("muted", false), optStr(o, "remoteId"),
            o.optString("description", ""), o.optString("siteTitle", "")) }

    private fun articleJson(a: ArticleEntity): JSONObject { val o = JSONObject()
        o.put("id", a.id); o.put("feedId", a.feedId); o.put("title", a.title); o.put("url", a.url)
        o.put("content", a.content); o.put("description", a.description); o.put("date", a.date)
        o.put("author", a.author); o.put("isRead", a.isRead); o.put("isFavorite", a.isFavorite)
        putOpt(o, "mediaUrl", a.mediaUrl); putOpt(o, "mediaType", a.mediaType)
        putOpt(o, "remoteId", a.remoteId); putOpt(o, "chaptersUrl", a.chaptersUrl)
        o.put("labels", a.labels); putOpt(o, "folder", a.folder)
        return o }
    private fun articleFromJson(o: JSONObject): ArticleEntity {
        val url = o.optString("url", ""); checkWebUrl(url, "article")
        checkWebUrl(optStr(o, "mediaUrl"), "article media")
        checkWebUrl(optStr(o, "chaptersUrl"), "article chapters link")
        return ArticleEntity(reqStr(o, "id"), reqLong(o, "feedId"), reqStr(o, "title"), url,
            o.optString("content", ""), o.optString("description", ""), o.optLong("date", 0L),
            o.optString("author", ""), o.optBoolean("isRead", false), o.optBoolean("isFavorite", false),
            optStr(o, "mediaUrl"), optStr(o, "mediaType"), optStr(o, "remoteId"),
            optStr(o, "chaptersUrl"), o.optString("labels", ""), optStr(o, "folder")) }

    private fun deletedJson(d: DeletedArticleEntity): JSONObject { val o = JSONObject()
        o.put("id", d.id); o.put("feedId", d.feedId); o.put("title", d.title); o.put("url", d.url)
        o.put("content", d.content); o.put("description", d.description); o.put("date", d.date)
        o.put("author", d.author); o.put("isRead", d.isRead); o.put("isFavorite", d.isFavorite)
        putOpt(o, "mediaUrl", d.mediaUrl); putOpt(o, "mediaType", d.mediaType); o.put("deletedAt", d.deletedAt)
        return o }
    private fun deletedFromJson(o: JSONObject): DeletedArticleEntity {
        checkWebUrl(o.optString("url", ""), "deleted article")
        checkWebUrl(optStr(o, "mediaUrl"), "deleted article media")
        return DeletedArticleEntity(reqStr(o, "id"), reqLong(o, "feedId"), reqStr(o, "title"),
            o.optString("url", ""), o.optString("content", ""), o.optString("description", ""),
            o.optLong("date", 0L), o.optString("author", ""), o.optBoolean("isRead", false),
            o.optBoolean("isFavorite", false), optStr(o, "mediaUrl"), optStr(o, "mediaType"),
            o.optLong("deletedAt", 0L)) }

    private fun chapterJson(c: ChapterEntity): JSONObject { val o = JSONObject()
        o.put("id", c.id); o.put("articleId", c.articleId); o.put("startMs", c.startMs); o.put("title", c.title)
        return o }
    private fun chapterFromJson(o: JSONObject) = ChapterEntity(
        reqLong(o, "id"), reqStr(o, "articleId"), reqLong(o, "startMs"), reqStr(o, "title"))

    private fun categoryJson(c: CategoryEntity): JSONObject { val o = JSONObject()
        o.put("id", c.id); o.put("title", c.title); putOptLong(o, "parentId", c.parentId); return o }
    private fun categoryFromJson(o: JSONObject) = CategoryEntity(
        reqLong(o, "id"), reqStr(o, "title"), optLong(o, "parentId"))

    private fun smartJson(s: SmartFolderEntity): JSONObject { val o = JSONObject()
        o.put("id", s.id); o.put("name", s.name); o.put("query", s.query); o.put("field", s.field)
        o.put("op", s.op); o.put("value", s.value); o.put("matchMode", s.matchMode)
        o.put("conditionsJson", s.conditionsJson); o.put("position", s.position); return o }
    private fun smartFromJson(o: JSONObject) = SmartFolderEntity(
        reqLong(o, "id"), reqStr(o, "name"), o.optString("query", ""), o.optString("field", "title"),
        o.optString("op", "contains"), o.optString("value", ""), o.optString("matchMode", "all"),
        o.optString("conditionsJson", ""), o.optInt("position", 0))

    private fun ruleJson(r: FilterRuleEntity): JSONObject { val o = JSONObject()
        o.put("id", r.id); o.put("name", r.name); o.put("field", r.field); o.put("op", r.op)
        o.put("value", r.value); o.put("action", r.action); putOpt(o, "target", r.target)
        o.put("enabled", r.enabled); o.put("stop", r.stop); o.put("matchMode", r.matchMode)
        o.put("conditionsJson", r.conditionsJson); o.put("position", r.position)
        putOpt(o, "labelTarget", r.labelTarget); return o }
    private fun ruleFromJson(o: JSONObject) = FilterRuleEntity(
        reqLong(o, "id"), reqStr(o, "name"), o.optString("field", "title"), o.optString("op", "contains"),
        o.optString("value", ""), o.optString("action", "mark_read"), optStr(o, "target"),
        o.optBoolean("enabled", true), o.optBoolean("stop", false), o.optString("matchMode", "all"),
        o.optString("conditionsJson", ""), o.optInt("position", 0), optStr(o, "labelTarget"))

    private fun downloadJson(d: DownloadEntity): JSONObject { val o = JSONObject()
        o.put("articleId", d.articleId); o.put("filePath", d.filePath); o.put("downloadedAt", d.downloadedAt)
        return o }
    private fun downloadFromJson(o: JSONObject): DownloadEntity {
        val path = reqStr(o, "filePath")
        val base = File(path).name
        if (base.isBlank() || base == "..") throw BackupException("Backup has a download with an unsafe file name.")
        return DownloadEntity(reqStr(o, "articleId"), path, o.optLong("downloadedAt", 0L)) }

    private fun playbackJson(p: PlaybackStateEntity): JSONObject { val o = JSONObject()
        o.put("articleId", p.articleId); o.put("positionMs", p.positionMs)
        o.put("durationMs", p.durationMs); o.put("completed", p.completed); return o }
    private fun playbackFromJson(o: JSONObject) = PlaybackStateEntity(
        reqStr(o, "articleId"), reqLong(o, "positionMs"), o.optLong("durationMs", 0L),
        o.optBoolean("completed", false))
}


