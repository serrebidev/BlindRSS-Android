// Copyright (c) serrebidev and contributors
// This file is part of BlindRSS
// SPDX-License-Identifier: MIT
package org.blindrss.android.playback

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.blindrss.android.feed.YoutubeText
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// YouTube audio without yt-dlp: port of foo_ytpyp's lib_YTPYP player resolve (github.com/amanKG777/foo_ytpyp,
// MIT, (c) 2026 Aman Kumar Gupta), same as desktop core/youtube_innertube.py. YouTube's app clients (Vision Pro,
// iPhone, Android VR) get plain googlevideo URLs from InnerTube "player": no cipher, no JavaScript, one ~0.1 s
// request, and no bundled Python, so it works on every device. yt-dlp stays the fallback. Calls block.
object YouTubeInnertube {
    private const val VISIONOS_UA = "com.google.visionos.youtube/1.02(RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; GB)"
    private const val IOS_UA = "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_7_2 like Mac OS X; en_US)"
    private const val GOOGLEAPIS_PLAYER = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
    private const val ANDROID_VR_PLAYER = "https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    private val random = SecureRandom()
    // Reuse a resolved format while under 3 h old and over 10 min before its
    // expire=. Keyed by video id plus preset so kinds never collide.
    private val cache = ConcurrentHashMap<String, Pair<ResolvedMedia, Long>>()
    @Volatile private var visitor: Pair<String, Long>? = null

    private fun nonce(n: Int) = String(CharArray(n) { ALPHABET[random.nextInt(ALPHABET.length)] })

    private fun visionClient() = JSONObject(mapOf("clientName" to "VISIONOS", "clientVersion" to "1.02", "clientScreen" to "WATCH",
        "platform" to "MOBILE", "deviceMake" to "Apple", "deviceModel" to "RealityDevice14,1", "osName" to "visionOS",
        "osVersion" to "25.6.0.23O471", "hl" to "en-GB", "gl" to "GB", "utcOffsetMinutes" to 0))

    private fun post(url: String, body: JSONObject, ua: String): JSONObject {
        val req = Request.Builder().url(url).header("User-Agent", ua).header("X-Goog-Api-Format-Version", "2")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
            val stream = r.body?.byteStream() ?: return JSONObject("{}")
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
            while (true) { val n = stream.read(buf); if (n < 0) break; total += n
                if (total > 4_000_000) throw java.io.IOException("YouTube response too large"); out.write(buf, 0, n) }
            return JSONObject(out.toString("UTF-8"))
        }
    }

    private fun visitorData(): String {
        visitor?.let { (v, at) -> if (System.currentTimeMillis() - at < 86_400_000L) return v }
        val v = try { post("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
            JSONObject().put("context", JSONObject().put("client", visionClient())), VISIONOS_UA)
            .optJSONObject("responseContext")?.optString("visitorData").orEmpty() } catch (_: Exception) { "" }
        if (v.isNotEmpty()) visitor = v to System.currentTimeMillis()
        return v
    }

    private fun request(client: String, id: String): Pair<JSONObject, String> {
        val body = JSONObject().put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true)
        return when (client) {
            "VISIONOS" -> {
                val cpn = nonce(16)
                val ctx = visionClient().also { c -> visitorData().takeIf { it.isNotEmpty() }?.let { c.put("visitorData", it) } }
                body.put("context", JSONObject().put("client", ctx).put("request", JSONObject().put("useSsl", true))
                    .put("user", JSONObject().put("lockedSafetyMode", false))).put("cpn", cpn)
                post("$GOOGLEAPIS_PLAYER&t=${nonce(12)}&id=$id", body, VISIONOS_UA) to cpn
            }
            "IOS" -> {
                val cpn = nonce(16)
                body.put("context", JSONObject().put("client", JSONObject(mapOf("clientName" to "IOS", "clientVersion" to "21.03.2",
                    "deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iOS", "osVersion" to "18.7.2.22H124",
                    "hl" to "en", "gl" to "US")))).put("cpn", cpn)
                post(GOOGLEAPIS_PLAYER, body, IOS_UA) to cpn
            }
            else -> {
                body.put("context", JSONObject().put("client", JSONObject(mapOf("clientName" to "ANDROID_VR",
                    "clientVersion" to "1.56.21", "hl" to "en", "gl" to "US"))))
                post(ANDROID_VR_PLAYER, body, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)") to ""
            }
        }
    }

    // Best audio format JSON in one player response, or null. Original-language track over AI dubs, normal
    // over DRC audio, then AAC/m4a (what downloads save as and what every Android decoder plays), then bitrate.
    private fun bestAudioJson(id: String, data: JSONObject): JSONObject? {
        if (data.optJSONObject("playabilityStatus")?.optString("status") != "OK") return null
        val returned = data.optJSONObject("videoDetails")?.optString("videoId").orEmpty()
        if (returned.isNotEmpty() && returned != id) return null
        val formats = data.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats") ?: return null
        return (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
            .filter { it.optString("mimeType").startsWith("audio/") && it.optString("url").isNotEmpty() }
            .maxWithOrNull(compareBy<JSONObject>(
                { f -> f.optJSONObject("audioTrack")?.let { it.optBoolean("audioIsDefault") || "original" in it.optString("displayName").lowercase() } ?: true },
                { !it.optBoolean("isDrc") },
                { it.optString("mimeType").startsWith("audio/mp4") },
                { it.optLong("bitrate") }))
    }

    // ---- Chapters from the watch-next response ----
    // Port of desktop core/youtube_fulltext.py `_chapters_from_watch_next`
    // (mirrored in the Rust edition's chapters_from_watch_next): one InnerTube
    // "next" request instead of a yt-dlp run. Sources in yt-dlp's order:
    // player-bar chapter markers, the "key moments" macro-marker panel, then
    // description timestamps validated against the length from one "player"
    // request. A null return means the responses could not settle the answer
    // (the caller falls back to yt-dlp); an empty list is a settled answer.
    private val chaptersCache = ConcurrentHashMap<String, Pair<List<Pair<Long, String>>, Long>>()

    // Every value stored under [key] anywhere in the JSON tree, in document
    // order (Python `_find_values`).
    private fun findValues(node: Any?, key: String, out: MutableList<Any?>) {
        when (node) {
            is JSONObject -> for (k in node.keys().asSequence()) {
                if (k == key) out += node.opt(k) else findValues(node.opt(k), key, out)
            }
            is JSONArray -> for (i in 0 until node.length()) findValues(node.opt(i), key, out)
        }
    }

    // Python `_runs_text`: simpleText, else the concatenated run texts.
    private fun runsText(node: Any?): String {
        val obj = node as? JSONObject ?: return ""
        if (obj.has("simpleText")) return obj.optString("simpleText")
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        return sb.toString()
    }

    // Python `_parse_clock`: 1-3 colon-separated integer parts to ms.
    private fun parseClockMs(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.size !in 1..3) return null
        var secs = 0L
        for (part in parts) { secs = secs * 60 + (part.toLongOrNull() ?: return null) }
        return secs * 1000
    }

    // Python `_valid_chapters` (yt-dlp's helper): ordered starts only, none
    // past the duration when it is known.
    private fun validChapters(pairs: List<Pair<Long?, String>>, durationMs: Long?): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>(); var last = 0L
        for ((start, title) in pairs) {
            if (start == null) continue
            if (last <= start && (durationMs == null || start <= durationMs)) { out += start to title; last = start }
        }
        return out
    }

    fun chaptersFromWatchNext(nextData: JSONObject, playerData: JSONObject? = null): List<Pair<Long, String>>? {
        if (!nextData.has("contents")) return null
        var chapters: List<Pair<Long, String>> = emptyList()

        // 1) Player-bar markers: chapteredPlayerBarRenderer lists, then the
        // markersMap chapters keyed DESCRIPTION_CHAPTERS / AUTO_CHAPTERS /
        // the rest, in that order.
        val overlays = nextData.optJSONObject("playerOverlays")
        if (overlays != null) {
            val candidates = mutableListOf<Any?>()
            findValues(overlays, "chapteredPlayerBarRenderer", candidates)
            val maps = mutableListOf<Any?>(); findValues(overlays, "markersMap", maps)
            val byKey = LinkedHashMap<String, Any?>()
            for (m in maps) {
                val entries = m as? JSONArray ?: continue
                for (i in 0 until entries.length()) {
                    val entry = entries.optJSONObject(i) ?: continue
                    val value = entry.optJSONObject("value")
                    val list = value?.optJSONArray("chapters")
                    if (value != null && list != null && list.length() > 0) byKey.putIfAbsent(entry.optString("key"), value)
                }
            }
            for (wanted in listOf("DESCRIPTION_CHAPTERS", "AUTO_CHAPTERS")) byKey[wanted]?.let { candidates += it }
            candidates.addAll(byKey.values)
            for (candidate in candidates) {
                val list = (candidate as? JSONObject)?.optJSONArray("chapters") ?: continue
                val pairs = mutableListOf<Pair<Long?, String>>()
                for (i in 0 until list.length()) {
                    val renderer = list.optJSONObject(i)?.optJSONObject("chapterRenderer") ?: continue
                    // Missing timeRangeStartMillis means 0; an unparseable
                    // one drops the row (Python int(value or 0) semantics).
                    val start: Long? = when {
                        !renderer.has("timeRangeStartMillis") -> 0L
                        renderer.optString("timeRangeStartMillis").toLongOrNull() != null -> renderer.optString("timeRangeStartMillis").toLong()
                        else -> null
                    }
                    pairs += start to runsText(renderer.opt("title"))
                }
                if (pairs.isNotEmpty()) { chapters = validChapters(pairs, null); break }
            }
        }

        // 2) The "key moments" engagement panel.
        if (chapters.isEmpty()) {
            val renderers = mutableListOf<Any?>()
            findValues(nextData.optJSONArray("engagementPanels"), "macroMarkersListRenderer", renderers)
            for (renderer in renderers) {
                val contents = (renderer as? JSONObject)?.opt("contents") ?: continue
                val items = mutableListOf<Any?>(); findValues(contents, "macroMarkersListItemRenderer", items)
                val pairs = items.map { item ->
                    val obj = item as? JSONObject
                    parseClockMs(runsText(obj?.opt("timeDescription"))) to runsText(obj?.opt("title"))
                }
                chapters = validChapters(pairs, null)
                if (chapters.isNotEmpty()) break
            }
        }

        // 3) Description timestamps, validated against the player length.
        if (chapters.isEmpty()) {
            val dur = "(?:\\d+:)?\\d{1,2}:\\d{2}"
            val timeFirst = Regex("^\\s*($dur)\\b\\W*\\s(.+?)\\s*$", RegexOption.MULTILINE)
            val titleFirst = Regex("^\\s*(.+?)\\b\\W*\\s($dur)\\s*$", RegexOption.MULTILINE)
            val descriptions = mutableListOf<Any?>(); findValues(nextData, "attributedDescription", descriptions)
            val nextText = descriptions.mapNotNull { (it as? JSONObject)?.optString("content") }.joinToString("\n")
            if (timeFirst.find(nextText) == null && titleFirst.find(nextText) == null) return emptyList()
            val details = playerData?.optJSONObject("videoDetails") ?: return null
            val durationMs = (details.optString("lengthSeconds").toLongOrNull() ?: 0L) * 1000
            if (durationMs <= 0) return null
            val text = details.optString("shortDescription").ifEmpty { nextText }
            for ((regex, clockFirst) in listOf(timeFirst to true, titleFirst to false)) {
                val found = regex.findAll(text).map { m ->
                    val clock = if (clockFirst) m.groupValues[1] else m.groupValues[2]
                    val title = if (clockFirst) m.groupValues[2] else m.groupValues[1]
                    parseClockMs(clock) to title
                }.sortedBy { it.first ?: 0L }.toList()
                chapters = validChapters(found, durationMs)
                if (chapters.isNotEmpty()) break
            }
        }

        if (chapters.isNotEmpty() && chapters.first().first > 0) {
            // yt-dlp fills the gap before a late first chapter the same way.
            chapters = listOf(0L to "<Untitled Chapter 1>") + chapters
        }
        return YoutubeText.normalizeChapterPairs(chapters.map { (start, title) ->
            start to title.trim().ifEmpty { "Chapter" }
        })
    }

    // Chapters for a YouTube page URL from InnerTube alone (blocking; call
    // on Dispatchers.IO). Settled results, empty included, are memoized for
    // 30 minutes like the desktop's `_chapter_memo`. Empty when InnerTube
    // cannot settle it: the caller falls back to yt-dlp.
    fun chapters(pageUrl: String): List<Pair<Long, String>> {
        val id = YoutubeText.videoId(pageUrl).ifEmpty { return emptyList() }
        val now = System.currentTimeMillis()
        chaptersCache[id]?.let { (rows, at) -> if (now - at < 30 * 60 * 1000L) return rows }
        val next = try {
            val body = JSONObject().put("videoId", id)
                .put("context", JSONObject().put("client", JSONObject(mapOf("clientName" to "WEB", "clientVersion" to "2.20251010.01.00", "hl" to "en"))))
            post("https://www.youtube.com/youtubei/v1/next?prettyPrint=false", body, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
        } catch (_: Exception) { return emptyList() }
        var settled = chaptersFromWatchNext(next)
        if (settled == null) {
            // Only the description path needs the player response.
            val player = try { request("VISIONOS", id).first } catch (_: Exception) { null }
            if (player != null) settled = chaptersFromWatchNext(next, player)
        }
        val rows = settled ?: return emptyList()
        chaptersCache[id] = rows to now
        return rows
    }

    private fun withCpn(url: String, cpn: String): String =
        // Without the playback nonce googlevideo throttles or cuts the stream off.
        if (cpn.isEmpty() || "cpn=" in url) url else url + (if ('?' in url) "&" else "?") + "cpn=$cpn"

    fun pickAudioUrl(id: String, cpn: String, data: JSONObject): String? =
        bestAudioJson(id, data)?.let { withCpn(it.getString("url"), cpn) }

    // Typed version of the same pick: the format's real MIME decides the
    // extension (audio/mp4 saved as .m4a, audio/webm as .webm), never a guess.
    fun pickAudioFormat(id: String, cpn: String, data: JSONObject): ResolvedMedia? {
        val best = bestAudioJson(id, data) ?: return null
        val url = withCpn(best.getString("url"), cpn)
        val mime = best.optString("mimeType").substringBefore(';').ifBlank { "audio/mp4" }
        val ext = DownloadFormats.extForMime(mime) ?: DownloadFormats.deriveExt(url, mime)
        val bitrate = best.optLong("bitrate")
        // contentLength arrives as a JSON number or a numeric string.
        val size = best.optLong("contentLength", 0L).let { if (it > 0) it else best.optString("contentLength").toLongOrNull() ?: 0L }
        return ResolvedMedia(url, ext, mime, DownloadKind.AUDIO, DownloadFormats.DEFAULT_PRESET,
            bitrateKbps = if (bitrate > 0) (bitrate / 1000).toInt() else null,
            fileSizeBytes = size.takeIf { it > 0 })
    }

    fun bestAudioFormat(pageUrl: String): ResolvedMedia? {
        val id = YoutubeText.videoId(pageUrl).ifEmpty { return null }
        val key = DownloadFormats.cacheKey(id, DownloadFormats.DEFAULT_PRESET)
        val now = System.currentTimeMillis()
        cache[key]?.let { (fmt, at) ->
            val expire = Regex("[?&]expire=(\\d+)").find(fmt.url)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (now - at < 3 * 3_600_000L && (expire == 0L || now / 1000 + 600 < expire)) return fmt
        }
        for (client in listOf("VISIONOS", "IOS", "ANDROID_VR")) {
            val fmt = try { request(client, id).let { (data, cpn) -> pickAudioFormat(id, cpn, data) } } catch (_: Exception) { null }
            if (fmt != null) { cache[key] = fmt to now; return fmt }
        }
        return null
    }

    fun streamUrl(pageUrl: String): String? = bestAudioFormat(pageUrl)?.url
}
