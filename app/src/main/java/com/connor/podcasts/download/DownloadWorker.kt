package com.connor.podcasts.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.connor.podcasts.App
import com.connor.podcasts.data.DownloadState
import com.connor.podcasts.data.enclosureTransportUrl
import com.connor.podcasts.net.FeedFetcher
import com.connor.podcasts.net.podcastsHttpClient
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * The only owner of episode transfers since v310.
 *
 * Why WorkManager + foreground, not the old app-process coroutine: Doze and
 * app-standby freeze/kill a backgrounded app process, which is what killed
 * downloads when the phone slept (a Desk Power Users download died at ~53%
 * on 2026-11-30, then resumed fine by hand, so the file/range path worked
 * and the process lifetime did not). An expedited worker promoted to a
 * foreground service (dataSync) is exempt from Doze network/CPU limits for
 * the transfer, WorkManager persists the request across process death and
 * reboot, and this worker re-derives progress from the .part file on disk,
 * so a killed attempt resumes instead of stranding a RUNNING record.
 *
 * One unique drain worker transfers one episode at a time (the old serial
 * gate), in record order, until the queue is empty.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Downloading", 0, 0)

    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val store = app.downloads
        val engine = DownloadEngine(podcastsHttpClient())
        setForeground(foregroundInfo("Downloading", 0, 0))
        while (true) {
            // RUNNING at drain start can only be a leftover from a dead
            // process (this worker is the sole, serial runner): resume it.
            val rec = store.records.value.values
                .filter { it.state == DownloadState.QUEUED || it.state == DownloadState.RUNNING }
                .minByOrNull { it.updatedAtMs } ?: break
            val root = app.downloadManager.root()
            val fileName = rec.fileName.ifBlank { "${rec.slug}/${rec.guid}.mp3" }
            val target = root.resolve(fileName)
            val part = File(target.path + ".part")
            if (rec.enclosureUrl.isBlank()) {
                store.upsert(rec.copy(state = DownloadState.FAILED, error = "missing enclosure URL: tap Retry", bytes = if (part.isFile) part.length() else rec.bytes))
                continue
            }
            var record = rec.copy(
                state = DownloadState.RUNNING,
                error = null,
                fileName = fileName,
                bytes = if (part.isFile) part.length() else rec.bytes,
                updatedAtMs = System.currentTimeMillis()
            )
            store.upsert(record)
            try {
                val url = enclosureTransportUrl(rec.enclosureUrl)
                val apiKey = if (FeedFetcher.isApiUrl(url)) com.connor.podcasts.BuildConfig.SERVER_API_KEY else null
                var lastPercent = -1
                val result = engine.download(
                    url = url,
                    apiKey = apiKey,
                    target = target,
                    etag = rec.etag,
                    onProgress = { written, total, etag ->
                        record = record.copy(bytes = written, totalBytes = total, etag = etag ?: record.etag, updatedAtMs = System.currentTimeMillis())
                        store.upsert(record)
                        val pct = if (total > 0) ((written * 100) / total).toInt() else -1
                        if (pct != lastPercent) {
                            lastPercent = pct
                            setForegroundAsync(foregroundInfo(target.name, written, total))
                        }
                    },
                    isCancelled = { store.get(rec.slug, rec.guid) == null }
                )
                store.upsert(
                    record.copy(
                        state = DownloadState.DONE,
                        bytes = result.bytes,
                        totalBytes = result.bytes,
                        fileName = "${rec.slug}/${result.file.name}",
                        etag = result.etag ?: record.etag,
                        error = null,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            } catch (e: CancellationException) {
                // Deleted mid-transfer (record gone) or WorkManager stopped
                // us: keep the partial and leave the record resumable.
                store.get(rec.slug, rec.guid)?.let {
                    store.upsert(it.copy(state = DownloadState.QUEUED, bytes = if (part.isFile) part.length() else it.bytes, error = null, updatedAtMs = System.currentTimeMillis()))
                }
                if (store.get(rec.slug, rec.guid) != null) return Result.retry()
            } catch (e: Exception) {
                // Progress on failure is the .part length, not the stale
                // record copy (the pre-v310 bug that reset the UI to 0%).
                store.upsert(
                    record.copy(
                        state = DownloadState.FAILED,
                        bytes = if (part.isFile) part.length() else 0L,
                        error = e.message ?: e.javaClass.simpleName,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
        return Result.success()
    }

    private fun foregroundInfo(name: String, written: Long, total: Long): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        val builder = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading episode")
            .setContentText(name)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (total > 0) builder.setProgress(100, ((written * 100) / total).toInt(), false)
        else builder.setProgress(0, 0, true)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, builder.build())
        }
    }

    companion object {
        const val CHANNEL = "downloads"
        const val NOTIF_ID = 4202
        const val UNIQUE_WORK = "episode-downloads"
    }
}
