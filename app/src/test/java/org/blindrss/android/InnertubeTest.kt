package org.blindrss.android

import org.blindrss.android.playback.YouTubeInnertube
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InnertubeTest {
    private fun response(formats: String, id: String = "dQw4w9WgXcQ") = JSONObject(
        """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$id"},"streamingData":{"adaptiveFormats":$formats}}""")

    @Test fun picksOriginalNonDrcAacThenBitrateAndAddsCpn() {
        val formats = """[
            {"mimeType":"video/mp4","url":"https://v/video?x=1","bitrate":9000000},
            {"mimeType":"audio/mp4","url":"https://v/dub?x=1","bitrate":200000,"audioTrack":{"audioIsDefault":false,"displayName":"French"}},
            {"mimeType":"audio/mp4","url":"https://v/drc?x=1","bitrate":300000,"isDrc":true},
            {"mimeType":"audio/webm","url":"https://v/opus?x=1","bitrate":160000},
            {"mimeType":"audio/mp4","url":"https://v/aac?x=1","bitrate":130000},
            {"mimeType":"audio/mp4","signatureCipher":"s=abc","bitrate":999999}]"""
        assertEquals("https://v/aac?x=1&cpn=N", YouTubeInnertube.pickAudioUrl("dQw4w9WgXcQ", "N", response(formats)))
    }

    @Test fun rejectsUnplayableAndMismatched() {
        assertNull(YouTubeInnertube.pickAudioUrl("dQw4w9WgXcQ", "", JSONObject("""{"playabilityStatus":{"status":"LOGIN_REQUIRED"}}""")))
        assertNull(YouTubeInnertube.pickAudioUrl("dQw4w9WgXcQ", "", response("""[{"mimeType":"audio/mp4","url":"u"}]""", "otherVideo1")))
        assertNull(YouTubeInnertube.pickAudioUrl("dQw4w9WgXcQ", "", response("[]")))
    }
}
