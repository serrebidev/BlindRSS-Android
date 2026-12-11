package org.blindrss.android.feed
import org.json.JSONArray
import org.json.JSONObject

// Forum threads read as one whole article, mirroring desktop forum_sources.py:
// the original post followed by the discussion, in thread order. Reddit via
// its public .json, Lemmy via its v3 API, Groups.io and Google Groups via
// their public pages (the desktop's HTML path; its optional Groups.io API-key
// path covers member-only archives and has no Android account setting).
// Parsing is pure; Repository fetches.
object ForumText {
    enum class Kind { REDDIT, LEMMY, GROUPS_IO, GOOGLE_GROUPS, DISCOURSE, GOOGLE_SUPPORT }
    // origin/entityId carry the validated instance origin (scheme://host:port)
    // and the post/topic/thread id for the expanded fetch-lambda routes in
    // ForumThreads (Lemmy, Discourse, Google Help); jsonUrl/commentsUrl stay
    // for the legacy single-fetch routes and existing callers/tests.
    data class Target(val kind: Kind, val jsonUrl: String, val commentsUrl: String? = null, val origin: String = "", val entityId: String = "")

    private const val MAX_COMMENTS = 100
    private const val MAX_EXPANDED_COMMENTS = 10000
    private const val MAX_FOLLOWUP_REQUESTS = 100

    fun targetFor(articleUrl: String, feedUrl: String): Target? {
        val u = try { java.net.URI(articleUrl.trim()) } catch (_: Exception) { return null }
        val host = (u.host ?: "").lowercase()
        val path = u.path ?: ""
        if (host == "reddit.com" || host.endsWith(".reddit.com")) {
            val m = Regex("^/r/([\\w]+)/comments/([\\w]+)").find(path) ?: return null
            return Target(Kind.REDDIT, "https://www.reddit.com/r/${m.groupValues[1]}/comments/${m.groupValues[2]}.json?raw_json=1&limit=500")
        }
        if (GoogleGroups.isThreadUrl(articleUrl)) return Target(Kind.GOOGLE_GROUPS, articleUrl)
        if (GroupsIo.isThreadUrl(articleUrl)) return Target(Kind.GROUPS_IO, articleUrl)
        // Lemmy post pages are /post/<id> on any instance (links cross
        // instances, and a link may be opened by URL with no feed at all).
        // The strict numeric route is only a candidate (desktop parity):
        // ForumThreads confirms a real Lemmy API post_view before rendering
        // and returns "" otherwise, so blog /post/123 pages fail closed to
        // article extraction. feedUrl is kept for signature compatibility.
        val scheme = (u.scheme ?: "").lowercase()
        fun originOf(): String? {
            if (scheme != "http" && scheme != "https") return null
            val auth = (u.authority ?: "").substringAfterLast("@")
            if (auth.isBlank() || host.isBlank()) return null
            return "$scheme://$auth"
        }
        val post = Regex("^/post/(\\d+)/?$").find(path)
        if (post != null) {
            val origin = originOf()
            if (origin != null) {
                val id = post.groupValues[1]
                return Target(Kind.LEMMY, "$origin/api/v3/post?id=$id", "$origin/api/v3/comment/list?post_id=$id&max_depth=8&limit=100&sort=Hot", origin, id)
            }
        }
        // Google Help Community threads: support.google.com/<product>/thread/<id>[/slug]
        if (host == "support.google.com") {
            val m = Regex("^/[A-Za-z0-9_-]+/thread/([0-9]+)(?:/[^/?#]+)?/?$", RegexOption.IGNORE_CASE).find(path)
            val origin = originOf()
            if (m != null && origin != null) return Target(Kind.GOOGLE_SUPPORT, articleUrl.trim(), null, origin, m.groupValues[1])
        }
        // Discourse topics: /t/<slug>/<id> or /t/<id>, optional post number.
        // Any host is a candidate; the topic JSON post_stream shape confirms
        // it in ForumThreads, exactly like the Lemmy candidate above.
        val topic = Regex("^/t/(?:[^/]+/)?([0-9]+)(?:/[0-9]+)?/?$", RegexOption.IGNORE_CASE).find(path)
        if (topic != null) {
            val origin = originOf()
            if (origin != null) {
                val id = topic.groupValues[1]
                return Target(Kind.DISCOURSE, "$origin/t/$id.json?print=true", null, origin, id)
            }
        }
        return null
    }

    fun buildHtml(payloads: List<String>, target: Target): String = when (target.kind) {
        Kind.REDDIT -> redditHtml(payloads.firstOrNull() ?: "")
        Kind.LEMMY -> lemmyHtml(payloads.getOrNull(0) ?: "", payloads.getOrNull(1) ?: "")
        Kind.GOOGLE_GROUPS -> GoogleGroups.threadHtml(payloads.firstOrNull() ?: "", target.jsonUrl)
        Kind.DISCOURSE -> ForumThreads.discourseHtml(payloads.firstOrNull() ?: "", target.origin, target.entityId)
        Kind.GOOGLE_SUPPORT -> ForumThreads.googleSupportHtml(payloads.firstOrNull() ?: "")
        // Payloads are the topic's pages, in order (Repository follows the
        // "next page" links); render them as one document.
        Kind.GROUPS_IO -> { val pages = payloads.map { GroupsIo.parseTopicPage(it, target.jsonUrl) }
            GroupsIo.renderDocument(pages.firstOrNull()?.title ?: "", pages) }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun paras(text: String): String = text.split(Regex("\\n\\s*\\n|\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString("") { "<p>${esc(it)}</p>" }

    // ---- Reddit ----
    data class Comment(val author: String, val body: String, val depth: Int)
    fun redditComments(listing: JSONObject, out: MutableList<Comment>) {
        val children = listing.optJSONObject("data")?.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            if (out.size >= MAX_COMMENTS) return
            val child = children.optJSONObject(i) ?: continue
            if (child.optString("kind") != "t1") continue
            val d = child.optJSONObject("data") ?: continue
            val body = d.optString("body").trim()
            if (body.isNotEmpty() && body != "[deleted]" && body != "[removed]")
                out += Comment(d.optString("author").ifBlank { "Unknown" }, body, d.optInt("depth", 0))
            d.optJSONObject("replies")?.let { redditComments(it, out) }
        }
    }
    private fun redditPostHtml(post: JSONObject, sb: StringBuilder) {
        val selftext = post.optString("selftext").trim()
        if (selftext.isNotEmpty()) sb.append("<h2>Post</h2>").append(paras(selftext))
        val linkUrl = post.optString("url").trim()
        if (selftext.isEmpty() && linkUrl.isNotEmpty() && !linkUrl.contains("reddit.com")) sb.append("<p>Link post: ").append(esc(linkUrl)).append("</p>")
    }
    private fun commentsHtml(comments: List<Comment>, sb: StringBuilder) {
        if (comments.isEmpty()) return
        sb.append("<h2>Comments</h2>")
        for (c in comments) {
            val who = if (c.depth > 0) "Reply by ${c.author}" else c.author
            sb.append("<p>").append(esc(who)).append(": ").append(esc(c.body.replace(Regex("\\s+"), " "))).append("</p>")
        }
    }
    // Whole-thread Reddit: the first listing drops most of a big thread into
    // "more" stubs. Expand them through morechildren (batches of 100) and
    // "continue this thread" links, caps 100 follow-up requests / 10000
    // comments. Deleted/removed placeholders stay visible here. Pure apart
    // from the caller's fetch lambda, so tests can drive it offline.
    suspend fun redditHtmlExpanded(firstJson: String, fetch: suspend (String) -> String): String {
        val arr = try { JSONArray(firstJson) } catch (_: Exception) { return "" }
        if (arr.length() < 1) return ""
        val post = arr.optJSONObject(0)?.optJSONObject("data")?.optJSONArray("children")?.optJSONObject(0)?.optJSONObject("data") ?: return ""
        val postId = post.optString("id").ifBlank { Regex("/comments/([\\w]+)").find(post.optString("permalink"))?.groupValues?.get(1) ?: "" }
        val sub = post.optString("subreddit").ifBlank { Regex("^/r/([\\w]+)").find(post.optString("permalink"))?.groupValues?.get(1) ?: "" }
        if (postId.isBlank()) return redditHtml(firstJson)
        val rootFull = "t3_$postId"
        data class Node(val id: String, val parentFull: String, val author: String, val body: String)
        val nodes = LinkedHashMap<String, Node>(); val kids = HashMap<String, MutableList<String>>(); val orphans = mutableListOf<String>()
        val seen = HashSet<String>(); val pending = mutableListOf<String>(); val pendingSet = HashSet<String>()
        val contQueue = mutableListOf<String>(); val contSeen = HashSet<String>()
        fun queueMore(d: JSONObject) {
            val childIds = d.optJSONArray("children")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            if (d.optString("id") == "_" || "_" in childIds) {
                val parent = d.optString("parent_id").removePrefix("t1_")
                if (parent.isNotBlank() && parent != postId && contSeen.add(parent)) contQueue += parent
                return
            }
            for (cid in childIds) if (cid.isNotBlank() && cid !in seen && pendingSet.add(cid)) pending += cid
        }
        fun addNested(id: String, parentFull: String, d: JSONObject) {
            if (!seen.add(id)) return
            val body = d.optString("body").trim(); if (body.isEmpty()) return
            nodes[id] = Node(id, parentFull, d.optString("author").ifBlank { "Unknown" }, body)
            kids.getOrPut(parentFull) { mutableListOf() } += id
        }
        fun visitNested(children: JSONArray, contextFull: String) {
            for (i in 0 until children.length()) {
                if (nodes.size >= MAX_EXPANDED_COMMENTS) return
                val child = children.optJSONObject(i) ?: continue
                val d = child.optJSONObject("data") ?: continue
                when (child.optString("kind")) {
                    "more" -> queueMore(d)
                    "t1" -> { val id = d.optString("id"); if (id.isBlank()) continue
                        addNested(id, d.optString("parent_id").ifBlank { contextFull }, d)
                        d.optJSONObject("replies")?.optJSONObject("data")?.optJSONArray("children")?.let { visitNested(it, "t1_$id") } }
                }
            }
        }
        // morechildren answers are flat: collect the batch first, register
        // every node, then attach in arrival order under each parent_id.
        fun collectFlat(things: JSONArray, flat: MutableList<Node>, contextFull: String) {
            for (i in 0 until things.length()) {
                val thing = things.optJSONObject(i) ?: continue
                val d = thing.optJSONObject("data") ?: continue
                when (thing.optString("kind")) {
                    "more" -> queueMore(d)
                    "t1" -> { val id = d.optString("id"); if (id.isBlank() || id in seen) continue
                        val body = d.optString("body").trim(); if (body.isEmpty()) continue
                        seen += id; flat += Node(id, d.optString("parent_id").ifBlank { contextFull }, d.optString("author").ifBlank { "Unknown" }, body)
                        d.optJSONObject("replies")?.optJSONObject("data")?.optJSONArray("children")?.let { collectFlat(it, flat, "t1_$id") } }
                }
            }
        }
        if (arr.length() > 1) arr.optJSONObject(1)?.optJSONObject("data")?.optJSONArray("children")?.let { visitNested(it, rootFull) }
        var requests = 0
        var truncated = false
        while (requests < MAX_FOLLOWUP_REQUESTS && nodes.size < MAX_EXPANDED_COMMENTS) {
            if (pending.isNotEmpty()) {
                val batch = pending.take(100).filter { it !in seen }; repeat(minOf(100, pending.size)) { pending.removeAt(0) }; batch.forEach { pendingSet.remove(it) }
                if (batch.isEmpty()) continue
                requests++
                val url = "https://www.reddit.com/api/morechildren.json?api_type=json&link_id=$rootFull&children=${batch.joinToString(",")}&limit_children=false&sort=confidence&raw_json=1"
                val resp = try { fetch(url) } catch (_: Exception) { truncated = true; break }
                val things = try { val o = JSONObject(resp); o.optJSONObject("data")?.optJSONArray("things") ?: o.optJSONObject("json")?.optJSONObject("data")?.optJSONArray("things") } catch (_: Exception) { null }
                if (things == null) { truncated = true; continue }
                val flat = mutableListOf<Node>(); collectFlat(things, flat, rootFull)
                for (n in flat) nodes[n.id] = n
                for (n in flat) { if (n.parentFull == rootFull || n.parentFull.removePrefix("t1_") in nodes) kids.getOrPut(n.parentFull) { mutableListOf() } += n.id else orphans += n.id }
            } else if (contQueue.isNotEmpty()) {
                val cid = contQueue.removeAt(0); requests++
                val url = "https://www.reddit.com/r/$sub/comments/$postId/_/$cid.json?raw_json=1&limit=500&depth=10&sort=confidence"
                val resp = try { fetch(url) } catch (_: Exception) { truncated = true; break }
                val thread = try { JSONArray(resp) } catch (_: Exception) { null }
                if (thread == null) truncated = true
                else if (thread.length() > 1) thread.optJSONObject(1)?.optJSONObject("data")?.optJSONArray("children")?.let { visitNested(it, rootFull) }
            } else break
        }
        // Request/comment caps stop the loop with expansion work queued.
        if (pending.isNotEmpty() || contQueue.isNotEmpty()) truncated = true
        val comments = mutableListOf<Comment>(); val rendered = HashSet<String>()
        fun render(parentFull: String, depth: Int) {
            for (id in kids[parentFull] ?: emptyList()) {
                if (comments.size >= MAX_EXPANDED_COMMENTS || !rendered.add(id)) continue
                val n = nodes[id] ?: continue
                comments += Comment(n.author, n.body, depth); render("t1_$id", depth + 1)
            }
        }
        render(rootFull, 0)
        for (id in orphans) { if (comments.size >= MAX_EXPANDED_COMMENTS) break
            if (rendered.add(id)) { val n = nodes[id] ?: continue; comments += Comment(n.author, n.body, 0); render("t1_$id", 1) } }
        val sb = StringBuilder(); redditPostHtml(post, sb); commentsHtml(comments, sb)
        if (truncated) sb.append("<p>Comments truncated: showing the first ").append(comments.size).append(" comments.</p>")
        return sb.toString()
    }
    fun redditHtml(json: String): String {
        val arr = try { JSONArray(json) } catch (_: Exception) { return "" }
        if (arr.length() < 1) return ""
        val post = arr.optJSONObject(0)?.optJSONObject("data")?.optJSONArray("children")?.optJSONObject(0)?.optJSONObject("data") ?: return ""
        val sb = StringBuilder()
        val selftext = post.optString("selftext").trim()
        if (selftext.isNotEmpty()) sb.append("<h2>Post</h2>").append(paras(selftext))
        val linkUrl = post.optString("url").trim()
        if (selftext.isEmpty() && linkUrl.isNotEmpty() && !linkUrl.contains("reddit.com")) sb.append("<p>Link post: ").append(esc(linkUrl)).append("</p>")
        val comments = mutableListOf<Comment>()
        if (arr.length() > 1) arr.optJSONObject(1)?.let { redditComments(it, comments) }
        if (comments.isNotEmpty()) {
            sb.append("<h2>Comments</h2>")
            for (c in comments) {
                val who = if (c.depth > 0) "Reply by ${c.author}" else c.author
                sb.append("<p>").append(esc(who)).append(": ").append(esc(c.body.replace(Regex("\\s+"), " "))).append("</p>")
            }
        }
        if (comments.size >= MAX_COMMENTS) sb.append("<p>Comments truncated: showing the first ").append(comments.size).append(" comments.</p>")
        return sb.toString()
    }

    // ---- Lemmy ----
    // Comment paths ("0.12.40") sort into thread order segment by segment.
    fun lemmyOrder(comments: List<Pair<String, Comment>>): List<Comment> =
        comments.sortedWith { x, y ->
            val a = x.first.split(".").map { it.toIntOrNull() ?: 0 }; val b = y.first.split(".").map { it.toIntOrNull() ?: 0 }
            var r = 0; for (i in 0 until minOf(a.size, b.size)) { if (a[i] != b[i]) { r = a[i] - b[i]; break } }
            if (r != 0) r else a.size - b.size
        }.map { it.second }
    private fun lemmyHostOf(url: String): String = try { (java.net.URI(url).host ?: "").lowercase() } catch (_: Exception) { "" }
    fun lemmyHtml(postJson: String, commentsJson: String): String {
        val postView = try { JSONObject(postJson).optJSONObject("post_view") } catch (_: Exception) { null } ?: return ""
        val post = postView.optJSONObject("post") ?: return ""
        val sb = StringBuilder()
        val postAuthor = postView.optJSONObject("creator")?.optString("name")?.trim().orEmpty()
        if (postAuthor.isNotEmpty()) sb.append("<p>Posted by ").append(esc(postAuthor)).append("</p>")
        val body = post.optString("body").trim()
        if (post.optBoolean("removed")) sb.append("<p>[removed]</p>")
        else if (post.optBoolean("deleted")) sb.append("<p>[deleted]</p>")
        else if (body.isNotEmpty()) sb.append("<h2>Post</h2>").append(paras(body))
        val comments = mutableListOf<Pair<String, Comment>>()
        // Fail closed: an unparseable comments payload yields "" so the
        // caller falls back instead of reading a post-only page as a thread.
        val arr = try { JSONObject(commentsJson).optJSONArray("comments") } catch (_: Exception) { null } ?: return ""
        val postHost = lemmyHostOf(post.optString("ap_id"))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val c = o.optJSONObject("comment") ?: continue
            val text = c.optString("content").trim()
            val shown = when { c.optBoolean("removed") -> "[removed]"; c.optBoolean("deleted") -> "[deleted]"; text.isEmpty() -> continue; else -> text }
            val path = c.optString("path", "0")
            val creator = o.optJSONObject("creator")
            val cname = creator?.optString("display_name")?.ifBlank { creator.optString("name") }?.trim().orEmpty()
            val actorHost = lemmyHostOf(creator?.optString("actor_id") ?: "")
            val author = when {
                cname.isEmpty() -> "[deleted]"
                actorHost.isNotEmpty() && postHost.isNotEmpty() && actorHost != postHost -> "$cname@$actorHost"
                else -> cname
            }
            comments += path to Comment(author, shown, path.split(".").size - 2)
        }
        val all = lemmyOrder(comments)
        val ordered = all.take(MAX_COMMENTS)
        if (ordered.isNotEmpty()) {
            sb.append("<h2>Comments</h2>")
            for (c in ordered) {
                val who = if (c.depth > 0) "Reply by ${c.author}" else c.author
                sb.append("<p>").append(esc(who)).append(": ").append(esc(c.body.replace(Regex("\\s+"), " "))).append("</p>")
            }
        }
        if (all.size > MAX_COMMENTS) sb.append("<p>Comments truncated: showing the first ").append(ordered.size).append(" comments.</p>")
        return sb.toString()
    }
}
