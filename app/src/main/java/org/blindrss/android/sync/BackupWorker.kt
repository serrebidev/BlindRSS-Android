package org.blindrss.android.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.first
import org.blindrss.android.data.LibraryBackup
import org.blindrss.android.data.Repository
import java.io.File
import java.util.concurrent.TimeUnit

// Opt-in scheduled backup (issue #15): one backup a day into the app's own
// external files "backups" folder, keeping the newest 7 (desktop parity).
// A user-chosen SAF document tree would need a persistable tree permission
// and document deletion across providers; the app-chosen folder needs
// neither and this worker can run unattended. Use Export for a copy in a
// folder you choose. Off unless the user turns it on in Settings.
class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        return try {
            val repo = Repository(applicationContext)
            if (!repo.settings.backupScheduleEnabled.first()) {
                WorkManager.getInstance(applicationContext).cancelUniqueWork("blindrss-backup")
                return Result.success()
            }
            val dir = applicationContext.getExternalFilesDir("backups")
                ?: File(applicationContext.filesDir, "backups")
            val backup = LibraryBackup(
                db = repo.db,
                settings = repo.settings,
                episodesDir = { applicationContext.getExternalFilesDir("episodes") ?: File(applicationContext.filesDir, "episodes") },
                appVersion = appVersionName(applicationContext))
            LibraryBackup.writeAutoBackup(backup, dir)
            repo.settings.setBackupLastAt(System.currentTimeMillis())
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private fun appVersionName(ctx: Context): String = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        }.getOrDefault("")

        suspend fun schedule(ctx: Context) {
            val enabled = org.blindrss.android.settings.SettingsStore(ctx).backupScheduleEnabled.first()
            val wm = WorkManager.getInstance(ctx)
            if (!enabled) {
                wm.cancelUniqueWork("blindrss-backup")
                return
            }
            val req = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS).build()
            wm.enqueueUniquePeriodicWork("blindrss-backup", ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}
