package org.blindrss.android.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.blindrss.android.data.DownloadEntity
import org.blindrss.android.data.Repository
import java.io.File
import java.io.IOException

// yt-dlp downloads that DownloadManager cannot do: merged video (separate
// video+audio streams) and MP3 re-encodes. yt-dlp does the selecting,
// merging and converting itself, then the produced file — whatever
// extension yt-dlp wrote — becomes the article's one downloaded file,
// replacing any earlier download of a different kind. Runs under
// WorkManager so it continues with the app closed; completion and failure
// both post a notification and record the failure text for the UI.
class YtdlDownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val articleId = inputData.getString(KEY_ARTICLE) ?: return Result.failure()
        val pageUrl = inputData.getString(KEY_URL) ?: return Result.failure()
        val title = inputData.getString(KEY_TITLE) ?: "Episode"
        val preset = DownloadFormats.preset(inputData.getString(KEY_PRESET))
        return try {
            val episodesDir = applicationContext.getExternalFilesDir("episodes")
                ?: throw IOException("No storage folder is available for downloads")
            episodesDir.mkdirs()
            val produced = withContext(Dispatchers.IO) { Ytdl.downloadBlocking(applicationContext, pageUrl, preset, episodesDir) }
            val ext = DownloadFormats.normalizeExt(produced.extension)
                ?: DownloadFormats.deriveExt(produced.name, null)
            val dest = File(episodesDir, "${articleId.take(16)}.$ext")
            try {
                if (!produced.renameTo(dest)) { produced.copyTo(dest, overwrite = true); produced.delete() }
            } finally {
                produced.parentFile?.deleteRecursively()
            }
            val repo = Repository(applicationContext)
            // One file per article: remove the previous kind's file only now
            // that the new file is safely in place.
            repo.misc.download(articleId)?.let { old ->
                if (old.filePath != dest.absolutePath) File(old.filePath).delete()
            }
            repo.misc.insertDownload(DownloadEntity(articleId, dest.absolutePath))
            notifyDone(applicationContext, articleId, "Downloaded: $title", "${preset.label} (${ext.uppercase()}) ready for offline playback")
            Result.success()
        } catch (e: Exception) {
            Downloads.recordFailure("Download failed: $title. ${e.message ?: "yt-dlp could not download this format"}")
            notifyDone(applicationContext, articleId, "Download failed: $title", e.message ?: "yt-dlp could not download this format")
            Result.failure()
        }
    }

    companion object {
        private const val KEY_ARTICLE = "articleId"
        private const val KEY_URL = "pageUrl"
        private const val KEY_TITLE = "title"
        private const val KEY_PRESET = "presetId"

        fun enqueue(ctx: Context, articleId: String, pageUrl: String, title: String, presetId: String) {
            val data = Data.Builder()
                .putString(KEY_ARTICLE, articleId).putString(KEY_URL, pageUrl)
                .putString(KEY_TITLE, title).putString(KEY_PRESET, presetId).build()
            val req = OneTimeWorkRequestBuilder<YtdlDownloadWorker>().setInputData(data).build()
            WorkManager.getInstance(ctx.applicationContext)
                .enqueueUniqueWork("ytdl-download-$articleId", ExistingWorkPolicy.REPLACE, req)
        }

        private fun notifyDone(ctx: Context, articleId: String, heading: String, text: String) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (android.os.Build.VERSION.SDK_INT >= 26)
                nm.createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, 0,
                Intent(ctx, org.blindrss.android.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(ctx, "downloads")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(heading).setContentText(text).setAutoCancel(true)
                .setContentIntent(open).build()
            try { nm.notify(2000 + (articleId.hashCode() and 0x3fff), n) } catch (_: SecurityException) {}
        }
    }
}
