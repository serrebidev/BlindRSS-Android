package org.blindrss.android.translation

import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

// Successful translations only, in app-private files. The key is a hash of
// the exact source text plus target language and service identity, never an
// article id: the reader's text changes when full text is fetched or fetched
// again, and article ids are rekeyed on refresh, so an id-keyed cache would
// serve stale translations and orphan rows. A content hash needs neither
// rekeying nor pruning on article deletion; the size bound below is the only
// lifecycle it needs. Writes are atomic (temp file, then rename in the same
// directory) so a crash mid-write can never leave a half file behind, and a
// corrupt or truncated entry reads as a miss, not an error.
class TranslationCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_BYTES = 20L * 1024 * 1024
        const val DEFAULT_MAX_FILES = 400
        const val DEFAULT_MAX_ENTRY_BYTES = 2 * 1024 * 1024
        const val ERROR_FREE_DIR_NAME = "translation_cache"

        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }

    fun keyFor(config: TranslationConfig, exactSourceText: String): String =
        sha256Hex(config.serviceId + "\n" + config.targetLanguage.trim().lowercase() + "\n" + exactSourceText)

    private fun fileFor(key: String): File = File(dir, "$key.json")

    @Synchronized
    fun load(key: String): List<String>? {
        val f = fileFor(key)
        if (!f.isFile) return null
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = (0 until arr.length()).map { arr.optString(it) }
            f.setLastModified(System.currentTimeMillis())
            out
        } catch (_: Exception) {
            // Corrupt entry: drop it and let the caller retry the service.
            runCatching { f.delete() }
            null
        }
    }

    @Synchronized
    fun store(key: String, values: List<String>) {
        val encoded = JSONArray(values).toString()
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxEntryBytes) return
        try {
            dir.mkdirs()
            val target = fileFor(key)
            val tmp = File(dir, "$key.json.tmp-${System.nanoTime()}")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                // Rename can fail on some filesystems if the target exists.
                target.delete()
                if (!tmp.renameTo(target)) { tmp.delete(); return }
            }
            evict()
        } catch (_: Exception) {
            // A cache write failure must never fail a translation the user
            // already paid for; the result is simply not remembered.
        }
    }

    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun evict() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.toList() ?: return
        val sorted = files.sortedByDescending { it.lastModified() }
        var keptBytes = 0L
        var kept = 0
        for (f in sorted) {
            if (keptBytes + f.length() > maxBytes || kept >= maxFiles) {
                runCatching { f.delete() }
            } else {
                keptBytes += f.length()
                kept++
            }
        }
    }
}
