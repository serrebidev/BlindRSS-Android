package org.blindrss.android.sync
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.flow.first
import org.blindrss.android.MainActivity
import org.blindrss.android.data.Repository
import java.util.concurrent.TimeUnit

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val repo = Repository(applicationContext)
        return try {
            val r = repo.refreshAll()
            if (r.notifyItems.isNotEmpty() && repo.settings.notifyNew.first()) {
                // Title-once dedup (opt-in) applies here, at posting
                // time: a manual refresh posts no notifications, and
                // notifications switched off must not consume titles.
                val once = repo.settings.notifyNewArticlesOnce.first()
                val history = if (once)
                    NotifyPlanner.parseNotifiedHistory(repo.settings.notifiedHistoryRaw())
                    else emptyList()
                val deduped = NotifyPlanner.dedupeForNotification(r.notifyItems, once, history)
                if (once) repo.settings.saveNotifiedHistoryRaw(
                    NotifyPlanner.encodeNotifiedHistory(deduped.history))
                if (deduped.items.isNotEmpty())
                    postNewArticleNotifications(applicationContext, deduped.items,
                        individual = repo.settings.notifyMode.first() == "INDIVIDUAL",
                        cap = repo.settings.notifyCap.first())
            }
            // An expired YouTube sign-in surfaces once, not on every run.
            if (repo.settings.flag("yt_expired_pending", false).first() && !repo.settings.flag("yt_expired_notified", false).first()) {
                notifyYouTubeSignIn(applicationContext); repo.settings.setFlag("yt_expired_notified", true) }
            // Retry only when nothing worked at all (likely offline); one broken feed must not cause endless retries.
            if (r.nothingWorked) Result.retry() else Result.success()
        } catch (_: Exception) { Result.retry() }
    }
    companion object {
        // Reads interval (0 = off) and Wi-Fi-only from settings.
        suspend fun schedule(ctx: Context) {
            val s = org.blindrss.android.settings.SettingsStore(ctx); val intervalMin = s.syncInterval.first()
            if (intervalMin <= 0) { WorkManager.getInstance(ctx).cancelUniqueWork("blindrss-sync"); return }
            val net = if (s.wifiOnly.first()) NetworkType.UNMETERED else NetworkType.CONNECTED
            val req = PeriodicWorkRequestBuilder<SyncWorker>(intervalMin.coerceAtLeast(15).toLong(), TimeUnit.MINUTES).setConstraints(Constraints.Builder().setRequiredNetworkType(net).build()).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("blindrss-sync", ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}
const val NEW_ARTICLES_CHANNEL = "new_articles"
const val NEW_ARTICLES_GROUP = "new_articles_group"
const val EXTRA_OPEN_ARTICLE = "open_article_id"
// Fixed ids: the summary always replaces itself; individual notifications
// are distinguished by their tag (the article id), never by truncating it.
const val SUMMARY_NOTIFICATION_ID = 1001
const val INDIVIDUAL_NOTIFICATION_ID = 2001
const val YT_EXPIRED_NOTIFICATION_ID = 1002

fun ensureNewArticlesChannel(ctx: Context) {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(NEW_ARTICLES_CHANNEL, "New articles", NotificationManager.IMPORTANCE_DEFAULT))
}

fun notifyYouTubeSignIn(ctx: Context) {
    ensureNewArticlesChannel(ctx)
    val nm = ctx.getSystemService(NotificationManager::class.java)
    val n = NotificationCompat.Builder(ctx, NEW_ARTICLES_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("BlindRSS").setContentText("Your YouTube sign-in expired. Sign in again in the YouTube account screen.").setAutoCancel(true)
        .setContentIntent(appPendingIntent(ctx)).build()
    try { nm.notify(YT_EXPIRED_NOTIFICATION_ID, n) } catch (_: SecurityException) {}
}

// A tap must reuse the article open-mode decision (reader, player or
// browser), which MainActivity performs from this extra. The distinct
// data URI and request code keep PendingIntents from collapsing onto the
// first article: extras alone are not part of PendingIntent identity.
fun articlePendingIntent(ctx: Context, item: NotifyItem): PendingIntent {
    val intent = Intent(ctx, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        data = Uri.parse("blindrss://article/${item.id}")
        putExtra(EXTRA_OPEN_ARTICLE, item.id)
    }
    return PendingIntent.getActivity(ctx, item.id.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

fun appPendingIntent(ctx: Context): PendingIntent {
    val intent = Intent(ctx, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        data = Uri.parse("blindrss://new-articles")
    }
    return PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

private fun summaryText(count: Int): String = if (count == 1) "1 new article" else "$count new articles"

fun notifyNew(ctx: Context, count: Int) {
    if (count <= 0) return
    val nm = ctx.getSystemService(NotificationManager::class.java)
    ensureNewArticlesChannel(ctx)
    val n = NotificationCompat.Builder(ctx, NEW_ARTICLES_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("BlindRSS").setContentText(summaryText(count)).setAutoCancel(true)
        .setContentIntent(appPendingIntent(ctx)).build()
    try { nm.notify(SUMMARY_NOTIFICATION_ID, n) } catch (_: SecurityException) {}
}

// Posts the burst for one refresh. Count mode keeps the single summary.
// Individual mode posts up to cap notifications carrying the article
// title and its source feed (VISIBILITY_PRIVATE keeps those titles off a
// secure lock screen), plus one group summary covering the overflow.
// An overflow summary is posted only when some articles were capped
// out; with no overflow there is nothing extra to report, so no
// summary notification is posted alongside the individual children.
fun postNewArticleNotifications(ctx: Context, items: List<NotifyItem>, individual: Boolean, cap: Int) {
    val plan = NotifyPlanner.plan(items, if (individual) cap else 0)
    if (plan.total == 0) return
    if (!individual) { notifyNew(ctx, plan.total); return }
    val nm = ctx.getSystemService(NotificationManager::class.java)
    ensureNewArticlesChannel(ctx)
    for (item in plan.individual) {
        val n = NotificationCompat.Builder(ctx, NEW_ARTICLES_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(item.title.ifBlank { "New article" })
            .setContentText(item.feedTitle)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setGroup(NEW_ARTICLES_GROUP)
            .setAutoCancel(true)
            .setContentIntent(articlePendingIntent(ctx, item))
            .build()
        try { nm.notify(item.id, INDIVIDUAL_NOTIFICATION_ID, n) } catch (_: SecurityException) {}
    }
    if (plan.overflow > 0) {
        val text = "${summaryText(plan.total)}: ${plan.individual.size} shown, ${plan.overflow} more"
        val inbox = NotificationCompat.InboxStyle()
        plan.individual.forEach { inbox.addLine("${it.title.ifBlank { "New article" }} (${it.feedTitle})") }
        if (plan.overflow > 0) inbox.addLine(summaryText(plan.overflow) + " more")
        val summary = NotificationCompat.Builder(ctx, NEW_ARTICLES_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("BlindRSS")
            .setContentText(text)
            .setStyle(inbox)
            .setGroup(NEW_ARTICLES_GROUP)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setContentIntent(appPendingIntent(ctx))
            .build()
        try { nm.notify(SUMMARY_NOTIFICATION_ID, summary) } catch (_: SecurityException) {}
    }
}
