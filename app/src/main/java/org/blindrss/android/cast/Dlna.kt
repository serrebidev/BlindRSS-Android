package org.blindrss.android.cast
import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.URL

data class DlnaDevice(val name: String, val controlUrl: String, val location: String)

// Minimal UPnP AVTransport casting: SSDP discover MediaRenderer, then SOAP
// SetAVTransportURI / Play / Seek / Pause with GetTransportInfo and
// GetPositionInfo confirming state and position. Local playback pauses
// only after the renderer confirms PLAYING (see playConfirmed).
object Dlna {
    private val http = OkHttpClient()
    private const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    suspend fun discover(ctx: Context): List<DlnaDevice> = withContext(Dispatchers.IO) {
        val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("blindrss-dlna")?.apply { setReferenceCounted(false); acquire() }
        val found = mutableMapOf<String, DlnaDevice>()
        try {
            MulticastSocket().use { socket ->
                socket.soTimeout = 3000
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
                val addr = InetAddress.getByName("239.255.255.250")
                socket.send(DatagramPacket(msg.toByteArray(), msg.length, addr, 1900))
                val buf = ByteArray(4096); val start = System.currentTimeMillis()
                while (System.currentTimeMillis() - start < 3500) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { socket.receive(pkt) } catch (_: Exception) { break }
                    val resp = String(pkt.data, 0, pkt.length)
                    val loc = Regex("LOCATION:\\s*(\\S+)", RegexOption.IGNORE_CASE).find(resp)?.groupValues?.get(1) ?: continue
                    if (!found.containsKey(loc)) describe(loc)?.let { found[loc] = it }
                }
            }
        } catch (_: Exception) {} finally { try { lock?.release() } catch (_: Exception) {} }
        found.values.toList()
    }
    // Streamed bounded body read for renderer-supplied responses (a hostile
    // or broken device on the LAN must not force an unbounded allocation).
    private fun boundedText(body: okhttp3.ResponseBody?, maxBytes: Int): String {
        val stream = body?.byteStream() ?: return ""
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
        while (true) { val n = stream.read(buf); if (n < 0) break; total += n
            if (total > maxBytes) throw java.io.IOException("Response too large"); out.write(buf, 0, n) }
        return out.toString("UTF-8")
    }
    private fun describe(location: String): DlnaDevice? {
        return try {
            val xml = http.newCall(Request.Builder().url(location).build()).execute().use { boundedText(it.body, 1_000_000) }
            val name = Regex("<friendlyName>([^<]+)</friendlyName>").find(xml)?.groupValues?.get(1) ?: "DLNA device"
            val services = Regex("<service>([\\s\\S]*?)</service>").findAll(xml).toList()
            var control: String? = null
            for (s in services) { if (s.groupValues[1].contains("AVTransport")) { control = Regex("<controlURL>([^<]+)</controlURL>").find(s.groupValues[1])?.groupValues?.get(1); break } }
            if (control == null) return null
            DlnaDevice(name, URL(URL(location), control).toString(), location)
        } catch (_: Exception) { null }
    }

    // Response body on HTTP success, null on any failure. The outcome
    // queries (transport state, position) need the body, not just a Boolean.
    fun soapRaw(controlUrl: String, action: String, args: String): String? {
        val body = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$SERVICE">$args</u:$action></s:Body></s:Envelope>"""
        return try { http.newCall(Request.Builder().url(controlUrl)
            .header("SOAPACTION", "\"$SERVICE#$action\"")
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .post(body.toRequestBody("text/xml".toMediaType())).build()).execute().use { r -> if (r.isSuccessful) boundedText(r.body, 1_000_000) else null } } catch (_: Exception) { null }
    }
    private fun soap(controlUrl: String, action: String, args: String): Boolean = soapRaw(controlUrl, action, args) != null

    fun escapeXml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    // DIDL-Lite metadata with the item class and protocolInfo matching the
    // actual media, so strict renderers accept video as video.
    fun didlMetadata(mediaUrl: String, title: String, contentType: String): String {
        val cls = if (contentType.startsWith("video/")) "object.item.videoItem" else "object.item.audioItem"
        val inner = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>${escapeXml(title)}</dc:title><upnp:class>$cls</upnp:class><res protocolInfo="http-get:*:$contentType:*">${escapeXml(mediaUrl)}</res></item></DIDL-Lite>"""
        return escapeXml(inner)
    }

    fun seekArgs(ms: Long): String =
        "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${formatRelTime(ms)}</Target>"

    private fun instanceArgs() = "<InstanceID>0</InstanceID>"

    suspend fun transportState(device: DlnaDevice): String? = withContext(Dispatchers.IO) {
        soapRaw(device.controlUrl, "GetTransportInfo", instanceArgs())?.let { parseTransportState(it) }
    }

    // (positionMs, durationMs) from GetPositionInfo; null when the renderer
    // will not answer either field.
    suspend fun positionInfo(device: DlnaDevice): Pair<Long?, Long?>? = withContext(Dispatchers.IO) {
        soapRaw(device.controlUrl, "GetPositionInfo", instanceArgs())?.let { parsePositionInfo(it) }
    }

    suspend fun pause(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) {
        soap(device.controlUrl, "Pause", instanceArgs())
    }
    suspend fun resume(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) {
        soap(device.controlUrl, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
    }
    suspend fun seek(device: DlnaDevice, ms: Long): Boolean = withContext(Dispatchers.IO) {
        soap(device.controlUrl, "Seek", seekArgs(ms))
    }
    suspend fun stop(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) { soap(device.controlUrl, "Stop", instanceArgs()) }

    // Set the URI, play, seek to the handoff position, and confirm via
    // GetTransportInfo that the renderer is actually PLAYING before
    // returning true. A paused handoff pauses the renderer again after
    // confirmation. Any step failing (including an unsupported Seek when a
    // position was requested) stops the renderer and returns false, so the
    // caller leaves local playback exactly as it was.
    suspend fun playConfirmed(
        device: DlnaDevice, mediaUrl: String, title: String, contentType: String,
        startMs: Long, autoplay: Boolean, timeoutMs: Long = 8_000,
    ): Boolean = withContext(Dispatchers.IO) {
        val meta = didlMetadata(mediaUrl, title, contentType)
        if (!soap(device.controlUrl, "SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>${escapeXml(mediaUrl)}</CurrentURI><CurrentURIMetaData>$meta</CurrentURIMetaData>")) return@withContext false
        if (!soap(device.controlUrl, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")) return@withContext false
        if (startMs > 1_000 && !soap(device.controlUrl, "Seek", seekArgs(startMs))) {
            soap(device.controlUrl, "Stop", instanceArgs())
            return@withContext false
        }
        var waited = 0L
        while (waited < timeoutMs) {
            if (transportState(device) == "PLAYING") {
                if (!autoplay) soap(device.controlUrl, "Pause", instanceArgs())
                return@withContext true
            }
            delay(400); waited += 400
        }
        soap(device.controlUrl, "Stop", instanceArgs())
        false
    }

    // Back-compat simple play (no position, no confirmation) kept for any
    // caller that only wants best-effort playback.
    suspend fun play(device: DlnaDevice, mediaUrl: String, title: String): Boolean {
        val ct = contentTypeForUrl(mediaUrl, null)
        return playConfirmed(device, mediaUrl, title, ct, 0, true)
    }
}

// RemotePlayer over DLNA: commands fire on the given scope (the view
// model's), and a poll job refreshes position, duration and playing state
// from the renderer every 2 seconds while attached.
class DlnaRemotePlayer(private val device: DlnaDevice, private val scope: CoroutineScope) : RemotePlayer {
    @Volatile private var posMs = 0L
    @Volatile private var durMs = 0L
    @Volatile private var playing = false
    private var poll: Job? = scope.launch {
        while (isActive) {
            Dlna.positionInfo(device)?.let { (p, d) ->
                p?.let { posMs = it }
                d?.let { durMs = it }
            }
            Dlna.transportState(device)?.let { playing = it == "PLAYING" }
            delay(2_000)
        }
    }
    override fun play() { playing = true; scope.launch { Dlna.resume(device) } }
    override fun pause() { playing = false; scope.launch { Dlna.pause(device) } }
    override fun seekTo(ms: Long) { posMs = ms.coerceAtLeast(0); scope.launch { Dlna.seek(device, ms) } }
    override fun positionMs(): Long = posMs
    override fun durationMs(): Long = durMs
    override fun isPlaying(): Boolean = playing
    override fun stopReceiver() { poll?.cancel(); poll = null; scope.launch { Dlna.stop(device) } }
}
