package org.blindrss.android.playback

import org.json.JSONObject

// Download As presets and typed resolved formats, mirroring the Python
// desktop's core/download_formats.py: stable preset identifiers, an
// MP4-first video ladder (avc1 + mp4a, then any pair, then progressive),
// and audio presets that either keep the served codec (audio_best, no
// re-encode) or re-encode to MP3 through yt-dlp/FFmpeg. Video merges and
// MP3 re-encodes cannot go through DownloadManager (it downloads one URL),
// so those presets run inside yt-dlp itself (see YtdlDownloadWorker).

enum class DownloadKind { AUDIO, VIDEO }

data class DownloadPreset(
    val id: String,
    val kind: DownloadKind,
    val label: String,
    val talkback: String,
    val selector: String,
    val mp3Kbps: Int? = null,
) {
    // True when yt-dlp itself must merge or re-encode to produce this file.
    val needsProcessing: Boolean get() = kind == DownloadKind.VIDEO || mp3Kbps != null
}

data class ResolvedMedia(
    val url: String,
    val ext: String,
    val mime: String,
    val kind: DownloadKind,
    val presetId: String,
    val height: Int? = null,
    val bitrateKbps: Int? = null,
    val fileSizeBytes: Long? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    val talkback: String get() = buildString {
        append(if (kind == DownloadKind.VIDEO) "Video" else "Audio only")
        height?.let { append(", $it pixels high") }
        bitrateKbps?.takeIf { it > 0 }?.let { append(", $it kilobits per second") }
        append(", ${ext.uppercase()} file")
        fileSizeBytes?.takeIf { it > 0 }?.let { append(", about ${DownloadFormats.sizeLabel(it)}") }
    }
}

object DownloadFormats {
    const val DEFAULT_PRESET = "audio_best"

    private const val AVC = "bv*[vcodec^=avc1]"
    private const val AAC = "ba[acodec^=mp4a]"
    private fun videoSelector(cap: Int?): String {
        val c = if (cap == null) "" else "[height<=?$cap]"
        val alts = listOf("$AVC$c+$AAC", "bv*$c+ba", "b$c", "b")
        return alts.distinct().joinToString("/")
    }

    val PRESETS: List<DownloadPreset> = listOf(
        DownloadPreset("video_best", DownloadKind.VIDEO,
            "Video, MP4, best quality",
            "Video, MP4, best quality. A merged MP4 file with sound.",
            videoSelector(null)),
        DownloadPreset("video_max", DownloadKind.VIDEO,
            "Video, highest resolution",
            "Video, highest resolution. May produce an MKV file.",
            "bv*+ba/b"),
        DownloadPreset("video_720", DownloadKind.VIDEO,
            "Video, MP4, up to 720p, smaller",
            "Video, MP4, up to 720 pixels high, smaller file.",
            videoSelector(720)),
        DownloadPreset("video_480", DownloadKind.VIDEO,
            "Video, MP4, up to 480p, smallest",
            "Video, MP4, up to 480 pixels high, smallest video file.",
            videoSelector(480)),
        DownloadPreset("audio_mp3_320", DownloadKind.AUDIO,
            "Audio only, MP3, 320 kbps",
            "Audio only, MP3, 320 kilobits per second.",
            "ba/b", 320),
        DownloadPreset("audio_mp3_192", DownloadKind.AUDIO,
            "Audio only, MP3, 192 kbps",
            "Audio only, MP3, 192 kilobits per second.",
            "ba/b", 192),
        DownloadPreset("audio_mp3_128", DownloadKind.AUDIO,
            "Audio only, MP3, 128 kbps",
            "Audio only, MP3, 128 kilobits per second.",
            "ba/b", 128),
        DownloadPreset("audio_best", DownloadKind.AUDIO,
            "Audio only, best quality, as served",
            "Audio only, best available quality, no re-encoding. M4A or Opus, as served.",
            "bestaudio[ext=m4a]/bestaudio/best[acodec!=none]"),
    )

    fun preset(id: String?): DownloadPreset =
        PRESETS.firstOrNull { it.id == id } ?: PRESETS.first { it.id == DEFAULT_PRESET }

    fun cacheKey(pageUrl: String, presetId: String): String = "$pageUrl|${preset(presetId).id}"

    // ---- Extension and MIME derivation ----
    // A media extension is only trusted when it is in this known set, so a
    // URL ending in ".xyz" or a tracker suffix never names the saved file.
    private val extToMime = linkedMapOf(
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac",
        "ogg" to "audio/ogg", "opus" to "audio/opus", "wav" to "audio/wav",
        "flac" to "audio/flac", "webm" to "audio/webm",
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "mov" to "video/quicktime",
    )
    private val mimeToExt = mapOf(
        "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/mp4" to "m4a",
        "audio/x-m4a" to "m4a", "audio/aac" to "aac", "audio/ogg" to "ogg",
        "audio/opus" to "opus", "audio/wav" to "wav", "audio/x-wav" to "wav",
        "audio/flac" to "flac", "audio/webm" to "webm", "video/webm" to "webm",
        "video/mp4" to "mp4", "video/x-matroska" to "mkv", "video/quicktime" to "mov",
    )
    private val videoExts = setOf("mp4", "mkv", "mov")

    fun mimeForExt(ext: String?): String? = extToMime[ext?.lowercase()]
    fun extForMime(mime: String?): String? =
        mimeToExt[mime?.substringBefore(';')?.trim()?.lowercase()]

    // Extension from the URL path only: query and fragment never count, and
    // the candidate must be a known media extension.
    fun extFromUrl(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#')
        val seg = path.substringAfterLast('/').substringAfterLast('\\')
        val ext = seg.substringAfterLast('.', "").lowercase()
        return ext.takeIf { it in extToMime }
    }

    fun normalizeExt(ext: String?): String? {
        val e = ext?.lowercase()?.trim()?.removePrefix(".") ?: return null
        return e.takeIf { it in extToMime }
    }

    fun kindOf(ext: String?, mime: String?): DownloadKind {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (m.startsWith("video/")) return DownloadKind.VIDEO
        if (m.startsWith("audio/")) return DownloadKind.AUDIO
        return if (ext?.lowercase() in videoExts || ext?.lowercase() == "webm" && m.startsWith("video")) DownloadKind.VIDEO else DownloadKind.AUDIO
    }

    // The extension the saved file will carry: a known URL extension first,
    // then the feed's declared media type, then a safe default per kind.
    fun deriveExt(url: String?, mediaType: String?): String {
        extFromUrl(url.orEmpty())?.let { return it }
        extForMime(mediaType)?.let { return it }
        return if (kindOf(null, mediaType) == DownloadKind.VIDEO) "mp4" else "mp3"
    }

    fun mimeFor(url: String?, mediaType: String?): String {
        // A known URL extension is authoritative: the saved file will carry
        // it, so the MIME must describe that same container.
        mimeForExt(extFromUrl(url.orEmpty()))?.let { return it }
        val mt = mediaType?.substringBefore(';')?.trim()?.lowercase()
        if (mt != null && (mt.startsWith("audio/") || mt.startsWith("video/"))) return mt
        return mimeForExt(deriveExt(url, mediaType)) ?: "audio/mpeg"
    }

    fun sizeLabel(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> "%.1f gigabytes".format(bytes / 1e9)
        bytes >= 1_000_000L -> "%.1f megabytes".format(bytes / 1e6)
        bytes >= 1_000L -> "%.1f kilobytes".format(bytes / 1e3)
        else -> "$bytes bytes"
    }

    // ---- Which presets can be offered for this item, with an honest note
    // for anything the device cannot produce. Returns presets + note. ----
    fun optionsFor(mediaUrl: String?, mediaType: String?, ytdlSupported: Boolean, isWebPage: Boolean): Pair<List<DownloadPreset>, String?> {
        if (mediaUrl != null) {
            // A direct enclosure downloads as served, one file, its own kind.
            val kind = kindOf(extFromUrl(mediaUrl), mimeFor(mediaUrl, mediaType))
            val ext = deriveExt(mediaUrl, mediaType)
            val only = PRESETS.first { it.id == if (kind == DownloadKind.VIDEO) "video_best" else DEFAULT_PRESET }
            val asServed = only.copy(
                label = if (kind == DownloadKind.VIDEO) "Video as served (${ext.uppercase()})" else "Audio as served (${ext.uppercase()})",
                talkback = if (kind == DownloadKind.VIDEO)
                    "Video as served by the feed, ${ext.uppercase()} file. This enclosure has no other format."
                else
                    "Audio as served by the feed, ${ext.uppercase()} file. This enclosure has no other format.")
            return listOf(asServed) to null
        }
        if (!isWebPage) return emptyList<DownloadPreset>() to
            "This article has no media link and is not a page yt-dlp or YouTube can resolve."
        if (!ytdlSupported) return listOf(preset(DEFAULT_PRESET)) to
            "Video and MP3 downloads need yt-dlp, which needs an ARM64 device with Android 11 or newer. " +
            "Audio as served works on this device."
        return PRESETS to null
    }

    // ---- yt-dlp info JSON: pick the best audio-only format. Pure. ----
    fun pickAudioFromInfo(json: JSONObject, presetId: String = DEFAULT_PRESET): ResolvedMedia? {
        val formats = json.optJSONArray("formats") ?: return null
        val candidates = (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
            .filter { f ->
                val acodec = f.optString("acodec")
                f.optString("url").startsWith("http") && acodec.isNotEmpty() && acodec != "none" &&
                    (f.optString("vcodec").equals("none", true) || f.optString("vcodec").isEmpty())
            }
        val best = candidates.maxWithOrNull(compareBy<JSONObject>(
            { it.optString("acodec").startsWith("mp4a") },
            { it.optString("ext") == "m4a" },
            { it.optDouble("abr", 0.0) },
        )) ?: return null
        val url = best.getString("url")
        val mimeRaw = best.optString("mimeType").ifBlank { best.optString("mime_type") }
        val mime = mimeFor(url, mimeRaw.ifBlank { null })
        val ext = normalizeExt(best.optString("ext")) ?: extForMime(mime) ?: deriveExt(url, mime)
        val headers = mutableMapOf<String, String>()
        best.optJSONObject("http_headers")?.let { h ->
            for (k in h.keys()) {
                val v = h.optString(k)
                if (k.isNotBlank() && v.isNotBlank() && '\r' !in k && '\n' !in k && '\r' !in v && '\n' !in v) headers[k] = v
            }
        }
        val size = listOf(best.optLong("filesize", 0L), best.optLong("filesize_approx", 0L)).firstOrNull { it > 0 }
        val abr = best.optDouble("abr", 0.0)
        return ResolvedMedia(url, ext, mime, DownloadKind.AUDIO, preset(presetId).id,
            bitrateKbps = if (abr > 0) abr.toInt() else null,
            fileSizeBytes = size, headers = headers)
    }
}
