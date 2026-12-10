package org.blindrss.android

import org.blindrss.android.cast.Dlna
import org.blindrss.android.cast.HandoffMachine
import org.blindrss.android.cast.contentTypeForUrl
import org.blindrss.android.cast.formatRelTime
import org.blindrss.android.cast.mayPauseLocal
import org.blindrss.android.cast.parsePositionInfo
import org.blindrss.android.cast.parseRelTime
import org.blindrss.android.cast.parseTransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastStateTest {
    @Test fun relTimeFormatsAndParses() {
        assertEquals("00:00:00", formatRelTime(0))
        assertEquals("00:00:00", formatRelTime(-5_000))
        assertEquals("01:01:01", formatRelTime(3_661_000))
        assertEquals("10:00:00", formatRelTime(36_000_000))
        assertEquals(3_723_000L, parseRelTime("01:02:03"))
        assertEquals(83_000L, parseRelTime("1:23"))
        assertEquals(0L, parseRelTime("00:00:00"))
        assertEquals(3_661_000L, parseRelTime(formatRelTime(3_661_000)))
    }

    @Test fun relTimeRejectsGarbage() {
        assertNull(parseRelTime("NOT_IMPLEMENTED"))
        assertNull(parseRelTime(""))
        assertNull(parseRelTime(null))
        assertNull(parseRelTime("1:2:3:4"))
        assertNull(parseRelTime("-1:00"))
        assertNull(parseRelTime("abc"))
    }

    @Test fun parsesPositionInfoAndTransportState() {
        val xml = """<u:GetPositionInfoResponse><Track>1</Track><TrackDuration>01:30:00</TrackDuration><RelTime>00:12:34</RelTime></u:GetPositionInfoResponse>"""
        val (pos, dur) = parsePositionInfo(xml)
        assertEquals(754_000L, pos)
        assertEquals(5_400_000L, dur)
        val (livePos, liveDur) = parsePositionInfo("<RelTime>NOT_IMPLEMENTED</RelTime><TrackDuration>NOT_IMPLEMENTED</TrackDuration>")
        assertNull(livePos); assertNull(liveDur)
        assertEquals("PLAYING", parseTransportState("<CurrentTransportState>PLAYING</CurrentTransportState>"))
        assertNull(parseTransportState("<other/>"))
    }

    @Test fun handoffPausesLocalOnlyOnConfirmation() {
        val m = HandoffMachine()
        assertFalse(m.localShouldPause)
        m.submitted(true)
        assertFalse("submitted is not confirmed", m.localShouldPause)
        m.confirmed()
        assertTrue(m.localShouldPause)
        m.ended()
        assertFalse(m.localShouldPause)
    }

    @Test fun failedHandoffLeavesLocalPlaying() {
        val m = HandoffMachine()
        m.submitted(true)
        m.failed()
        assertFalse(m.localShouldPause)
        val m2 = HandoffMachine()
        m2.submitted(false)
        assertFalse(m2.localShouldPause)
        assertFalse(mayPauseLocal(true, false))
        assertFalse(mayPauseLocal(false, true))
        assertTrue(mayPauseLocal(true, true))
    }

    @Test fun contentTypeIgnoresQueryStringTraps() {
        assertEquals("audio/mpeg", contentTypeForUrl("https://x/ep.mp3?next=.mp4", null))
        assertEquals("video/mp4", contentTypeForUrl("https://x/V.MP4?token=1", null))
        assertEquals("audio/mp4", contentTypeForUrl("https://x/watch?v=1", "audio/mp4"))
        assertEquals("audio/webm", contentTypeForUrl("https://x/a.webm", null))
        assertEquals("video/mp4", contentTypeForUrl("https://x/a.mp3", "video/mp4"))
        assertEquals("audio/mpeg", contentTypeForUrl("https://x/watch", null))
    }

    @Test fun dlnaMetadataMatchesMediaAndEscapes() {
        val meta = Dlna.didlMetadata("https://x/a.mp4?x=1&y=2", "Tom & Jerry <Ep>", "video/mp4")
        // The outer DIDL-Lite is XML-escaped for CurrentURIMetaData; the
        // escaped form still carries the class, protocolInfo and title.
        assertTrue(meta.contains("videoItem"))
        assertTrue(meta.contains("video/mp4"))
        assertTrue(meta.contains("Tom &amp;amp; Jerry"))
        assertTrue(meta.contains("x=1&amp;amp;y=2"))
        val audio = Dlna.didlMetadata("https://x/a.mp3", "Ep", "audio/mpeg")
        assertTrue(audio.contains("audioItem"))
        assertTrue(audio.contains("audio/mpeg"))
    }

    @Test fun dlnaSeekArgsUseRelTime() {
        val args = Dlna.seekArgs(3_661_000)
        assertTrue(args.contains("<Unit>REL_TIME</Unit>"))
        assertTrue(args.contains("<Target>01:01:01</Target>"))
        assertEquals("<Target>00:00:00</Target>", Dlna.seekArgs(0).substringAfterLast("<InstanceID>0</InstanceID><Unit>REL_TIME</Unit>"))
    }
}
