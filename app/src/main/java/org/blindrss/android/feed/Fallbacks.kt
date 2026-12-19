package org.blindrss.android.feed

import okhttp3.OkHttpClient
import okhttp3.Request

// Desktop fetch fallback chain (core/article_extractor.py _fetch_page): when
// the direct page is blocked or unreadable, try live sources first (Sky's
// translate proxy, the Jina and Smry readers), then the Wayback Machine.
// Every body is re-checked so a gate served by a fallback is never shown.
object FetchFallbacks {
    private val gateMarkers = listOf(
        "attention required! | cloudflare", "checking your browser before accessing", "cf-browser-verification",
        "__cf_chl_", "cf_chl_opt", "enable javascript and cookies to continue", "ddos protection by cloudflare",
        "performance & security by cloudflare", "we've detected unusual activity from your computer network",
        "let us know you're not a robot", "please verify you are a human", "verify you are human",
        "press & hold to confirm you", "please make sure your browser supports javascript and cookies",
        "block reference id", "why have i been blocked", "access to this page has been denied",
        "please complete the security check to access", "pardon our interruption",
        "as you were browsing, something about your browser made us think you were a bot",
        "performing security verification", "uses a security service to protect against malicious bots",
        "while the website verifies you are not a bot", "geo.captcha-delivery.com", "ct.captcha-delivery.com")

    fun looksGated(page: String): Boolean { if (page.length >= 60_000) return false; val l = page.lowercase(); return gateMarkers.any { l.contains(it) } }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    // Sky's Akamai edge refuses apps; Google's English-to-English proxy serves the live page.
    fun skyTranslateUrl(url: String): String? {
        val u = try { java.net.URI(url) } catch (_: Exception) { return null }
        if (u.host?.lowercase() != "news.sky.com") return null
        val tr = "_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en"
        val path = u.rawPath?.ifEmpty { "/" } ?: "/"
        return "https://news-sky-com.translate.goog$path?" + (u.rawQuery?.let { "$it&$tr" } ?: tr)
    }
    fun jinaUrl(url: String): String? = url.trim().replace(Regex("^https?://"), "").takeIf { it.isNotEmpty() }?.let { "https://r.jina.ai/http://$it" }
    fun smryUrl(url: String) = "https://smry.ai/api/article/auto/stream?url=${enc(url)}&uiLocale=en"
    fun waybackLookupUrl(url: String) = "https://archive.org/wayback/available?url=${enc(url)}"

    // Jina answers in Markdown: keep link labels, drop images, emphasis and heading marks.
    fun jinaText(body: String): String {
        val text = body.substringAfter("Markdown Content:", body)
        return text.lines().map { raw ->
            raw.trim().replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "").replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
                .replace(Regex("^[#> ]+"), "").replace(Regex("^[*-] "), "").replace("**", "").replace("__", "").trim()
        }.filter { it.isNotEmpty() }.joinToString("\n")
    }
    // The `data:` line whose JSON carries an "article": textContent (else content HTML), 300+ chars.
    fun smryText(stream: String): String? {
        for (line in stream.lines()) {
            val t = line.trim(); if (!t.startsWith("data:")) continue
            val article = try { org.json.JSONObject(t.removePrefix("data:").trim()).optJSONObject("article") } catch (_: Exception) { null } ?: continue
            val plain = article.optString("textContent").ifBlank { FullText.toPlain(article.optString("content")) }.trim()
            return plain.takeIf { it.length >= 300 }
        }
        return null
    }
    // Closest snapshot as raw `id_` (no Wayback toolbar), then as is.
    fun waybackSnapshots(lookup: String): List<String> {
        val closest = try { org.json.JSONObject(lookup).optJSONObject("archived_snapshots")?.optJSONObject("closest") } catch (_: Exception) { null } ?: return emptyList()
        if (!closest.optBoolean("available")) return emptyList()
        var snap = closest.optString("url").trim(); if (snap.isEmpty()) return emptyList()
        if (snap.startsWith("http://")) snap = "https://" + snap.removePrefix("http://")
        val raw = Regex("/web/([0-9]{4,14})/").find(snap)?.let { snap.replaceRange(it.range, "/web/${it.groupValues[1]}id_/") } ?: snap
        return listOf(raw, snap).distinct()
    }
    private fun plainToHtml(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString("") { "<p>" + it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</p>" }

    // Blocking: call on Dispatchers.IO. Returns reader HTML of 200+ plain chars, or null.
    fun recover(http: OkHttpClient, url: String, ua: String): String? {
        fun body(target: String?, accept: String = "text/html,application/xhtml+xml"): String? {
            target ?: return null
            return try { http.newCall(Request.Builder().url(target).header("User-Agent", ua).header("Accept", accept).build()).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()?.takeIf { it.isNotBlank() && !looksGated(it) } } } catch (_: Exception) { null }
        }
        fun ok(html: String) = html.takeIf { FullText.plainLength(it) >= 200 }
        body(skyTranslateUrl(url))?.let { h -> ok(FullText.extract(h, url))?.let { return it } }
        body(jinaUrl(url), "text/plain, text/markdown, */*;q=0.8")?.let { m -> ok(plainToHtml(FullText.stripSkipLinkLines(FullText.stripNprBoilerplate(FullText.stripAndroidAuthorityPromoText(jinaText(m), url), url))))?.let { return it } }
        body(smryUrl(url), "text/event-stream, application/json;q=0.9, */*;q=0.8")?.let { s -> smryText(s)?.let { return plainToHtml(FullText.stripSkipLinkLines(FullText.stripNprBoilerplate(FullText.stripAndroidAuthorityPromoText(it, url), url))) } }
        body(waybackLookupUrl(url), "application/json")?.let { lookup ->
            for (snap in waybackSnapshots(lookup)) body(snap)?.let { h -> ok(FullText.extract(h, url))?.let { return it } } }
        return null
    }
}

// Show notes in an MP3's leading ID3 tag (desktop utils.embedded_id3_metadata):
// podcast publishers put complete notes or transcripts in USLT/COMM/TXXX.
// Reads only the declared tag (1 MB cap), never the audio.
object Id3Notes {
    data class Notes(val title: String, val author: String, val content: String)
    private const val MAX_TAG = 1_000_000
    private val usefulTxxx = setOf("description", "summary", "show notes", "shownotes", "transcript")

    fun isMp3(url: String?, type: String?): Boolean {
        val path = try { java.net.URI(url ?: return false).path?.lowercase() ?: "" } catch (_: Exception) { return false }
        val t = type?.lowercase()?.substringBefore(';')?.trim()
        return path.endsWith(".mp3") || t == "audio/mpeg" || t == "audio/mp3"
    }

    private fun syncsafe(b: ByteArray, o: Int) = ((b[o].toInt() and 0x7F) shl 21) or ((b[o + 1].toInt() and 0x7F) shl 14) or ((b[o + 2].toInt() and 0x7F) shl 7) or (b[o + 3].toInt() and 0x7F)
    private fun int32(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun charset(e: Int) = when (e) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
    private fun decode(b: ByteArray, from: Int, to: Int, e: Int) = if (to <= from) "" else String(b, from, to - from, charset(e)).replace('\u0000', '\n').trim()
    // End of a terminated string starting at `from` (exclusive) and where the next field starts.
    private fun terminator(b: ByteArray, from: Int, e: Int): Pair<Int, Int> {
        if (e == 1 || e == 2) { var i = from; while (i + 1 < b.size) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) return i to i + 2; i += 2 }; return b.size to b.size }
        var i = from; while (i < b.size) { if (b[i].toInt() == 0) return i to i + 1; i++ }; return b.size to b.size
    }

    // Total tag length from its 10-byte header, or 0 when there is no usable tag.
    fun tagLength(header: ByteArray): Int {
        if (header.size < 10 || header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return 0
        val total = syncsafe(header, 6) + 10 + if (header[5].toInt() and 0x10 != 0) 10 else 0
        return if (total <= 10 || total > MAX_TAG) 0 else total
    }

    fun parse(tag: ByteArray): Notes? {
        if (tagLength(tag) == 0) return null
        val ver = tag[3].toInt(); if (ver != 3 && ver != 4) return null // v2.2 has 3-letter frame ids
        val end = minOf(tag.size, 10 + syncsafe(tag, 6))
        var pos = 10
        if (tag[5].toInt() and 0x40 != 0 && end >= 14) pos += if (ver == 4) syncsafe(tag, 10) else 4 + int32(tag, 10)
        val texts = mutableMapOf<String, String>(); val candidates = mutableListOf<String>()
        while (pos + 10 <= end) {
            if (tag[pos].toInt() == 0) break
            val id = String(tag, pos, 4, Charsets.ISO_8859_1)
            val size = if (ver == 4) syncsafe(tag, pos + 4) else int32(tag, pos + 4)
            val fmt = tag[pos + 9].toInt()
            var start = pos + 10; val stop = start + size
            if (size <= 0 || stop > end) break
            pos = stop
            // Compressed or encrypted frames cannot be read without more machinery.
            if (if (ver == 4) fmt and 0x0C != 0 else fmt and 0xC0 != 0) continue
            if (ver == 4 && fmt and 0x01 != 0) start += 4 // data length indicator
            if (start >= stop) continue
            val f = tag.copyOfRange(start, stop); val e = f[0].toInt()
            when {
                id == "TIT2" || id == "TPE1" || id == "TPE2" -> texts.putIfAbsent(id, decode(f, 1, f.size, e).replace('\n', ' '))
                (id == "USLT" || id == "COMM") && f.size > 4 -> { val (_, next) = terminator(f, 4, e); decode(f, next, f.size, e).takeIf { it.isNotEmpty() }?.let { if (it !in candidates) candidates += it } }
                id == "TXXX" -> { val (descEnd, next) = terminator(f, 1, e)
                    if (decode(f, 1, descEnd, e).lowercase() in usefulTxxx) decode(f, next, f.size, e).takeIf { it.isNotEmpty() }?.let { if (it !in candidates) candidates += it } }
            }
        }
        val content = candidates.maxByOrNull { it.length } ?: return null
        return Notes(texts["TIT2"].orEmpty(), texts["TPE1"].orEmpty().ifEmpty { texts["TPE2"].orEmpty() }, content)
    }

    // Notes as reader HTML: authored HTML passes through (the reader strips tags), plain text becomes paragraphs.
    fun toHtml(n: Notes): String = if (Regex("<(p|br|a|div|li|ul|ol|h[1-6])\\b", RegexOption.IGNORE_CASE).containsMatchIn(n.content)) n.content
        else n.content.split(Regex("\\r?\\n")).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("") { "<p>" + it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</p>" }

    // Blocking: one ranged GET, reading the header then only the declared tag.
    fun fetch(http: OkHttpClient, url: String, ua: String): Notes? = try {
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).header("Range", "bytes=0-${MAX_TAG - 1}").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val input = r.body?.byteStream() ?: return null
            fun readN(n: Int): ByteArray { val buf = ByteArray(n); var got = 0; while (got < n) { val k = input.read(buf, got, n - got); if (k < 0) break; got += k }; return if (got == n) buf else buf.copyOf(got) }
            val header = readN(10); val total = tagLength(header); if (total == 0) return null
            parse(header + readN(total - 10))
        }
    } catch (_: Exception) { null }
}
