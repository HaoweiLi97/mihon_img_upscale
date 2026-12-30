package eu.kanade.tachiyomi.data.upscale

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Foreground job that batch upscales downloaded chapters. Chapters are queued as unique work so
 * repeated requests run one after another instead of being dropped.
 */
class UpscaleWorker(
    private val context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        val mangaId = inputData.getLong(MANGA_ID, -1L)
        val chapterIds = inputData.getLongArray(CHAPTER_IDS)?.toList().orEmpty()
        val method = inputData.getString(METHOD)
            ?.let { name -> UpscaleMethod.entries.firstOrNull { it.name == name } }
            ?: return Result.failure()
        if (mangaId == -1L || chapterIds.isEmpty()) return Result.success()
        val mangaTitle = inputData.getString(MANGA_TITLE).orEmpty()

        setForegroundSafely()
        val outcomes = applicationContext.appGraph.upscaleManager.upscaleChapters(
            mangaId,
            chapterIds,
            method,
        ) { progress ->
            try {
                setForeground(progressInfo(mangaTitle, progress))
            } catch (e: IllegalStateException) {
                logcat(LogPriority.WARN, e) { "UpscaleWorker: could not update foreground notification" }
            }
        }
        val failed = outcomes.values.count { it is UpscaleManager.Outcome.Failed }
        logcat(LogPriority.INFO) {
            "UpscaleWorker finished: ${outcomes.size} chapters, $failed failed"
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        progressInfo(inputData.getString(MANGA_TITLE).orEmpty(), null)

    private fun progressInfo(mangaTitle: String, progress: UpscaleManager.Progress?): ForegroundInfo {
        val context = applicationContext
        val title = if (mangaTitle.isBlank()) {
            context.stringResource(MR.strings.upscale_notification_title_generic)
        } else {
            context.stringResource(MR.strings.upscale_notification_title, mangaTitle)
        }
        val text = if (progress == null || progress.pageTotal == 0) {
            context.stringResource(MR.strings.upscale_notification_preparing)
        } else {
            context.stringResource(
                MR.strings.upscale_notification_progress,
                progress.chapterName,
                progress.pageIndex,
                progress.pageTotal,
            )
        }
        val notification = context.notificationBuilder(Notifications.CHANNEL_UPSCALE_PROGRESS) {
            setSmallIcon(R.drawable.ic_mihon)
            setContentTitle(title)
            setContentText(text)
            setCategory(NotificationCompat.CATEGORY_PROGRESS)
            setShowWhen(false)
            setOnlyAlertOnce(true)
            setOngoing(true)
            setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            addAction(
                0,
                context.stringResource(MR.strings.action_cancel),
                NotificationReceiver.cancelUpscalePendingBroadcast(context),
            )
        }.build()
        return ForegroundInfo(
            Notifications.ID_UPSCALE_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    companion object {
        const val UNIQUE_NAME = "upscale-chapters"
        private const val MANGA_ID = "manga_id"
        private const val MANGA_TITLE = "manga_title"
        private const val CHAPTER_IDS = "chapter_ids"
        private const val METHOD = "method"

        fun enqueue(
            context: Context,
            mangaId: Long,
            chapterIds: List<Long>,
            method: UpscaleMethod,
            mangaTitle: String,
        ) {
            if (chapterIds.isEmpty()) return
            val request = OneTimeWorkRequestBuilder<UpscaleWorker>()
                .setInputData(
                    workDataOf(
                        MANGA_ID to mangaId,
                        MANGA_TITLE to mangaTitle,
                        CHAPTER_IDS to chapterIds.toLongArray(),
                        METHOD to method.name,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
        }
    }
}
