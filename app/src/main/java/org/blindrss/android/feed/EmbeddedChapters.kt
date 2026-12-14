package org.blindrss.android.feed

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

// Embedded podcast chapters: ID3v2 CHAP/CTOC (MP3, incl. the v2.2 "CHA"
// form), MP4 `chpl` boxes and QuickTime chapter tracks, and Vorbis-comment
// chapters in Ogg Vorbis / Opus / FLAC (the mutagen-based desktop edition
// exposes the first two families; the Vorbis-comment form follows the
// xiph.org chapter extension spec, which the desktop does not parse).
// Pure parsers take bytes (fixture-tested with synthetic data); the fetch
// helpers bound every read. Remote MP4 moov-at-end is handled with a bounded
// tail range; local files are read by seeking over top-level boxes.
object EmbeddedChapters {
    const val MAX_ID3_TAG = 1_000_000
    const val MAX_MOOV = 4_000_000
    const val MAX_CHAPTERS_FETCH = MAX_MOOV
    // Vorbis/Opus/FLAC comment packets sit at the head of the file.
    const val MAX_COMMENT_BYTES = 1_000_000

    fun isOggOrFlac(url: String?, type: String?): Boolean {
        val path = try { java.net.URI(url ?: return false).path?.lowercase() ?: "" } catch (_: Exception) { return false }
        val t = type?.lowercase()?.substringBefore(';')?.trim()
        return path.endsWith(".ogg") || path.endsWith(".oga") || path.endsWith(".opus") ||
            path.endsWith(".flac") || t == "audio/ogg" || t == "application/ogg" || t == "audio/opus" ||
            t == "audio/flac" || t == "audio/x-flac"
    }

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
    private fun leInt32(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    private fun uint16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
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
        val ver = tag[3].toInt()
        if (ver == 2) return parseId3v22(tag)
        if (ver != 3 && ver != 4) return emptyList()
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

    // ---- ID3v2.2 chapters ----
    // v2.2 frame headers are 6 bytes: a 3-char id and a 3-byte big-endian
    // size, no flag bytes, and there is no extended header. The chapter
    // frame id is "CHA"; its body is the CHAP body (Latin-1 element id,
    // four uint32 times/offsets in ms, then sub-frames), with sub-frames in
    // v2.2 form too, so the title sub-frame is "TT2", not "TIT2". Mutagen
    // (the Python edition's parser) defines no v2.2 subclass of its CHAP
    // frame class, so this follows the v2.2 frame-header spec directly.
    // There is no v2.2 table-of-contents frame: file order is kept.
    private fun parseId3v22(tag: ByteArray): List<Pair<Long, String>> {
        val end = minOf(tag.size, 10 + syncsafe(tag, 6))
        var pos = 10
        val rows = mutableListOf<Pair<Long, String>>()
        while (pos + 6 <= end) {
            if (tag[pos].toInt() == 0) break
            val id = String(tag, pos, 3, Charsets.ISO_8859_1)
            val size = ((tag[pos + 3].toInt() and 0xFF) shl 16) or ((tag[pos + 4].toInt() and 0xFF) shl 8) or (tag[pos + 5].toInt() and 0xFF)
            val start = pos + 6; val stop = start + size
            if (size <= 0 || stop > end) break
            pos = stop
            if (id != "CHA") continue
            val (_, afterId) = terminator(tag, start, 3, stop) // element id is Latin-1
            var p = afterId
            if (p + 16 > stop) continue
            val startMs = uint32(tag, p)
            p += 16 // start, end, start offset, end offset
            var title = ""
            while (p + 6 <= stop) {
                if (tag[p].toInt() == 0) break
                val sid = String(tag, p, 3, Charsets.ISO_8859_1)
                val ssize = ((tag[p + 3].toInt() and 0xFF) shl 16) or ((tag[p + 4].toInt() and 0xFF) shl 8) or (tag[p + 5].toInt() and 0xFF)
                val sstop = p + 6 + ssize
                if (ssize <= 0 || sstop > stop) break
                val sstart = p + 6
                if (sid == "TT2" && sstart < sstop) title = decode(tag, sstart + 1, sstop, tag[sstart].toInt())
                p = sstop
            }
            rows += startMs to title
        }
        val titled = rows.mapIndexed { i, c -> c.first to c.second.ifBlank { "Chapter ${i + 1}" } }
        return YoutubeText.normalizeChapterPairs(titled)
    }

    // ---- Vorbis-comment chapters (Ogg Vorbis / Opus / FLAC) ----
    // The xiph.org chapter extension: CHAPTERnnn holds the start time
    // ("HH:MM:SS.mmm", the hours field optional) and CHAPTERnnnNAME the
    // title, nnn zero-padded. Numbering gaps end nothing; entries are
    // keyed by their numeric suffix, a bad time drops only its own entry,
    // and a missing NAME falls back to "Chapter N" like the other parsers.
    private val chapterKey = Regex("^CHAPTER(\\d+)$")
    private val chapterNameKey = Regex("^CHAPTER(\\d+)NAME$")

    fun chaptersFromVorbisComments(comments: List<Pair<String, String>>): List<Pair<Long, String>> {
        val starts = mutableMapOf<Int, Long>(); val titles = mutableMapOf<Int, String>()
        for ((key, value) in comments) {
            val k = key.trim().uppercase()
            chapterKey.matchEntire(k)?.let { m ->
                val n = m.groupValues[1].toIntOrNull() ?: return@let
                parseChapterClock(value)?.let { starts[n] = it }
            }
            chapterNameKey.matchEntire(k)?.let { m ->
                val n = m.groupValues[1].toIntOrNull() ?: return@let
                titles[n] = value.trim()
            }
        }
        val rows = starts.entries.sortedBy { it.key }.map { (n, start) ->
            start to titles[n].orEmpty().ifBlank { "Chapter ${n + 1}" }
        }
        return YoutubeText.normalizeChapterPairs(rows)
    }

    // "MM:SS" / "MM:SS.mmm" / "H:MM:SS.mmm" to milliseconds, or null.
    private fun parseChapterClock(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.size !in 2..3) return null
        val secParts = parts.last().split(".", ",")
        if (secParts.size !in 1..2) return null
        val whole = parts.dropLast(1).map { it.toLongOrNull() ?: return null } + (secParts[0].toLongOrNull() ?: return null)
        if (whole.any { it < 0 }) return null
        val frac = if (secParts.size == 2) {
            val f = secParts[1]
            if (f.isEmpty() || f.length > 3 || !f.all { it.isDigit() }) return null
            f.padEnd(3, '0').toLong()
        } else 0L
        var secs = 0L; for (v in whole) secs = secs * 60 + v
        return secs * 1000 + frac
    }

    // One Vorbis comment packet body (vendor string + count + length-
    // prefixed "KEY=value" strings, all lengths little-endian uint32).
    // [from] points at the vendor length. Returns the comment pairs, or an
    // empty list when the block is truncated.
    private fun parseVorbisCommentBlock(b: ByteArray, from: Int, to: Int): List<Pair<String, String>> {
        var p = from
        if (p + 4 > to) return emptyList()
        val vendorLen = leInt32(b, p); p += 4
        if (vendorLen < 0 || p + vendorLen + 4 > to) return emptyList()
        p += vendorLen
        val count = leInt32(b, p); p += 4
        if (count < 0 || count > 10_000) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until count) {
            if (p + 4 > to) return emptyList()
            val len = leInt32(b, p); p += 4
            if (len < 0 || p + len > to) return emptyList()
            val entry = String(b, p, len, Charsets.UTF_8); p += len
            val eq = entry.indexOf('=')
            if (eq > 0) out += entry.substring(0, eq) to entry.substring(eq + 1)
        }
        return out
    }

    // FLAC: "fLaC" magic, then metadata blocks (1-byte type/last flag +
    // 3-byte big-endian length); block type 4 is the Vorbis comment.
    fun parseFlac(bytes: ByteArray): List<Pair<Long, String>> {
        if (bytes.size < 8 || String(bytes, 0, 4, Charsets.ISO_8859_1) != "fLaC") return emptyList()
        var p = 4
        while (p + 4 <= bytes.size) {
            val last = bytes[p].toInt() and 0x80 != 0
            val type = bytes[p].toInt() and 0x7F
            val len = ((bytes[p + 1].toInt() and 0xFF) shl 16) or ((bytes[p + 2].toInt() and 0xFF) shl 8) or (bytes[p + 3].toInt() and 0xFF)
            val start = p + 4; val stop = start + len
            if (stop > bytes.size) return emptyList()
            if (type == 4) return chaptersFromVorbisComments(parseVorbisCommentBlock(bytes, start, stop))
            if (last) break
            p = stop
        }
        return emptyList()
    }

    // Ogg container: pages ("OggS" + segment table) are reassembled into
    // packets (a lacing value of 255 continues the packet on the next
    // page). The comment packet is the second Vorbis header packet
    // (\x03"vorbis") or the Opus "OpusTags" packet; both carry a plain
    // Vorbis comment block after their magic.
    fun parseOgg(bytes: ByteArray): List<Pair<Long, String>> {
        if (bytes.size < 27 || String(bytes, 0, 4, Charsets.ISO_8859_1) != "OggS") return emptyList()
        var p = 0; var packet = java.io.ByteArrayOutputStream(); var packets = 0
        while (p + 27 <= bytes.size && packets < 4) {
            if (String(bytes, p, 4, Charsets.ISO_8859_1) != "OggS") break
            val nSeg = bytes[p + 26].toInt() and 0xFF
            val segTable = p + 27; val dataStart = segTable + nSeg
            if (dataStart > bytes.size) break
            var data = dataStart
            var pageDone = true
            for (s in 0 until nSeg) {
                val lace = bytes[segTable + s].toInt() and 0xFF
                if (data + lace > bytes.size) { pageDone = false; break }
                packet.write(bytes, data, lace); data += lace
                if (lace < 255) {
                    val done = packet.toByteArray(); packet = java.io.ByteArrayOutputStream(); packets++
                    chapterCommentsFromPacket(done)?.let { return it }
                }
            }
            if (!pageDone) break
            p = data
        }
        return emptyList()
    }

    // The chapters in one header packet, or null when this packet is not
    // a Vorbis/Opus comment packet.
    private fun chapterCommentsFromPacket(packet: ByteArray): List<Pair<Long, String>>? {
        val magicLen = when {
            packet.size >= 7 && packet[0].toInt() == 3 && String(packet, 1, 6, Charsets.ISO_8859_1) == "vorbis" -> 7
            packet.size >= 8 && String(packet, 0, 8, Charsets.ISO_8859_1) == "OpusTags" -> 8
            else -> return null
        }
        return chaptersFromVorbisComments(parseVorbisCommentBlock(packet, magicLen, packet.size))
    }

    // Sniff-and-parse for a bounded head-of-file window: ID3, FLAC or Ogg.
    fun parseAudioHead(bytes: ByteArray): List<Pair<Long, String>> = when {
        bytes.size >= 4 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "fLaC" -> parseFlac(bytes)
        bytes.size >= 4 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "OggS" -> parseOgg(bytes)
        Id3Notes.tagLength(bytes) > 0 -> parseId3(bytes.copyOf(Id3Notes.tagLength(bytes)))
        else -> emptyList()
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
        val chpl = YoutubeText.normalizeChapterPairs(found)
        if (chpl.isNotEmpty()) return chpl
        // QuickTime chapter track: samples live outside the moov box, at
        // absolute file offsets, so this only yields rows when [bytes] is
        // a whole file (or a prefix containing both moov and the samples).
        // The local-file path re-runs the same sample table over a
        // RandomAccessFile instead of loading the whole file.
        return quickTimeRows(bytes) { off, size ->
            if (off >= 0 && size >= 0 && off + size <= bytes.size) bytes.copyOfRange(off.toInt(), (off + size).toInt()) else null
        }
    }

    // ---- MP4 QuickTime chapter track ----
    // Distinct from the Nero `chpl` atom: a separate text track holds one
    // text sample per chapter, and the media track points at it with a
    // `tref`/`chap` track reference (a list of track ids). A chapter
    // sample's start is the cumulative `stts` delta sum on the chapter
    // track's own `mdhd` timescale; its bytes sit at the offset the
    // stsc/stco/stsz tables compute, as a uint16 length + UTF-8 text
    // (QuickTime text sample format; any style box after the text is
    // ignored). Only `chap`-referenced tracks are read, per the spec.
    private class QtTrack {
        var id = -1L
        var timescale = 0L
        val chapRefs = mutableListOf<Long>()
        var stts = emptyList<Pair<Long, Long>>() // (sample count, delta)
        var chunkOffsets = emptyList<Long>()
        var sampleSizes = emptyList<Int>()
        var stsc = emptyList<Triple<Long, Long, Long>>() // (first chunk, samples per chunk, description)
    }

    private fun collectQtTracks(b: ByteArray): List<QtTrack> {
        val tracks = mutableListOf<QtTrack>()
        fun walk(from: Int, to: Int, depth: Int, track: QtTrack?) {
            var p = from
            while (p + 8 <= to && depth < 8) {
                var size = uint32(b, p); val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) { if (p + 16 > to) return; size = uint64(b, p + 8); header = 16 }
                else if (size == 0L) size = (to - p).toLong()
                if (size < header.toLong() || p + size > to + 8) return
                val body = p + header; val bodyEnd = minOf(to, p + size.toInt())
                when (type) {
                    "trak" -> { val t = QtTrack(); tracks += t; walk(body, bodyEnd, depth + 1, t) }
                    "moov", "mdia", "minf", "stbl", "tref", "edts", "udta" -> walk(body, bodyEnd, depth + 1, track)
                    "meta" -> walk(body + 4, bodyEnd, depth + 1, track)
                    "tkhd" -> if (track != null) {
                        val v = b[body].toInt()
                        val off = if (v == 1) body + 20 else body + 12
                        if (off + 4 <= bodyEnd) track.id = uint32(b, off)
                    }
                    "chap" -> if (track != null) {
                        var q = body; while (q + 4 <= bodyEnd) { track.chapRefs += uint32(b, q); q += 4 }
                    }
                    "mdhd" -> if (track != null) {
                        val v = b[body].toInt()
                        val off = if (v == 1) body + 20 else body + 12
                        if (off + 4 <= bodyEnd) track.timescale = uint32(b, off)
                    }
                    "stts" -> if (track != null && body + 8 <= bodyEnd) {
                        val count = uint32(b, body + 4)
                        if (count <= 10_000) track.stts = (0 until count.toInt()).mapNotNull { i ->
                            val o = body + 8 + i * 8; if (o + 8 <= bodyEnd) uint32(b, o) to uint32(b, o + 4) else null
                        }
                    }
                    "stco" -> if (track != null && body + 8 <= bodyEnd) {
                        val count = uint32(b, body + 4)
                        if (count <= 10_000) track.chunkOffsets = (0 until count.toInt()).mapNotNull { i ->
                            val o = body + 8 + i * 4; if (o + 4 <= bodyEnd) uint32(b, o) else null
                        }
                    }
                    "co64" -> if (track != null && body + 8 <= bodyEnd) {
                        val count = uint32(b, body + 4)
                        if (count <= 10_000) track.chunkOffsets = (0 until count.toInt()).mapNotNull { i ->
                            val o = body + 8 + i * 8; if (o + 8 <= bodyEnd) uint64(b, o) else null
                        }
                    }
                    "stsz" -> if (track != null && body + 12 <= bodyEnd) {
                        val uniform = uint32(b, body + 4); val count = uint32(b, body + 8)
                        if (count <= 10_000) track.sampleSizes = if (uniform > 0) List(count.toInt()) { uniform.toInt() }
                            else (0 until count.toInt()).mapNotNull { i ->
                                val o = body + 12 + i * 4; if (o + 4 <= bodyEnd) uint32(b, o).toInt() else null
                            }
                    }
                    "stsc" -> if (track != null && body + 8 <= bodyEnd) {
                        val count = uint32(b, body + 4)
                        if (count <= 10_000) track.stsc = (0 until count.toInt()).mapNotNull { i ->
                            val o = body + 8 + i * 12
                            if (o + 12 <= bodyEnd) Triple(uint32(b, o), uint32(b, o + 4), uint32(b, o + 8)) else null
                        }
                    }
                }
                p += size.toInt()
            }
        }
        walk(0, b.size, 0, null)
        return tracks
    }

    // (startMs, absolute file offset, size) per chapter sample, from the
    // sample tables of every `chap`-referenced track in a moov window.
    private fun quickTimeChapterSamples(moov: ByteArray): List<Triple<Long, Long, Int>> {
        val tracks = collectQtTracks(moov)
        val referenced = tracks.flatMap { it.chapRefs }.toSet()
        if (referenced.isEmpty()) return emptyList()
        val out = mutableListOf<Triple<Long, Long, Int>>()
        for (track in tracks) {
            if (track.id !in referenced || track.timescale <= 0 || track.sampleSizes.isEmpty() || track.chunkOffsets.isEmpty()) continue
            // Sample start times: cumulative stts deltas.
            val starts = mutableListOf<Long>()
            var at = 0L
            for ((count, delta) in track.stts) {
                var i = 0L; while (i < count && starts.size < 10_000) { starts += at; at += delta; i++ }
            }
            // Sample offsets: chunks in order, samples packed inside each.
            val offsets = mutableListOf<Long>()
            var sampleIdx = 0
            for (chunkIdx in track.chunkOffsets.indices) {
                val chunkNo = chunkIdx + 1L
                val perChunk = track.stsc.lastOrNull { it.first <= chunkNo }?.second?.toInt() ?: 1
                var off = track.chunkOffsets[chunkIdx]
                var j = 0; while (j < perChunk && sampleIdx < track.sampleSizes.size) {
                    offsets += off; off += track.sampleSizes[sampleIdx]; sampleIdx++; j++
                }
            }
            val n = minOf(track.sampleSizes.size, minOf(starts.size, offsets.size))
            for (i in 0 until n) out += Triple(starts[i] * 1000 / track.timescale, offsets[i], track.sampleSizes[i])
        }
        return out.take(500)
    }

    private fun decodeTextSample(sample: ByteArray): String {
        if (sample.size >= 2) {
            val len = uint16(sample, 0)
            if (len in 1..sample.size - 2) return String(sample, 2, len, Charsets.UTF_8).trim().trimEnd('\u0000').trim()
        }
        return String(sample, Charsets.UTF_8).replace('\u0000', ' ').trim()
    }

    private fun quickTimeRows(moov: ByteArray, readSample: (Long, Int) -> ByteArray?): List<Pair<Long, String>> {
        val rows = mutableListOf<Pair<Long, String>>()
        for ((startMs, off, size) in quickTimeChapterSamples(moov)) {
            if (size <= 0 || size > 8192) continue
            val sample = readSample(off, size) ?: continue
            rows += startMs to decodeTextSample(sample)
        }
        val titled = rows.mapIndexed { i, c -> c.first to c.second.ifBlank { "Chapter ${i + 1}" } }
        return YoutubeText.normalizeChapterPairs(titled)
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

    // One ranged GET capped at the comment-packet bound (1 MB), sniffed as
    // FLAC / Ogg Vorbis / Opus / ID3 by magic, never by file name.
    fun fetchVorbisChapters(http: OkHttpClient, url: String, ua: String): List<Pair<Long, String>> = try {
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).header("Range", "bytes=0-${MAX_COMMENT_BYTES - 1}").build())
            .execute().use { r ->
                if (!r.isSuccessful && r.code != 206) return emptyList()
                val stream = r.body?.byteStream() ?: return emptyList()
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (total < MAX_COMMENT_BYTES) { val n = stream.read(buf, 0, minOf(buf.size, MAX_COMMENT_BYTES - total)); if (n < 0) break; total += n; out.write(buf, 0, n) }
                parseAudioHead(out.toByteArray())
            }
    } catch (_: Exception) { emptyList() }

    fun chaptersFromLocalFile(file: File, isMp4File: Boolean): List<Pair<Long, String>> = try {
        if (isMp4File) chaptersFromLocalMp4(file) else {
            val bytes = file.inputStream().use { val buf = ByteArray(MAX_COMMENT_BYTES); var got = 0; while (got < buf.size) { val n = it.read(buf, got, buf.size - got); if (n < 0) break; got += n }; buf.copyOf(got) }
            parseAudioHead(bytes)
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
                    val parsed = parseMp4(buf)
                    if (parsed.isNotEmpty()) return parsed
                    // QuickTime chapter samples live in mdat, outside the
                    // moov window parseMp4 could see: seek to each sample.
                    return quickTimeRows(buf) { off, size ->
                        if (off < 0 || size < 0 || off + size > len) null
                        else { val s = ByteArray(size); raf.seek(off); raf.readFully(s); s }
                    }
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
