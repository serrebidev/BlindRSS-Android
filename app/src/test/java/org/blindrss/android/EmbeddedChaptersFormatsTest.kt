package org.blindrss.android

import org.blindrss.android.feed.EmbeddedChapters
import org.blindrss.android.playback.YouTubeInnertube
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Issue #3 residual formats: Vorbis-comment chapters (Ogg Vorbis / Opus /
// FLAC), ID3v2.2 "CHA", the MP4 QuickTime chapter track, and the InnerTube
// watch-next chapter fallback. All fixtures are built in-test.
class EmbeddedChaptersFormatsTest {
    private fun u32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun u24(v: Int) = byteArrayOf((v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun box(type: String, body: ByteArray): ByteArray = u32(8 + body.size) + type.toByteArray() + body

    // ---- Vorbis comments ----
    private fun commentBlock(entries: List<String>): ByteArray {
        var out = le32(4) + "brss".toByteArray() + le32(entries.size)
        for (e in entries) { val b = e.toByteArray(Charsets.UTF_8); out += le32(b.size) + b }
        return out
    }

    private fun oggPage(packet: ByteArray, seq: Int): ByteArray {
        val lacing = mutableListOf<Int>(); var rem = packet.size
        while (rem >= 255) { lacing += 255; rem -= 255 }
        lacing += rem
        var head = "OggS".toByteArray() + byteArrayOf(0, 0) + ByteArray(8) + le32(1) + le32(seq) + le32(0) + byteArrayOf(lacing.size.toByte())
        for (l in lacing) head += byteArrayOf(l.toByte())
        return head + packet
    }

    @Test fun vorbisCommentsKeyedBySuffixWithDefaultTitles() {
        val comments = listOf(
            "title" to "Song",
            "CHAPTER001" to "00:02:00.000", "CHAPTER001NAME" to "Second",
            "CHAPTER000" to "00:00:00.000", // no NAME: falls back to Chapter 1
            "CHAPTER002" to "bogus", "CHAPTER002NAME" to "Dropped")
        assertEquals(listOf(0L to "Chapter 1", 120000L to "Second"), EmbeddedChapters.chaptersFromVorbisComments(comments))
    }

    @Test fun oggVorbisCommentPacketChapters() {
        val idHeader = byteArrayOf(1) + "vorbis".toByteArray() + ByteArray(30)
        val comment = byteArrayOf(3) + "vorbis".toByteArray() + commentBlock(listOf(
            "CHAPTER000=00:00:00.000", "CHAPTER000NAME=Intro",
            "CHAPTER001=00:01:35.500", "CHAPTER001NAME=Main"))
        val bytes = oggPage(idHeader, 0) + oggPage(comment, 1)
        assertEquals(listOf(0L to "Intro", 95500L to "Main"), EmbeddedChapters.parseOgg(bytes))
    }

    @Test fun oggOpusTagsChapters() {
        val head = "OpusHead".toByteArray() + ByteArray(19)
        val tags = "OpusTags".toByteArray() + commentBlock(listOf(
            "CHAPTER000=00:00.000", "CHAPTER000NAME=Start",
            "CHAPTER001=01:00.000", "CHAPTER001NAME=Next"))
        val bytes = oggPage(head, 0) + oggPage(tags, 1)
        assertEquals(listOf(0L to "Start", 60000L to "Next"), EmbeddedChapters.parseOgg(bytes))
    }

    @Test fun flacVorbisCommentBlockChapters() {
        val streamInfo = byteArrayOf(0) + u24(34) + ByteArray(34)
        val commentBody = commentBlock(listOf(
            "CHAPTER000=00:00:00.000", "CHAPTER000NAME=Intro",
            "CHAPTER001=00:00:42.250", "CHAPTER001NAME=Main"))
        val comment = byteArrayOf(0x84.toByte()) + u24(commentBody.size) + commentBody
        val bytes = "fLaC".toByteArray() + streamInfo + comment
        assertEquals(listOf(0L to "Intro", 42250L to "Main"), EmbeddedChapters.parseFlac(bytes))
        assertEquals(listOf(0L to "Intro", 42250L to "Main"), EmbeddedChapters.parseAudioHead(bytes))
    }

    // ---- ID3v2.2 ----
    private fun frame22(id: String, body: ByteArray): ByteArray = id.toByteArray(Charsets.ISO_8859_1) + u24(body.size) + body
    private fun chaFrame22(elementId: String, startMs: Int, title: String): ByteArray {
        val tt2 = frame22("TT2", byteArrayOf(3) + title.toByteArray())
        val body = elementId.toByteArray() + byteArrayOf(0) + u32(startMs) + u32(startMs + 1000) + u32(0) + u32(0) + tt2
        return frame22("CHA", body)
    }
    private fun id3v22Tag(vararg frames: ByteArray): ByteArray {
        val body = frames.fold(ByteArray(0)) { a, b -> a + b }; val n = body.size
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 2, 0, 0,
            ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte()) + body
    }

    @Test fun id3v22ChaFramesWithTt2Titles() {
        val tag = id3v22Tag(
            frame22("TT2", byteArrayOf(3) + "Song title".toByteArray()),
            chaFrame22("c2", 60000, "Main"),
            chaFrame22("c1", 0, "Intro"))
        assertEquals(listOf(0L to "Intro", 60000L to "Main"), EmbeddedChapters.parseId3(tag))
    }

    // ---- MP4 QuickTime chapter track ----
    private fun tkhd(id: Int): ByteArray {
        val body = ByteArray(84); System.arraycopy(u32(id), 0, body, 12, 4); return box("tkhd", body)
    }
    private fun textSample(text: String): ByteArray {
        val b = text.toByteArray(Charsets.UTF_8)
        return byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b
    }

    @Test fun mp4QuickTimeChapterTrack() {
        val s1 = textSample("Intro"); val s2 = textSample("Main")
        val ftyp = box("ftyp", "isom".toByteArray() + u32(0) + "isom".toByteArray() + "iso2".toByteArray())
        val mdatData = ftyp.size + 8
        val off1 = mdatData; val off2 = mdatData + s1.size
        val mediaTrak = box("trak", tkhd(1) + box("tref", box("chap", u32(2))))
        val stbl = box("stbl",
            box("stsd", u32(0) + u32(1) + box("text", ByteArray(8))) +
            box("stts", u32(0) + u32(1) + u32(2) + u32(5000)) +
            box("stsc", u32(0) + u32(1) + u32(1) + u32(2) + u32(1)) +
            box("stsz", u32(0) + u32(0) + u32(2) + u32(s1.size) + u32(s2.size)) +
            box("stco", u32(0) + u32(1) + u32(off1)))
        val mdhdBody = ByteArray(24); System.arraycopy(u32(1000), 0, mdhdBody, 12, 4)
        val chapterTrak = box("trak", tkhd(2) + box("mdia", box("mdhd", mdhdBody) + box("minf", stbl)))
        val bytes = ftyp + box("mdat", s1 + s2) + box("moov", mediaTrak + chapterTrak)
        assertEquals(listOf(0L to "Intro", 5000L to "Main"), EmbeddedChapters.parseMp4(bytes))
        // The second sample's offset is exercised implicitly: "Main" is read
        // from mdatData + s1.size via the stco/stsz walk.
        assertTrue(off2 > off1)
    }

    // ---- InnerTube watch-next chapters ----
    @Test fun innertubePlayerBarMarkersMapChapters() {
        val next = JSONObject("""{"contents":{},"playerOverlays":{"x":{"markersMap":[
            {"key":"HEATSEEKER","value":{"markers":[]}},
            {"key":"DESCRIPTION_CHAPTERS","value":{"chapters":[
                {"chapterRenderer":{"title":{"simpleText":"Intro"},"timeRangeStartMillis":"0"}},
                {"chapterRenderer":{"title":{"runs":[{"text":"Main"}]},"timeRangeStartMillis":"60000"}}]}}]}}}""")
        assertEquals(listOf(0L to "Intro", 60000L to "Main"), YouTubeInnertube.chaptersFromWatchNext(next))
    }

    @Test fun innertubeMacroMarkersChapters() {
        val next = JSONObject("""{"contents":{},"engagementPanels":[{"x":{"macroMarkersListRenderer":{"contents":[
            {"macroMarkersListItemRenderer":{"title":{"simpleText":"Start"},"timeDescription":{"simpleText":"0:00"}}},
            {"macroMarkersListItemRenderer":{"title":{"simpleText":"Later"},"timeDescription":{"simpleText":"1:30"}}}]}}}]}""")
        assertEquals(listOf(0L to "Start", 90000L to "Later"), YouTubeInnertube.chaptersFromWatchNext(next))
    }

    @Test fun innertubeLateFirstChapterGetsUntitledOpener() {
        val next = JSONObject("""{"contents":{},"engagementPanels":[{"x":{"macroMarkersListRenderer":{"contents":[
            {"macroMarkersListItemRenderer":{"title":{"simpleText":"Big moment"},"timeDescription":{"simpleText":"1:30"}}}]}}}]}""")
        assertEquals(listOf(0L to "<Untitled Chapter 1>", 90000L to "Big moment"), YouTubeInnertube.chaptersFromWatchNext(next))
    }

    @Test fun innertubeDescriptionChaptersNeedPlayerDuration() {
        val description = "0:00 Intro\n10:00 Main\n99:00 Beyond the end"
        val next = JSONObject().put("contents", JSONObject())
            .put("engagementPanels", JSONArray().put(JSONObject().put("attributedDescription", JSONObject().put("content", description))))
        // Without the player response the length is unknown: unsettled.
        assertNull(YouTubeInnertube.chaptersFromWatchNext(next))
        val player = JSONObject().put("videoDetails", JSONObject().put("lengthSeconds", "1200").put("shortDescription", description))
        // 99:00 is past the 20-minute length and drops, like yt-dlp.
        assertEquals(listOf(0L to "Intro", 600000L to "Main"), YouTubeInnertube.chaptersFromWatchNext(next, player))
    }

    // ---- negative: no chapters anywhere ----
    @Test fun noChaptersNegative() {
        assertTrue(EmbeddedChapters.parseOgg(byteArrayOf(1, 2, 3)).isEmpty())
        assertTrue(EmbeddedChapters.parseFlac("fLaC".toByteArray() + byteArrayOf(0x84.toByte(), 0, 0, 0)).isEmpty())
        assertTrue(EmbeddedChapters.chaptersFromVorbisComments(listOf("title" to "Song", "artist" to "A")).isEmpty())
        assertTrue(EmbeddedChapters.parseId3(id3v22Tag(frame22("TT2", byteArrayOf(3) + "Song".toByteArray()))).isEmpty())
        assertTrue(EmbeddedChapters.parseMp4(box("moov", box("trak", tkhd(1)))).isEmpty())
        assertNull(YouTubeInnertube.chaptersFromWatchNext(JSONObject("{}")))
        assertEquals(emptyList<Pair<Long, String>>(), YouTubeInnertube.chaptersFromWatchNext(JSONObject("""{"contents":{}}""")))
    }
}
