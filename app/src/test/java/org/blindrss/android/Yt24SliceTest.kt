package org.blindrss.android

import org.blindrss.android.feed.EmbeddedChapters
import org.blindrss.android.feed.PodcastChapterJson
import org.blindrss.android.feed.YoutubeText
import org.blindrss.android.playback.ChapterFreshness
import org.blindrss.android.playback.ChapterLogic
import org.junit.Assert.*
import org.junit.Test

// Issues #2 (YouTube transcripts/comments) and #4 (player chapters).
class Yt24SliceTest {
    private fun track(url: String, ext: String = "json3") = """{"ext":"$ext","url":"$url"}"""

    @Test fun captionCandidatesPreferInterfaceLocaleBaseAndExact() {
        val info = """{"subtitles":{"fr":[${track("https://v/fr")}],"en":[${track("https://v/en")}]},
            "automatic_captions":{"de":[${track("https://v/deauto")}],"de-DE":[${track("https://v/dede")}]}}"""
        val cands = YoutubeText.subtitleCandidates(info, "de-DE")
        assertEquals("https://v/dede", cands[0].url) // exact locale match first
        assertEquals("https://v/deauto", cands[1].url) // then base language, still ahead of English manual
        assertEquals("https://v/en", cands[2].url)
        val base = YoutubeText.subtitleCandidates(
            """{"subtitles":{"es":[${track("https://v/es")}]},"automatic_captions":{"de":[${track("https://v/de")}]}}""", "de-AT")
        assertEquals("https://v/de", base.first().url) // base-language match for de-AT
    }

    @Test fun captionCandidatesManualBeatsAutoWithinGroupAndSkipsBadFormats() {
        val info = """{"subtitles":{"en":[${track("https://v/manual")}]},
            "automatic_captions":{"en":[${track("https://v/auto")},{"ext":"json3","url":"https://v/live","protocol":"http"}]}}"""
        val cands = YoutubeText.subtitleCandidates(info, "en")
        assertEquals(listOf("https://v/manual", "https://v/auto"), cands.map { it.url })
        // Translation into the UI language is offered after untranslated en.
        val trans = """{"automatic_captions":{"en-orig":[${track("https://v/enorig?tlang=de")},{"ext":"json3","url":"https://v/orig"}]}}"""
        val tc = YoutubeText.subtitleCandidates(trans, "de")
        assertEquals(1, tc.size); assertTrue(tc[0].url.contains("tlang=de")) // best format of that track is the UI-language translation
    }

    @Test fun failedFirstCaptionTrackFallsThroughToNext() {
        val info = """{"subtitles":{"de":[${track("https://v/de")}],"en":[${track("https://v/en")}]}}"""
        val bodies = mapOf("https://v/de" to "not json", "https://v/en" to """{"events":[{"tStartMs":0,"segs":[{"utf8":"Hello"}]}]}""")
        var lines: List<Pair<Long, String>> = emptyList()
        for (cand in YoutubeText.subtitleCandidates(info, "de")) {
            lines = YoutubeText.transcriptLines(bodies[cand.url] ?: "")
            if (lines.isNotEmpty()) break
        }
        assertEquals(listOf(0L to "Hello"), lines)
    }

    @Test fun rollingCaptionsMergeWordOverlap() {
        val json3 = """{"events":[
            {"tStartMs":0,"segs":[{"utf8":"Hello brave"}]},
            {"tStartMs":1000,"segs":[{"utf8":"brave new world"}]},
            {"tStartMs":2000,"segs":[{"utf8":"brave new world today"}]},
            {"tStartMs":3000,"segs":[{"utf8":">> Next sentence."}]}]}"""
        val lines = YoutubeText.transcriptLines(json3)
        assertEquals(2, lines.size)
        assertEquals("Hello brave new world today", lines[0].second)
        assertEquals("Next sentence.", lines[1].second) // speaker chevrons stripped
        val paras = YoutubeText.transcriptParagraphs(lines)
        assertEquals(listOf("Hello brave new world today Next sentence."), paras)
    }

    @Test fun vttTranscriptParsesAndDedupes() {
        val vtt = "WEBVTT\n\n00:00.000 --> 00:02.000\nHello world\n\n00:02.000 --> 00:04.000\nHello world\nagain\n"
        val lines = YoutubeText.transcriptLinesVtt(vtt)
        assertEquals(1, lines.size); assertEquals("Hello world again", lines[0].second)
    }

    @Test fun commentsThreadRepliesUnderParentAndPreserveLongText() {
        val long = "x".repeat(1500)
        val info = """{"comment_count":99,"comments":[
            {"id":"p1","author":"Low","text":"Parent text","like_count":1,"is_pinned":false},
            {"id":"r1","parent":"p1","author":"Kid","text":"$long\n\nSecond para","like_count":500},
            {"id":"p2","author":"Pin","text":"Pinned root","like_count":2,"is_pinned":true},
            {"id":"r2","parent":"missing","author":"Orphan","text":"Orphan reply","like_count":9}]}"""
        val threaded = YoutubeText.threadedComments(org.json.JSONObject(info).getJSONArray("comments"))
        assertEquals(listOf("Pin", "Orphan", "Low", "Kid"), threaded.map { it.author }) // orphan is a root, ranked by likes
        assertEquals(1, threaded[3].depth)
        assertTrue(threaded[3].text.contains("Second para")); assertEquals(1513, threaded[3].text.length)
        val html = YoutubeText.buildHtml(info, emptyList())
        assertTrue(html.contains("Reply by Kid:")); assertTrue(html.contains("Showing 4 of 99"))
        assertTrue(html.indexOf("Low: Parent text") < html.indexOf("Reply by Kid:"))
    }

    @Test fun youtubeChaptersStructuredSortedDeduped() {
        val info = """{"chapters":[{"start_time":65,"title":"Main"},{"start_time":0,"title":"Intro"},{"start_time":65,"title":"Dup"}]}"""
        assertEquals(listOf(0L to "Intro", 65000L to "Main"), YoutubeText.chapters(info))
    }

    @Test fun captionUrlAllowedHostsOnly() {
        assertTrue(YoutubeText.captionUrlAllowed("https://r1---sn.googlevideo.com/videoplayback?t=1"))
        assertTrue(YoutubeText.captionUrlAllowed("https://www.youtube.com/api/timedtext?v=x"))
        assertFalse(YoutubeText.captionUrlAllowed("http://r1.googlevideo.com/x"))
        assertFalse(YoutubeText.captionUrlAllowed("https://e.com/steal-cookies"))
        assertFalse(YoutubeText.captionUrlAllowed("not a url"))
    }

    // ---- embedded chapters fixtures ----
    private fun u32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun u64(v: Long): ByteArray { val b = ByteArray(8); var x = v; for (i in 7 downTo 0) { b[i] = (x and 0xFF).toByte(); x = x ushr 8 }; return b }
    private fun frame(id: String, body: ByteArray): ByteArray {
        val n = body.size
        return id.toByteArray(Charsets.ISO_8859_1) + u32(n) + byteArrayOf(0, 0) + body
    }
    private fun id3Tag(vararg frames: ByteArray): ByteArray {
        val body = frames.fold(ByteArray(0)) { a, b -> a + b }; val n = body.size
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte()) + body
    }
    private fun chapFrame(elementId: String, startMs: Int, title: String): ByteArray {
        val tit2 = frame("TIT2", byteArrayOf(3) + title.toByteArray())
        val body = elementId.toByteArray() + byteArrayOf(0) + u32(startMs) + u32(startMs + 1000) + u32(0) + u32(0) + tit2
        return frame("CHAP", body)
    }

    @Test fun id3ChapAndCtocSelectAndOrder() {
        val ctocBody = "toc".toByteArray() + byteArrayOf(0, 0, 0, 1) + "c2".toByteArray() + byteArrayOf(0) + "c1".toByteArray() + byteArrayOf(0)
        val tag = id3Tag(chapFrame("c1", 0, "Intro"), chapFrame("c2", 60000, "Main"), chapFrame("c3", 90000, "Excluded"),
            frame("CTOC", ctocBody))
        assertEquals(listOf(0L to "Intro", 60000L to "Main"), EmbeddedChapters.parseId3(tag))
        val noCtoc = id3Tag(chapFrame("c1", 5000, ""))
        assertEquals(listOf(5000L to "Chapter 1"), EmbeddedChapters.parseId3(noCtoc))
    }

    private fun box(type: String, body: ByteArray): ByteArray = u32(8 + body.size) + type.toByteArray() + body

    @Test fun mp4ChplInsideMoovUdta() {
        // Real Nero chpl layout (Media3 BoxParser.parseChpl): version(1) +
        // flags(3) + reserved(1), chapter count int32, then u64 start in
        // 100-ns units, u8 title length, title.
        val chplBody = byteArrayOf(1, 0, 0, 0, 0) + u32(2) +
            u64(0) + byteArrayOf(5) + "Intro".toByteArray() +
            u64(95_500L * 10_000) + byteArrayOf(4) + "Main".toByteArray()
        val bytes = box("moov", box("udta", box("chpl", chplBody)))
        assertEquals(listOf(0L to "Intro", 95500L to "Main"), EmbeddedChapters.parseMp4(bytes))
        assertTrue(EmbeddedChapters.parseMp4(byteArrayOf(1, 2, 3)).isEmpty())
    }

    @Test fun podcastChapterJsonRealParsing() {
        val json = """{"chapters":[{"startTime":0,"title":"A \"quoted\" title"},{"startTime":10},{"startTime":20,"title":"Hidden","toc":false},{"startTime":30,"title":"Last"}]}"""
        assertEquals(listOf(0L to "A \"quoted\" title", 10000L to "Chapter 2", 30000L to "Last"), PodcastChapterJson.parse(json))
    }

    @Test fun chapterNextPrevAndClamp() {
        val starts = listOf(0L, 60_000, 120_000)
        assertEquals(1, ChapterLogic.nextIndex(starts, 0)); assertEquals(2, ChapterLogic.nextIndex(starts, 60_000))
        assertEquals(-1, ChapterLogic.nextIndex(starts, 120_000))
        assertEquals(1, ChapterLogic.prevIndex(starts, 65_000))
        assertEquals(0, ChapterLogic.prevIndex(starts, 61_000)) // within 3 s grace: restart current chapter
        assertEquals(0, ChapterLogic.prevIndex(starts, 1_000))
        assertEquals(180_000L, ChapterLogic.clampSeek(999_000, 180_000)) // clamped to duration
        assertEquals(999_000L, ChapterLogic.clampSeek(999_000, 0)) // unknown duration keeps
        assertEquals(listOf(0L to "A", 60_000L to "B"), ChapterLogic.normalize(listOf(60_000L to "B", 0L to "A", 999_000L to "Beyond"), 300_000))
    }

    // ---- comment completeness retry/union (desktop youtube_fulltext parity) ----
    private fun comment(id: String, author: String, text: String, likes: Int = 0, parent: String? = null, pinned: Boolean = false): String {
        val o = org.json.JSONObject()
        o.put("id", id); o.put("author", author); o.put("text", text); o.put("like_count", likes)
        if (parent != null) o.put("parent", parent)
        if (pinned) o.put("is_pinned", true)
        return o.toString()
    }

    @Test fun commentRetryUnionsMissingCommentsAndClearsNotice() {
        val first = """{"comment_count":3,"comments":[${comment("p1", "Low", "Parent", 1)},${comment("r1", "Kid", "Reply", 5, parent = "p1")}]}"""
        val retry = """{"comment_count":3,"comments":[${comment("p1", "Low", "Parent", 1)},${comment("p2", "Pin", "Pinned root", 2, pinned = true)}]}"""
        var calls = 0
        val merged = YoutubeText.completeComments(first) { calls++; retry }
        assertEquals(1, calls) // exactly one retry
        val info = org.json.JSONObject(merged)
        assertFalse(info.optBoolean(YoutubeText.COMMENTS_INCOMPLETE_KEY, false))
        assertFalse(YoutubeText.commentsIncomplete(info))
        assertEquals(3, YoutubeText.receivedCommentCount(info.getJSONArray("comments")))
        val html = YoutubeText.buildHtml(merged, emptyList())
        assertTrue(html.contains("Pin: Pinned root")); assertTrue(html.contains("Reply by Kid:"))
        assertFalse(html.contains("Showing ")); assertFalse(html.contains("incomplete comment page"))
    }

    @Test fun commentRetriesExhaustedKeepNoticeWithCorrectCounts() {
        val first = """{"comment_count":5,"comments":[${comment("p1", "A", "One")},${comment("p2", "B", "Two")}]}"""
        var calls = 0
        val merged = YoutubeText.completeComments(first) { calls++; first } // retry returns nothing new
        assertEquals(YoutubeText.MAX_COMMENT_ATTEMPTS - 1, calls) // bounded: one retry, never more
        val info = org.json.JSONObject(merged)
        assertTrue(info.optBoolean(YoutubeText.COMMENTS_INCOMPLETE_KEY, false))
        assertTrue(YoutubeText.commentsIncomplete(info))
        val html = YoutubeText.buildHtml(merged, emptyList())
        assertTrue(html.contains("Showing 2 of 5 public comments; the source returned only 2."))
    }

    @Test fun commentRetryFailureKeepsReceivedCommentsAndFlags() {
        val first = """{"comment_count":4,"comments":[${comment("p1", "A", "One")}]}"""
        val merged = YoutubeText.completeComments(first) { throw java.io.IOException("yt-dlp failed") }
        val info = org.json.JSONObject(merged)
        assertTrue(info.optBoolean(YoutubeText.COMMENTS_INCOMPLETE_KEY, false))
        assertEquals(1, YoutubeText.receivedCommentCount(info.getJSONArray("comments")))
        // Count unknown but the yt-dlp signal was set: the after-retry notice shows.
        val signalOnly = """{"_blindrss_comments_incomplete":true,"comments":[${comment("p1", "A", "One")}]}"""
        val flagged = YoutubeText.completeComments(signalOnly) { null }
        assertTrue(YoutubeText.buildHtml(flagged, emptyList()).contains("incomplete comment page after retry"))
    }

    @Test fun commentUnionDedupesDuplicateIds() {
        val a = org.json.JSONArray("""[${comment("x", "A", "First copy")},${comment("y", "B", "Why")}]""")
        val b = org.json.JSONArray("""[${comment("x", "A", "Duplicate copy")},${comment("z", "C", "Zed")}]""")
        val union = YoutubeText.unionComments(a, b)
        assertEquals(3, union.length())
        assertEquals("First copy", union.getJSONObject(0).getString("text")) // first fetch wins
        // No-id comments dedupe on the canonical object dump, as desktop.
        val anon = YoutubeText.unionComments(
            org.json.JSONArray("""[{"author":"Anon","text":"Same"}]"""),
            org.json.JSONArray("""[{"text":"Same","author":"Anon"}]"""))
        assertEquals(1, anon.length())
    }

    @Test fun commentUnionPreservesParentsPinnedAndThreading() {
        val first = """{"comment_count":3,"comments":[${comment("p1", "Low", "Parent", 1)},${comment("r1", "Kid", "Reply", 500, parent = "p1")}]}"""
        val retry = """{"comment_count":3,"comments":[${comment("p2", "Pin", "Pinned root", 2, pinned = true)}]}"""
        val merged = YoutubeText.completeComments(first) { retry }
        val threaded = YoutubeText.threadedComments(org.json.JSONObject(merged).getJSONArray("comments"))
        assertEquals(listOf("Pin", "Low", "Kid"), threaded.map { it.author }) // pinned root first, reply under its parent
        assertEquals("p1", threaded[2].parentId); assertEquals(1, threaded[2].depth)
        assertTrue(threaded[0].pinned)
    }

    @Test fun completeCommentsAreNotRetried() {
        val full = """{"comment_count":2,"comments":[${comment("p1", "A", "One")},${comment("p2", "B", "Two")}]}"""
        var calls = 0
        val out = YoutubeText.completeComments(full) { calls++; full }
        assertEquals(0, calls); assertEquals(full, out) // untouched, no extra yt-dlp run
    }

    @Test fun chapterFreshnessAndNegativeCache() {
        val now = 100L * ChapterFreshness.NEGATIVE_MS
        assertFalse(ChapterFreshness.shouldLoad(true, "linked", "u", now - 1000, "u", now))
        assertTrue(ChapterFreshness.shouldLoad(true, "linked", "u", now - ChapterFreshness.LINKED_FRESH_MS - 1, "u", now))
        assertFalse(ChapterFreshness.shouldLoad(false, "none", "u", now - 1000, "u", now))
        assertTrue(ChapterFreshness.shouldLoad(false, "none", "u", now - ChapterFreshness.NEGATIVE_MS - 1, "u", now))
        assertTrue(ChapterFreshness.shouldLoad(false, "none", "old", now - 1000, "new", now))
        assertTrue(ChapterFreshness.shouldLoad(false, null, null, 0, "u", now))
    }
}
