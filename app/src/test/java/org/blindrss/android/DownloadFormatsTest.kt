package org.blindrss.android

import org.blindrss.android.playback.DownloadFormats
import org.blindrss.android.playback.DownloadKind
import org.blindrss.android.playback.YouTubeInnertube
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadFormatsTest {
    @Test fun extFromUrlUsesPathOnlyAndKnownSet() {
        assertEquals("mp3", DownloadFormats.extFromUrl("https://x/feed/ep.MP3?token=1"))
        assertEquals("m4a", DownloadFormats.extFromUrl("https://x/a/b.m4a#frag"))
        assertNull(DownloadFormats.extFromUrl("https://x/episode?file=a.mp4"))
        assertNull(DownloadFormats.extFromUrl("https://x/episode.xyz"))
        assertNull(DownloadFormats.extFromUrl("https://x/episode."))
        assertNull(DownloadFormats.extFromUrl(""))
    }

    @Test fun deriveExtFallsBackToMediaTypeThenDefault() {
        assertEquals("mp4", DownloadFormats.deriveExt("https://x/watch", "video/mp4"))
        assertEquals("m4a", DownloadFormats.deriveExt("https://x/watch", "audio/mp4"))
        assertEquals("mp3", DownloadFormats.deriveExt("https://x/watch", null))
        assertEquals("mp4", DownloadFormats.deriveExt("https://x/watch.mp4?x=1", null))
        // A known URL extension beats a conflicting declared type.
        assertEquals("mp3", DownloadFormats.deriveExt("https://x/ep.mp3", "audio/mp4"))
    }

    @Test fun mimeForRespectsDeclaredTypeWithinFamily() {
        assertEquals("audio/mp4", DownloadFormats.mimeFor("https://x/watch", "audio/mp4"))
        assertEquals("audio/mpeg", DownloadFormats.mimeFor("https://x/ep.mp3", "audio/mp4"))
        assertEquals("video/mp4", DownloadFormats.mimeFor("https://x/v.mp4", "video/mp4"))
        assertEquals("audio/mpeg", DownloadFormats.mimeFor("https://x/watch", "application/octet-stream"))
        assertEquals("audio/mpeg", DownloadFormats.mimeFor(null, null))
    }

    @Test fun kindOfFromMimeAndExt() {
        assertEquals(DownloadKind.VIDEO, DownloadFormats.kindOf("mp4", null))
        assertEquals(DownloadKind.VIDEO, DownloadFormats.kindOf(null, "video/webm"))
        assertEquals(DownloadKind.AUDIO, DownloadFormats.kindOf("m4a", null))
        assertEquals(DownloadKind.AUDIO, DownloadFormats.kindOf(null, "audio/mpeg"))
    }

    @Test fun presetNormalizeAndProcessingFlag() {
        assertEquals("audio_best", DownloadFormats.preset("nonsense").id)
        assertEquals("audio_best", DownloadFormats.preset(null).id)
        assertTrue(DownloadFormats.preset("video_720").needsProcessing)
        assertTrue(DownloadFormats.preset("audio_mp3_192").needsProcessing)
        assertEquals(192, DownloadFormats.preset("audio_mp3_192").mp3Kbps)
        assertTrue(!DownloadFormats.preset("audio_best").needsProcessing)
    }

    @Test fun cacheKeysSeparateKindsForSamePage() {
        val audio = DownloadFormats.cacheKey("https://youtu.be/x", "audio_best")
        val video = DownloadFormats.cacheKey("https://youtu.be/x", "video_best")
        val mp3 = DownloadFormats.cacheKey("https://youtu.be/x", "audio_mp3_320")
        assertTrue(audio != video && audio != mp3 && video != mp3)
    }

    @Test fun optionsForEnclosureIsAsServedOnly() {
        val (audioOpts, audioNote) = DownloadFormats.optionsFor("https://x/ep.mp3", "audio/mpeg", true, false)
        assertEquals(1, audioOpts.size)
        assertEquals(DownloadKind.AUDIO, audioOpts[0].kind)
        assertTrue(audioOpts[0].talkback.contains("MP3"))
        assertNull(audioNote)
        val (videoOpts, _) = DownloadFormats.optionsFor("https://x/v", "video/mp4", false, false)
        assertEquals(1, videoOpts.size)
        assertEquals(DownloadKind.VIDEO, videoOpts[0].kind)
    }

    @Test fun optionsForUnsupportedPageIsHonest() {
        val (noYtdl, note) = DownloadFormats.optionsFor(null, null, ytdlSupported = false, isWebPage = true)
        assertEquals(listOf("audio_best"), noYtdl.map { it.id })
        assertTrue(note!!.contains("yt-dlp"))
        val (none, noneNote) = DownloadFormats.optionsFor(null, null, ytdlSupported = false, isWebPage = false)
        assertTrue(none.isEmpty())
        assertTrue(noneNote!!.contains("no media link"))
        val (all, _) = DownloadFormats.optionsFor(null, null, ytdlSupported = true, isWebPage = true)
        assertTrue(all.any { it.kind == DownloadKind.VIDEO })
        assertTrue(all.any { it.mp3Kbps == 320 })
    }

    @Test fun pickAudioFromInfoPrefersMp4aAndReadsHeaders() {
        val json = JSONObject("""{"formats":[
            {"url":"https://v/webm","ext":"webm","acodec":"opus","vcodec":"none","abr":160.0,"mimeType":"audio/webm"},
            {"url":"https://v/aac","ext":"m4a","acodec":"mp4a.40.2","vcodec":"none","abr":128.0,"mimeType":"audio/mp4","filesize_approx":4200000,
             "http_headers":{"User-Agent":"UA/1.0","Referer":"https://site.example/"}},
            {"url":"https://v/mp4","ext":"mp4","acodec":"mp4a","vcodec":"avc1","abr":999.0,"mimeType":"video/mp4"}
        ]}""")
        val fmt = DownloadFormats.pickAudioFromInfo(json)!!
        assertEquals("https://v/aac", fmt.url)
        assertEquals("m4a", fmt.ext)
        assertEquals("audio/mp4", fmt.mime)
        assertEquals(128, fmt.bitrateKbps)
        assertEquals(4_200_000L, fmt.fileSizeBytes)
        assertEquals("UA/1.0", fmt.headers["User-Agent"])
        assertNull(DownloadFormats.pickAudioFromInfo(JSONObject("""{"formats":[]}""")))
        assertNull(DownloadFormats.pickAudioFromInfo(JSONObject("{}")))
    }

    @Test fun innertubeTypedPickNamesRealExtension() {
        val data = JSONObject("""{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"dQw4w9WgXcQ"},
            "streamingData":{"adaptiveFormats":[
            {"mimeType":"audio/webm","url":"https://v/opus?x=1","bitrate":160000},
            {"mimeType":"audio/mp4","url":"https://v/aac?x=1","bitrate":130000,"contentLength":"3000000"}]}}""")
        val fmt = YouTubeInnertube.pickAudioFormat("dQw4w9WgXcQ", "N", data)!!
        assertEquals("https://v/aac?x=1&cpn=N", fmt.url)
        assertEquals("m4a", fmt.ext)
        assertEquals("audio/mp4", fmt.mime)
        assertEquals(130, fmt.bitrateKbps)
        assertEquals(3_000_000L, fmt.fileSizeBytes)
        assertTrue(fmt.talkback.contains("M4A"))
    }

    @Test fun resolvedTalkbackDescribesKindQualityAndSize() {
        val fmt = DownloadFormats.pickAudioFromInfo(JSONObject("""{"formats":[
            {"url":"https://v/aac","ext":"m4a","acodec":"mp4a","vcodec":"none","abr":192.0,"mimeType":"audio/mp4","filesize":1500000}]}"""))!!
        assertTrue(fmt.talkback.contains("Audio only"))
        assertTrue(fmt.talkback.contains("192"))
        assertTrue(fmt.talkback.contains("megabytes"))
    }
}
