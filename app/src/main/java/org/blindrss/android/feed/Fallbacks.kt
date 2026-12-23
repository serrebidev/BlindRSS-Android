package org.blindrss.android.feed

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

// Third-party recovery (Jina, Smry, Wayback, Google's Sky proxy) hands the
// article address to an outside service, so only a public article address may
// go there: never embedded credentials, a fragment, an intranet/localhost/
// private host, or a query that could carry a session or signed token.
// Tracking-only queries are dropped (feeds append utm_* to nearly every
// link); any other query means the address may identify something private
// (or a different page once stripped), so recovery is skipped for it.
// Parity: Python core/article_extractor.py _recovery_url (BlindRSS#63).
object RecoveryPolicy {
    private val trackingParamRe = Regex(
        "^(?:utm_[a-z0-9_]+|fbclid|gclid|dclid|msclkid|yclid|igshid|mc_cid|mc_eid|" +
        "ncid|cmpid|cmp|ito|ref|ref_src|smid|taid|ocid|at_medium|at_campaign|sr_share|guccounter|rss|feed)$",
        RegexOption.IGNORE_CASE)
    private val privateSuffixes = listOf(
        "localhost", "local", "lan", "internal", "intranet", "corp", "home", "localdomain",
        "home.arpa", "onion", "test", "invalid")
    private val numericLabelRe = Regex("^(?:0x[0-9a-f]*|[0-9]+)$", RegexOption.IGNORE_CASE)

    fun isPublicHost(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        ipv4Bytes(host)?.let { return isPublicIpv4(it) }
        if (host.contains(':')) return isPublicIpv6(host)
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() }) return false // single-label intranet name
        if (labels.all { numericLabelRe.matches(it) }) return false // non-canonical IP spelling (127.1, 0x7f.0.0.1)
        return privateSuffixes.none { host == it || host.endsWith(".$it") }
    }

    // Canonical dotted-quad only; other numeric spellings are refused by the
    // all-numeric-label check in isPublicHost.
    private fun ipv4Bytes(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in parts.indices) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p[0] == '0') return null // leading zero: not the canonical spelling
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v
        }
        return out
    }

    private fun isPublicIpv4(b: IntArray): Boolean {
        val a = b[0]; val c = b[1]
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && c in 64..127 -> false // shared address space
            a == 169 && c == 254 -> false // link local
            a == 172 && c in 16..31 -> false
            a == 192 && c == 0 && b[2] == 0 -> false // protocol assignments
            a == 192 && c == 0 && b[2] == 2 -> false // TEST-NET-1
            a == 192 && c == 88 && b[2] == 99 -> false
            a == 192 && c == 168 -> false
            a == 198 && (c == 18 || c == 19) -> false // benchmarking
            a == 198 && c == 51 && b[2] == 100 -> false // TEST-NET-2
            a == 203 && c == 0 && b[2] == 113 -> false // TEST-NET-3
            a >= 224 -> false // multicast and reserved
            else -> true
        }
    }

    private fun isPublicIpv6(host: String): Boolean {
        // IP literals only: getByName parses the literal, never a DNS lookup.
        val addr = try { java.net.InetAddress.getByName(host) } catch (_: Exception) { return false }
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
            addr.isMulticastAddress || addr.isAnyLocalAddress) return false
        val bytes = addr.address
        if (bytes.size == 16) {
            if (bytes.take(12).all { it == 0.toByte() }) return false // :: and ::1 forms
            // 2001:db8::/32 documentation range
            if (bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() &&
                bytes[2] == 0x0d.toByte() && bytes[3] == 0xb8.toByte()) return false
            // IPv4-mapped ::ffff:a.b.c.d: judge by the embedded IPv4.
            if (bytes.take(10).all { it == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte())
                return isPublicIpv4(IntArray(4) { bytes[12 + it].toInt() and 0xFF })
        }
        return true
    }

    /** The address a third-party recovery service may see for [url], or null. */
    fun recoveryUrl(url: String): String? {
        val u = try { java.net.URI((url).trim()) } catch (_: Exception) { return null }
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = u.host ?: return null
        if (!isPublicHost(host)) return null
        val rawQuery = u.rawQuery
        if (!rawQuery.isNullOrEmpty()) {
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val key = try { java.net.URLDecoder.decode(pair.substringBefore('='), "UTF-8") } catch (_: Exception) { return null }
                if (!trackingParamRe.matches(key)) return null
            }
        }
        val port = try { u.port } catch (_: Exception) { return null }
        val hostPart = if (host.contains(':')) "[${host.lowercase()}]" else host.lowercase().trimEnd('.')
        val path = u.rawPath?.ifEmpty { "/" } ?: "/"
        return scheme + "://" + hostPart + (if (port >= 0) ":$port" else "") + path
    }
}

// Desktop fetch fallback chain (core/article_extractor.py _fetch_page): when
// the direct page is blocked or unreadable, try live sources first (Sky's
// translate proxy, the Jina and Smry readers), then the Wayback Machine.
// Every body is re-checked so a gate served by a fallback is never shown.
// Every helper address is built from RecoveryPolicy.recoveryUrl, so the raw
// article link (credentials, session query, fragment, private host) never
// reaches a third party, and one deadline bounds the whole chain.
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

    // Challenge machinery that also ships on ordinary article pages (AWS
    // WAF's bot-control SDK), so its presence alone proves nothing: such a
    // page is a gate only when it has almost no visible text, measured after
    // dropping scripts, so a padded challenge shell still counts while a
    // real story carrying the SDK still reads. (Python _SCRIPT_GATE_MARKERS.)
    private val scriptGateMarkers = listOf(
        "awswafintegration", "captcha.awswaf.com", "awswaf.js", "gokuprops", "aws-waf-token", "px-captcha")
    private const val SCRIPT_GATE_MAX_VISIBLE = 600

    fun looksGated(page: String): Boolean {
        val l = page.lowercase()
        if (scriptGateMarkers.any { l.contains(it) } && visibleTextLength(page) < SCRIPT_GATE_MAX_VISIBLE) return true
        if (page.length >= 60_000) return false
        return gateMarkers.any { l.contains(it) }
    }

    private fun visibleTextLength(page: String): Int {
        var t = page.replace(Regex("(?is)<(script|style|noscript|template)\\b[^>]*>.*?</\\1>"), " ")
        t = t.replace(Regex("<[^>]+>"), " ")
        return t.replace(Regex("\\s+"), " ").trim().length
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    // Sky's Akamai edge refuses apps; Google's English-to-English proxy serves the live page.
    fun skyTranslateUrl(url: String): String? {
        val clean = RecoveryPolicy.recoveryUrl(url) ?: return null
        val u = try { java.net.URI(clean) } catch (_: Exception) { return null }
        if (u.host?.lowercase() != "news.sky.com") return null
        val path = u.rawPath?.ifEmpty { "/" } ?: "/"
        return "https://news-sky-com.translate.goog$path?_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en"
    }
    fun jinaUrl(url: String): String? = RecoveryPolicy.recoveryUrl(url)
        ?.replace(Regex("^https?://"), "")?.takeIf { it.isNotEmpty() }?.let { "https://r.jina.ai/http://$it" }
    fun smryUrl(url: String): String? = RecoveryPolicy.recoveryUrl(url)
        ?.let { "https://smry.ai/api/article/auto/stream?url=${enc(it)}&uiLocale=en" }
    fun waybackLookupUrl(url: String): String? = RecoveryPolicy.recoveryUrl(url)
        ?.let { "https://archive.org/wayback/available?url=${enc(it)}" }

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

    // One deadline bounds the whole recovery chain (iOS parity: 90 s): each
    // request's call timeout shrinks to what is left, and an expired budget
    // skips the remaining sources instead of chaining minutes of requests.
    const val RECOVERY_DEADLINE_MS = 90_000L

    // Blocking: call on Dispatchers.IO. Returns reader HTML of 200+ plain chars, or null.
    fun recover(http: OkHttpClient, url: String, ua: String, deadlineMs: Long = RECOVERY_DEADLINE_MS): String? {
        val started = System.nanoTime()
        fun remainingMs() = deadlineMs - (System.nanoTime() - started) / 1_000_000
        fun body(target: String?, accept: String = "text/html,application/xhtml+xml"): String? {
            target ?: return null
            val left = remainingMs(); if (left <= 0) return null
            val bounded = http.newBuilder().callTimeout(left, TimeUnit.MILLISECONDS).build()
            return try { bounded.newCall(Request.Builder().url(target).header("User-Agent", ua).header("Accept", accept).build()).execute().use { r ->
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
