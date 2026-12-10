package org.blindrss.android.feed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

// YouTube account sign-in, following the approach audited in SmartTube /
// MediaServiceCore (both MIT; this is an independent implementation of the
// same documented protocol, no code copied):
//  - The OAuth client constants are NOT Brandon's and NOT shipped: they are
//    the official YouTube TV client's own, scraped at runtime from the TV
//    client's base.js exactly as MediaServiceCore's ClientData does (first
//    occurrence of its two documented regex patterns).
//  - Sign-in is Google's OAuth2 device-code flow for limited-input devices:
//    POST oauth2.googleapis.com/device/code, the user enters the code at the
//    verification URL, the app polls oauth2.googleapis.com/token.
//  - With the access token, Innertube browse (FEwhat_to_watch /
//    FEsubscriptions) serves recommendations and the subscriptions shelf
//    with an Authorization: Bearer header.
object YouTubeAccount {
    const val SCOPE = "https://www.googleapis.com/auth/youtube https://www.googleapis.com/auth/youtube-paid-content"
    private const val TV_UA = "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebKit/537.36 (KHTML, like Gecko) SamsungBrowser/4.0 Chrome/76.0.3809.146 TV Safari/537.36"
    private val http = OkHttpClient()

    data class ClientConstants(val id: String, val secret: String) {
        override fun toString(): String = "ClientConstants(id=$id, secret=[REDACTED])"
    }
    data class DeviceCode(val userCode: String, val deviceCode: String, val verificationUrl: String, val intervalSec: Int, val expiresInSec: Int) {
        override fun toString(): String = "DeviceCode(userCode=$userCode, deviceCode=[REDACTED], verificationUrl=$verificationUrl, intervalSec=$intervalSec, expiresInSec=$expiresInSec)"
    }
    data class Tokens(val accessToken: String, val refreshToken: String) {
        override fun toString(): String = "Tokens(accessToken=[REDACTED], refreshToken=[REDACTED])"
    }

    // MediaServiceCore ClientData patterns (first occurrence is the TV one).
    private val ID_RE = Regex("""clientId:"([-\w]+\.apps\.googleusercontent\.com)",\n?[$\w]+:"\w+"""")
    private val SECRET_RE = Regex("""clientId:"[-\w]+\.apps\.googleusercontent\.com",\n?[$\w]+:"(\w+)"""")

    fun parseClientConstants(js: String): ClientConstants? {
        val id = ID_RE.find(js)?.groupValues?.get(1) ?: return null
        val secret = SECRET_RE.find(js)?.groupValues?.get(1) ?: return null
        return ClientConstants(id, secret)
    }
    // Candidate script URLs in the youtube.com/tv page (player + m=base).
    fun scriptCandidates(tvHtml: String): List<String> {
        val out = mutableListOf<String>()
        Regex("""player_url":"([^"]+)"""").find(tvHtml)?.groupValues?.get(1)?.replace("\\/", "/")?.let { out += "https://www.youtube.com$it" }
        for (m in Regex("""https://www\.youtube\.com/s/player/[^\s"']+""").findAll(tvHtml)) out += m.value.replace("\\/", "/")
        return out.distinct()
    }
    fun baseVariant(url: String): String = url.replace("/m=main", "/m=base").let {
        if ("m=base" in it || "m=main" in it) it else it.replace("tv-player-ias.vflset", "tv-player-ias.vflset") }

    suspend fun fetchClientConstants(): ClientConstants = withContext(Dispatchers.IO) {
        val tv = get("https://www.youtube.com/tv?hl=en", TV_UA)
        val candidates = scriptCandidates(tv)
        for (u in candidates + candidates.map { baseVariant(it) }) {
            val js = try { get(u, TV_UA) } catch (_: Exception) { continue }
            parseClientConstants(js)?.let { return@withContext it }
            // The player js names its base module; follow one hop.
            for (m in Regex("""https://www\.youtube\.com/s/player/[^\s"']*m=base[^\s"']*""").findAll(js)) {
                val deep = try { get(m.value, TV_UA) } catch (_: Exception) { continue }
                parseClientConstants(deep)?.let { return@withContext it }
            }
        }
        throw java.io.IOException("Could not read the YouTube TV client constants")
    }

    fun parseDeviceCode(json: String): DeviceCode { val o = JSONObject(json)
        return DeviceCode(o.optString("user_code"), o.optString("device_code"),
            o.optString("verification_url").ifEmpty { "https://www.google.com/device" },
            o.optInt("interval", 5), o.optInt("expires_in", 1800)) }
    // Token endpoint answer: tokens, "pending" while the user has not
    // finished, or any other error string.
    fun parseTokenResponse(json: String): Pair<Tokens?, String> { val o = JSONObject(json)
        val err = o.optString("error")
        if (err == "authorization_pending" || err == "slow_down") return null to "pending"
        if (err.isNotEmpty()) return null to err
        val access = o.optString("access_token"); if (access.isEmpty()) return null to "empty"
        return Tokens(access, o.optString("refresh_token")) to "" }

    suspend fun requestDeviceCode(c: ClientConstants): DeviceCode = withContext(Dispatchers.IO) {
        parseDeviceCode(postForm("https://oauth2.googleapis.com/device/code",
            mapOf("client_id" to c.id, "scope" to SCOPE))) }
    suspend fun pollToken(c: ClientConstants, deviceCode: String): Pair<Tokens?, String> = withContext(Dispatchers.IO) {
        parseTokenResponse(postForm("https://oauth2.googleapis.com/token",
            mapOf("client_id" to c.id, "client_secret" to c.secret, "device_code" to deviceCode,
                "grant_type" to "http://oauth.net/grant_type/device/1.0"))) }
    suspend fun refresh(c: ClientConstants, refreshToken: String): Tokens = withContext(Dispatchers.IO) {
        val (t, err) = parseTokenResponse(postForm("https://oauth2.googleapis.com/token",
            mapOf("client_id" to c.id, "client_secret" to c.secret, "grant_type" to "refresh_token", "refresh_token" to refreshToken)))
        t?.copy(refreshToken = t.refreshToken.ifEmpty { refreshToken }) ?: throw java.io.IOException("YouTube sign-in expired ($err). Sign in again.") }

    // The key in the browse URL is YouTube's public web-client API key (the
    // one every youtube.com page ships), not a user credential.
    private const val BROWSE_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private val boundedHttp = http.newBuilder().connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
    data class ChannelInfo(val id: String, val title: String)
    data class BrowseVideos(val videos: List<VideoResult>, val missingChannelIds: Int = 0, val pages: Int = 1)
    data class ChannelEnumeration(val channels: List<ChannelInfo>, val pages: Int)

    private fun localeHlGl(): Pair<String, String> {
        val loc = java.util.Locale.getDefault()
        val hl = loc.language.ifBlank { "en" }.lowercase(java.util.Locale.US)
        val gl = loc.country.ifBlank { "US" }.uppercase(java.util.Locale.US)
        return hl to gl
    }
    // One raw Innertube browse POST. The token goes only to youtube.com.
    suspend fun browseRaw(accessToken: String, browseId: String, continuation: String? = null): String = withContext(Dispatchers.IO) {
        val (hl, gl) = localeHlGl()
        val client = JSONObject().put("clientName", "TVHTML5").put("clientVersion", "7.20251020.21.00").put("hl", hl).put("gl", gl)
        val body = JSONObject().put("context", JSONObject().put("client", client)).put("browseId", browseId)
        if (!continuation.isNullOrBlank()) body.put("continuation", continuation)
        val req = Request.Builder().url("https://www.youtube.com/youtubei/v1/browse?key=$BROWSE_KEY")
            .header("Authorization", "Bearer $accessToken").header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        boundedHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} from YouTube")
            // Streamed cap: stop the download past 10 MB instead of checking
            // an already-buffered body.
            val stream = r.body?.byteStream() ?: return@use ""
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
            while (true) { val n = stream.read(buf); if (n < 0) break; total += n
                if (total > 10 * 1024 * 1024) throw java.io.IOException("YouTube response too large"); out.write(buf, 0, n) }
            out.toString("UTF-8") }
    }
    // Innertube browse with the account token. browseId FEwhat_to_watch is
    // the home/recommendations feed; FEsubscriptions the subscriptions shelf.
    // Throws on HTTP errors, malformed JSON, error payloads, and payloads
    // with no recognized browse shape: an empty result is a real answer
    // only when YouTube returned a recognizable browse page.
    suspend fun browse(accessToken: String, browseId: String): List<VideoResult> =
        parseBrowse(browseRaw(accessToken, browseId))
    // Paginated recommendations/home videos. Stops when YouTube stops
    // offering a new continuation, a token repeats, or maxPages is hit.
    // A first page with no videos at all is a failure, not an empty account.
    suspend fun browseVideosPaged(accessToken: String, browseId: String, maxPages: Int = 3): BrowseVideos {
        val seenTokens = mutableSetOf<String>(); val seenVideos = mutableSetOf<String>()
        val out = mutableListOf<VideoResult>(); var missing = 0; var token: String? = null; var pages = 0
        while (pages < maxPages) {
            val parsed = parseBrowseDetailed(browseRaw(accessToken, browseId, token), System.currentTimeMillis())
            pages++
            if (pages == 1 && parsed.videos.isEmpty())
                throw java.io.IOException("YouTube returned no videos for this account. The sign-in may have expired or YouTube changed its response.")
            for (v in parsed.videos) { val id = v.url.substringAfter("v=").substringBefore("&")
                if (seenVideos.add(id)) out += v }
            missing += parsed.missingChannelIds
            val next = parsed.nextContinuation ?: break
            if (!seenTokens.add(next)) break
            token = next
        }
        return BrowseVideos(out, missing, pages)
    }
    // Channel enumeration for subscription import: the TV client's
    // FEchannels browse page (the desktop's surface), paginated the same
    // way. Zero channels on the first page is a failure, never "the user
    // unsubscribed from everything", so callers must not delete feeds from it.
    suspend fun enumerateChannels(accessToken: String, maxPages: Int = 50): ChannelEnumeration =
        enumerateChannels(maxPages) { cont -> browseRaw(accessToken, "FEchannels", cont) }
    suspend fun enumerateChannels(maxPages: Int = 50, fetch: suspend (String?) -> String): ChannelEnumeration {
        val seenTokens = mutableSetOf<String>(); val found = LinkedHashMap<String, String>()
        var token: String? = null; var pages = 0
        while (pages < maxPages) {
            val json = fetch(token); pages++
            val page = parseChannelsPage(json)
            if (pages == 1 && page.channels.isEmpty())
                throw java.io.IOException("YouTube returned no subscriptions. The sign-in may have expired or YouTube changed its response.")
            for (c in page.channels) found.putIfAbsent(c.id, c.title)
            val next = page.nextContinuation ?: break
            if (!seenTokens.add(next)) break
            token = next
        }
        return ChannelEnumeration(found.entries.map { ChannelInfo(it.key, it.value) }.sortedBy { it.title.lowercase() }, pages)
    }
    data class ParsedPage(val videos: List<VideoResult> = emptyList(), val missingChannelIds: Int = 0,
        val nextContinuation: String? = null, val channels: List<ChannelInfo> = emptyList())
    private fun runsText(o: JSONObject?): String { if (o == null) return ""
        o.optString("simpleText").ifEmpty { null }?.let { return it }
        val runs = o.optJSONArray("runs"); val sb = StringBuilder()
        if (runs != null) for (i in 0 until runs.length()) sb.append(runs.optJSONObject(i)?.optString("text") ?: "")
        return sb.toString() }
    // A browse root must look like a browse answer; anything else (an error
    // payload, a consent page parsed as JSON, a shape change) fails loudly
    // instead of looking like an account with no videos or subscriptions.
    private fun browseRoot(json: String): JSONObject {
        val root = try { JSONObject(json) } catch (e: Exception) { throw java.io.IOException("YouTube returned an unreadable response") }
        root.optJSONObject("error")?.let { er ->
            val msg = er.optString("message").ifEmpty { er.optString("status") }
            throw java.io.IOException("YouTube browse failed" + if (msg.isNotEmpty()) ": $msg" else "") }
        val status = root.optJSONObject("playabilityStatus")?.optString("status") ?: ""
        if (status.isNotEmpty() && status != "OK") throw java.io.IOException("YouTube browse failed: $status")
        val recognized = root.has("responseContext") || root.has("contents") || root.has("onResponseReceivedActions")
            || root.has("continuationContents") || root.has("header") || root.has("engagementPanel")
        if (!recognized) throw java.io.IOException("YouTube returned an unrecognized response")
        return root
    }
    private fun findContinuation(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("continuationCommand")?.optString("token")?.takeIf { it.isNotBlank() }?.let { return it }
                node.optJSONObject("nextContinuationData")?.optString("continuation")?.takeIf { it.isNotBlank() }?.let { return it }
                node.optString("continuation").takeIf { node.has("continuationCommand") || node.has("nextContinuationData") }?.let { if (it.isNotBlank()) return it }
                val keys = node.keys(); while (keys.hasNext()) { findContinuation(node.opt(keys.next()))?.let { return it } }
            }
            is org.json.JSONArray -> for (i in 0 until node.length()) { findContinuation(node.opt(i))?.let { return it } }
        }
        return null
    }
    // Channel id from ANY byline run (not only the first: badges and
    // separators can precede it), plus a direct channelId field when present.
    private fun bylineChannel(vr: JSONObject): Pair<String, String> {
        var channelId = vr.optString("channelId")
        var name = ""
        for (key in listOf("shortBylineText", "longBylineText", "owner")) {
            val byline = vr.optJSONObject(key) ?: continue
            if (name.isEmpty()) name = runsText(byline)
            val runs = byline.optJSONArray("runs") ?: continue
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val id = run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                if (id.startsWith("UC")) { channelId = id; name = name.ifEmpty { run.optString("text") }; break }
            }
            if (channelId.startsWith("UC")) break
        }
        return channelId to name
    }
    private fun tileVideo(tile: JSONObject): Triple<String, String, String>? {
        // TV home tiles: contentId is the video id, metadata carries title/author.
        if (tile.optString("contentType") != "TILE_CONTENT_TYPE_VIDEO") return null
        val videoId = tile.optString("contentId"); if (!YouTubeAccountSync.isVideoId(videoId)) return null
        val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer") ?: return null
        val title = meta.optJSONObject("title")?.optString("simpleText")?.trim().orEmpty()
        if (title.isEmpty()) return null
        var author = ""
        val lines = meta.optJSONArray("lines")
        val items = lines?.optJSONObject(0)?.optJSONObject("lineRenderer")?.optJSONArray("items")
        val textObj = items?.optJSONObject(0)?.optJSONObject("lineItemRenderer")?.optJSONObject("text")
        if (textObj != null) author = textObj.optString("simpleText").ifEmpty { runsText(textObj) }
        return Triple(videoId, title, author.trim())
    }
    // Walk the browse JSON collecting video renderers (home + shelves) and
    // TV tiles. Videos whose byline carries no channel id are counted in
    // missingChannelIds, never silently dropped from that count.
    fun parseBrowseDetailed(json: String, nowMs: Long): ParsedPage {
        val root = browseRoot(json)
        val out = mutableListOf<VideoResult>(); val seen = mutableSetOf<String>(); var missing = 0
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    val tile = node.optJSONObject("tileRenderer")
                    val tiled = tile?.let { tileVideo(it) }
                    if (tiled != null && seen.add(tiled.first)) {
                        out += VideoResult(tiled.second, "https://www.youtube.com/watch?v=${tiled.first}", "YouTube", tiled.third, 0, 0, 0, "")
                        missing++
                    }
                    val vr = node.optJSONObject("videoRenderer") ?: node.optJSONObject("compactVideoRenderer")
                        ?: node.optJSONObject("gridVideoRenderer")
                    if (vr != null) {
                        val videoId = vr.optString("videoId")
                        if (YouTubeAccountSync.isVideoId(videoId) && seen.add(videoId)) {
                            val (channelId, channelName) = bylineChannel(vr)
                            val published = YouTubeAccountSync.parseRelativePublishedMs(runsText(vr.optJSONObject("publishedTimeText")), nowMs) ?: 0L
                            val duration = YouTubeAccountSync.parseDurationSec(runsText(vr.optJSONObject("lengthText")))
                            val views = YouTubeAccountSync.parseViewCount(runsText(vr.optJSONObject("viewCountText")))
                            if (!channelId.startsWith("UC")) missing++
                            out += VideoResult(runsText(vr.optJSONObject("title")).ifEmpty { videoId },
                                "https://www.youtube.com/watch?v=$videoId", "YouTube", channelName, duration, views, published,
                                if (channelId.startsWith("UC")) "https://www.youtube.com/channel/$channelId" else "")
                        }
                    }
                    val keys = node.keys(); while (keys.hasNext()) walk(node.opt(keys.next()))
                }
                is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(root)
        return ParsedPage(out, missing, findContinuation(root))
    }
    fun parseBrowse(json: String): List<VideoResult> = parseBrowseDetailed(json, System.currentTimeMillis()).videos
    // FEchannels page: TV channel tiles (tileRenderer, as on desktop) and
    // plain channel renderers, deduplicated by channel id.
    fun parseChannelsPage(json: String): ParsedPage {
        val root = browseRoot(json)
        val found = LinkedHashMap<String, String>()
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    val tile = node.optJSONObject("tileRenderer")
                    if (tile != null && tile.optString("contentType") == "TILE_CONTENT_TYPE_CHANNEL") {
                        val cid = tile.optString("contentId")
                        val title = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
                            ?.optJSONObject("title")?.optString("simpleText")?.trim().orEmpty()
                        if (YouTubeAccountSync.isChannelId(cid)) found.putIfAbsent(cid, title.ifEmpty { cid })
                    }
                    val cr = node.optJSONObject("channelRenderer")
                    if (cr != null) {
                        val cid = cr.optString("channelId")
                        if (YouTubeAccountSync.isChannelId(cid)) {
                            val title = runsText(cr.optJSONObject("title"))
                            found.putIfAbsent(cid, title.ifEmpty { cid })
                        }
                    }
                    val keys = node.keys(); while (keys.hasNext()) walk(node.opt(keys.next()))
                }
                is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(root)
        return ParsedPage(nextContinuation = findContinuation(root),
            channels = found.entries.map { ChannelInfo(it.key, it.value) })
    }

    // Streamed bounded body read (cap stops the download, not just the parse).
    private fun boundedText(body: okhttp3.ResponseBody?, maxBytes: Int, url: String): String {
        val stream = body?.byteStream() ?: return ""
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
        while (true) { val n = stream.read(buf); if (n < 0) break; total += n
            if (total > maxBytes) throw java.io.IOException("Response too large for $url"); out.write(buf, 0, n) }
        return out.toString("UTF-8")
    }
    private fun get(url: String, ua: String): String {
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); return boundedText(r.body, 4_000_000, url) } }
    private fun postForm(url: String, fields: Map<String, String>): String {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        http.newCall(Request.Builder().url(url).post(form).build()).execute().use { r ->
            val text = boundedText(r.body, 4_000_000, url)
            // The token endpoint answers 4xx while pending; the body still
            // carries the machine-readable error, so return it for parsing
            // unless it is not JSON at all.
            if (!r.isSuccessful && !text.trimStart().startsWith("{")) throw java.io.IOException("HTTP ${r.code} for $url")
            return text } }
}
