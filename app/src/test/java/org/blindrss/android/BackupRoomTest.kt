package org.blindrss.android

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.AppDatabase
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.BackupException
import org.blindrss.android.data.CategoryEntity
import org.blindrss.android.data.ChapterEntity
import org.blindrss.android.data.DeletedArticleEntity
import org.blindrss.android.data.DownloadEntity
import org.blindrss.android.data.FeedEntity
import org.blindrss.android.data.FilterRuleEntity
import org.blindrss.android.data.LibraryBackup
import org.blindrss.android.data.PlaybackStateEntity
import org.blindrss.android.data.SmartFolderEntity
import org.blindrss.android.settings.ProviderType
import org.blindrss.android.settings.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// Whole-library backup round-trip and rejection behaviour (issue #15):
// export from one Room database, restore into another that holds junk,
// and check full article content, tombstones (including the blank-title
// permanent-delete marker), chapters, folders, compound rules, playback
// and settings survive; corrupt, truncated, future-version and orphaned
// backups are refused with the current library untouched; a failure
// injected inside the restore transaction rolls back; no credential key
// or value reaches the export.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupRoomTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val settings get() = SettingsStore(ctx)

    private fun newDb(): AppDatabase = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
        .allowMainThreadQueries().build()

    private fun backupFor(db: AppDatabase, episodes: File) = LibraryBackup(
        db = db, settings = settings, episodesDir = { episodes },
        appVersion = "test", nowMs = { 1_700_000_000_000L })

    private suspend fun seed(db: AppDatabase, episodes: File) {
        db.feedDao().insert(FeedEntity(
            id = 7L, url = "https://example.com/feed.xml", title = "Example", category = "News/Tech",
            remoteId = "remote-feed-7", description = "desc", siteTitle = "Example Site"))
        db.miscDao().insertCategory(CategoryEntity(id = 3L, title = "News", parentId = null))
        db.miscDao().insertCategory(CategoryEntity(id = 4L, title = "Tech", parentId = 3L))
        val longDesc = "d".repeat(500)
        db.articleDao().insertAll(listOf(
            ArticleEntity(id = "a1", feedId = 7L, title = "First", url = "https://example.com/a1",
                content = "<p>Full body text that list queries would blank.</p>", description = longDesc,
                date = 100L, author = "Ann", isRead = true, isFavorite = true,
                mediaUrl = "https://example.com/a1.mp3", mediaType = "audio/mpeg", remoteId = "remote-a1",
                labels = "someday", folder = "News/Tech"),
            ArticleEntity(id = "a2", feedId = 7L, title = "Second", url = "https://example.com/a2",
                content = "second body", date = 200L)))
        db.miscDao().insertChapters(listOf(
            ChapterEntity(id = 11L, articleId = "a1", startMs = 0L, title = "Intro"),
            ChapterEntity(id = 12L, articleId = "a1", startMs = 60_000L, title = "Main")))
        db.miscDao().insertDeleted(DeletedArticleEntity(
            id = "gone1", feedId = 7L, title = "Trashed", url = "https://example.com/gone1",
            content = "trashed body", deletedAt = 42L))
        db.miscDao().insertDeleted(DeletedArticleEntity(
            id = "gone-blank", feedId = 7L, title = "", url = "https://example.com/gone-blank",
            deletedAt = 43L))
        db.miscDao().insertSmart(SmartFolderEntity(
            id = 5L, name = "Tech audio", field = "title", op = "contains", value = "tech",
            matchMode = "all", conditionsJson = """{"mode":"all","conditions":[]}""", position = 2))
        db.miscDao().insertRule(FilterRuleEntity(
            id = 6L, name = "Tech label", field = "title", op = "contains", value = "tech",
            action = "label", target = "News", enabled = true, stop = false, matchMode = "any",
            conditionsJson = """{"mode":"any","conditions":[]}""", position = 1, labelTarget = "tech-label"))
        File(episodes, "ep1.mp3").writeText("fake episode")
        db.miscDao().insertDownload(DownloadEntity("a1", File(episodes, "ep1.mp3").absolutePath, 10L))
        db.miscDao().insertDownload(DownloadEntity("a2", File(episodes, "missing.mp3").absolutePath, 11L))
        db.miscDao().upsertPlayback(PlaybackStateEntity("a1", positionMs = 12_345L, durationMs = 99_000L, completed = false))
        db.miscDao().upsertPlayback(PlaybackStateEntity("a2", positionMs = 99_000L, durationMs = 99_000L, completed = true))
        settings.setSpeed(1.5f)
        settings.saveQueue(listOf("a1", "a2"), 1)
        settings.saveDeletedLabels("gone1", "__archive")
    }

    private fun exportBytes(db: AppDatabase, episodes: File): ByteArray = runBlocking {
        val out = ByteArrayOutputStream()
        backupFor(db, episodes).exportTo(out)
        out.toByteArray()
    }

    private fun entriesOf(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var e = zip.nextEntry
            while (e != null) { out[e.name] = zip.readBytes(); zip.closeEntry(); e = zip.nextEntry }
        }
        return out
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
        return out.toByteArray()
    }

    // Rewrites manifest hashes for changed entries so later validation
    // stages (version, counts, orphans) are what actually fire.
    private fun fixHashes(entries: MutableMap<String, ByteArray>, vararg changed: String) {
        val manifest = JSONObject(String(entries.getValue("manifest.json"), Charsets.UTF_8))
        val hashes = manifest.getJSONObject("sha256")
        for (name in changed) hashes.put(name, LibraryBackup.sha256Hex(entries.getValue(name)))
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
    }

    @Test fun roundTripRestoresWholeLibraryIntoWipedDatabase() {
        val episodes = File(ctx.cacheDir, "backup-test-episodes").apply { mkdirs() }
        val db1 = newDb(); val db2 = newDb()
        try {
            runBlocking {
                seed(db1, episodes)
                val bytes = exportBytes(db1, episodes)
                // Wipe target: existing junk must be replaced, not merged.
                db2.feedDao().insert(FeedEntity(id = 99L, url = "https://junk.example/feed", title = "Junk"))
                db2.articleDao().insertAll(listOf(ArticleEntity(id = "junk1", feedId = 99L, title = "Junk", url = "https://junk.example/1", content = "junk")))
                val backup2 = backupFor(db2, episodes)
                val parsed = backup2.readAndValidate(ByteArrayInputStream(bytes))
                val result = backup2.restore(parsed)
                assertEquals(1, result.downloadsDroppedMissingFile)
                assertTrue(result.providerIdentityMatched)
                // Feeds, full content and the long description survive.
                assertEquals(db1.feedDao().all(), db2.feedDao().all())
                assertNull(db2.articleDao().byId("junk1"))
                val a1 = db2.articleDao().byId("a1")
                assertNotNull(a1)
                assertEquals("<p>Full body text that list queries would blank.</p>", a1!!.content)
                assertEquals(500, a1.description.length)
                assertTrue(a1.isRead && a1.isFavorite)
                assertEquals("remote-a1", a1.remoteId)
                // Chapters, tombstones incl. blank-title marker, tree, rules.
                assertEquals(db1.miscDao().allChapters(), db2.miscDao().allChapters())
                val deleted = db2.miscDao().allDeleted().associateBy { it.id }
                assertEquals(setOf("gone1", "gone-blank"), deleted.keys)
                assertEquals("", deleted.getValue("gone-blank").title)
                assertEquals("trashed body", deleted.getValue("gone1").content)
                assertEquals(db1.miscDao().allCategories(), db2.miscDao().allCategories())
                assertEquals(db1.miscDao().allSmart(), db2.miscDao().allSmart())
                assertEquals(db1.miscDao().allRules(), db2.miscDao().allRules())
                assertEquals("tech-label", db2.miscDao().allRules().single().labelTarget)
                // Playback state and queue.
                assertEquals(PlaybackStateEntity("a1", 12_345L, 99_000L, false), db2.miscDao().playback("a1"))
                assertTrue(db2.miscDao().playback("a2")!!.completed)
                assertEquals(listOf("a1", "a2") to 1, settings.savedQueue())
                assertEquals(1.5f, settings.playbackSpeed.first(), 0.001f)
                assertEquals("__archive", settings.deletedLabels("gone1"))
                // Downloads: present file kept (remapped by name), missing dropped.
                assertEquals(File(episodes, "ep1.mp3").absolutePath, db2.miscDao().download("a1")!!.filePath)
                assertNull(db2.miscDao().download("a2"))
            }
        } finally { db1.close(); db2.close() }
    }

    @Test fun corruptTruncatedAndFutureBackupsRejectedWithLibraryUntouched() {
        val episodes = File(ctx.cacheDir, "backup-test-episodes2").apply { mkdirs() }
        val db1 = newDb(); val db2 = newDb()
        try {
            runBlocking {
                seed(db1, episodes)
                val bytes = exportBytes(db1, episodes)
                db2.feedDao().insert(FeedEntity(id = 99L, url = "https://junk.example/feed", title = "Junk"))
                db2.articleDao().insertAll(listOf(ArticleEntity(id = "keep-me", feedId = 99L, title = "Keep", url = "https://junk.example/1", content = "keep")))
                val backup2 = backupFor(db2, episodes)
                suspend fun assertUntouched() {
                    assertNotNull(db2.articleDao().byId("keep-me"))
                    assertNull(db2.articleDao().byId("a1"))
                }
                // Truncated archive.
                assertThrows(BackupException::class.java) {
                    runBlocking { backup2.readAndValidate(ByteArrayInputStream(bytes.copyOf(bytes.size / 2))) }
                }
                assertUntouched()
                // Tampered entry: checksum mismatch.
                val tampered = entriesOf(bytes)
                val articlesText = String(tampered.getValue("articles.jsonl"), Charsets.UTF_8)
                    .replace("Full body text", "Hacked body text")
                tampered["articles.jsonl"] = articlesText.toByteArray(Charsets.UTF_8)
                assertThrows(BackupException::class.java) {
                    runBlocking { backup2.readAndValidate(ByteArrayInputStream(zipOf(tampered))) }
                }
                assertUntouched()
                // Future format version (hashes fixed so the version gate fires).
                val future = entriesOf(bytes)
                val manifest = JSONObject(String(future.getValue("manifest.json"), Charsets.UTF_8))
                manifest.put("formatVersion", 99)
                future["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
                val ex = assertThrows(BackupException::class.java) {
                    runBlocking { backup2.readAndValidate(ByteArrayInputStream(zipOf(future))) }
                }
                assertTrue(ex.message!!.contains("newer"))
                assertUntouched()
                // Orphan article: hashes and counts fixed, reference dangling.
                val orphan = entriesOf(bytes)
                val lines = String(orphan.getValue("articles.jsonl"), Charsets.UTF_8).lines()
                val rewritten = lines.filter { it.isNotBlank() }.joinToString("\n") { line ->
                    val o = JSONObject(line)
                    if (o.optString("id") == "a1") o.put("feedId", 999L)
                    o.toString()
                } + "\n"
                orphan["articles.jsonl"] = rewritten.toByteArray(Charsets.UTF_8)
                fixHashes(orphan, "articles.jsonl")
                assertThrows(BackupException::class.java) {
                    runBlocking { backup2.readAndValidate(ByteArrayInputStream(zipOf(orphan))) }
                }
                assertUntouched()
                // Path-traversal entry name is refused outright.
                val traversal = entriesOf(bytes)
                traversal["../evil.jsonl"] = ByteArray(0)
                assertThrows(BackupException::class.java) {
                    runBlocking { backup2.readAndValidate(ByteArrayInputStream(zipOf(traversal))) }
                }
                assertUntouched()
            }
        } finally { db1.close(); db2.close() }
    }

    @Test fun failureInsideRestoreTransactionRollsBackToCurrentLibrary() {
        val episodes = File(ctx.cacheDir, "backup-test-episodes3").apply { mkdirs() }
        val db1 = newDb(); val db2 = newDb()
        try {
            runBlocking {
                seed(db1, episodes)
                val bytes = exportBytes(db1, episodes)
                db2.feedDao().insert(FeedEntity(id = 99L, url = "https://junk.example/feed", title = "Junk"))
                db2.articleDao().insertAll(listOf(ArticleEntity(id = "keep-me", feedId = 99L, title = "Keep", url = "https://junk.example/1", content = "keep")))
                val backup2 = backupFor(db2, episodes)
                val parsed = backup2.readAndValidate(ByteArrayInputStream(bytes))
                assertThrows(RuntimeException::class.java) {
                    runBlocking { backup2.restore(parsed) { throw RuntimeException("injected failure") } }
                }
                assertNotNull(db2.articleDao().byId("keep-me"))
                assertEquals("keep", db2.articleDao().byId("keep-me")!!.content)
                assertNull(db2.articleDao().byId("a1"))
                assertEquals("Junk", db2.feedDao().byId(99L)!!.title)
            }
        } finally { db1.close(); db2.close() }
    }

    @Test fun providerMismatchClearsRemoteIdsAndCredentialsNeverExported() {
        val episodes = File(ctx.cacheDir, "backup-test-episodes4").apply { mkdirs() }
        val db1 = newDb(); val db2 = newDb()
        try {
            runBlocking {
                seed(db1, episodes)
                // Real secret writes need the AndroidKeyStore; where the
                // test runtime has one, the value must still be absent.
                runCatching {
                    settings.saveProvider(ProviderType.LOCAL, "", "", "TOPSECRET-PROVIDER")
                    settings.setApiKeys("TOPSECRET-NEWSAPI", "TOPSECRET-THENews")
                    settings.setSiteCookies("session=TOPSECRET-COOKIE")
                    settings.saveYoutubeSession("TOPSECRET-YT", "id", "TOPSECRET-YTSECRET", "acct")
                }
                val secretKeys = listOf(
                    "secret_enc", "refresh_token_enc", "app_key", "newsapi_key_enc",
                    "thenewsapi_key_enc", "groupsio_key_enc", "site_cookies_enc",
                    "yt_refresh_enc", "yt_client_id_enc", "yt_client_secret_enc",
                    "translation_key_grok_enc", "acct_MINIFLUX_secret", "acct_MINIFLUX_refresh",
                    "acct_INOREADER_appkey", "outbox", "miniflux_cursor")
                for (key in secretKeys) assertFalse(key, settings.isExportableBackupKey(key))
                assertTrue(settings.isExportableBackupKey("playback_speed"))
                assertTrue(settings.isExportableBackupKey("queue"))
                assertTrue(settings.isExportableBackupKey("acct_MINIFLUX_url"))
                val bytes = exportBytes(db1, episodes)
                val allText = entriesOf(bytes).values.joinToString("\n") { String(it, Charsets.UTF_8) }
                for (secret in listOf("TOPSECRET-PROVIDER", "TOPSECRET-NEWSAPI", "TOPSECRET-COOKIE", "TOPSECRET-YT"))
                    assertFalse(secret, allText.contains(secret))
                val settingsEntry = JSONObject(entriesOf(bytes).getValue("settings.json").toString(Charsets.UTF_8))
                val keys = settingsEntry.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    assertTrue(key, settings.isExportableBackupKey(key))
                    assertFalse(key, key.contains("_enc"))
                }
                // Identity mismatch: backup claims another provider, so
                // remoteIds are nulled instead of replayed onto this account.
                val backup2 = backupFor(db2, episodes)
                val parsed = backup2.readAndValidate(ByteArrayInputStream(bytes))
                parsed.data.settings.put("provider", JSONObject().put("t", "s").put("v", "MINIFLUX"))
                try {
                    val result = backup2.restore(parsed)
                    assertFalse(result.providerIdentityMatched)
                    assertNull(db2.feedDao().byId(7L)!!.remoteId)
                    assertNull(db2.articleDao().byId("a1")!!.remoteId)
                } finally {
                    settings.setActive(ProviderType.LOCAL)
                }
            }
        } finally { db1.close(); db2.close() }
    }
}
