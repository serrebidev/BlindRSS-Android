package org.blindrss.android.playback
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.blindrss.android.cast.RemotePlayer
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.DownloadEntity
import org.blindrss.android.data.PlaybackStateEntity
import org.blindrss.android.data.Repository
import java.io.File
import java.io.IOException

// Background audio: the one process-wide ExoPlayer is wrapped in a MediaSession here. Media3 keeps this service
// in the foreground while playing and provides the media notification, lock screen and headset button controls.
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(this, 0, Intent(this, org.blindrss.android.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, PlayerController.get(this).exo).setSessionActivity(open).build()
    }
    override fun onGetSession(info: MediaSession.ControllerInfo): MediaSession? = session
    // Swiping the app away keeps audio playing; the service only goes when nothing is playing.
    override fun onTaskRemoved(rootIntent: Intent?) { val p = session?.player; if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf() }
    override fun onDestroy() { session?.release(); session = null; super.onDestroy() }
}

data class QueueEntry(val articleId: String, val title: String)

/** The fixed large seek step in milliseconds (60 seconds). */
const val SEEK_BIG_MS = 60_000L

/** Parse a "jump to time" entry into milliseconds: plain seconds ("90"),
 * mm:ss ("1:23") or h:mm:ss ("1:23:45"). Null on invalid input. */
fun parseJumpToMs(text: String?): Long? {
    val t = (text ?: "").trim()
    if (t.isEmpty()) return null
    val parts = t.split(":")
    if (parts.size > 3) return null
    var total = 0L
    for (part in parts) {
        val v = part.trim().toLongOrNull() ?: return null
        if (v < 0) return null
        total = total * 60 + v
    }
    return total * 1000
}

// One per process (the service and every screen share it). The ExoPlayer playlist is the Up next queue; it is
// saved on every change and restored, paused, at the next launch. Positions are saved while playing.
class PlayerController private constructor(private val ctx: Context, private val repo: Repository) {
    companion object {
        @Volatile private var inst: PlayerController? = null
        fun get(ctx: Context): PlayerController = inst ?: synchronized(this) { inst ?: PlayerController(ctx.applicationContext, Repository(ctx.applicationContext)).also { inst = it } }
        const val BACK_MS = 10_000L; const val FORWARD_MS = 30_000L
    }
    // "ytdl:<page url>" items (YouTube and other sites without a direct audio link) are resolved by yt-dlp on
    // ExoPlayer's loading thread, only when the item actually loads.
    private val sources = DefaultMediaSourceFactory(ResolvingDataSource.Factory(DefaultDataSource.Factory(ctx)) { spec ->
        if (spec.uri.scheme == Ytdl.SCHEME) spec.withUri(Uri.parse(Ytdl.streamUrlBlocking(ctx, spec.uri.schemeSpecificPart))) else spec })
    val exo: ExoPlayer = ExoPlayer.Builder(ctx).setMediaSourceFactory(sources)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true) // audio focus
        .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
        .setWakeMode(C.WAKE_MODE_NETWORK) // keep streaming with the screen off
        .setSeekBackIncrementMs(BACK_MS).setSeekForwardIncrementMs(FORWARD_MS).build()
    // The handler matters: this scope does the playback bookkeeping
    // (position saves, queue saves, played marks) on timers and player
    // callbacks. Without it, one failed database or settings write in
    // that bookkeeping reached the default handler and crashed the app
    // mid-listen; now it is recorded to the crash report instead.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + org.blindrss.android.CrashLog.handler(ctx))
    private val _title = MutableStateFlow(""); val title: StateFlow<String> = _title
    private val _playing = MutableStateFlow(false); val playing: StateFlow<Boolean> = _playing
    private val _speed = MutableStateFlow(1f); val speed: StateFlow<Float> = _speed
    private val _seekMs = MutableStateFlow(10_000L); val seekMs: StateFlow<Long> = _seekMs
    private val _sleepAt = MutableStateFlow(0L); val sleepAt: StateFlow<Long> = _sleepAt
    private val _stopAtEnd = MutableStateFlow(false); val stopAtEnd: StateFlow<Boolean> = _stopAtEnd
    private val _queue = MutableStateFlow<List<QueueEntry>>(emptyList()); val queue: StateFlow<List<QueueEntry>> = _queue
    private val _index = MutableStateFlow(-1); val index: StateFlow<Int> = _index
    private val _error = MutableStateFlow(""); val error: StateFlow<String> = _error
    // While a cast receiver owns playback, the transport controls below route
    // to it (see cast/CastState.kt RemotePlayer) and the local player stays
    // paused at the handoff position. Null again once the handoff ends.
    private val _casting = MutableStateFlow(false); val casting: StateFlow<Boolean> = _casting
    var remotePlayer: RemotePlayer? = null
        private set
    fun attachRemote(r: RemotePlayer) { remotePlayer = r; _casting.value = true }
    fun detachRemote() { remotePlayer = null; _casting.value = false }
    private var sleepJob: Job? = null
    private val _chapters = MutableStateFlow<List<org.blindrss.android.data.ChapterEntity>>(emptyList()); val chaptersFlow: StateFlow<List<org.blindrss.android.data.ChapterEntity>> = _chapters
    private val _chaptersLoading = MutableStateFlow(false); val chaptersLoading: StateFlow<Boolean> = _chaptersLoading
    private var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var eq: android.media.audiofx.Equalizer? = null
    private var sponsorSegments: List<Pair<Long, Long>> = emptyList()
    // True while read aloud owns the player: its parts are not episodes (no resume, no played marks, queue not saved).
    private var spoken = false
    // Set by read aloud to move on when a spoken article ends; any episode playback clears it.
    var onEnded: (() -> Unit)? = null
    private var currentEpisode: String? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var ticks = 0
    private val tick = object : Runnable { override fun run() {
        if (exo.isPlaying) { val pos = exo.currentPosition
            sponsorSegments.firstOrNull { pos >= it.first && pos < it.second - 500 }?.let { exo.seekTo(it.second) }
            if (++ticks % 20 == 0) scope.launch { saveState() } } // every 10 s
        mainHandler.postDelayed(this, 500) } }

    init {
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(p: Boolean) { _playing.value = p; if (p) _error.value = "" else scope.launch { saveState() } }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    if (!spoken) currentEpisode?.let { markPlayed(it) }
                    if (_stopAtEnd.value) { exo.pause(); _stopAtEnd.value = false }
                }
                started(item); syncQueue()
            }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) { syncQueue() }
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED) return
                if (!spoken) { currentEpisode?.let { markPlayed(it) }; _stopAtEnd.value = false }
                onEnded?.invoke()
            }
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
                _error.value = "Playback failed: ${e.cause?.message ?: e.errorCodeName}"
            }
        })
        scope.launch { try { exo.skipSilenceEnabled = repo.settings.skipSilence.first(); setSpeed(repo.settings.playbackSpeed.first())
            applySeekInterval(repo.settings.seekIntervalMs.first())
            val bands = repo.settings.eqBands.first(); val enabled = repo.settings.eqEnabled.first()
            if (enabled || bands.isNotEmpty()) applyEqualizer(enabled, bands) } catch (_: Exception) {}
            restoreQueue() }
        mainHandler.post(tick)
    }
    // Binding a controller starts PlaybackService, which then owns the foreground notification while playing.
    private fun connect() { if (connection == null) connection = MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))).buildAsync() }

    private fun started(item: MediaItem?) {
        if (spoken) return
        currentEpisode = item?.mediaId?.takeIf { it.isNotEmpty() }
        _title.value = item?.mediaMetadata?.title?.toString().orEmpty()
        _chapters.value = emptyList(); sponsorSegments = emptyList()
        val id = currentEpisode ?: run { _chaptersLoading.value = false; return }
        _chaptersLoading.value = true
        scope.launch {
            val a = repo.articles.byId(id) ?: run { if (currentEpisode == id) _chaptersLoading.value = false; return@launch }
            val loaded = repo.ensureChapters(a)
            // Switching episodes during a slow load must not install the
            // previous episode's chapters.
            if (currentEpisode == id) { _chapters.value = loaded; _chaptersLoading.value = false }
            loadSponsorBlock(a.url)
            // Resume where this episode was left, unless it was finished.
            val saved = repo.misc.playback(id)
            if (saved != null && !saved.completed && saved.positionMs > 5_000 && exo.currentMediaItem?.mediaId == id && exo.currentPosition < 2_000) exo.seekTo(saved.positionMs)
        }
    }
    private fun syncQueue() {
        if (spoken) return
        _queue.value = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).let { m -> QueueEntry(m.mediaId, m.mediaMetadata.title?.toString().orEmpty()) } }
        _index.value = exo.currentMediaItemIndex
        val ids = _queue.value.map { it.articleId }; val i = _index.value
        scope.launch { repo.settings.saveQueue(ids, i) }
    }
    private fun markPlayed(id: String) { scope.launch {
        repo.misc.upsertPlayback(PlaybackStateEntity(id, 0, 0, true))
        repo.articles.byId(id)?.let { if (!it.isRead) { repo.articles.setRead(id, true); repo.pushRead(it, true) } } } }

    private suspend fun itemFor(a: ArticleEntity): MediaItem {
        val local = repo.misc.download(a.id)?.filePath?.let { File(it) }?.takeIf { it.exists() }
        val feed = repo.feeds.byId(a.feedId)?.title
        val uri = when { local != null -> Uri.fromFile(local); a.mediaUrl != null -> Uri.parse(a.mediaUrl); else -> Ytdl.uriFor(a.url) }
        // Name a local file's real type so other players and share/export agree.
        val localMime = local?.let { DownloadFormats.mimeForExt(it.extension) }
        return MediaItem.Builder().setMediaId(a.id).setUri(uri).apply { localMime?.let { setMimeType(it) } }
            .setMediaMetadata(MediaMetadata.Builder().setTitle(a.title).setArtist(feed).setAlbumTitle(feed).build()).build()
    }
    private fun leaveSpoken() { if (spoken) { spoken = false; onEnded = null; exo.clearMediaItems() } }
    // Play now: replaces the current episode and keeps the rest of Up next.
    suspend fun play(a: ArticleEntity) {
        remotePlayer?.let { runCatching { it.stopReceiver() }; detachRemote() }
        connect(); saveState(); leaveSpoken(); _error.value = ""
        val existing = (0 until exo.mediaItemCount).firstOrNull { exo.getMediaItemAt(it).mediaId == a.id }
        if (existing != null) exo.seekTo(existing, C.TIME_UNSET)
        else if (exo.mediaItemCount == 0) exo.setMediaItem(itemFor(a))
        else { val cur = exo.currentMediaItemIndex; exo.addMediaItem(cur + 1, itemFor(a)); exo.seekTo(cur + 1, C.TIME_UNSET); exo.removeMediaItem(cur) }
        exo.prepare(); exo.play()
    }
    suspend fun playNext(a: ArticleEntity) { leaveSpoken(); removeById(a.id)
        if (exo.mediaItemCount == 0) { exo.setMediaItem(itemFor(a)); exo.prepare() } else exo.addMediaItem(exo.currentMediaItemIndex + 1, itemFor(a)) }
    suspend fun enqueue(a: ArticleEntity) { leaveSpoken(); if ((0 until exo.mediaItemCount).any { exo.getMediaItemAt(it).mediaId == a.id }) return
        exo.addMediaItem(itemFor(a)); if (exo.mediaItemCount == 1) exo.prepare() }
    private fun removeById(id: String) { (0 until exo.mediaItemCount).firstOrNull { exo.getMediaItemAt(it).mediaId == id && it != exo.currentMediaItemIndex }?.let { exo.removeMediaItem(it) } }
    // Bulk delete drops queued episodes so deleted articles do not play from
    // Up next; the currently playing item is left playing.
    fun removeArticle(id: String) { removeById(id) }
    fun removeAt(i: Int) { if (i in 0 until exo.mediaItemCount) exo.removeMediaItem(i) }
    fun playAt(i: Int) { if (i in 0 until exo.mediaItemCount) { remotePlayer?.let { runCatching { it.stopReceiver() }; detachRemote() }; connect(); exo.seekTo(i, C.TIME_UNSET); exo.prepare(); exo.play() } }
    fun moveUp(i: Int) { if (i in 1 until exo.mediaItemCount) exo.moveMediaItem(i, i - 1) }
    fun clearQueue() { scope.launch { saveState() }; exo.stop(); exo.clearMediaItems() }
    private suspend fun restoreQueue() {
        val (ids, i) = repo.settings.savedQueue(); if (ids.isEmpty() || exo.mediaItemCount > 0) return
        val items = ids.mapNotNull { id -> repo.articles.byId(id)?.let { itemFor(it) } }; if (items.isEmpty()) return
        exo.setMediaItems(items, i.coerceIn(0, items.size - 1), C.TIME_UNSET); exo.playWhenReady = false; exo.prepare()
    }

    // Read aloud: first audio part now, later parts appended as they are synthesized.
    fun playSpoken(articleId: String, title: String, first: File) {
        connect(); scope.launch { saveState() }; spoken = true; currentEpisode = null; _title.value = title; _chapters.value = emptyList(); _chaptersLoading.value = false; sponsorSegments = emptyList()
        exo.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(first)).setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()); exo.prepare(); exo.play()
    }
    // If playback already ran out while this part was being made, continue from it.
    fun appendSpoken(part: File) {
        exo.addMediaItem(MediaItem.Builder().setUri(Uri.fromFile(part)).setMediaMetadata(MediaMetadata.Builder().setTitle(_title.value).build()).build())
        if (exo.playbackState == Player.STATE_ENDED) { exo.seekTo(exo.mediaItemCount - 1, 0); exo.play() }
    }
    fun isEnded() = exo.playbackState == Player.STATE_ENDED

    fun setSkipSilence(on: Boolean) { exo.skipSilenceEnabled = on; scope.launch { repo.settings.setSkipSilence(on) } }
    fun applyEqualizer(enabled: Boolean, bands: List<Int>) {
        try { if (eq == null) eq = android.media.audiofx.Equalizer(0, exo.audioSessionId)
            eq!!.enabled = enabled
            val n = minOf(eq!!.numberOfBands.toInt(), bands.size)
            for (i in 0 until n) { val range = eq!!.getBandLevelRange(); eq!!.setBandLevel(i.toShort(), bands[i].coerceIn(range[0].toInt(), range[1].toInt()).toShort()) }
            scope.launch { repo.settings.setEq(enabled, bands) }
        } catch (_: Exception) {}
    }
    suspend fun loadSponsorBlock(articleUrl: String) {
        sponsorSegments = emptyList()
        // The settings read lives inside the try: it used to sit outside,
        // so a settings failure aborted the caller's launch (and, before
        // the scope handler, crashed the app) before resume could run.
        try { if (!repo.settings.sponsorBlock.first()) return
        val vid = Regex("(?:v=|youtu\\.be/|/shorts/)([\\w-]{11})").find(articleUrl)?.groupValues?.get(1) ?: return
        val json = withContext(Dispatchers.IO) {
            val conn = (java.net.URL("https://sponsor.ajay.app/api/skipSegments?videoID=$vid&categories=[%22sponsor%22,%22selfpromo%22,%22interaction%22]").openConnection() as java.net.HttpURLConnection)
                .apply { connectTimeout = 10_000; readTimeout = 15_000; requestMethod = "GET" }
            conn.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (true) { val n = stream.read(buf); if (n < 0) break; total += n
                    if (total > 256_000) throw java.io.IOException("SponsorBlock response too large"); out.write(buf, 0, n) }
                out.toString("UTF-8") } }
            sponsorSegments = Regex("\"segment\"\\s*:\\s*\\[\\s*([0-9.]+)\\s*,\\s*([0-9.]+)\\s*\\]").findAll(json).map { (it.groupValues[1].toDouble() * 1000).toLong() to (it.groupValues[2].toDouble() * 1000).toLong() }.toList()
        } catch (_: Exception) {}
    }
    fun toggle() { connect(); val r = remotePlayer
        if (r != null) { if (r.isPlaying()) r.pause() else r.play(); return }
        if (exo.isPlaying) exo.pause() else { if (exo.playbackState == Player.STATE_IDLE) exo.prepare(); exo.play() } }
    fun back() = seekTo((position() - _seekMs.value).coerceAtLeast(0))
    fun forward() { val d = duration(); val t = position() + _seekMs.value; seekTo(if (d > 0) minOf(t, d) else t) }
    /** Apply the user-configured seek step and save it. */
    fun applySeekInterval(ms: Long) {
        val v = ms.coerceIn(1_000L, 600_000L)
        _seekMs.value = v
        scope.launch { repo.settings.setSeekIntervalMs(v) }
    }
    /** Fixed 60-second steps, independent of the configured step. */
    fun back60() = seekTo((position() - SEEK_BIG_MS).coerceAtLeast(0))
    fun forward60() { val d = duration(); val t = position() + SEEK_BIG_MS; seekTo(if (d > 0) minOf(t, d) else t) }
    /** Jump to an absolute position (the Jump to Time dialog). */
    fun jumpTo(ms: Long) = seekTo(ms.coerceAtLeast(0))
    fun nextEpisode() { if (exo.hasNextMediaItem()) exo.seekToNextMediaItem() }
    fun previousEpisode() = exo.seekToPreviousMediaItem()
    fun seekTo(ms: Long) { val r = remotePlayer; if (r != null) r.seekTo(ms.coerceAtLeast(0)) else exo.seekTo(ms) }
    // Speed stays a local setting while casting: neither receiver path here
    // applies a rate, and the player screen says so while casting.
    fun setSpeed(s: Float) { _speed.value = s; exo.setPlaybackSpeed(s) }
    fun position() = remotePlayer?.positionMs() ?: exo.currentPosition
    fun duration() = remotePlayer?.durationMs()?.coerceAtLeast(0) ?: exo.duration.coerceAtLeast(0)
    // minutes > 0: pause after that long. -1: pause when this episode ends. 0: off.
    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel(); _sleepAt.value = 0; _stopAtEnd.value = minutes == -1
        if (minutes <= 0) return
        _sleepAt.value = System.currentTimeMillis() + minutes * 60000L
        sleepJob = scope.launch { delay(minutes * 60000L); remotePlayer?.pause() ?: exo.pause(); _sleepAt.value = 0 }
    }
    fun chapterList() = _chapters.value
    fun currentId(): String? = currentEpisode
    // Chapter seeks go through seekTo() so they drive the cast receiver while
    // attached (cast #12), clamped with the remote-aware duration() rather
    // than the local exo duration; next/prev indexes come from ChapterLogic.
    fun seekChapter(i: Int) { _chapters.value.getOrNull(i)?.let { seekTo(ChapterLogic.clampSeek(it.startMs, duration())) } }
    fun nextChapter() { val list = _chapters.value; ChapterLogic.nextIndex(list.map { it.startMs }, position()).takeIf { it >= 0 }?.let { seekChapter(it) } }
    fun prevChapter() { val list = _chapters.value; if (list.isNotEmpty()) seekChapter(ChapterLogic.prevIndex(list.map { it.startMs }, position())) }
    suspend fun saveState() {
        val id = currentEpisode ?: return; val dur = duration(); val pos = position()
        if (dur > 0 && pos > dur - 30_000) return // near the end: the end handler marks it played
        repo.misc.upsertPlayback(PlaybackStateEntity(id, pos, dur.coerceAtLeast(0), false))
    }
}

// Episode downloads: one file per article, named for its real extension.
// Single-stream downloads (feed enclosures and audio as served by a page)
// go through Android's DownloadManager, which continues with the app
// closed and shows progress. Presets yt-dlp must merge or re-encode (video,
// MP3) run in YtdlDownloadWorker instead. DownloadDoneReceiver records each
// finished file and replaces any previous kind's file; failures read
// COLUMN_REASON and are surfaced in-app, not only in the system notification.
object Downloads {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("downloads", Context.MODE_PRIVATE)

    // Recent failure announcements, newest last. The view model announces new
    // entries; the player screen also lists them under Downloads.
    private val _failures = MutableStateFlow<List<String>>(emptyList())
    val failures: StateFlow<List<String>> = _failures
    fun recordFailure(message: String) { _failures.value = (_failures.value + message).takeLast(20) }

    suspend fun enqueue(ctx: Context, a: ArticleEntity) = enqueue(ctx, a, DownloadFormats.DEFAULT_PRESET)

    suspend fun enqueue(ctx: Context, a: ArticleEntity, presetId: String) {
        val preset = DownloadFormats.preset(presetId)
        if (a.mediaUrl != null) {
            val ext = DownloadFormats.deriveExt(a.mediaUrl, a.mediaType)
            val mime = DownloadFormats.mimeFor(a.mediaUrl, a.mediaType)
            val kind = DownloadFormats.kindOf(ext, mime)
            if (preset.kind == DownloadKind.VIDEO && kind == DownloadKind.AUDIO)
                throw IOException("This episode is audio only (${ext.uppercase()}). No video download is available for it.")
            if (preset.kind == DownloadKind.AUDIO && kind == DownloadKind.VIDEO)
                throw IOException("This episode media is video (${ext.uppercase()}). Download it as video.")
            if (preset.mp3Kbps != null)
                throw IOException("This enclosure downloads as served (${ext.uppercase()}). MP3 conversion is only available for web pages.")
            enqueueDm(ctx, a, a.mediaUrl, ext, mime, emptyMap())
            return
        }
        val isYouTube = org.blindrss.android.feed.YoutubeText.isVideoUrl(a.url)
        if (!Ytdl.supported() && !isYouTube)
            throw IOException("No episode audio to download. This page needs yt-dlp, which needs an ARM64 device with Android 11 or newer.")
        if (preset.needsProcessing) {
            if (!Ytdl.supported())
                throw IOException("${preset.label} needs yt-dlp, which needs an ARM64 device with Android 11 or newer. Audio as served is available on this device.")
            YtdlDownloadWorker.enqueue(ctx, a.id, a.url, a.title, preset.id)
            return
        }
        val fmt = withContext(Dispatchers.IO) { Ytdl.audioFormatBlocking(ctx, a.url) }
        enqueueDm(ctx, a, fmt.url, fmt.ext, fmt.mime, fmt.headers)
    }

    private fun enqueueDm(ctx: Context, a: ArticleEntity, url: String, ext: String, mime: String, headers: Map<String, String>) {
        val fileName = "${a.id.take(16)}.$ext"
        // Replace a previous download of this same kind now; a previous file
        // of another kind is removed by the receiver only on success.
        ctx.getExternalFilesDir("episodes")?.let { File(it, fileName).delete() }
        val req = DownloadManager.Request(Uri.parse(url)).setTitle(a.title).setDescription("BlindRSS episode")
            .setMimeType(mime)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, "episodes", fileName)
        for ((k, v) in headers) req.addRequestHeader(k, v)
        val id = ctx.getSystemService(DownloadManager::class.java).enqueue(req)
        prefs(ctx).edit().putString(id.toString(), "${a.id}\t${a.title}\t$ext").apply()
    }

    suspend fun delete(repo: Repository, articleId: String) = withContext(Dispatchers.IO) {
        repo.misc.download(articleId)?.let { File(it.filePath).delete() }; repo.misc.deleteDownload(articleId)
    }

    sealed interface Outcome {
        data class Success(val articleId: String, val path: String) : Outcome
        data class Failed(val articleId: String, val title: String, val reason: String) : Outcome
    }

    fun reasonText(code: Int): String = when (code) {
        DownloadManager.ERROR_UNKNOWN -> "an unknown error"
        DownloadManager.ERROR_FILE_ERROR -> "a file error (storage problem)"
        DownloadManager.ERROR_NO_CONNECTION -> "no connection"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "a network data error"
        DownloadManager.ERROR_TOO_MANY_DOWNLOADS -> "too many downloads at once"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage space"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "the storage device was not found"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "the file already exists"
        DownloadManager.ERROR_CANNOT_RESUME -> "the download could not resume"
        DownloadManager.ERROR_CANCELED -> "the download was canceled"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "the server refused the download"
        DownloadManager.ERROR_UNHANDLED_REDIRECT -> "the server redirect could not be followed"
        else -> "error $code"
    }

    fun finished(ctx: Context, downloadId: Long): Outcome? {
        val stored = prefs(ctx).getString(downloadId.toString(), null) ?: return null
        prefs(ctx).edit().remove(downloadId.toString()).apply()
        val parts = stored.split("\t")
        val articleId = parts[0]
        val title = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: articleId
        ctx.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(downloadId)).use { c ->
            if (!c.moveToFirst()) return Outcome.Failed(articleId, title, "the download record was lost")
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                val reasonCol = c.getColumnIndex(DownloadManager.COLUMN_REASON)
                val reason = if (reasonCol >= 0) reasonText(c.getInt(reasonCol)) else "the download failed"
                return Outcome.Failed(articleId, title, reason)
            }
            val path = Uri.parse(c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))).path
                ?: return Outcome.Failed(articleId, title, "the downloaded file was not found")
            return Outcome.Success(articleId, path)
        }
    }
}
class DownloadDoneReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
        val outcome = Downloads.finished(ctx, id) ?: return
        when (outcome) {
            is Downloads.Outcome.Failed ->
                Downloads.recordFailure("Download failed: ${outcome.title}. ${outcome.reason.replaceFirstChar { it.uppercase() }}.")
            is Downloads.Outcome.Success -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch { try {
                    val repo = Repository(ctx.applicationContext)
                    // Replace-and-delete-old: the new file is in place, so the
                    // previous kind's file (if any) can go.
                    repo.misc.download(outcome.articleId)?.let { old ->
                        if (old.filePath != outcome.path) File(old.filePath).delete()
                    }
                    repo.misc.insertDownload(DownloadEntity(outcome.articleId, outcome.path))
                } catch (e: Exception) {
                    Downloads.recordFailure("Download finished but could not be recorded: ${e.message}")
                } finally { pending.finish() } }
            }
        }
    }
}
