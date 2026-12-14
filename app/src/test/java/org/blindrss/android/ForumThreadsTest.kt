package org.blindrss.android

import kotlinx.coroutines.runBlocking
import org.blindrss.android.feed.ForumText
import org.blindrss.android.feed.ForumThreads
import org.blindrss.android.feed.GroupsIo
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Offline fixture tests for the expanded forum routes (issue #1): Lemmy
// v3/v4 pagination and cursors, Discourse topic JSON paging, and Google
// Help Community embedded thread_view JSON. The fake fetch records every
// URL and throws IOException for anything unmapped, so these also pin the
// request bounds. Device-only proof (real instances, TalkBack order in the
// reader) is listed in the slice report.
class ForumThreadsTest {

    private class FakeFetch(private val routes: List<Pair<String, String>>) {
        val requested = mutableListOf<String>()
        suspend fun fetch(url: String): String {
            requested += url
            for ((needle, body) in routes) if (url.contains(needle)) return body
            throw java.io.IOException("unexpected url $url")
        }
    }

    private fun lemmyPost(id: Int, author: String = "pam", actorHost: String = "lemmy.example") =
        """{"post_view":{"post":{"id":$id,"name":"A title","body":"Post body here.","ap_id":"https://$actorHost/post/$id","published":"2024-01-02T03:04:05"},"creator":{"name":"$author","actor_id":"https://$actorHost/u/$author"}}}"""

    private fun lemmyComment(id: Int, content: String, path: String, creator: String?, actor: String = "", deleted: Boolean = false) = run {
        val creatorJson = if (creator == null) "" else ""","creator":{"name":"$creator","actor_id":"$actor"}"""
        """{"comment":{"id":$id,"content":"$content","path":"$path","published":"2024-01-02T04:00:00"${if (deleted) ",\"deleted\":true" else ""}}$creatorJson}"""
    }

    // ---- Lemmy v3: page-number pagination, deleted parent keeps its place,
    // cross-instance author gains the @instance suffix, path order wins.
    @Test fun lemmyV3PaginationDeletedAndCrossInstance() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(11, "Child reply", "0.10.11", "cid", "https://other.example/u/cid")},${lemmyComment(10, "", "0.10", null, deleted = true)}]}"""
        val page2 = """{"comments":[${lemmyComment(12, "Second top", "0.12", "sam", "https://lemmy.example/u/sam")}]}"""
        val fake = FakeFetch(listOf("/api/v3/post" to lemmyPost(42), "page=1" to page1, "page=2" to page2))
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", fake::fetch, pageSize = 2)
        assertTrue(html.contains("<h1>A title</h1>"))
        assertTrue(html.contains("#1 Posted by pam"))
        assertTrue(html.contains("Post body here."))
        assertTrue(html.contains("[deleted]"))
        assertTrue(html.contains("cid@other.example"))
        assertTrue(html.indexOf("[deleted]") < html.indexOf("Child reply"))
        assertTrue(html.indexOf("Child reply") < html.indexOf("Second top"))
        assertTrue(html.contains("Reply level 2"))
        assertEquals(3, fake.requested.size) // post + 2 comment pages, short page stops
    }

    // ---- Lemmy v4: v3 unavailable, cursor pagination via next_page.
    @Test fun lemmyV4CursorWhenV3Missing() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(20, "First via cursor", "0.20", "amy", "https://lemmy.example/u/amy")}],"next_page":"abc"}"""
        val page2 = """{"comments":[${lemmyComment(21, "Second via cursor", "0.21", "ben", "https://lemmy.example/u/ben")}],"next_page":""}"""
        val fake = FakeFetch(listOf("/api/v4/post" to lemmyPost(7), "page_cursor=abc" to page2, "/api/v4/comment/list" to page1))
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "7", fake::fetch, pageSize = 1)
        assertTrue(html.contains("First via cursor"))
        assertTrue(html.contains("Second via cursor"))
        assertTrue(fake.requested.any { it.contains("page_cursor=abc") })
        assertFalse(html.contains("truncated"))
    }

    @Test fun lemmyUnrecognizedHostAndBadIdReturnEmpty() = runBlocking {
        val fake = FakeFetch(listOf("/api/" to "{}"))
        assertEquals("", ForumThreads.lemmyHtmlExpanded("https://blog.example", "123", fake::fetch))
        val wrongId = FakeFetch(listOf("/api/" to lemmyPost(99)))
        assertEquals("", ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", wrongId::fetch))
    }

    @Test fun lemmyCommentsParseFailureReturnsEmpty() = runBlocking {
        val fake = FakeFetch(listOf("/api/v3/post" to lemmyPost(42), "/api/" to lemmyPost(42)))
        // Post parses on both versions but comments are never JSON.
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", fetch = { url ->
            if (url.contains("/post?")) lemmyPost(42) else throw java.io.IOException("boom")
        })
        assertEquals("", html)
        assertTrue(fake.requested.isEmpty())
    }

    @Test fun lemmyCapAddsTruncationNotice() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(30, "One", "0.30", "amy", "https://lemmy.example/u/amy")},${lemmyComment(31, "Two", "0.31", "ben", "https://lemmy.example/u/ben")}]}"""
        val fake = FakeFetch(listOf("/api/v3/post" to lemmyPost(42), "page=1" to page1))
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", fake::fetch, maxComments = 2, pageSize = 2)
        assertTrue(html.contains("One"))
        assertTrue(html.contains("Comments truncated"))
        assertFalse(html.contains("#4 Comment"))
    }

    @Test fun lemmyRequestCapBoundsPagination() = runBlocking {
        val page = """{"comments":[${lemmyComment(40, "Paged", "0.40", "amy", "https://lemmy.example/u/amy")},${lemmyComment(41, "Paged two", "0.41", "ben", "https://lemmy.example/u/ben")}]}"""
        var calls = 0
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", maxRequests = 1, pageSize = 2, fetch = { url ->
            calls++; if (url.contains("/post?")) lemmyPost(42) else page
        })
        assertEquals(2, calls) // post + one comments request
        assertTrue(html.contains("Comments truncated"))
    }

    @Test fun lemmyLegacyHtmlKeepsDeletedAndFailsClosed() {
        val comments = """{"comments":[{"comment":{"content":"","path":"0.10","deleted":true},"creator":{"name":"gone"}},{"comment":{"content":"Kid","path":"0.10.11"},"creator":{"name":"cid","actor_id":"https://other.example/u/cid"}}]}"""
        val post = """{"post_view":{"post":{"id":1,"body":"Body","ap_id":"https://lemmy.example/post/1"},"creator":{"name":"pam"}}}"""
        val html = ForumText.lemmyHtml(post, comments)
        assertTrue(html.contains("Posted by pam"))
        assertTrue(html.contains("[deleted]"))
        assertTrue(html.contains("cid@other.example: Kid") || html.contains("Reply by cid@other.example: Kid"))
        assertEquals("", ForumText.lemmyHtml(post, "not json"))
    }

    // ---- Discourse: first page plus posts.json batches, post_number order,
    // deleted placeholder, @username fallback, cooked HTML sanitized.
    private fun discoursePost(id: Int, number: Int, cooked: String, name: String = "", username: String = "user$id", replyTo: Int = 0, deletedAt: String = "", postType: Int = 0, hidden: Boolean = false) =
        """{"id":$id,"post_number":$number,"username":"$username","name":"$name","cooked":"$cooked","created_at":"2024-01-02T03:04:05.000Z"${if (replyTo > 0) ",\"reply_to_post_number\":$replyTo" else ""}${if (deletedAt.isNotEmpty()) ",\"deleted_at\":\"$deletedAt\"" else ""}${if (postType > 0) ",\"post_type\":$postType" else ""}${if (hidden) ",\"hidden\":true" else ""}}"""

    @Test fun discourseMultiPageDeletedAndSanitized() = runBlocking {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>", name = "Amy A")
        val p2 = discoursePost(102, 2, "", deletedAt = "2024-01-03T00:00:00.000Z")
        val p3 = discoursePost(103, 3, "<p>Third <script>alert(1)</script>post</p>")
        val p4 = discoursePost(104, 4, "<p>Fourth</p>", username = "dan", replyTo = 2)
        val first = """{"title":"Topic title","post_stream":{"posts":[$p2,$p1],"stream":[101,102,103,104]}}"""
        val page3 = """{"post_stream":{"posts":[$p3]}}"""
        val page4 = """{"post_stream":{"posts":[$p4]}}"""
        val fake = FakeFetch(listOf("posts.json" to page3, "/t/55.json" to first))
        // posts.json must answer per requested id; route by id instead:
        val html = ForumThreads.discourseHtmlExpanded("https://forum.example", "55", batchSize = 1, fetch = { url ->
            fake.requested += url
            when {
                url.contains("post_ids[]=103") -> page3
                url.contains("post_ids[]=104") -> page4
                url.contains("/t/55.json") -> first
                else -> throw java.io.IOException("unexpected $url")
            }
        })
        assertTrue(html.contains("<h1>Topic title</h1>"))
        assertTrue(html.contains("#1 Posted by Amy A"))
        assertTrue(html.contains("[deleted]"))
        assertTrue(html.contains("#3 Message by @user103"))
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("Third"))
        assertTrue(html.contains("#4 Message by @dan"))
        assertTrue(html.contains("Reply to #2"))
        assertTrue(html.indexOf("Opening post") < html.indexOf("[deleted]"))
        assertTrue(html.indexOf("[deleted]") < html.indexOf("Third"))
        assertEquals(3, fake.requested.size) // topic + 2 single-post batches
    }

    @Test fun discourseUnrecognizedAndTruncation() = runBlocking {
        val empty = ForumThreads.discourseHtmlExpanded("https://example.com", "9", fetch = { "{}" })
        assertEquals("", empty)
        val p1 = discoursePost(201, 1, "<p>One</p>")
        val p2 = discoursePost(202, 2, "<p>Two</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1],"stream":[201,202,203]}}"""
        val html = ForumThreads.discourseHtmlExpanded("https://forum.example", "56", maxPosts = 2, fetch = { url ->
            if (url.contains("posts.json")) """{"post_stream":{"posts":[$p2]}}""" else first
        })
        assertTrue(html.contains("Two"))
        assertTrue(html.contains("Thread truncated"))
    }

    // ---- Discourse post_type / hidden (issue #6 residual): whispers
    // (post_type 4) and small actions (post_type 3) are not public posts
    // and are dropped outright; a hidden post keeps its place as a
    // [hidden] placeholder with its body withheld; post_type 1 and a
    // missing post_type render exactly as before.
    @Test fun discourseWhisperAndSmallActionPostsDropped() {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>", postType = 1)
        val p2 = discoursePost(102, 2, "<p>Staff only whisper body</p>", username = "mod", postType = 4)
        val p3 = discoursePost(103, 3, "<p>Topic closed action body</p>", username = "system", postType = 3)
        val p4 = discoursePost(104, 4, "<p>Ordinary reply</p>", postType = 1)
        val first = """{"title":"T","post_stream":{"posts":[$p1,$p2,$p3,$p4],"stream":[101,102,103,104]}}"""
        val html = ForumThreads.discourseHtml(first, "https://forum.example", "55")
        assertTrue(html.contains("Opening post"))
        assertTrue(html.contains("Ordinary reply"))
        assertFalse(html.contains("Staff only whisper body"))
        assertFalse(html.contains("Topic closed action body"))
        assertFalse(html.contains("#2 Message"))
        assertFalse(html.contains("#3 Message"))
        assertFalse(html.contains("@mod"))
        assertFalse(html.contains("truncated"))
    }

    @Test fun discourseHiddenPostMarkedAndBodyWithheld() {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>")
        val p2 = discoursePost(102, 2, "<p>Flagged body text</p>", hidden = true)
        val p3 = discoursePost(103, 3, "<p>After hidden</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1,$p2,$p3],"stream":[101,102,103]}}"""
        val html = ForumThreads.discourseHtml(first, "https://forum.example", "55")
        assertTrue(html.contains("#2 Message by @user102"))
        assertTrue(html.contains("[hidden]"))
        assertFalse(html.contains("Flagged body text"))
        assertTrue(html.indexOf("Opening post") < html.indexOf("[hidden]"))
        assertTrue(html.indexOf("[hidden]") < html.indexOf("After hidden"))
    }

    @Test fun discourseRegularAndMissingPostTypeUnaffected() {
        val p1 = discoursePost(101, 1, "<p>Typed opening</p>", postType = 1)
        val p2 = discoursePost(102, 2, "<p>Untyped reply</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1,$p2],"stream":[101,102]}}"""
        val html = ForumThreads.discourseHtml(first, "https://forum.example", "55")
        assertTrue(html.contains("#1 Posted by @user101"))
        assertTrue(html.contains("Typed opening"))
        assertTrue(html.contains("#2 Message by @user102"))
        assertTrue(html.contains("Untyped reply"))
        assertFalse(html.contains("[hidden]"))
        assertFalse(html.contains("truncated"))
    }

    @Test fun discourseExpandedBatchWhisperDroppedAndHiddenMarked() = runBlocking {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>")
        val p2 = discoursePost(102, 2, "<p>Batch whisper body</p>", username = "mod", postType = 4)
        val p3 = discoursePost(103, 3, "<p>Batch flagged body</p>", hidden = true)
        val first = """{"title":"T","post_stream":{"posts":[$p1],"stream":[101,102,103]}}"""
        val page = """{"post_stream":{"posts":[$p2,$p3]}}"""
        val fake = FakeFetch(listOf("posts.json" to page, "/t/59.json" to first))
        val html = ForumThreads.discourseHtmlExpanded("https://forum.example", "59", fake::fetch)
        assertTrue(html.contains("Opening post"))
        assertFalse(html.contains("Batch whisper body"))
        assertTrue(html.contains("[hidden]"))
        assertFalse(html.contains("Batch flagged body"))
        assertFalse(html.contains("truncated"))
        assertEquals(2, fake.requested.size) // topic + one batch
    }

    // ---- Single-payload Discourse entry: a stream listing posts the
    // payload does not carry is a partial thread and must say so (the
    // expanded path already notices mid-pagination failures).
    @Test fun discourseSinglePayloadMissingStreamPostsShowsTruncationNotice() {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1],"stream":[101,102,103]}}"""
        val html = ForumThreads.discourseHtml(first, "https://forum.example", "55")
        assertTrue(html.contains("Opening post"))
        assertTrue(html.contains("Thread truncated: showing the first 1 posts."))
    }

    // ---- Google Help Community: embedded thread_view JSON (JS string escapes).
    private fun googlePage(): String {
        val topicMeta = JSONArray(); topicMeta.put(999); topicMeta.put(1700000000L)
        val topic = JSONArray(); topic.put(0, topicMeta); topic.put(8, "Cannot sign in"); topic.put(12, "<p>Help with <b>login</b></p><script>bad()</script>")
        val postMeta = JSONArray(); postMeta.put(501); postMeta.put(1700000100000L)
        val post1 = JSONArray(); post1.put(0, postMeta); post1.put(3, "<p>Try a password reset</p>")
        val wrap1 = JSONArray(); wrap1.put(0, post1)
        val author1 = JSONArray(); author1.put(0, "ben"); wrap1.put(2, parentOf(author1))
        val post2 = JSONArray(); post2.put(0, JSONArray()); post2.put(3, "<p>It's still broken</p>")
        val wrap2 = JSONArray(); wrap2.put(0, post2)
        val author2 = JSONArray(); author2.put(0, "cy"); wrap2.put(2, parentOf(author2))
        val replies = JSONArray(); replies.put(wrap1); replies.put(wrap2)
        val data = JSONArray()
        data.put(1, topic)
        val opAuthor = JSONArray(); opAuthor.put(0, "amy"); data.put(3, parentOf(opAuthor))
        val replyWrap = JSONArray(); replyWrap.put(0, replies); data.put(39, replyWrap)
        val json = data.toString()
        val escaped = json.replace("\\", "\\\\").replace("'", "\\'")
        return "<html><script>var thread_view='$escaped';</script></html>"
    }
    private fun parentOf(inner: JSONArray): JSONArray { val outer = JSONArray(); outer.put(0, inner); return outer }

    @Test fun googleSupportThreadFromEmbeddedJson() {
        val html = ForumThreads.googleSupportHtml(googlePage())
        assertTrue(html.contains("<h1>Cannot sign in</h1>"))
        assertTrue(html.contains("#1 Posted by amy"))
        assertTrue(html.contains("2023-11-14"))
        assertTrue(html.contains("#2 Message by ben"))
        assertTrue(html.contains("password reset"))
        assertTrue(html.contains("It's still broken"))
        assertFalse(html.contains("<script>"))
        assertTrue(html.indexOf("ben") < html.indexOf("cy"))
    }

    @Test fun googleSupportFallbacksAndCap() {
        assertEquals("", ForumThreads.googleSupportHtml("<html>no thread here</html>"))
        assertEquals("", ForumThreads.googleSupportHtml("<html><script>var thread_view='not json';</script></html>"))
        val html = ForumThreads.googleSupportHtml(googlePage(), maxPosts = 2)
        assertTrue(html.contains("Thread truncated"))
        assertTrue(html.contains("#2 Message by ben"))
        assertFalse(html.contains("#3 Message"))
    }

    @Test fun jsStringDecoderEscapes() {
        assertEquals("AB'\\", ForumThreads.decodeJsString("\\x41\\u0042\\'\\\\"))
        assertEquals("a\nb", ForumThreads.decodeJsString("a\\nb"))
    }

    // ---- Detection: candidates for the new routes, ports and schemes.
    @Test fun forumTargetsNewRoutes() {
        val lemmy = ForumText.targetFor("https://lemmy.example:8536/post/9", "https://elsewhere.example/feed.xml")
        assertEquals(ForumText.Kind.LEMMY, lemmy?.kind)
        assertEquals("https://lemmy.example:8536", lemmy?.origin)
        assertEquals("9", lemmy?.entityId)
        val topic = ForumText.targetFor("https://forum.example/t/hello-world/123/4", "")
        assertEquals(ForumText.Kind.DISCOURSE, topic?.kind)
        assertEquals("123", topic?.entityId)
        assertEquals(ForumText.Kind.DISCOURSE, ForumText.targetFor("https://forum.example/t/123", "")?.kind)
        val google = ForumText.targetFor("https://support.google.com/android/thread/456/how-to-reset", "")
        assertEquals(ForumText.Kind.GOOGLE_SUPPORT, google?.kind)
        assertEquals("456", google?.entityId)
        assertNull(ForumText.targetFor("https://support.google.com/android/answer/1", ""))
        assertNull(ForumText.targetFor("ftp://lemmy.example/post/9", ""))
        assertNull(ForumText.targetFor("https://example.com/news/story", "https://example.com/feed"))
    }

    // ---- Residual #1: a failure after the first Lemmy page must render
    // the comments already fetched plus the plain-text truncation notice,
    // never a silently partial thread (v3 pages and the v4 cursor alike).
    @Test fun lemmyPageTwoFetchFailureShowsTruncationNotice() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(50, "Page one only", "0.50", "amy", "https://lemmy.example/u/amy")}]}"""
        val fake = FakeFetch(listOf("/api/v3/post" to lemmyPost(42), "page=1" to page1))
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", fake::fetch, pageSize = 1)
        assertTrue(html.contains("Page one only"))
        assertTrue(html.contains("Comments truncated: showing the first 1 comments."))
        assertEquals(3, fake.requested.size) // post + page 1 + failed page 2
    }

    @Test fun lemmyPageTwoMissingCommentsArrayShowsTruncationNotice() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(51, "Still page one", "0.51", "amy", "https://lemmy.example/u/amy")}]}"""
        val fake = FakeFetch(listOf("/api/v3/post" to lemmyPost(42), "page=1" to page1, "page=2" to "{}"))
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "42", fake::fetch, pageSize = 1)
        assertTrue(html.contains("Still page one"))
        assertTrue(html.contains("Comments truncated"))
    }

    @Test fun lemmyV4CursorPageTwoFailureShowsTruncationNotice() = runBlocking {
        val page1 = """{"comments":[${lemmyComment(52, "Cursor page one", "0.52", "amy", "https://lemmy.example/u/amy")}],"next_page":"abc"}"""
        val asked = mutableListOf<String>()
        val html = ForumThreads.lemmyHtmlExpanded("https://lemmy.example", "7", pageSize = 1, fetch = { url ->
            asked += url
            when {
                url.contains("page_cursor=abc") -> throw java.io.IOException("boom")
                url.contains("/api/v4/post") -> lemmyPost(7)
                url.contains("/api/v4/comment/list") -> page1
                else -> throw java.io.IOException("no v3")
            }
        })
        assertTrue(html.contains("Cursor page one"))
        assertTrue(html.contains("Comments truncated"))
        assertTrue(asked.any { it.contains("page_cursor=abc") })
    }

    // ---- Residual #1: the final Discourse batch failing (fetch throw or
    // a payload without posts) must not end the thread silently just
    // because the offset already advanced past the wanted ids.
    @Test fun discourseFinalBatchFailureShowsTruncationNotice() = runBlocking {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1],"stream":[101,102]}}"""
        val html = ForumThreads.discourseHtmlExpanded("https://forum.example", "57", fetch = { url ->
            if (url.contains("posts.json")) throw java.io.IOException("boom") else first
        })
        assertTrue(html.contains("Opening post"))
        assertTrue(html.contains("Thread truncated: showing the first 1 posts."))
    }

    @Test fun discourseBatchWithoutPostsShowsTruncationNotice() = runBlocking {
        val p1 = discoursePost(101, 1, "<p>Opening post</p>")
        val first = """{"title":"T","post_stream":{"posts":[$p1],"stream":[101,102]}}"""
        val html = ForumThreads.discourseHtmlExpanded("https://forum.example", "58", fetch = { url ->
            if (url.contains("posts.json")) "{}" else first
        })
        assertTrue(html.contains("Opening post"))
        assertTrue(html.contains("Thread truncated"))
    }

    // ---- Same class, audited sibling paths: Reddit expanded fetch
    // failure, the legacy 100-comment caps, and the Groups.io page cap.
    @Test fun redditExpandedFetchFailureShowsTruncationNotice() = runBlocking {
        val first = """[{"data":{"children":[{"data":{"id":"post1","subreddit":"x","selftext":"Post body here.","url":"https://www.reddit.com/r/x/comments/post1"}}]}},
            {"data":{"children":[
              {"kind":"t1","data":{"id":"c1","parent_id":"t3_post1","author":"amy","body":"Top comment","replies":""}},
              {"kind":"more","data":{"id":"m1","parent_id":"t1_c1","count":2,"depth":1,"children":["c2","c3"]}}]}}]"""
        val html = ForumText.redditHtmlExpanded(first) { throw java.io.IOException("boom") }
        assertTrue(html.contains("amy: Top comment"))
        assertTrue(html.contains("Comments truncated: showing the first 1 comments."))
    }

    @Test fun redditLegacyCapShowsTruncationNotice() {
        val comments = (1..101).joinToString("") { i ->
            """{"kind":"t1","data":{"author":"a$i","body":"Body $i here","depth":0,"replies":""}},"""
        }.trimEnd(',')
        val json = """[{"data":{"children":[{"data":{"selftext":"Post body here.","url":"https://www.reddit.com/r/x/comments/1"}}]}},
            {"data":{"children":[$comments]}}]"""
        val html = ForumText.redditHtml(json)
        assertTrue(html.contains("a100: Body 100 here"))
        assertFalse(html.contains("Body 101 here"))
        assertTrue(html.contains("Comments truncated: showing the first 100 comments."))
    }

    @Test fun lemmyLegacyCapShowsTruncationNotice() {
        val comments = (1..101).joinToString("") { i ->
            """{"comment":{"content":"Comment $i here","path":"0.$i"},"creator":{"name":"pam"}},"""
        }.trimEnd(',')
        val post = """{"post_view":{"post":{"id":1,"body":"Body","ap_id":"https://lemmy.example/post/1"},"creator":{"name":"pam"}}}"""
        val html = ForumText.lemmyHtml(post, """{"comments":[$comments]}""")
        assertTrue(html.contains("Comment 100 here"))
        assertFalse(html.contains("Comment 101 here"))
        assertTrue(html.contains("Comments truncated: showing the first 100 comments."))
    }

    @Test fun groupsIoNextPageShowsTruncationNotice() {
        val capped = GroupsIo.renderDocument("T", listOf(
            GroupsIo.TopicPage("T", listOf("amy" to "<p>One</p>"), "https://groups.io/g/x/topic/1?page=2")))
        assertTrue(capped.contains("One"))
        assertTrue(capped.contains("Thread truncated: showing the first 1 posts."))
        val complete = GroupsIo.renderDocument("T", listOf(
            GroupsIo.TopicPage("T", listOf("amy" to "<p>One</p>"), null)))
        assertFalse(complete.contains("truncated"))
    }
}
