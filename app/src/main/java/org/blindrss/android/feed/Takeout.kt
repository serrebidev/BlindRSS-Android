package org.blindrss.android.feed
import java.io.ByteArrayInputStream
import org.blindrss.android.data.ArticleEntity
import java.util.zip.ZipInputStream

// YouTube Takeout import, mirroring the desktop importer (core/takeout.py)
// and the iOS port: subscription CSVs, the owner's channel CSV, playlist
// CSVs, and channel links in watch history all become native YouTube RSS
// feeds. Pure functions over bytes so the pipeline is unit-testable.
object Takeout {
    data class Entry(val title: String, val feedUrl: String)

    fun feedEntries(zipBytes: ByteArray): List<Entry> {
        val out = mutableListOf<Entry>(); val seen = mutableSetOf<String>()
        fun add(entries: List<Entry>) { for (e in entries) if (seen.add(e.feedUrl)) out += e }
        try { ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.lowercase()
                if (!entry.isDirectory && entry.size != 0L) {
                    val text = try { String(zip.readBytes(), Charsets.UTF_8) } catch (_: Exception) { "" }
                    when {
                        name.endsWith("subscriptions.csv") || name.endsWith("channel.csv") ->
                            add(csvEntries(text, "channel id", "channel title", "https://www.youtube.com/feeds/videos.xml?channel_id={id}"))
                        name.endsWith("playlists.csv") ->
                            add(csvEntries(text, "playlist id", "playlist title", "https://www.youtube.com/feeds/videos.xml?playlist_id={id}"))
                        name.endsWith("watch-history.html") -> add(historyHtmlEntries(text))
                        name.endsWith("watch-history.json") -> add(historyJsonEntries(text))
                    }
                }
                entry = zip.nextEntry
            }
        } } catch (_: Exception) { }
        return out
    }

    // Minimal RFC 4180 CSV: quoted fields, embedded commas/quotes, CRLF —
    // CRLF is two characters on Android (the iOS round found Swift treats it
    // as one grapheme; here rows split on \n and a trailing \r is trimmed).
    fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); var field = StringBuilder()
        var inQuotes = false; var i = 0; val s = text.removePrefix("﻿")
        fun endField() { row += field.toString(); field = StringBuilder() }
        fun endRow() { endField(); rows += row; row = mutableListOf() }
        while (i < s.length) { val c = s[i]
            when {
                inQuotes -> if (c == '"') { if (i + 1 < s.length && s[i + 1] == '"') { field.append('"'); i++ } else inQuotes = false } else field.append(c)
                c == '"' && field.isEmpty() -> inQuotes = true
                c == ',' -> endField()
                c == '\n' -> { if (field.isNotEmpty() || row.isNotEmpty()) { if (field.endsWith('\r')) field.deleteCharAt(field.length - 1); endRow() } }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { if (field.endsWith('\r')) field.deleteCharAt(field.length - 1); endRow() }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    fun csvEntries(text: String, idHeader: String, titleHeader: String, template: String): List<Entry> {
        val rows = parseCsv(text); val header = rows.firstOrNull() ?: return emptyList()
        val lowered = header.map { it.trim().lowercase() }
        val idIndex = lowered.indexOfFirst { it.contains(idHeader) }; if (idIndex < 0) return emptyList()
        val titleIndex = lowered.indexOfFirst { it.contains(titleHeader) }
        return rows.drop(1).mapNotNull { row ->
            val id = row.getOrNull(idIndex)?.trim() ?: return@mapNotNull null
            if (id.length < 2) return@mapNotNull null
            val title = if (titleIndex >= 0) row.getOrNull(titleIndex)?.trim().orEmpty() else ""
            Entry(title.ifEmpty { id }, template.replace("{id}", id))
        }
    }

    // Channel links inside watch-history.html: youtube.com/channel/UC…
    fun historyHtmlEntries(html: String): List<Entry> {
        val out = mutableListOf<Entry>(); val seen = mutableSetOf<String>()
        for (m in Regex("youtube\\.com/channel/([A-Za-z0-9_\\-]{8,})").findAll(html)) {
            val id = m.groupValues[1]
            if (id.startsWith("UC") && seen.add(id)) out += Entry("YouTube channel", "https://www.youtube.com/feeds/videos.xml?channel_id=$id")
        }
        return out
    }

    // watch-history.json: each record's subtitles block names the channel and
    // links its page; the channel page subscribes through normal discovery.
    fun historyJsonEntries(json: String): List<Entry> {
        val out = mutableListOf<Entry>(); val seen = mutableSetOf<String>()
        try { val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) { val subs = arr.optJSONObject(i)?.optJSONArray("subtitles") ?: continue
                for (j in 0 until subs.length()) { val s = subs.optJSONObject(j) ?: continue
                    val url = s.optString("url"); val name = s.optString("name")
                    if (url.contains("youtube.com/") && seen.add(url)) out += Entry(name.ifEmpty { "YouTube channel" }, url) } }
        } catch (_: Exception) { }
        return out
    }
}

// Wayback Machine podcast archive recovery (desktop hosted podcast archive;
// iOS ported it in 0.1.0): old snapshots of a feed recover episodes the live
// feed no longer lists. CDX index is keyless.
object WaybackArchive {
    data class Snapshot(val timestamp: String, val url: String)
    fun cdxUrl(feedUrl: String) = "https://web.archive.org/cdx/search/cdx?url=${java.net.URLEncoder.encode(feedUrl, "UTF-8")}&output=json&fl=timestamp,original&filter=statuscode:200&collapse=digest"
    // CDX JSON rows (first row is the header) -> snapshots, oldest first.
    // Every distinct snapshot is returned; bounding a scan is the caller's
    // cursor decision, so a later scan can reach snapshots past the first page.
    // A body that is not a readable JSON array (an error page, a truncated
    // reply) throws: that is a retryable failure, never "no snapshots".
    fun snapshots(cdxJson: String): List<Snapshot> {
        val unreadable = java.io.IOException("Unreadable Wayback snapshot index")
        if (!cdxJson.trimStart().startsWith("[")) throw unreadable
        val arr = try { org.json.JSONArray(cdxJson.trim()) } catch (_: Exception) { throw unreadable }
        val out = mutableListOf<Snapshot>()
        for (i in 1 until arr.length()) { val row = arr.optJSONArray(i) ?: continue
            val ts = row.optString(0); val orig = row.optString(1)
            if (ts.isNotBlank() && orig.isNotBlank()) out += Snapshot(ts, "https://web.archive.org/web/${ts}id_/$orig") }
        return out.sortedBy { it.timestamp }
    }
    fun snapshotUrls(cdxJson: String, limit: Int = 24): List<String> = snapshots(cdxJson).take(limit).map { it.url }
}

// Pure decisions behind automatic podcast archive recovery (issue #6), kept
// out of the repository so cursor, dedupe and privacy rules are unit-tested.
object ArchiveRecovery {
    data class Existing(val id: String, val link: String, val media: String?)
    private val SENSITIVE = setOf("key", "api_key", "apikey", "auth", "authorization", "password", "passwd", "secret", "session", "sig", "signature", "token", "access_token", "refresh_token", "private", "credential", "credentials")
    // An automatic scan sends the full feed address to web.archive.org, so a
    // credentialed or tokenized address is never sent on a schedule. The
    // manual History button remains the listener's deliberate choice.
    fun safeForAutomatic(url: String): Boolean {
        val uri = try { java.net.URI(url) } catch (_: Exception) { return false }
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null) return false
        val names = (uri.rawQuery ?: "").split("&").filter { it.isNotBlank() }.map { it.substringBefore("=").lowercase() }
        if (names.any { it in SENSITIVE || it.contains("token") || it.contains("secret") || it.contains("password") || it.contains("signature") }) return false
        val path = (uri.path ?: "").lowercase()
        return listOf("/token/", "/private/", "/secret/", "/auth/").none { it in path }
    }
    // Unfinished catalogs continue on a later refresh the same day; a finished
    // one is rescanned monthly, matching the desktop rescan interval.
    fun due(lastScanAt: Long, complete: Boolean, now: Long): Boolean =
        lastScanAt <= 0L || now - lastScanAt >= if (complete) 30L * 86_400_000L else 6L * 3_600_000L
    fun batch(snapshots: List<WaybackArchive.Snapshot>, cursor: String, limit: Int): List<WaybackArchive.Snapshot> =
        snapshots.sortedBy { it.timestamp }.filter { cursor.isEmpty() || it.timestamp > cursor }.take(limit)
    // Playable episodes only, enclosure identity first. A link only proves
    // "already have it" when it is unique on both sides: podcast feeds often
    // link every episode to the show home page, and link-only dedupe there
    // would drop the whole back catalog (the rekeyPlan uniqueness rule).
    fun newEpisodes(incoming: List<ParsedArticle>, existing: List<Existing>, idOf: (ParsedArticle) -> String): List<ParsedArticle> {
        val playable = incoming.filter { !it.mediaUrl.isNullOrBlank() }
        val haveIds = existing.map { it.id }.toHashSet()
        val haveMedia = existing.mapNotNull { it.media?.takeIf { m -> m.isNotBlank() } }.toHashSet()
        val haveLinkCounts = existing.map { it.link }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        val incomingLinkCounts = playable.map { it.url }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        val seenMedia = mutableSetOf<String>(); val seenIds = mutableSetOf<String>()
        return playable.filter { p ->
            val id = idOf(p); val media = p.mediaUrl!!
            id !in haveIds && media !in haveMedia &&
                !(haveLinkCounts[p.url] == 1 && incomingLinkCounts[p.url] == 1) &&
                seenMedia.add(media) && seenIds.add(id)
        }
    }
    // Recovered back catalog: inserted already read (it is history, not new
    // episodes), quiet, and labelled __archive. insertAll ignores rows that
    // already exist, so a later refresh or scan never flips them unread.
    fun markRecovered(a: ArticleEntity): ArticleEntity =
        a.copy(isRead = true, labels = (a.labels.split(",") + listOf("__archive", "__no_notify")).filter { it.isNotBlank() }.distinct().joinToString(","))
    // Provider sync adopting a local row (fetched before the feed was synced):
    // never a recovered __archive row; an exact enclosure match first; a link
    // alone only when exactly one local row of the feed has it, since podcast
    // feeds often link every episode to the show page. Two different
    // enclosures under one link are different episodes.
    fun adoptionTarget(link: String, media: String?, rows: List<ArticleEntity>): ArticleEntity? {
        val local = rows.filter { it.remoteId == null }
        fun archived(a: ArticleEntity) = "__archive" in a.labels.split(",")
        val m = media?.takeIf { it.isNotBlank() }
        if (m != null) local.firstOrNull { !archived(it) && it.mediaUrl == m }?.let { return it }
        if (link.isEmpty()) return null
        val only = local.filter { it.url == link }.singleOrNull() ?: return null
        if (archived(only) || (m != null && !only.mediaUrl.isNullOrBlank() && only.mediaUrl != m)) return null
        return only
    }

    // Feed lineage, as the desktop follows it (core/podcast_archive.py
    // _feed_lineage_urls): itunes:new-feed-url and Atom rel="self" addresses a
    // feed document names, other than the address it was read from. Earlier
    // addresses carry older Wayback snapshots of the same show. Only public,
    // untokenized addresses are kept (the same gate as automatic scans), and
    // at most MAX_LINEAGE besides the subscribed address (desktop caps 12).
    const val MAX_LINEAGE = 11
    private val NEW_FEED_URL = Regex("<(?:[\\w.-]+:)?new-feed-url\\b[^>]*>\\s*(?:<!\\[CDATA\\[)?\\s*([^<\\s\\]]+)", RegexOption.IGNORE_CASE)
    private val LINK_TAG = Regex("<(?:[\\w.-]+:)?link\\s[^>]*>", RegexOption.IGNORE_CASE)
    private val REL = Regex("\\srel\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
    private val HREF = Regex("\\shref\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
    fun sameAddress(a: String, b: String) = a.trim().trimEnd('/').equals(b.trim().trimEnd('/'), ignoreCase = true)
    fun lineageUrls(xml: String, source: String): List<String> {
        val found = mutableListOf<String>()
        fun add(raw: String) {
            val u = raw.trim().replace("&amp;", "&"); if (u.isEmpty()) return
            val abs = try { java.net.URI(source).resolve(u).toString() } catch (_: Exception) { u }
            if (!sameAddress(abs, source) && safeForAutomatic(abs) && found.none { sameAddress(it, abs) }) found += abs
        }
        NEW_FEED_URL.findAll(xml).forEach { add(it.groupValues[1]) }
        LINK_TAG.findAll(xml).forEach { tag ->
            if (REL.find(tag.value)?.groupValues?.get(1)?.trim()?.lowercase() == "self") HREF.find(tag.value)?.let { add(it.groupValues[1]) } }
        return found
    }
    // Known lineage plus newly found addresses: deduplicated, never the
    // subscribed address itself, privacy-gated, bounded.
    fun mergeLineage(current: String, known: List<String>, found: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (u in known + found) if (out.size < MAX_LINEAGE && safeForAutomatic(u) && !sameAddress(u, current) && out.none { sameAddress(it, u) }) out += u
        return out
    }
    // Persisted scan state key per address: the subscribed address keeps the
    // original key; each lineage address gets its own cursor under a hash.
    fun addressHash(url: String) = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    fun stateKey(feedId: Long, feedUrl: String, address: String): String =
        if (address == feedUrl) "archive_$feedId" else "archive_${feedId}_${addressHash(address)}"
}
