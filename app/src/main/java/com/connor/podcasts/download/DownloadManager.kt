package com.connor.podcasts.download

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.connor.podcasts.data.DownloadRecord
import com.connor.podcasts.data.DownloadState
import com.connor.podcasts.data.DownloadStore
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.net.FeedFetcher
import okhttp3.OkHttpClient
import java.io.File

/**
 * Download queue front-end: persists a [DownloadRecord] (now including the
 * enclosure URL, so the transfer survives process death) and hands the
 * actual transfer to [DownloadWorker] (WorkManager, expedited, foreground
 * dataSync service). This class owns no transfer and no coroutine scope:
 * before v310 the transfer ran on a SupervisorJob in the app process and
 * died when the phone slept / Doze froze the process.
 *
 * [client] and [fetcher] are retained constructor parameters for call-site
 * compatibility; the worker builds its own client.
 */
class DownloadManager(
    context: Context,
    @Suppress("unused") private val client: OkHttpClient,
    private val store: DownloadStore,
    @Suppress("unused") private val fetcher: FeedFetcher
) {
    private val appContext = context.applicationContext
    private val rootDir: File = appContext
        .getExternalFilesDir(null)?.resolve("Podcasts")
        ?: appContext.filesDir.resolve("Podcasts")

    fun root(): File = rootDir

    /** Local file for a downloaded episode, or null when not on disk. */
    fun fileFor(sub: Subscription, episode: Episode): File? {
        store.get(sub.slug, episode.guid)?.let { rec ->
            if (rec.state == DownloadState.DONE && rec.fileName.isNotBlank()) {
                val f = rootDir.resolve(rec.fileName)
                if (f.isFile) return f
            }
        }
        return null
    }

    fun enqueue(sub: Subscription, episode: Episode) {
        val existing = store.get(sub.slug, episode.guid)
        if (existing?.state == DownloadState.RUNNING || existing?.state == DownloadState.QUEUED) {
            // A live or queued record is already owned by the worker. A
            // stale RUNNING record (dead process) is re-armed by
            // resumePending() at process start and by the drain itself.
            if (existing.enclosureUrl.isNotBlank()) return
        }
        if (fileFor(sub, episode) != null) return
        queueRecord(sub, episode)
    }

    fun retry(sub: Subscription, episode: Episode) = queueRecord(sub, episode)

    private fun queueRecord(sub: Subscription, episode: Episode) {
        val fileName = "${sub.slug}/${fileNameFor(episode)}"
        val part = rootDir.resolve(fileName + ".part")
        val existing = store.get(sub.slug, episode.guid)
        store.upsert(
            DownloadRecord(
                slug = sub.slug,
                guid = episode.guid,
                state = DownloadState.QUEUED,
                bytes = if (part.isFile) part.length() else 0L,
                totalBytes = existing?.totalBytes ?: 0L,
                fileName = existing?.fileName?.ifBlank { fileName } ?: fileName,
                enclosureUrl = episode.enclosureUrl,
                // Keep the ETag only for the same URL: If-Range guards the resume.
                etag = if (existing?.enclosureUrl == episode.enclosureUrl) existing.etag else null,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        schedule()
    }

    fun delete(sub: Subscription, episode: Episode) {
        val rec = store.get(sub.slug, episode.guid) ?: return
        // Removing the record is the cancellation signal: the worker polls
        // for it per chunk, aborts, and leaves no record behind.
        store.remove(sub.slug, episode.guid)
        if (rec.fileName.isNotBlank()) {
            rootDir.resolve(rec.fileName).delete()
            rootDir.resolve(rec.fileName + ".part").delete()
        }
    }

    /** Delete a whole podcast's folder + records (local unsubscribe). */
    fun removeFolder(slug: String) {
        store.records.value.values.filter { it.slug == slug }.forEach {
            store.remove(slug, it.guid)
        }
        rootDir.resolve(slug).deleteRecursively()
    }

    /**
     * Process-start recovery: records left QUEUED or RUNNING by a dead
     * process are re-armed with progress taken from the .part on disk, and
     * the drain worker is scheduled. WorkManager also re-runs a worker
     * that was active at death; the unique APPEND policy makes the two
     * paths converge instead of racing.
     */
    fun resumePending() {
        var any = false
        for (rec in store.records.value.values) {
            if (rec.state != DownloadState.QUEUED && rec.state != DownloadState.RUNNING) continue
            any = true
            if (rec.state == DownloadState.RUNNING) {
                val part = rootDir.resolve(rec.fileName + ".part")
                store.upsert(
                    rec.copy(
                        state = DownloadState.QUEUED,
                        bytes = if (part.isFile) part.length() else rec.bytes,
                        error = null,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
        if (any) schedule()
    }

    private fun schedule() {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            DownloadWorker.UNIQUE_WORK,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    companion object {
        /** File name for an episode: guid (sanitized) + extension from the
         *  enclosure URL or type; falls back to .mp3. */
        fun fileNameFor(episode: Episode): String {
            val safeGuid = episode.guid.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(120)
            val extFromUrl = Regex("\\.([A-Za-z0-9]{2,4})(?:\\?|$)").find(episode.enclosureUrl)
                ?.groupValues?.get(1)?.lowercase()
            val extFromType = when (episode.enclosureType?.lowercase()) {
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/mp4", "audio/x-m4a", "audio/aac" -> "m4a"
                "audio/ogg" -> "ogg"
                "audio/opus" -> "opus"
                "audio/flac" -> "flac"
                "audio/wav" -> "wav"
                else -> null
            }
            val ext = extFromUrl?.takeIf { it.length in 2..4 } ?: extFromType ?: "mp3"
            return "$safeGuid.$ext"
        }
    }
}
