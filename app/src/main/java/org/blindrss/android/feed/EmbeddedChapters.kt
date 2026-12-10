package org.blindrss.android.feed

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

// Embedded podcast chapters: ID3v2 CHAP/CTOC (MP3) and MP4 `chpl` boxes.
// Pure parsers take bytes (fixture-tested with synthetic data); the fetch
// helpers bound every read. Remote MP4 moov-at-end is handled with a bounded
// tail range; local files are read by seeking over top-level boxes.
object EmbeddedChapters {
    const val MAX_ID3_TAG = 1_000_000
    const val MAX_MOOV = 4_000_000
    const val MAX_CHAPTERS_FETCH = MAX_MOOV

    fun isMp4(url: String?, type: String?): Boolean {
        val path = try { java.net.URI(url ?: return false).path?.lowercase() ?: "" } catch (_: Exception) { return false }
        val t = type?.lowercase()?.substringBefore(';')?.trim()
        return path.endsWith(".mp4") || path.endsWith(".m4a") || path.endsWith(".m4b") ||
            t == "audio/mp4" || t == "video/mp4" || t == "audio/x-m4a"
    }

    private fun syncsafe(b: ByteArray, o: Int) = ((b[o].toInt() and 0x7F) shl 21) or ((b[o + 1].toInt() and 0x7F) shl 14) or ((b[o + 2].toInt() and 0x7F) shl 7) or (b[o + 3].toInt() and 0x7F)
    private fun int32(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun uint32(b: ByteArray, o: Int) = int32(b, o).toLong() and 0xFFFF_FFFFL
    private fun uint64(b: ByteArray, o: Int): Long {
        var v = 0L; for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v
    }
    private fun charset(e: Int) = when (e) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
    private fun decode(b: ByteArray, from: Int, to: Int, e: Int): String =
        if (to <= from) "" else String(b, from, to - from, charset(e)).replace('\u0000', ' ').replace(Regex("\\s+"), " ").trim()
    private fun terminator(b: ByteArray, from: Int, e: Int, end: Int): Pair<Int, Int> {
        if (e == 1 || e == 2) { var i = from; while (i + 1 < end) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) return i to i + 2; i += 2 }; return end to end }
        var i = from; while (i < end) { if (b[i].toInt() == 0) return i to i + 1; i++ }; return end to end
    }

    // ---- ID3v2 CHAP / CTOC (sibling of Id3Notes.parse; v2.3/v2.4) ----
    fun parseId3(tag: ByteArray): List<Pair<Long, String>> {
        if (tag.size < 10 || String(tag, 0, 3, Charsets.ISO_8859_1) != "ID3") return emptyList()
        val ver = tag[3].toInt(); if (ver != 3 && ver != 4) return emptyList()
        val end = minOf(tag.size, 10 + syncsafe(tag, 6))
        var pos = 10
        if (tag[5].toInt() and 0x40 != 0 && end >= 14) pos += if (ver == 4) syncsafe(tag, 10) else 4 + int32(tag, 10)
        data class Chap(val elementId: String, val startMs: Long, val title: String)
        val chaps = mutableListOf<Chap>(); var ctocOrder: List<String>? = null
        while (pos + 10 <= end) {
            if (tag[pos].toInt() == 0) break
            val id = String(tag, pos, 4, Charsets.ISO_8859_1)
            val size = if (ver == 4) syncsafe(tag, pos + 4) else int32(tag, pos + 4)
            val fmt = tag[pos + 9].toInt()
            var start = pos + 10; val stop = start + size
            if (size <= 0 || stop > end) break
            pos = stop
            if (if (ver == 4) fmt and 0x0C != 0 else fmt and 0xC0 != 0) continue
            if (ver == 4 && fmt and 0x01 != 0) start += 4
            if (start >= stop) continue
            when (id) {
                "CHAP" -> {
                    val (idEnd, afterId) = terminator(tag, start, 3, stop) // element id is Latin-1
                    val elementId = String(tag, start, (idEnd - start).coerceAtLeast(0), Charsets.ISO_8859_1)
                    var p = afterId
                    if (p + 16 > stop) continue
                    val startMs = uint32(tag, p) // start time in ms per ID3 spec
                    p += 16 // start, end, start offset, end offset
                    var title = ""
                    while (p + 10 <= stop) {
                        if (tag[p].toInt() == 0) break
                        val sid = String(tag, p, 4, Charsets.ISO_8859_1)
                        val ssize = if (ver == 4) syncsafe(tag, p + 4) else int32(tag, p + 4)
                        val sstop = p + 10 + ssize
                        if (ssize <= 0 || sstop > stop) break
                        val sstart = p + 10
                        if (sid == "TIT2" && sstart < sstop) title = decode(tag, sstart + 1, sstop, tag[sstart].toInt())
                        p = sstop
                    }
                    chaps += Chap(elementId, startMs, title)
                }
                "CTOC" -> {
                    val (idEnd, afterId) = terminator(tag, start, 3, stop)
                    var p = afterId + 3 // flags(1) + first child idx(1) + last child idx(1)
                    val order = mutableListOf<String>()
                    while (p < stop) {
                        val (e, next) = terminator(tag, p, 3, stop)
                        order += String(tag, p, (e - p).coerceAtLeast(0), Charsets.ISO_8859_1)
                        if (next <= p) break
                        p = next
                    }
                    if (order.isNotEmpty()) ctocOrder = order
                }
            }
        }
        val byId = chaps.associateBy { it.elementId }
        val ordered = ctocOrder?.mapNotNull { byId[it] }
        val rows = (ordered ?: chaps).mapIndexed { i, c -> c.startMs to c.title.ifBlank { "Chapter ${i + 1}" } }
        return YoutubeText.normalizeChapterPairs(rows)
    }

    // ---- MP4 chpl ----
    // Parses a whole moov box (or any byte window containing udta/chpl).
    fun parseMp4(bytes: ByteArray): List<Pair<Long, String>> {
        val found = mutableListOf<Pair<Long, String>>()
        fun walk(from: Int, to: Int, depth: Int) {
            var p = from
            while (p + 8 <= to && depth < 6) {
                var size = uint32(bytes, p); val type = String(bytes, p + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) { if (p + 16 > to) return; size = uint64(bytes, p + 8); header = 16 }
                else if (size == 0L) size = (to - p).toLong()
                if (size < header.toLong() || p + size > to + 8) return
                val body = p + header; val bodyEnd = minOf(to, p + size.toInt())
                when (type) {
                    "chpl" -> found += parseChpl(bytes, body, bodyEnd)
                    "moov", "udta", "meta" -> {
                        var inner = body
                        if (type == "meta") inner += 4 // version/flags before child boxes
                        walk(inner, bodyEnd, depth + 1)
                    }
                }
                p += size.toInt()
            }
        }
        walk(0, bytes.size, 0)
        return YoutubeText.normalizeChapterPairs(found)
    }

    private fun parseChpl(b: ByteArray, from: Int, to: Int): List<Pair<Long, String>> {
        // Real Nero chpl layout (Media3 BoxParser.parseChpl, mutagen, TagLib):
        // version(1) + flags(3) + reserved(1), chapter count int32, then per
        // chapter startTime u64 in 100-ns units, title length u8, UTF-8 title.
        // A u64-count variant after 8 header bytes is accepted only when the
        // spec layout does not parse exactly to the end of the box.
        fun entries(count: Long, start: Int): Pair<List<Pair<Long, String>>, Int>? {
            if (count < 0 || count > 500 || start > to) return null
            var p = start
            val out = mutableListOf<Pair<Long, String>>()
            var i = 0L
            while (i < count) {
                if (p + 9 > to) return null
                val startMs = uint64(b, p) / 10_000L
                val len = b[p + 8].toInt() and 0xFF
                val titleStart = p + 9; val titleEnd = titleStart + len
                if (titleEnd > to) return null
                val title = String(b, titleStart, len, Charsets.UTF_8).trimEnd('\u0000').trim()
                out += startMs to title.ifBlank { "Chapter ${out.size + 1}" }
                p = titleEnd; i++
            }
            return out to p
        }
        val spec = if (from + 9 <= to) entries(uint32(b, from + 5), from + 9) else null
        if (spec != null && spec.second == to) return spec.first
        val wide = if (from + 16 <= to) entries(uint64(b, from + 8), from + 16) else null
        if (wide != null && wide.second == to) return wide.first
        return (spec ?: wide)?.first.orEmpty()
    }

    // ---- Bounded fetch helpers (blocking; call on Dispatchers.IO) ----

    // One ranged GET capped at the declared ID3 tag (1 MB).
    fun fetchId3Chapters(http: OkHttpClient, url: String, ua: String): List<Pair<Long, String>> = try {
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).header("Range", "bytes=0-${MAX_ID3_TAG - 1}").build())
            .execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                val input = r.body?.byteStream() ?: return emptyList()
                fun readN(n: Int): ByteArray { val buf = ByteArray(n); var got = 0; while (got < n) { val k = input.read(buf, got, n - got); if (k < 0) break; got += k }; return if (got == n) buf else buf.copyOf(got) }
                val header = readN(10); if (Id3Notes.tagLength(header) == 0) return emptyList()
                parseId3(header + readN(Id3Notes.tagLength(header) - 10))
            }
    } catch (_: Exception) { emptyList() }

    fun chaptersFromLocalFile(file: File, isMp4File: Boolean): List<Pair<Long, String>> = try {
        if (isMp4File) chaptersFromLocalMp4(file) else {
            val bytes = file.inputStream().use { val buf = ByteArray(MAX_ID3_TAG); var got = 0; while (got < buf.size) { val n = it.read(buf, got, buf.size - got); if (n < 0) break; got += n }; buf.copyOf(got) }
            if (Id3Notes.tagLength(bytes) == 0) emptyList() else parseId3(bytes.copyOf(Id3Notes.tagLength(bytes)))
        }
    } catch (_: Exception) { emptyList() }

    private fun chaptersFromLocalMp4(file: File): List<Pair<Long, String>> {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length(); var p = 0L
            while (p + 8 <= len) {
                val header = ByteArray(8); raf.seek(p); raf.readFully(header)
                var size = uint32(header, 0); var hlen = 8
                if (size == 1L) { val ext = ByteArray(8); raf.readFully(ext); size = uint64(ext, 0); hlen = 16 }
                else if (size == 0L) size = len - p
                if (size < hlen) return emptyList()
                if (String(header, 4, 4, Charsets.ISO_8859_1) == "moov") {
                    if (size > MAX_MOOV) return emptyList()
                    val buf = ByteArray(size.toInt()); raf.seek(p); raf.readFully(buf)
                    return parseMp4(buf)
                }
                p += size
            }
        }
        return emptyList()
    }

    // Remote MP4: ranged prefix first; if no moov there, a bounded tail range
    // (moov commonly sits at the end). Never more than ~4 MB per request.
    fun fetchMp4Chapters(http: OkHttpClient, url: String, ua: String): List<Pair<Long, String>> = try {
        fun range(range: String): Pair<ByteArray, String?> {
            http.newCall(Request.Builder().url(url).header("User-Agent", ua).header("Range", range).build()).execute().use { r ->
                if (!r.isSuccessful && r.code != 206) return ByteArray(0) to null
                // Bounded stream read: a server ignoring Range must not be
                // able to force an unbounded body into memory before the cap.
                val stream = r.body?.byteStream() ?: return ByteArray(0) to null
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (total < MAX_MOOV) { val n = stream.read(buf, 0, minOf(buf.size, MAX_MOOV - total)); if (n < 0) break; total += n; out.write(buf, 0, n) }
                return out.toByteArray() to r.header("Content-Range")
            }
        }
        val (prefix, _) = range("bytes=0-${MAX_MOOV - 1}")
        parseMp4(prefix).takeIf { it.isNotEmpty() }?.let { return it }
        // Suffix range for a trailing moov.
        val (tail, _) = range("bytes=-$MAX_MOOV")
        parseMp4(tail)
    } catch (_: Exception) { emptyList() }
}

// Podcasting 2.0 chapters JSON with real JSON parsing (FeedParser's regex
// version is left untouched for its parallel editor; this is the player path).
object PodcastChapterJson {
    fun parse(json: String): List<Pair<Long, String>> {
        val root = try { JSONObject(json) } catch (_: Exception) { return emptyList() }
        val arr = root.optJSONArray("chapters") ?: return emptyList()
        val rows = mutableListOf<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.has("toc") && !c.optBoolean("toc", true)) continue
            if (!c.has("startTime")) continue
            val start = (c.optDouble("startTime", -1.0) * 1000).toLong()
            if (start < 0) continue
            val title = c.optString("title").trim().ifEmpty { "Chapter ${rows.size + 1}" }
            rows += start to title
        }
        return YoutubeText.normalizeChapterPairs(rows)
    }
}
