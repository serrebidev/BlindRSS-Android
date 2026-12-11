package org.blindrss.android

import android.content.Context
import org.blindrss.android.feed.ArchiveRecovery
import org.blindrss.android.feed.HttpStatusException
import org.json.JSONObject
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

// The RSS log (Settings > About > RSS Log): OPML/Takeout import results,
// per-feed refresh failures and full-text failures, so a blind user can
// find out which feeds failed and why instead of a silent skip. File-based
// like CrashLog (filesDir, JSON lines, corrupt lines skipped, every failure
// swallowed), but structured: refresh/import run concurrently, so all
// access is synchronized and the list keeps at most the last 500 entries
// spanning at most 30 days. Privacy is a hard rule: URLs are sanitized
// (userinfo and sensitive query parameters removed) and exception text is
// sanitized before it is stored, so no credential, cookie or signed token
// ever reaches the file, the screen, the clipboard or a share.
enum class RssLogCategory(val label: String) {
    IMPORT("Import"), FETCH("Fetch"), FULL_TEXT("Full text")
}

data class RssLogEntry(
    val timestampMs: Long,
    val category: RssLogCategory,
    val feedTitle: String,
    val url: String,
    val message: String,
    val success: Boolean
)

// Honest OPML import counts: newly added, already subscribed (moved to the
// OPML folder), and failed. The completion announcement is built here so
// its wording is unit-tested apart from the repository.
data class ImportCounts(val imported: Int = 0, val alreadyPresent: Int = 0, val failed: Int = 0) {
    val handled: Int get() = imported + alreadyPresent + failed
    fun completionMessage(): String = buildString {
        append("$imported ${if (imported == 1) "feed" else "feeds"} imported from OPML")
        if (alreadyPresent > 0) append(", $alreadyPresent already subscribed")
        if (failed > 0) append(", $failed failed. See the RSS Log in Settings, under About, for details.")
        else append(". Details are in the RSS Log in Settings, under About.")
    }
}

object RssLog {
    const val MAX_ENTRIES = 500
    const val MAX_AGE_MS = 30L * 86_400_000L
    private const val FETCH_DEDUP_MS = 60L * 60_000L
    private val lock = Any()

    fun file(ctx: Context): File = File(ctx.applicationContext.filesDir, "rss-log.jsonl")

    // ---- privacy ----

    // Names ArchiveRecovery.sensitiveQueryName does not cover on its own;
    // the existing helper stays the authority and this is only a supplement.
    private val extraSensitiveNames = setOf(
        "cookie", "cookies", "passwd", "passphrase", "api-key", "apikey", "api_key",
        "access_token", "auth_token", "x-auth-token", "authorization", "credentials")

    fun isSensitiveParam(rawName: String): Boolean {
        val name = try { java.net.URLDecoder.decode(rawName, "UTF-8") } catch (_: Exception) { rawName }
        val lower = name.lowercase()
        return ArchiveRecovery.sensitiveQueryName(name) || lower in extraSensitiveNames || "cookie" in lower
    }

    // Strips fragment, URL userinfo and every sensitive query parameter
    // (values dropped with the whole parameter); ordinary parameters,
    // path and encoding are preserved. Never throws on odd input: a URL
    // that cannot be understood is reduced to what manual parsing finds.
    fun sanitizeUrl(raw: String): String {
        var url = raw.trim().substringBefore('#')
        val schemeEnd = url.indexOf("://")
        val authorityStart = if (schemeEnd >= 0) schemeEnd + 3 else 0
        var pathStart = url.length
        for (i in authorityStart until url.length) {
            val c = url[i]
            if (c == '/' || c == '?') { pathStart = i; break }
        }
        val authority = url.substring(authorityStart, pathStart)
        val at = authority.lastIndexOf('@')
        if (at >= 0) url = url.substring(0, authorityStart) + authority.substring(at + 1) + url.substring(pathStart)
        val q = url.indexOf('?')
        if (q >= 0) {
            val kept = url.substring(q + 1).split('&').filter { p ->
                p.isNotEmpty() && !isSensitiveParam(p.substringBefore('='))
            }
            url = if (kept.isEmpty()) url.substring(0, q) else url.substring(0, q + 1) + kept.joinToString("&")
        }
        return url.take(600)
    }

    // Exception text may embed the raw URL it failed on; sanitize any URL
    // inside it, collapse whitespace and bound the length.
    fun sanitizeText(raw: String): String {
        val withUrls = Regex("https?://[^\\s\"'<>\\]]+").replace(raw) { m ->
            val v = m.value
            var end = v.length
            while (end > 0 && v[end - 1] in ".,;:!?)]") end--
            sanitizeUrl(v.substring(0, end)) + v.substring(end)
        }
        return withUrls.replace(Regex("\\s+"), " ").trim().take(220)
    }

    fun hostOf(url: String): String {
        val clean = sanitizeUrl(url)
        return try { java.net.URI(clean).host } catch (_: Exception) { null }
            ?: clean.substringAfter("://", clean).substringBefore('/').substringBefore('?')
    }

    fun displayTitle(title: String, url: String): String {
        val t = title.trim()
        if (t.isNotEmpty()) return sanitizeText(t).take(200)
        // A signed path stays out of the spoken title: host only.
        return hostOf(url).ifEmpty { sanitizeUrl(url).take(120) }
    }

    // The human reason a failure path actually knows: HTTP status when the
    // code carries one, timeout/host/connect classes, otherwise the
    // exception's own (sanitized) message, never its raw stack text.
    fun reasonFor(e: Throwable): String {
        if (e is HttpStatusException) {
            val what = when (e.code) {
                401 -> "unauthorized"
                403 -> "forbidden"
                404 -> "not found"
                410 -> "gone"
                429 -> "rate limited"
                in 500..599 -> "server error"
                else -> ""
            }
            return "HTTP ${e.code}" + if (what.isEmpty()) "" else " ($what)"
        }
        val msg = e.message?.let { sanitizeText(it) }.orEmpty()
        Regex("HTTP ([3-9][0-9]{2})").find(msg)?.let { return "HTTP ${it.groupValues[1]}" }
        return when {
            e is SocketTimeoutException -> "Timed out waiting for the server to answer"
            e is UnknownHostException -> "Server not found. Check the address."
            e is ConnectException -> "Could not connect to the server"
            e is SSLException -> "Secure connection failed"
            msg.isNotEmpty() -> msg
            else -> e.javaClass.simpleName
        }
    }

    // ---- store ----

    // Prune to the bounds: newer than 30 days at `nowMs`, then last 500.
    fun prune(entries: List<RssLogEntry>, nowMs: Long): List<RssLogEntry> =
        entries.filter { it.timestampMs >= nowMs - MAX_AGE_MS && it.timestampMs > 0 }.takeLast(MAX_ENTRIES)

    fun readFrom(f: File, nowMs: Long = System.currentTimeMillis()): List<RssLogEntry> {
        if (!f.exists()) return emptyList()
        val lines = try { f.readLines() } catch (_: Exception) { return emptyList() }
        val out = mutableListOf<RssLogEntry>()
        for (line in lines) {
            if (line.isBlank()) continue
            try {
                val o = JSONObject(line)
                out += RssLogEntry(
                    timestampMs = o.optLong("t", 0L),
                    category = RssLogCategory.valueOf(o.optString("c", "")),
                    feedTitle = o.optString("title", ""),
                    url = o.optString("url", ""),
                    message = o.optString("msg", ""),
                    success = o.optInt("ok", 0) == 1)
            } catch (_: Exception) { /* corrupt line: skip it */ }
        }
        return prune(out, nowMs)
    }

    private fun toLine(e: RssLogEntry): String = JSONObject().apply {
        put("t", e.timestampMs); put("c", e.category.name); put("title", e.feedTitle)
        put("url", e.url); put("msg", e.message); put("ok", if (e.success) 1 else 0)
    }.toString()

    // Appends one already-sanitized entry under the lock, pruning on write.
    // A repeated fetch failure for the same feed and reason inside an hour
    // is not stored again, so a dead feed refreshed hourly cannot flood
    // the log and evict import results. Never throws.
    fun appendTo(f: File, entry: RssLogEntry) {
        try {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val existing = readFrom(f, now)
                if (!entry.success && entry.category != RssLogCategory.IMPORT &&
                    existing.any { !it.success && it.category == entry.category && it.url == entry.url &&
                        it.message == entry.message && entry.timestampMs - it.timestampMs in 0..FETCH_DEDUP_MS }) return
                val all = prune(existing + entry, now)
                val tmp = File(f.path + ".tmp")
                tmp.writeText(all.joinToString("\n") { toLine(it) } + if (all.isEmpty()) "" else "\n")
                if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
            }
        } catch (_: Exception) { }
    }

    fun log(ctx: Context, category: RssLogCategory, title: String, url: String, message: String, success: Boolean) {
        try {
            appendTo(file(ctx), RssLogEntry(System.currentTimeMillis(), category,
                displayTitle(title, url), sanitizeUrl(url), sanitizeText(message), success))
        } catch (_: Exception) { }
    }

    fun logFailure(ctx: Context, category: RssLogCategory, title: String, url: String, e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) return
        log(ctx, category, title, url, reasonFor(e), success = false)
    }

    // Newest first, pruned on read.
    fun read(ctx: Context): List<RssLogEntry> = try {
        synchronized(lock) { readFrom(file(ctx)).reversed() }
    } catch (_: Exception) { emptyList() }

    fun clear(ctx: Context) {
        try { synchronized(lock) { file(ctx).delete() } } catch (_: Exception) { }
    }

    // ---- presentation (pure) ----

    // One TalkBack stop per entry: time, category and outcome, feed, URL,
    // message. formattedTime is supplied by the UI's date formatter.
    fun spokenLabel(e: RssLogEntry, formattedTime: String): String = buildString {
        append("$formattedTime. ${e.category.label} ")
        append(if (e.success) "succeeded" else "failed")
        append(". ${e.feedTitle}")
        if (e.url.isNotEmpty()) append(". ${e.url}")
        if (e.message.isNotEmpty()) append(". ${e.message}")
    }

    fun filtered(entries: List<RssLogEntry>, category: RssLogCategory?): List<RssLogEntry> =
        if (category == null) entries else entries.filter { it.category == category }

    // Plain-text export/copy: newest-first lines in log order.
    fun exportText(entries: List<RssLogEntry>, formatTime: (Long) -> String): String =
        entries.joinToString("\n") { spokenLabel(it, formatTime(it.timestampMs)) }
}
