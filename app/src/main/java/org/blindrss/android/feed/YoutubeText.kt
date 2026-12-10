package org.blindrss.android.feed
import org.json.JSONArray
import org.json.JSONObject

// YouTube articles as full text, mirroring desktop core/youtube_fulltext.py:
// description, chapters, transcript and threaded comments, all from yt-dlp's
// info JSON (never by scraping the watch page). Parsing here is pure;
// fetching lives in Ytdl + Repository.
object YoutubeText {
    private val HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be", "www.youtu.be")

    fun videoId(url: String): String {
        val u = try { java.net.URI(url.trim()) } catch (_: Exception) { return "" }
        val host = (u.host ?: "").lowercase()
        if (host !in HOSTS) return ""
        val path = u.path ?: ""
        val candidate = when {
            host.endsWith("youtu.be") -> path.trim('/').split("/").firstOrNull() ?: ""
            path == "/watch" -> (u.query ?: "").split("&").firstOrNull { it.startsWith("v=") }?.removePrefix("v=") ?: ""
            else -> Regex("^/(?:shorts|embed|live)/([^/?#]+)").find(path)?.groupValues?.get(1) ?: ""
        }
        return candidate.takeIf { Regex("[A-Za-z0-9_-]{6,20}").matches(it) } ?: ""
    }
    fun isVideoUrl(url: String) = videoId(url).isNotEmpty()

    // One caption track to try, best first. [ext] is json3/vtt/other; fetching
    // tries candidates in order until one yields non-empty lines.
    data class SubtitleCandidate(val lang: String, val url: String, val ext: String, val manual: Boolean)

    private val zhScriptForRegion = mapOf("zh-tw" to "zh-hant", "zh-hk" to "zh-hant", "zh-mo" to "zh-hant", "zh-cn" to "zh-hans", "zh-sg" to "zh-hans")

    // 0 same tag, 1 same script (zh), 2 bare base language, 3 another variant
    // of the base language; null when unrelated. Port of desktop
    // _language_match. "-orig" names the spoken-language track.
    fun languageMatch(code: String, wanted: String): Int? {
        val c = code.lowercase().replace('_', '-').removeSuffix("-orig")
        val w = wanted.lowercase().replace('_', '-')
        if (c.isEmpty() || w.isEmpty()) return null
        if (c == w) return 0
        if (zhScriptForRegion[w] == c) return 1
        val base = w.substringBefore('-')
        if (c == base) return 2
        return if (c.substringBefore('-') == base) 3 else null
    }

    private fun trackTranslation(url: String): String = try {
        java.net.URI(url).query.orEmpty().split("&").firstOrNull { it.startsWith("tlang=") }
            ?.removePrefix("tlang=")?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""
    } catch (_: Exception) { "" }

    // Caption URLs come from remote JSON: https on a Google video/YouTube host
    // only, and never with the user's site cookies (see Repository).
    fun captionUrlAllowed(url: String): Boolean {
        val u = try { java.net.URI(url.trim()) } catch (_: Exception) { return false }
        if (!u.scheme.equals("https", true)) return false
        val host = (u.host ?: "").lowercase()
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
            host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "google.com" || host.endsWith(".google.com") || host.endsWith(".ytimg.com")
    }

    // Ordered candidates, port of desktop _subtitle_candidates: untranslated
    // UI-language track, untranslated English, machine translation into the
    // UI language, the video's original language, then other tracks. Manual
    // beats automatic within each step. Translations into a language other
    // than the UI language are never offered. Formats prefer json3, then vtt.
    fun subtitleCandidates(infoJson: String, localeTag: String): List<SubtitleCandidate> {
        val info = try { JSONObject(infoJson) } catch (_: Exception) { return emptyList() }
        return subtitleCandidates(info, localeTag)
    }
    fun subtitleCandidates(info: JSONObject, localeTag: String): List<SubtitleCandidate> {
        val ui = localeTag.ifBlank { "en" }
        val auto = info.optJSONObject("automatic_captions")
        val original = auto?.keys()?.asSequence()?.firstOrNull { it.endsWith("-orig") }?.removeSuffix("-orig") ?: ""
        // rank: (group, matchScore), kind: 0 manual, 1 automatic
        data class Ranked(val group: Int, val score: Int, val kind: Int, val lang: String, val cand: SubtitleCandidate)
        val out = mutableListOf<Ranked>()
        for ((key, kind) in listOf("subtitles" to 0, "automatic_captions" to 1)) {
            val tracks = info.optJSONObject(key) ?: continue
            for (lang in tracks.keys().asSequence()) {
                val formats = tracks.optJSONArray(lang) ?: continue
                val usable = (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
                    .filter { it.optString("url").isNotEmpty() && !it.has("protocol") }
                    .sortedBy { when (it.optString("ext")) { "json3" -> 0; "vtt" -> 1; else -> 2 } }
                val best = usable.firstOrNull() ?: continue
                val url = best.optString("url"); val ext = best.optString("ext").ifEmpty { "json3" }
                val translation = trackTranslation(url)
                val (group, score) = when {
                    translation.isNotEmpty() -> {
                        val m = languageMatch(translation, ui) ?: continue
                        2 to m
                    }
                    else -> {
                        val uiMatch = languageMatch(lang, ui)
                        val enMatch = languageMatch(lang, "en")
                        when {
                            uiMatch != null -> 0 to uiMatch
                            enMatch != null -> 1 to enMatch
                            original.isNotEmpty() && languageMatch(lang, original) != null -> 3 to 0
                            else -> 4 to 0
                        }
                    }
                }
                out += Ranked(group, score, kind, lang, SubtitleCandidate(lang.removeSuffix("-orig"), url, ext, kind == 0))
            }
        }
        return out.sortedWith(compareBy<Ranked>({ it.group }, { it.score }, { it.kind }, { it.lang })).map { it.cand }
    }

    // First candidate URL (kept for compatibility). Prefer the explicit
    // ordered list; callers should try each candidate until one succeeds.
    fun subtitleUrl(infoJson: String, localeTag: String = "en"): String? =
        subtitleCandidates(infoJson, localeTag).firstOrNull()?.url

    private fun cleanCue(raw: String): String {
        val decoded = raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
        return decoded.replace(Regex("\\s+"), " ").trim().replace(Regex("^(?:>\\s*)+(?=\\S)"), "").trim()
    }

    // json3 caption events -> (startMs, text) lines with rolling-caption
    // overlap merged: when a cue repeats the tail of the previous line and
    // adds words, only the new words are appended (or the line extended).
    fun transcriptLines(json3: String): List<Pair<Long, String>> {
        val root = try { JSONObject(json3) } catch (_: Exception) { return emptyList() }
        val events = root.optJSONArray("events") ?: return emptyList()
        val out = mutableListOf<Pair<Long, String>>()
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val segs = ev.optJSONArray("segs") ?: continue
            val sb = StringBuilder()
            for (j in 0 until segs.length()) sb.append(segs.optJSONObject(j)?.optString("utf8") ?: "")
            val text = cleanCue(sb.toString().replace("\n", " "))
            if (text.isEmpty()) continue
            val last = out.lastOrNull()
            if (last != null && last.second == text) continue
            if (last != null && text == "[Music]" && last.second == "[Music]") continue
            if (last != null) {
                val merged = mergeRolling(last.second, text)
                if (merged != null) { out[out.lastIndex] = last.first to merged; continue }
            }
            out += ev.optLong("tStartMs", 0) to text
        }
        return out
    }

    // WebVTT cues -> (startMs, text), same cleaning/overlap rules as json3.
    fun transcriptLinesVtt(vtt: String): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        val cueRe = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{3})\\s+-->")
        for (block in vtt.split(Regex("\\r?\\n\\s*\\r?\\n"))) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val idx = lines.indexOfFirst { cueRe.containsMatchIn(it) }
            if (idx < 0) continue
            val m = cueRe.find(lines[idx]) ?: continue
            val start = ((m.groupValues[1].toLongOrNull() ?: 0L) * 3600 + (m.groupValues[2].toLongOrNull() ?: 0L) * 60 +
                (m.groupValues[3].toLongOrNull() ?: 0L)) * 1000 + (m.groupValues[4].toLongOrNull() ?: 0L)
            val text = cleanCue(lines.drop(idx + 1).joinToString(" ").replace(Regex("<[^>]+>"), ""))
            if (text.isEmpty()) continue
            val last = out.lastOrNull()
            if (last != null && last.second == text) continue
            val merged = last?.let { mergeRolling(it.second, text) }
            if (merged != null) { out[out.lastIndex] = last.first to merged; continue }
            out += start to text
        }
        return out
    }

    // Rolling auto captions: new cue extends the previous one. Returns the
    // merged text, or null when there is no word-level overlap to merge.
    private fun mergeRolling(prev: String, next: String): String? {
        if (next.startsWith(prev)) return next
        if (prev.endsWith(next)) return prev
        val p = prev.split(" "); val n = next.split(" ")
        var k = minOf(p.size, n.size)
        while (k > 0) {
            var ok = true
            for (i in 0 until k) if (p[p.size - k + i] != n[i]) { ok = false; break }
            if (ok) return (p + n.drop(k)).joinToString(" ")
            k--
        }
        return null
    }

    fun timestamp(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun paragraphs(text: String): String = text.split(Regex("\\n\\s*\\n|\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString("") { "<p>${esc(it)}</p>" }

    // Continuous readable transcript: cues joined into paragraphs that break
    // at sentence ends (or a length cap), without a timestamp before every
    // paragraph. Chapter timestamps stay available in the Chapters section.
    fun transcriptParagraphs(transcript: List<Pair<Long, String>>): List<String> {
        val out = mutableListOf<String>(); var cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { out += cur.toString().trim(); cur = StringBuilder() } }
        for ((_, line) in transcript) {
            val t = line.trim(); if (t.isEmpty()) continue
            if (cur.isNotEmpty() && cur.length + t.length > 600) flush()
            if (cur.isNotEmpty()) cur.append(" ")
            cur.append(t)
            if (t.endsWith(".") || t.endsWith("!") || t.endsWith("?") || t.endsWith("。") || t.endsWith("！") || t.endsWith("？")) flush()
        }
        flush()
        return out
    }

    // Structured YouTube chapters (startMs, title), sorted and deduped.
    // Shared by the reader HTML and the player chapter list.
    fun chapters(infoJson: String): List<Pair<Long, String>> {
        val info = try { JSONObject(infoJson) } catch (_: Exception) { return emptyList() }
        return chapters(info)
    }
    fun chapters(info: JSONObject): List<Pair<Long, String>> {
        val arr = info.optJSONArray("chapters") ?: return emptyList()
        val rows = mutableListOf<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val title = c.optString("title").trim().ifEmpty { "Chapter ${i + 1}" }
            val start = (c.optDouble("start_time", 0.0) * 1000).toLong().coerceAtLeast(0)
            rows += start to title
        }
        return normalizeChapterPairs(rows)
    }
    fun normalizeChapterPairs(rows: List<Pair<Long, String>>): List<Pair<Long, String>> {
        val sorted = rows.filter { it.first >= 0 }.sortedBy { it.first }.take(500)
        val out = mutableListOf<Pair<Long, String>>()
        for ((start, title) in sorted) {
            val last = out.lastOrNull()
            if (last != null && last.first == start) {
                if (last.second.isBlank() && title.isNotBlank()) out[out.lastIndex] = start to title
                continue
            }
            out += start to title
        }
        return out
    }

    // The reader document: description, chapters, transcript, threaded comments.
    fun buildHtml(infoJson: String, transcript: List<Pair<Long, String>>): String {
        val info = try { JSONObject(infoJson) } catch (_: Exception) { return "" }
        val sb = StringBuilder()
        val description = info.optString("description").trim()
        if (description.isNotEmpty()) sb.append("<h2>Description</h2>").append(paragraphs(description))
        val chapters = chapters(info)
        if (chapters.isNotEmpty()) {
            sb.append("<h2>Chapters</h2>")
            for ((start, title) in chapters) sb.append("<p>").append(timestamp(start)).append(" ").append(esc(title)).append("</p>")
        }
        if (transcript.isNotEmpty()) {
            sb.append("<h2>Transcript</h2>")
            for (p in transcriptParagraphs(transcript)) sb.append("<p>").append(esc(p)).append("</p>")
        }
        val comments = threadedComments(info.optJSONArray("comments"))
        if (comments.isNotEmpty()) {
            val total = info.optInt("comment_count", -1)
            sb.append("<h2>Top comments</h2>")
            if (total > comments.size) sb.append("<p>Showing ").append(comments.size)
                .append(" of ").append(total).append(" public comments; the source returned only ")
                .append(comments.size).append(".</p>")
            for (c in comments) {
                val label = if (c.depth > 0) "Reply by ${c.author}" else c.author
                sb.append("<p>").append(esc(label)).append(": ")
                sb.append(c.text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }
                    .joinToString(" ") { esc(it) }.ifEmpty { esc(c.text) }).append("</p>")
            }
        }
        return sb.toString()
    }

    data class Comment(val id: String, val parentId: String?, val author: String, val text: String,
                       val likes: Int, val pinned: Boolean, val depth: Int)

    // yt-dlp comment objects -> comments with ids/parents preserved and long
    // multi-paragraph text intact (whitespace only trimmed per line).
    fun parseComments(arr: JSONArray?): List<Comment> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Comment>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val raw = o.optString("text").ifEmpty { o.optString("html") }
            val text = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")
                .map { it.replace(Regex("[ \t]+"), " ").trim() }
                .joinToString("\n").replace(Regex("\\n{3,}"), "\n\n").trim()
            if (text.isEmpty()) continue
            val id = o.optString("id").ifEmpty { "index:$i" }
            val parentRaw = o.optString("parent")
            val parent = parentRaw.takeUnless { it.isBlank() || it == "root" || it == "None" }
            val depth = if (o.has("depth")) o.optInt("depth", 0) else if (parent == null) 0 else 1
            out += Comment(id, parent, o.optString("author").ifBlank { "Unknown" }, text,
                o.optInt("like_count", 0), o.optBoolean("is_pinned", false), depth.coerceAtLeast(0))
        }
        return out
    }

    // Replies directly under their parent (recursively). Roots: pinned first,
    // then most liked. Orphan replies (parent not fetched) become roots so
    // nothing fetched is hidden. Depth is the tree depth, capped at 5.
    fun threadedComments(arr: JSONArray?, limit: Int = 1000): List<Comment> {
        val all = parseComments(arr)
        if (all.isEmpty()) return emptyList()
        val byId = all.associateBy { it.id }
        val children = mutableMapOf<String, MutableList<Comment>>()
        val roots = mutableListOf<Comment>()
        for (c in all) {
            val p = c.parentId
            if (p != null && p in byId && p != c.id) children.getOrPut(p) { mutableListOf() } += c else roots += c
        }
        val rootOrder = compareByDescending<Comment> { it.pinned }.thenByDescending { it.likes }
        val childOrder = compareByDescending<Comment> { it.likes }
        val out = mutableListOf<Comment>(); val seen = mutableSetOf<String>()
        fun walk(c: Comment, depth: Int) {
            if (!seen.add(c.id) || out.size >= limit) return
            out += c.copy(depth = minOf(depth, 5))
            for (child in children[c.id].orEmpty().sortedWith(childOrder)) walk(child, depth + 1)
        }
        for (r in roots.sortedWith(rootOrder)) walk(r, 0)
        for (c in all) if (c.id !in seen) walk(c, minOf(c.depth, 5))
        return out
    }
    // Highest-liked first, pinned first if present; plain text only.
    // Kept for compatibility; threadedComments preferred (no truncation).
    fun topComments(arr: JSONArray?, limit: Int = 25): List<Pair<String, String>> =
        threadedComments(arr, limit).map { it.author to it.text }
}
