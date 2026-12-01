package org.blindrss.android

import org.blindrss.android.feed.FetchFallbacks
import org.blindrss.android.feed.Id3Notes
import org.junit.Assert.*
import org.junit.Test

class FallbacksTest {
    private fun frame(id: String, body: ByteArray): ByteArray {
        val n = body.size
        return id.toByteArray(Charsets.ISO_8859_1) + byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte(), 0, 0) + body
    }
    private fun tag(vararg frames: ByteArray): ByteArray {
        val body = frames.fold(ByteArray(0)) { a, b -> a + b }; val n = body.size
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte()) + body
    }

    @Test fun id3NotesPickLongestOfCommUsltAndUsefulTxxx() {
        val notes = "Episode notes: we talk about screen readers and much more."
        val t = tag(
            frame("TIT2", byteArrayOf(3) + "Episode 12".toByteArray()),
            frame("TPE1", byteArrayOf(1) + "Host Name".toByteArray(Charsets.UTF_16)),
            frame("COMM", byteArrayOf(0) + "eng".toByteArray() + byteArrayOf(0) + "short".toByteArray()),
            frame("COMM", byteArrayOf(1) + "eng".toByteArray() + "".toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0) + notes.toByteArray(Charsets.UTF_16)),
            frame("TXXX", byteArrayOf(3) + "iTunNORM".toByteArray() + byteArrayOf(0) + "x".repeat(200).toByteArray()))
        assertEquals(t.size, Id3Notes.tagLength(t.copyOf(10)))
        val n = Id3Notes.parse(t)!!
        assertEquals("Episode 12", n.title); assertEquals("Host Name", n.author); assertEquals(notes, n.content)
        assertEquals("<p>$notes</p>", Id3Notes.toHtml(n))
    }

    @Test fun id3UsefulTxxxAndHtmlPassThrough() {
        val html = "<p>Show notes with <a href=\"https://x.example\">a link</a>.</p>"
        val n = Id3Notes.parse(tag(frame("TXXX", byteArrayOf(3) + "Show Notes".toByteArray() + byteArrayOf(0) + html.toByteArray())))!!
        assertEquals(html, Id3Notes.toHtml(n))
        assertNull(Id3Notes.parse(tag(frame("TIT2", byteArrayOf(3) + "Only a title".toByteArray()))))
        assertEquals(0, Id3Notes.tagLength("RIFF......".toByteArray()))
        assertTrue(Id3Notes.isMp3("https://cdn.example/ep.mp3?x=1", null)); assertTrue(Id3Notes.isMp3("https://cdn.example/ep", "audio/mpeg"))
        assertFalse(Id3Notes.isMp3("https://cdn.example/ep.m4a", "audio/mp4"))
    }

    @Test fun fallbackUrlsAndParsers() {
        assertEquals("https://news-sky-com.translate.goog/story/x-1?_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en", FetchFallbacks.skyTranslateUrl("https://news.sky.com/story/x-1"))
        assertNull(FetchFallbacks.skyTranslateUrl("https://example.com/story"))
        assertEquals("https://r.jina.ai/http://example.com/a", FetchFallbacks.jinaUrl("https://example.com/a"))
        assertEquals("Title\nSee the docs here\nbold text", FetchFallbacks.jinaText("Title: x\nMarkdown Content:\n# Title\n![img](i.png)\nSee [the docs](https://d) here\n* **bold** text"))
        val long = "word ".repeat(80).trim()
        assertEquals(long, FetchFallbacks.smryText("event: status\ndata: {\"s\":1}\nevent: article\ndata: {\"article\":{\"title\":\"T\",\"textContent\":\"$long\"}}\n"))
        assertNull(FetchFallbacks.smryText("data: {\"article\":{\"textContent\":\"too short\"}}"))
        assertEquals(listOf("https://web.archive.org/web/20250101000000id_/https://example.com/a", "https://web.archive.org/web/20250101000000/https://example.com/a"),
            FetchFallbacks.waybackSnapshots("{\"archived_snapshots\":{\"closest\":{\"available\":true,\"url\":\"http://web.archive.org/web/20250101000000/https://example.com/a\"}}}"))
        assertTrue(FetchFallbacks.waybackSnapshots("{\"archived_snapshots\":{}}").isEmpty())
        assertTrue(FetchFallbacks.looksGated("<title>Just a moment...</title> Performing security verification"))
        assertFalse(FetchFallbacks.looksGated("<p>An ordinary article about Cloudflare.</p>"))
    }
}
