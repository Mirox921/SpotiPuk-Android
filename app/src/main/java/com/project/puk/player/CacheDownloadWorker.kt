package com.project.puk.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.project.puk.R
import com.project.puk.core.Lang
import com.project.puk.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.util.concurrent.TimeUnit

class CacheDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try { coroutineScope {
        withContext(Dispatchers.Main) { Lang.load(applicationContext) }
        if (!SpotiDlCache.hasPending(applicationContext)) return@coroutineScope Result.success()
        setForeground(foreground())
        val updates = launch {
            SpotiDlCache.status.collect {
                // A notification update can race WorkManager stopping this work.
                // Its failure must not discard the durable download request.
                try { setForeground(foreground()) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { DownloadDiagnostics.record(applicationContext, DownloadDiagnostics.Event.WORK_RETRY) }
                delay(1000) // StateFlow conflates byte counters while this collector is busy.
            }
        }
        try {
            if (SpotiDlCache.runPending(applicationContext)) schedule(applicationContext,afterCurrent=true)
            Result.success()
        } finally {
            updates.cancelAndJoin()
            if (isStopped) DownloadDiagnostics.record(applicationContext, DownloadDiagnostics.Event.WORK_STOPPED)
        }
    } } catch (e: CancellationException) { throw e }
    catch (_: Exception) {
        DownloadDiagnostics.record(applicationContext, DownloadDiagnostics.Event.WORK_RETRY)
        Result.retry()
    }
    private fun foreground(): ForegroundInfo {
        val c = applicationContext
        val manager = c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, Lang.t(Lang.Key.CACHE_TITLE), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(c, 4021, Intent(c, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getBroadcast(c, 4022, Intent(c, CacheDownloadCancelReceiver::class.java)
            .putExtra("downloadId", SpotiDlCache.currentDownloadId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ember_ctx_download)
            .setContentTitle(Lang.t(Lang.Key.CACHE_TITLE)).setContentText(SpotiDlCache.status.value.text().ifBlank { Lang.t(Lang.Key.CACHE_QUEUED_STATUS, "") })
            .setStyle(NotificationCompat.BigTextStyle().bigText(SpotiDlCache.status.value.text()))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .addAction(0, Lang.t(Lang.Key.CACHE_CANCEL_CURRENT), cancel).build()
        return ForegroundInfo(4021, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    companion object {
        private const val CHANNEL = "spotipukdl-downloads"
        fun schedule(c: Context, afterCurrent: Boolean = false) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresStorageNotLow(true)
            if (SpotiDlCache.pendingNeedsWifi(c)) constraints.setRequiredNetworkRequest(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),NetworkType.UNMETERED)
            val wait = maxOf(0,SpotiPukLocalDl.blockedUntil(c)-System.currentTimeMillis())
            val request = OneTimeWorkRequestBuilder<CacheDownloadWorker>()
                .setConstraints(constraints.build())
                .setInitialDelay(maxOf(wait,if(afterCurrent) DownloadRecoveryPolicy.delayMs(SpotiDlCache.status.value.key == Lang.Key.CACHE_WAIT_SPACE) else 0),TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build()
            // Replace idle/waiting work so a cellular-allowed manual request is never stuck
            // behind a Wi-Fi-only automatic job. Active transfers are allowed to finish.
            val policy = if (afterCurrent || SpotiDlCache.currentDownloadId != null) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            WorkManager.getInstance(c).enqueueUniqueWork("spotipukdl-downloads",policy,request)
        }
    }
}

class CacheDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { SpotiDlCache.cancelPending(context, intent.getStringExtra("downloadId")) }
            catch (_: Exception) { SpotiDlCache.status.value = SpotiDlCache.Notice(Lang.Key.CACHE_QUEUE_ERROR) }
            finally { pending.finish() }
        }
    }
}
