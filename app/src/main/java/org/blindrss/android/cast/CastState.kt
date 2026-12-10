package org.blindrss.android.cast

import org.blindrss.android.playback.DownloadFormats

// Shared cast playback surface: the surface the existing player controls
// route through while a receiver owns playback. Implementations are the
// Google Cast RemoteMediaClient wrapper (GoogleCast.kt) and the DLNA
// AVTransport poller (Dlna.kt). All calls are fire-and-forget; position and
// playing state come from the receiver on its next status update.

interface RemotePlayer {
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun positionMs(): Long
    fun durationMs(): Long
    fun isPlaying(): Boolean
    fun stopReceiver()
}

// Handoff state machine. Local playback pauses only once the receiver has
// confirmed it is playing (or paused at the handoff position for a paused
// handoff); submitting a load is never enough, and any failure leaves the
// local player exactly as it was. Pure logic, unit-tested with fakes.
enum class HandoffPhase { IDLE, PENDING, ACTIVE }

class HandoffMachine {
    var phase: HandoffPhase = HandoffPhase.IDLE
        private set
    // True only in ACTIVE, i.e. after receiver confirmation.
    val localShouldPause: Boolean get() = phase == HandoffPhase.ACTIVE

    fun submitted(ok: Boolean) { phase = if (ok) HandoffPhase.PENDING else HandoffPhase.IDLE }
    fun confirmed() { if (phase == HandoffPhase.PENDING) phase = HandoffPhase.ACTIVE }
    fun failed() { phase = HandoffPhase.IDLE }
    fun ended() { phase = HandoffPhase.IDLE }
    fun reset() { phase = HandoffPhase.IDLE }
}

fun mayPauseLocal(submitted: Boolean, confirmed: Boolean): Boolean = submitted && confirmed

// ---- UPnP AVTransport REL_TIME helpers (pure) ----

// "HH:MM:SS" for an AVTransport Seek target; negative or unset reads as zero.
fun formatRelTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0)) / 1000
    return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
}

// Parse "HH:MM:SS" (also "MM:SS") into milliseconds. Null on garbage such
// as "NOT_IMPLEMENTED", which some renderers return for live content.
fun parseRelTime(text: String?): Long? {
    val t = text?.trim().orEmpty()
    if (t.isEmpty()) return null
    val parts = t.split(":")
    if (parts.size !in 2..3) return null
    var total = 0L
    for (p in parts) {
        val v = p.toLongOrNull() ?: return null
        if (v < 0) return null
        total = total * 60 + v
    }
    return total * 1000
}

private fun xmlTag(xml: String, tag: String): String? =
    Regex("<$tag>([^<]*)</$tag>").find(xml)?.groupValues?.get(1)?.trim()

// GetPositionInfo response -> (positionMs, durationMs), either side nullable
// inside the pair when the renderer reports NOT_IMPLEMENTED.
fun parsePositionInfo(xml: String): Pair<Long?, Long?> =
    parseRelTime(xmlTag(xml, "RelTime")) to parseRelTime(xmlTag(xml, "TrackDuration"))

fun parseTransportState(xml: String): String? =
    xmlTag(xml, "CurrentTransportState")?.takeIf { it.isNotEmpty() }

// Content type for a cast MediaInfo or DLNA protocolInfo: a declared audio
// or video media type wins, then the known extension from the URL path
// (query strings never count), then a safe audio default.
fun contentTypeForUrl(url: String, mediaType: String?): String {
    val mt = mediaType?.substringBefore(';')?.trim()?.lowercase()
    if (mt != null && (mt.startsWith("audio/") || mt.startsWith("video/"))) return mt
    return DownloadFormats.mimeForExt(DownloadFormats.extFromUrl(url)) ?: "audio/mpeg"
}
