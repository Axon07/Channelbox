package io.github.axon07.channelbox.system

import android.content.Context
import io.github.axon07.channelbox.data.QUICK_RELOAD_MINUTES
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.axon07.channelbox.container
import java.util.concurrent.TimeUnit

/**
 * Reloads the playlists and TV guide in the background on the interval chosen in Settings, and the
 * TV guide alone on its own interval (Settings → TV guide → Update interval) when it has one.
 */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val c = applicationContext.container
        val s = c.settings.current()
        if (!s.hasSource) return Result.success()
        val now = System.currentTimeMillis()
        fun due(last: Long, hours: Int) = hours > 0 && now - last >= hours * HOUR - SLACK
        val every = s.reloadEveryMinutes
        val playlistsDue = every > 0 && now - s.lastRefresh >= every * 60_000L - minOf(SLACK, every * 60_000L / 4)
        return when {
            playlistsDue ->
                if (c.repository.refresh(quick = every < QUICK_RELOAD_MINUTES)) Result.success() else Result.retry()
            due(s.lastGuideRefresh, s.guideRefreshHours) -> if (c.repository.refreshGuide()) Result.success() else Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        private const val NAME = "refresh"
        private const val HOUR = 3_600_000L
        /** Runs come a little early or late; a run within half an hour of being due counts. */
        private const val SLACK = 30 * 60_000L

        /**
         * Every [refreshMinutes] (playlists) and [guideHours] (guide alone); 0 = off for that one.
         * Android runs background work at most every 15 minutes; shorter Custom intervals are kept
         * by the app itself while it's open.
         */
        fun schedule(context: Context, refreshMinutes: Int, guideHours: Int = 0) {
            val minutes = listOf(refreshMinutes, guideHours * 60).filter { it > 0 }.minOrNull() ?: 0
            val workManager = WorkManager.getInstance(context)
            if (minutes <= 0) {
                workManager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(minutes.coerceAtLeast(15).toLong(), TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            workManager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
