package org.blindrss.android.cast
import android.content.Context
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Google Cast on the Default Media Receiver: Google's own docs and Cast
// SDK samples initialize with CastMediaControlIntent.
// DEFAULT_MEDIA_RECEIVER_APPLICATION_ID (CC1AD845), which "doesn't
// require registration" — no developer account, no application id of
// Brandon's. (The 0.12-era note "Chromecast needs the owner's Cast
// credentials" was wrong for media casting; a custom receiver would.)
// DLNA/UPnP in Dlna.kt remains for non-Google renderers.
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(com.google.android.gms.cast.CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setCastMediaOptions(CastMediaOptions.Builder().build())
            .build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

object GoogleCast {
    fun context(ctx: Context): CastContext? = try { CastContext.getSharedInstance(ctx) } catch (_: Exception) { null }

    sealed interface LoadOutcome {
        data class Confirmed(val client: RemoteMediaClient) : LoadOutcome
        data class Failed(val reason: String) : LoadOutcome
    }

    // Submit a load at [startMs] and wait until the receiver itself
    // confirms it is playing (or paused there, for a paused handoff).
    // Only a Confirmed result may pause local playback; on timeout the
    // receiver is stopped so nothing starts unexpectedly later, and the
    // caller leaves local playback untouched.
    suspend fun loadConfirmed(
        session: CastSession, url: String, title: String, contentType: String,
        startMs: Long, autoplay: Boolean, timeoutMs: Long = 15_000,
    ): LoadOutcome = withContext(Dispatchers.Main) {
        val client = session.remoteMediaClient
            ?: return@withContext LoadOutcome.Failed("The Cast session has no media client")
        val metadataType = if (contentType.startsWith("video/")) MediaMetadata.MEDIA_TYPE_MOVIE else MediaMetadata.MEDIA_TYPE_MUSIC_TRACK
        val metadata = MediaMetadata(metadataType).apply { putString(MediaMetadata.KEY_TITLE, title) }
        val info = MediaInfo.Builder(url).setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType).setMetadata(metadata).build()
        runCatching {
            client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(autoplay).build())
        }.onFailure { return@withContext LoadOutcome.Failed("The receiver refused the load: ${it.message}") }
        var waited = 0L
        while (waited < timeoutMs) {
            val state = client.mediaStatus?.playerState ?: MediaStatus.PLAYER_STATE_IDLE
            if (state == MediaStatus.PLAYER_STATE_PLAYING || state == MediaStatus.PLAYER_STATE_PAUSED) {
                // The receiver is live: move it to the handoff position, and
                // pause it there when local playback was paused.
                if (startMs > 2_000) runCatching { client.seek(startMs) }
                if (!autoplay) runCatching { client.pause() }
                return@withContext LoadOutcome.Confirmed(client)
            }
            delay(400); waited += 400
        }
        runCatching { client.stop() }
        LoadOutcome.Failed("The receiver did not start playback")
    }

    fun contentTypeFor(url: String, mediaType: String?): String = contentTypeForUrl(url, mediaType)
    val STATE_IDLE: Int = MediaStatus.IDLE_REASON_FINISHED
}

// RemotePlayer over a live RemoteMediaClient: pause, resume and seek go to
// the receiver; position and playing state read its latest media status.
class GoogleRemotePlayer(private val client: RemoteMediaClient) : RemotePlayer {
    @Volatile private var lastPositionMs = 0L
    override fun play() { runCatching { client.play() } }
    override fun pause() { runCatching { client.pause() } }
    override fun seekTo(ms: Long) { lastPositionMs = ms.coerceAtLeast(0); runCatching { client.seek(ms.coerceAtLeast(0)) } }
    override fun positionMs(): Long = client.mediaStatus?.streamPosition?.takeIf { it >= 0 } ?: lastPositionMs
    override fun durationMs(): Long = client.mediaStatus?.mediaInfo?.streamDuration?.takeIf { it > 0 } ?: 0L
    override fun isPlaying(): Boolean = client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING
    override fun stopReceiver() { runCatching { client.stop() } }
}
