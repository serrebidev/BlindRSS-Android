package org.blindrss.android.playback
import android.content.Context
import android.net.Uri
import android.os.Build
import com.sipun.ffmpeg.FFmpeg
import com.sipun.youtubedl_android.YoutubeDL
import com.sipun.youtubedl_android.YoutubeDLRequest
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

// yt-dlp (nightly channel) through the bundled youtubedl-kotlin runtime: plays and downloads audio from YouTube and
// the other sites yt-dlp supports. QuickJS is the JavaScript runtime it uses for YouTube's challenges (Deno has
// no Android build). Calls block; run them off the main thread.
object Ytdl {
    const val SCHEME = "ytdl"
    // The bundled Python and FFmpeg are built for 64-bit ARM, Android 11 and newer.
    fun supported() = Build.VERSION.SDK_INT >= 30 && "arm64-v8a" in Build.SUPPORTED_ABIS
    fun uriFor(pageUrl: String): Uri = Uri.parse("$SCHEME:$pageUrl")
    private var ready = false
    // Stream addresses expire after a few hours; reuse them for 1 hour.
    // Keyed by page URL plus preset: an audio choice and a video choice for
    // the same page must never collide in one cache slot.
    private val streams = ConcurrentHashMap<String, Pair<ResolvedMedia, Long>>()

    @Synchronized private fun init(ctx: Context) {
        if (!supported()) throw IOException("Playing from web pages needs Android 11 or newer on a 64-bit device")
        if (ready) return
        try { FFmpeg.init(ctx.applicationContext); YoutubeDL.init(ctx.applicationContext) } catch (e: Exception) { throw IOException("yt-dlp could not start: ${e.message}", e) }
        ready = true
        Thread { updateIfDue(ctx) }.start()
    }
    // Nightly yt-dlp, checked at most once a day.
    private fun updateIfDue(ctx: Context) {
        val prefs = ctx.getSharedPreferences("ytdl", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("checked", 0) < 86_400_000L) return
        try { YoutubeDL.updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY); prefs.edit().putLong("checked", System.currentTimeMillis()).apply() } catch (_: Exception) {}
    }
    fun updateNow(ctx: Context): String {
        init(ctx)
        return try { val s = YoutubeDL.updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            ctx.getSharedPreferences("ytdl", Context.MODE_PRIVATE).edit().putLong("checked", System.currentTimeMillis()).apply()
            if (s == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "yt-dlp is up to date" else "yt-dlp updated to ${version(ctx)}"
        } catch (e: Exception) { "yt-dlp update failed: ${e.message}" }
    }
    fun version(ctx: Context): String = YoutubeDL.versionName(ctx.applicationContext) ?: YoutubeDL.version(ctx.applicationContext) ?: "bundled nightly"

    // Full info JSON for a page (description, chapters, subtitle tracks, top
    // comments) without downloading media. Backs the reader's YouTube full text.
    // One flat-playlist JSON document for a search query target
    // ("ytsearch20:cats") or a listing page URL (channel/playlist page).
    // The same -J --flat-playlist shape as the desktop's yt-dlp calls.
    fun flatJsonBlocking(ctx: Context, target: String, limit: Int): String {
        init(ctx)
        val request = YoutubeDLRequest(target)
        request.addOption("-J")
        request.addOption("--flat-playlist")
        request.addOption("--playlist-end", limit.coerceIn(1, 200).toString())
        request.addOption("--skip-download")
        request.addOption("--no-warnings")
        val response = YoutubeDL.getInstance().execute(request, null, null)
        return response.out ?: ""
    }

    fun infoJsonBlocking(ctx: Context, pageUrl: String): String {
        init(ctx)
        // max_comments spelled out (all parents, replies, per-thread replies
        // and depth), as on desktop, so a future yt-dlp default cannot
        // silently collapse discussions.
        val req = YoutubeDLRequest(pageUrl).addOption("-J").addOption("--skip-download").addOption("--write-comments")
            .addOption("--extractor-args", "youtube:max_comments=all,all,all,all,all")
            .addOption("--no-playlist").addOption("--no-warnings")
        val res = try { YoutubeDL.execute(req, null, null) } catch (e: Exception) { throw IOException(e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "yt-dlp failed", e) }
        val out = res.out.trim()
        if (!out.startsWith("{")) throw IOException(res.err.lines().lastOrNull { it.isNotBlank() } ?: "No video info found on this page")
        // YouTube occasionally cuts a comment continuation off with
        // "Incomplete data received" while still returning a partial
        // document. Keep that signal in the JSON (desktop's
        // _blindrss_comments_incomplete) so YoutubeText.completeComments can
        // run its one union retry; without the signal the JSON is untouched.
        if (!res.err.contains("incomplete data received", ignoreCase = true)) return out
        return try { org.json.JSONObject(out).put(org.blindrss.android.feed.YoutubeText.COMMENTS_INCOMPLETE_KEY, true).toString() }
            catch (_: Exception) { out }
    }

    // The comment-completeness retry fetch. yt-dlp has no comments-only
    // extraction, so this is a second full info fetch (desktop also retries
    // the whole extraction); YoutubeText.completeComments unions the two
    // comment lists by id and discards the rest of this document.
    fun commentsJsonBlocking(ctx: Context, pageUrl: String): String = infoJsonBlocking(ctx, pageUrl)

    // Light info for player chapters: no comments, far cheaper than the
    // reader's full info call. Raises IOException when yt-dlp cannot run.
    fun chaptersInfoJsonBlocking(ctx: Context, pageUrl: String): String {
        init(ctx)
        val req = YoutubeDLRequest(pageUrl).addOption("-J").addOption("--skip-download")
            .addOption("--no-playlist").addOption("--no-warnings")
        val res = try { YoutubeDL.execute(req, null, null) } catch (e: Exception) { throw IOException(e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "yt-dlp failed", e) }
        val out = res.out.trim()
        if (!out.startsWith("{")) throw IOException(res.err.lines().lastOrNull { it.isNotBlank() } ?: "No video info found on this page")
        return out
    }

    // Direct audio address for a page: m4a first (plays everywhere without conversion), else any audio.
    // YouTube goes through InnerTube first (no yt-dlp, any device); yt-dlp is the fallback.
    fun streamUrlBlocking(ctx: Context, pageUrl: String): String {
        YouTubeInnertube.streamUrl(pageUrl)?.let { return it }
        val key = DownloadFormats.cacheKey(pageUrl, DownloadFormats.DEFAULT_PRESET)
        streams[key]?.let { (fmt, at) -> if (System.currentTimeMillis() - at < 3_600_000L) return fmt.url }
        init(ctx)
        val req = YoutubeDLRequest(pageUrl).addOption("-f", "bestaudio[ext=m4a]/bestaudio/best[acodec!=none]")
            .addOption("--get-url").addOption("--no-playlist").addOption("--no-warnings")
        val res = try { YoutubeDL.execute(req, null, null) } catch (e: Exception) { throw IOException(e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "yt-dlp failed", e) }
        val url = res.out.lines().firstOrNull { it.startsWith("http") } ?: throw IOException(res.err.lines().lastOrNull { it.isNotBlank() } ?: "No audio found on this page")
        val ext = DownloadFormats.deriveExt(url, null)
        streams[key] = ResolvedMedia(url, ext, DownloadFormats.mimeFor(url, null), DownloadKind.AUDIO,
            DownloadFormats.DEFAULT_PRESET) to System.currentTimeMillis()
        return url
    }

    // Typed audio format for a page (URL, real extension, MIME, headers,
    // size), for downloads and casting. YouTube goes through InnerTube's
    // typed pick first; other pages use yt-dlp's info JSON format list.
    // Throws IOException with an honest reason when nothing resolves.
    fun audioFormatBlocking(ctx: Context, pageUrl: String): ResolvedMedia {
        YouTubeInnertube.bestAudioFormat(pageUrl)?.let { return it }
        val key = DownloadFormats.cacheKey(pageUrl, DownloadFormats.DEFAULT_PRESET)
        streams[key]?.let { (fmt, at) -> if (System.currentTimeMillis() - at < 3_600_000L) return fmt }
        if (!supported()) throw IOException("No audio stream could be resolved for this page on this device")
        val fmt = DownloadFormats.pickAudioFromInfo(org.json.JSONObject(infoJsonBlocking(ctx, pageUrl)))
            ?: throw IOException("No audio found on this page")
        streams[key] = fmt to System.currentTimeMillis()
        return fmt
    }

    // Download with yt-dlp itself: format selection, merging separate
    // video+audio streams, and MP3 re-encoding all happen inside yt-dlp
    // with the bundled FFmpeg, so the file's extension is whatever yt-dlp
    // actually wrote. Downloads into a fresh subdirectory of [outDir] and
    // returns the single media file produced; the caller moves it into
    // place and removes the subdirectory. Blocking; call off the main thread.
    fun downloadBlocking(ctx: Context, pageUrl: String, preset: DownloadPreset, outDir: java.io.File): java.io.File {
        init(ctx)
        val dir = java.io.File(outDir, "ytdl-" + System.currentTimeMillis() + "-" + kotlin.random.Random.nextInt(1_000_000))
        if (!dir.mkdirs()) throw IOException("Could not create the download folder")
        val req = YoutubeDLRequest(pageUrl).addOption("-f", preset.selector)
            .addOption("--no-playlist").addOption("--no-warnings")
            .addOption("-o", java.io.File(dir, "file.%(ext)s").absolutePath)
        if (preset.kind == DownloadKind.AUDIO) {
            req.addOption("-x").addOption("--audio-format", if (preset.mp3Kbps != null) "mp3" else "best")
            preset.mp3Kbps?.let { req.addOption("--audio-quality", "${it}K") }
        } else {
            req.addOption("--merge-output-format", "mp4")
        }
        try {
            YoutubeDL.getInstance().execute(req, null, null)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw IOException(e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "yt-dlp download failed", e)
        }
        val file = dir.listFiles()?.filter { it.isFile && it.length() > 0 }?.maxByOrNull { it.lastModified() }
        if (file == null) { dir.deleteRecursively(); throw IOException("yt-dlp produced no file for this page and format") }
        return file
    }
}
