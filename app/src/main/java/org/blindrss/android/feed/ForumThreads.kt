package org.blindrss.android.feed

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Complete-thread reconstruction for Lemmy (v3 pagination and v4 cursors),
// Discourse (public topic JSON) and Google Help Community (embedded
// thread_view JSON), mirroring desktop core/article_extractor.py Lemmy
// handling and core/forum_sources.py. Parsing is pure apart from the
// caller's bounded fetch lambda, so tests drive it offline with fixtures.
// A candidate URL is only a route hint: each handler validates the payload
// shape (Lemmy post_view, Discourse post_stream, Google thread_view) and
// returns "" when the host is not really that forum, so Repository falls
// back to normal article extraction. Caps bound requests and rendered
// posts; hitting a cap adds an explicit truncation notice.
object ForumThreads {
    const val LEMMY_PAGE_SIZE = 50
    const val LEMMY_MAX_COMMENTS = 10000
    const val LEMMY_MAX_REQUESTS = 250
    const val DISCOURSE_MAX_POSTS = 10000
    const val DISCOURSE_BATCH = 100
    const val GOOGLE_MAX_POSTS = 10000

    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun escAttr(s: String): String = esc(s).replace("\"", "&quot;")
    private fun paras(text: String): String = text.split(Regex("\\n\\s*\\n|\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString("") { "<p>${esc(it)}</p>" }
    private fun oneLine(s: String): String = s.replace(Regex("\\s+"), " ").trim()

    // Remote post HTML (Discourse cooked, Google bodies) is cleaned with a
    // relaxed safelist instead of passed through: scripts, forms, event
    // handlers and unsafe URL schemes are removed, formatting and safe links stay.
    fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return try { org.jsoup.Jsoup.clean(raw, "", org.jsoup.safety.Safelist.relaxed()).trim() } catch (_: Exception) { "" }
    }
    private fun plainTextOfHtml(html: String): String = try {
        oneLine(org.jsoup.Jsoup.parseBodyFragment(html).text())
    } catch (_: Exception) { "" }

    private fun hostOf(url: String): String = try { (URI(url).host ?: "").lowercase() } catch (_: Exception) { "" }
    private fun validatedHttpUrl(raw: String, originHost: String): String {
        val v = raw.trim(); if (v.isEmpty()) return ""
        val u = try { URI(v) } catch (_: Exception) { return "" }
        val scheme = (u.scheme ?: "").lowercase(); if (scheme != "http" && scheme != "https") return ""
        if ((u.host ?: "").isBlank()) return ""
        return v
    }
    // Title for links opened by URL: first h1/h2 text of a rendered fragment.
    fun titleFromHtml(html: String): String {
        val m = Regex("<h[12][^>]*>(.*?)</h[12]>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html) ?: return ""
        val text = plainTextOfHtml(m.groupValues[1])
        return text.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
    }

    private fun idString(o: JSONObject, key: String): String {
        val v = o.opt(key) ?: return ""
        return if (v == JSONObject.NULL) "" else v.toString().trim()
    }

    // ---------- Lemmy (API v3 page numbers, API v4 page_cursor) ----------
    private fun lemmyAuthor(view: JSONObject, originHost: String): String {
        val creator = view.optJSONObject("creator") ?: return "[deleted]"
        val name = creator.optString("display_name").ifBlank { creator.optString("name") }.trim()
        if (name.isEmpty()) return "[deleted]"
        val actorHost = hostOf(creator.optString("actor_id").trim())
        return if (actorHost.isNotEmpty() && actorHost != originHost) "$name@$actorHost" else name
    }
    private fun lemmyTimeLabel(raw: String): String {
        val v = raw.trim(); if (v.isEmpty()) return ""
        // Lemmy timestamps are ISO-8601 UTC with or without trailing Z.
        val norm = if (v.endsWith("Z")) v else v + "Z"
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
        for (p in patterns) {
            try {
                val f = SimpleDateFormat(p, Locale.US); f.timeZone = TimeZone.getTimeZone("UTC"); f.isLenient = false
                return f.format(f.parse(norm) ?: continue) + " UTC"
            } catch (_: Exception) { continue }
        }
        return v
    }
    private fun lemmyPostBody(post: JSONObject): String {
        if (post.optBoolean("removed")) return "<p>[removed]</p>"
        if (post.optBoolean("deleted")) return "<p>[deleted]</p>"
        val sb = StringBuilder()
        val body = post.optString("body").trim()
        if (body.isNotEmpty()) sb.append(paras(body))
        val target = validatedHttpUrl(post.optString("url"), "")
        val apId = post.optString("ap_id").trim()
        if (target.isNotEmpty() && target != apId) sb.append("<p>Linked content: <a href=\"").append(escAttr(target)).append("\">").append(esc(target)).append("</a></p>")
        return if (sb.isEmpty()) "<p>[no text available]</p>" else sb.toString()
    }
    private fun lemmyCommentBody(comment: JSONObject): String {
        if (comment.optBoolean("removed")) return "<p>[removed]</p>"
        if (comment.optBoolean("deleted")) return "<p>[deleted]</p>"
        val text = comment.optString("content").trim()
        return if (text.isEmpty()) "<p>[no text available]</p>" else paras(text)
    }
    private fun lemmyDepth(path: String): Int {
        val parts = path.trim('.').split(".").filter { it.isNotEmpty() && it != "0" }
        return maxOf(0, parts.size - 1)
    }

    suspend fun lemmyHtmlExpanded(
        origin: String, postId: String, fetch: suspend (String) -> String,
        maxComments: Int = LEMMY_MAX_COMMENTS, maxRequests: Int = LEMMY_MAX_REQUESTS, pageSize: Int = LEMMY_PAGE_SIZE,
    ): String {
        val cleanOrigin = origin.trimEnd('/'); val originHost = hostOf(cleanOrigin)
        if (originHost.isBlank() || postId.isBlank()) return ""
        for (version in listOf(3, 4)) {
            val apiRoot = "$cleanOrigin/api/v$version"
            val postJson = try { fetch("$apiRoot/post?id=$postId") } catch (_: Exception) { continue }
            val postView = try { JSONObject(postJson).optJSONObject("post_view") } catch (_: Exception) { null } ?: continue
            val post = postView.optJSONObject("post") ?: continue
            val gotId = idString(post, "id"); if (gotId.isEmpty() || gotId != postId) continue
            val comments = mutableListOf<JSONObject>()
            val seen = HashSet<String>()
            var cursor = ""; var truncated = false; var pageOneOk = false
            var requests = 0
            while (requests < maxRequests) {
                val url = if (version >= 4) {
                    "$apiRoot/comment/list?post_id=$postId&sort=Old&max_depth=999&limit=$pageSize" + if (cursor.isNotEmpty()) "&page_cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}" else ""
                } else {
                    "$apiRoot/comment/list?post_id=$postId&sort=Old&max_depth=999&limit=$pageSize&page=${requests + 1}"
                }
                requests++
                val payload = try { JSONObject(fetch(url)) } catch (_: Exception) { null }
                if (payload == null) { if (pageOneOk) truncated = true; break }
                val pageComments = payload.optJSONArray("comments")
                if (pageComments == null) { if (pageOneOk) truncated = true; break }
                if (requests == 1) pageOneOk = true
                var newCount = 0
                for (i in 0 until pageComments.length()) {
                    val view = pageComments.optJSONObject(i) ?: continue
                    val c = view.optJSONObject("comment") ?: continue
                    val cid = idString(c, "id").ifBlank { c.optString("ap_id").trim() }
                    if (cid.isEmpty() || !seen.add(cid)) continue
                    comments += view; newCount++
                    if (comments.size >= maxComments) break
                }
                if (comments.size >= maxComments) { truncated = pageComments.length() >= pageSize; break }
                if (pageComments.length() == 0 || newCount == 0) break
                if (version >= 4) {
                    val next = payload.optString("next_page").trim()
                    if (next.isEmpty() || next == cursor) break
                    cursor = next
                    if (requests >= maxRequests) truncated = true
                } else {
                    if (pageComments.length() < pageSize) break
                    if (requests >= maxRequests) truncated = true
                }
            }
            // A first comments page that never parsed means this is not a
            // Lemmy API response for this post: try the next API version.
            if (!pageOneOk && comments.isEmpty()) continue
            if (comments.size >= maxComments && !truncated) truncated = requests >= maxRequests
            return renderLemmy(postView, comments, truncated, originHost)
        }
        return ""
    }
    private fun renderLemmy(postView: JSONObject, comments: List<JSONObject>, truncated: Boolean, originHost: String): String {
        val post = postView.optJSONObject("post") ?: return ""
        val sb = StringBuilder()
        val title = post.optString("name").trim()
        if (title.isNotEmpty()) sb.append("<h1>").append(esc(title)).append("</h1>")
        fun heading(idx: Int, role: String, author: String, whenText: String, depth: Int?) {
            val h = StringBuilder("#$idx $role by ${esc(author)}")
            if (whenText.isNotEmpty()) h.append(" — ").append(esc(whenText))
            if (depth != null) h.append(" — Reply level ").append(depth + 1)
            sb.append("<h2>").append(h).append("</h2>")
        }
        heading(1, "Posted", lemmyAuthor(postView, originHost), lemmyTimeLabel(post.optString("published")), null)
        sb.append(lemmyPostBody(post))
        // Path order is thread order regardless of the page a comment came on.
        val sorted = comments.sortedWith { x, y ->
            val a = (x.optJSONObject("comment")?.optString("path", "0") ?: "0").split(".").map { it.toIntOrNull() ?: 0 }
            val b = (y.optJSONObject("comment")?.optString("path", "0") ?: "0").split(".").map { it.toIntOrNull() ?: 0 }
            var r = 0; for (i in 0 until minOf(a.size, b.size)) { if (a[i] != b[i]) { r = a[i] - b[i]; break } }
            if (r != 0) r else a.size - b.size
        }
        var idx = 1
        for (view in sorted) {
            val c = view.optJSONObject("comment") ?: continue
            idx++
            heading(idx, "Comment", lemmyAuthor(view, originHost), lemmyTimeLabel(c.optString("published")), lemmyDepth(c.optString("path", "0")))
            sb.append(lemmyCommentBody(c))
        }
        if (truncated) sb.append("<p>Comments truncated: showing the first ").append(sorted.size).append(" comments.</p>")
        return sb.toString()
    }

    // ---------- Discourse (public topic JSON) ----------
    suspend fun discourseHtmlExpanded(
        origin: String, topicId: String, fetch: suspend (String) -> String,
        maxPosts: Int = DISCOURSE_MAX_POSTS, maxFollowUps: Int = 100, batchSize: Int = DISCOURSE_BATCH,
    ): String {
        val cleanOrigin = origin.trimEnd('/'); if (hostOf(cleanOrigin).isBlank() || topicId.isBlank()) return ""
        val firstJson = try { fetch("$cleanOrigin/t/$topicId.json?print=true") } catch (_: Exception) { return "" }
        val payload = try { JSONObject(firstJson) } catch (_: Exception) { return "" }
        return discourseHtmlFromPayload(payload, cleanOrigin, topicId, fetch, maxPosts, maxFollowUps, batchSize)
    }
    // Single-payload entry (tests, ForumText.buildHtml): renders what the
    // first topic response already contains.
    fun discourseHtml(firstJson: String, origin: String, topicId: String): String {
        val payload = try { JSONObject(firstJson) } catch (_: Exception) { return "" }
        val stream = payload.optJSONObject("post_stream") ?: return ""
        val posts = stream.optJSONArray("posts") ?: return ""
        val byId = LinkedHashMap<String, JSONObject>()
        for (i in 0 until posts.length()) { val p = posts.optJSONObject(i) ?: continue; val id = idString(p, "id"); if (id.isNotEmpty()) byId[id] = p }
        // This entry has no fetch to complete the thread with: a stream
        // listing ids the payload does not carry is a partial thread and
        // must say so, like the expanded path below.
        var truncated = false
        val streamArr = stream.optJSONArray("stream")
        if (streamArr != null) for (i in 0 until streamArr.length()) {
            val v = streamArr.opt(i)?.toString()?.trim() ?: ""
            if (v.isNotEmpty() && v.all { it.isDigit() } && v !in byId) { truncated = true; break }
        }
        return renderDiscourse(payload.optString("title").trim(), byId.values.sortedBy { it.optInt("post_number", 0) }, truncated)
    }
    private suspend fun discourseHtmlFromPayload(
        payload: JSONObject, origin: String, topicId: String, fetch: suspend (String) -> String,
        maxPosts: Int, maxFollowUps: Int, batchSize: Int,
    ): String {
        val stream = payload.optJSONObject("post_stream") ?: return ""
        val firstPosts = stream.optJSONArray("posts") ?: return ""
        val byId = LinkedHashMap<String, JSONObject>()
        for (i in 0 until firstPosts.length()) { val p = firstPosts.optJSONObject(i) ?: continue; val id = idString(p, "id"); if (id.isNotEmpty()) byId[id] = p }
        val streamIds = mutableListOf<String>()
        val streamArr = stream.optJSONArray("stream")
        if (streamArr != null) for (i in 0 until streamArr.length()) {
            val v = streamArr.opt(i)?.toString()?.trim() ?: ""
            if (v.isNotEmpty() && v.all { it.isDigit() }) streamIds += v
        }
        val wanted = streamIds.filter { it !in byId }.take(maxPosts)
        var truncated = streamIds.size > maxPosts
        var followUps = 0
        var offset = 0
        while (offset < wanted.size && byId.size < maxPosts) {
            if (followUps >= maxFollowUps) { truncated = true; break }
            val batch = wanted.subList(offset, minOf(wanted.size, offset + batchSize))
            offset += batch.size; followUps++
            val qs = batch.joinToString("&") { "post_ids[]=$it" }
            val pageJson = try { fetch("$origin/t/$topicId/posts.json?$qs") } catch (_: Exception) { truncated = true; break }
            val page = try { JSONObject(pageJson) } catch (_: Exception) { truncated = true; break }
            val pagePosts = page.optJSONObject("post_stream")?.optJSONArray("posts") ?: page.optJSONArray("posts")
            if (pagePosts == null) { truncated = true; break }
            for (i in 0 until pagePosts.length()) {
                val p = pagePosts.optJSONObject(i) ?: continue; val id = idString(p, "id")
                if (id.isNotEmpty() && id !in byId && byId.size < maxPosts) byId[id] = p
            }
            if (byId.size >= maxPosts) { truncated = true; break }
        }
        if (offset < wanted.size) truncated = true
        // A batch the server answered only in part leaves wanted ids
        // unfetched with offset already past them: still a partial thread.
        if (wanted.any { it !in byId }) truncated = true
        val ordered = byId.values.sortedBy { it.optInt("post_number", 0) }.take(maxPosts)
        return renderDiscourse(payload.optString("title").trim().ifBlank { "Discourse topic" }, ordered, truncated)
    }
    private fun renderDiscourse(title: String, posts: List<JSONObject>, truncated: Boolean): String {
        val sb = StringBuilder()
        if (title.isNotEmpty()) sb.append("<h1>").append(esc(title)).append("</h1>")
        var sections = 0
        posts.forEachIndexed { index, post ->
            // Discourse post_type (Post.types: regular 1, moderator_action
            // 2, small_action 3, whisper 4): only regular posts are public
            // thread content. Whispers are staff-only and small/moderator
            // actions are notices, not posts; the public rendering the
            // desktop editions mirror never shows them as ordinary posts,
            // so drop them outright (no heading, no body) if a payload
            // exposes them. A missing post_type is a regular post (the
            // desktop fixtures omit the field).
            if (post.has("post_type") && !post.isNull("post_type") && post.optInt("post_type", 1) != 1) return@forEachIndexed
            val number = post.optInt("post_number", 0).takeIf { it > 0 } ?: (index + 1)
            val deleted = post.optString("deleted_at").trim().isNotEmpty()
            // A hidden post (flagged, awaiting review) keeps its place in
            // the thread but its body is not public: render the same kind
            // of placeholder as a deleted post instead of the cooked body.
            val hidden = post.optBoolean("hidden")
            val body = if (deleted) "<p>[deleted]</p>" else if (hidden) "<p>[hidden]</p>" else cleanHtml(post.optString("cooked"))
            if (!deleted && !hidden && plainTextOfHtml(body).isEmpty()) return@forEachIndexed
            val username = post.optString("username").trim()
            val author = post.optString("name").trim().ifBlank { if (username.isNotEmpty()) "@$username" else "Unknown author" }
            val role = if (sections == 0) "Posted" else "Message"
            val h = StringBuilder("#$number $role by ${esc(author)}")
            val created = post.optString("created_at").trim()
            if (created.isNotEmpty()) h.append(" — ").append(esc(created))
            val replyTo = post.optInt("reply_to_post_number", 0)
            if (replyTo > 0) h.append(" — Reply to #").append(replyTo)
            sb.append("<h2>").append(h).append("</h2>").append(if (body.isEmpty()) "<p>[no text available]</p>" else body)
            sections++
        }
        if (sections == 0) return ""
        if (truncated) sb.append("<p>Thread truncated: showing the first ").append(sections).append(" posts.</p>")
        return sb.toString()
    }

    // ---------- Google Help Community (support.google.com) ----------
    // The page embeds the complete conversation as a JavaScript string
    // literal holding JSON: var thread_view='<json>'; Ported from desktop
    // forum_sources._decode_thread_view / google_support_thread_document:
    // data[1] is the topic (id+time at [0], title [8], body HTML [12]),
    // data[3][0][0] the topic author, data[39][0] reply wrappers whose
    // [0] is the post array (id+time at [0], body [3]) and [2][0][0] author.
    private val threadViewRe = Regex("""\bvar\s+thread_view='((?:\\.|[^'])*)';""", setOf(RegexOption.DOT_MATCHES_ALL))
    fun decodeJsString(s: String): String {
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) { sb.append(c); i++; continue }
            when (val n = s[i + 1]) {
                'n' -> { sb.append('\n'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'b' -> { sb.append('\b'); i += 2 }
                'f' -> { sb.append('\u000C'); i += 2 }
                'v' -> { sb.append('\u000B'); i += 2 }
                '0' -> { sb.append('\u0000'); i += 2 }
                'x' -> {
                    val hex = s.substring(i + 2, minOf(s.length, i + 4))
                    val v = hex.toIntOrNull(16)
                    if (v != null && hex.length == 2) { sb.append(v.toChar()); i += 4 } else { sb.append('x'); i += 2 }
                }
                'u' -> {
                    if (i + 2 < s.length && s[i + 2] == '{') {
                        val end = s.indexOf('}', i + 3)
                        val v = if (end > i + 3) s.substring(i + 3, end).toIntOrNull(16) else null
                        if (v != null) { sb.appendCodePoint(v); i = end + 1 } else { sb.append('u'); i += 2 }
                    } else {
                        val hex = s.substring(i + 2, minOf(s.length, i + 6))
                        val v = hex.toIntOrNull(16)
                        if (v != null && hex.length == 4) { sb.append(v.toChar()); i += 6 } else { sb.append('u'); i += 2 }
                    }
                }
                else -> { sb.append(n); i += 2 }
            }
        }
        return sb.toString()
    }
    private fun nestedArr(a: JSONArray?, vararg idx: Int): JSONArray? {
        var cur: JSONArray? = a
        for (i in idx) { cur = cur?.optJSONArray(i) ?: return null }
        return cur
    }
    private fun nestedStr(a: JSONArray?, vararg idx: Int): String {
        var cur: Any? = a
        for (i in idx) { cur = (cur as? JSONArray)?.opt(i) ?: return "" }
        if (cur == null || cur == JSONObject.NULL) return ""
        return cur.toString().trim()
    }
    private fun timestampLabel(value: Any?): String {
        var number = (value as? Number)?.toDouble() ?: value?.toString()?.toDoubleOrNull() ?: return ""
        if (number > 10_000_000_000_000.0) number /= 1_000_000.0
        else if (number > 10_000_000_000.0) number /= 1000.0
        if (number <= 0) return ""
        return try {
            val f = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US); f.timeZone = TimeZone.getTimeZone("UTC")
            f.format(Date((number * 1000).toLong()))
        } catch (_: Exception) { "" }
    }
    fun googleSupportHtml(pageHtml: String, maxPosts: Int = GOOGLE_MAX_POSTS): String {
        if (pageHtml.isBlank() || pageHtml.length > 8_000_000) return ""
        val encoded = threadViewRe.find(pageHtml)?.groupValues?.getOrNull(1) ?: return ""
        val data = try { JSONArray(decodeJsString(encoded)) } catch (_: Exception) { return "" }
        val topic = data.optJSONArray(1) ?: return ""
        val title = nestedStr(topic, 8).ifBlank { "Google Support thread" }
        val author = nestedStr(data, 3, 0, 0).ifBlank { "Unknown author" }
        val sb = StringBuilder()
        sb.append("<h1>").append(esc(title)).append("</h1>")
        fun section(number: Int, authorName: String, whenText: String, bodyHtml: String): Boolean {
            val body = cleanHtml(bodyHtml)
            if (plainTextOfHtml(body).isEmpty() && plainTextOfHtml(bodyHtml).isEmpty()) return false
            val role = if (number == 1) "Posted" else "Message"
            val h = StringBuilder("#$number $role by ${esc(authorName)}")
            if (whenText.isNotEmpty()) h.append(" — ").append(esc(whenText))
            sb.append("<h2>").append(h).append("</h2>")
            sb.append(if (body.isEmpty()) paras(bodyHtml) else body)
            return true
        }
        val topicTime = nestedArr(topic, 0)?.opt(1)
        var count = 0
        if (section(1, author, timestampLabel(topicTime), topic.optString(12))) count++
        val replies = nestedArr(data, 39, 0)
        if (replies != null) {
            for (i in 0 until replies.length()) {
                if (count >= maxPosts) break
                val wrapper = replies.optJSONArray(i) ?: continue
                val post = wrapper.optJSONArray(0) ?: continue
                val body = post.optString(3)
                if (body.isBlank()) continue
                val replyAuthor = nestedStr(wrapper, 2, 0, 0).ifBlank { "Unknown author" }
                val next = count + 1
                if (section(next, replyAuthor, timestampLabel(post.optJSONArray(0)?.opt(1)), body)) count = next
            }
        }
        if (count == 0) return ""
        if (count >= maxPosts) sb.append("<p>Thread truncated: showing the first ").append(count).append(" posts.</p>")
        return sb.toString()
    }
    suspend fun googleSupportHtmlExpanded(pageUrl: String, fetch: suspend (String) -> String): String {
        val page = try { fetch(pageUrl) } catch (_: Exception) { return "" }
        return googleSupportHtml(page)
    }
}
