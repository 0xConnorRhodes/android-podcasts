package com.connor.podcasts2.clip

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds

/**
 * Exports the audio between [startMs] and [endMs] of [sourceUri] as a new
 * .m4a file named [fileName] inside [folderUri] (a SAF tree uri) and returns
 * the uri of the created document. Same Transformer pipeline as the
 * audiobook player's clip export: video is dropped, audio is re-encoded to
 * AAC in an mp4 container regardless of the source format.
 */
class ClipExporter(private val context: Context) {

    suspend fun export(
        sourceUri: Uri,
        startMs: Long,
        endMs: Long,
        folderUri: Uri,
        fileName: String
    ): Uri {
        val cacheFile = File(context.cacheDir, "clip_export_${System.currentTimeMillis()}.m4a")
        try {
            // IO-class failures (2000-2008: transient read errors, e.g. a
            // streaming source dropping mid-export) are retried once; codec
            // and muxer errors are permanent and a retry would only burn time.
            try {
                transform(sourceUri, startMs, endMs, cacheFile)
            } catch (e: ExportException) {
                if (e.errorCode !in IO_ERROR_CODES) throw e
                cacheFile.delete()
                delay(1.seconds)
                transform(sourceUri, startMs, endMs, cacheFile)
            }
            return withContext(Dispatchers.IO) {
                copyIntoFolder(cacheFile, folderUri, fileName)
            }
        } finally {
            cacheFile.delete()
        }
    }

    private suspend fun transform(sourceUri: Uri, startMs: Long, endMs: Long, cacheFile: File) {
        val transformer = Transformer.Builder(context).build()
        val mediaItem = MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()
        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
            .setRemoveVideo(true)
            .build()
        suspendCancellableCoroutine { cont ->
            transformer.addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    cont.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    cont.resumeWithException(exportException)
                }
            })
            transformer.start(editedMediaItem, cacheFile.absolutePath)
            cont.invokeOnCancellation { transformer.cancel() }
        }
    }

    private fun copyIntoFolder(cacheFile: File, folderUri: Uri, fileName: String): Uri {
        val treeDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
            folderUri,
            DocumentsContract.getTreeDocumentId(folderUri)
        )
        val name = if (fileName.endsWith(FILE_EXTENSION)) fileName else fileName + FILE_EXTENSION
        val documentUri = DocumentsContract.createDocument(
            context.contentResolver,
            treeDocumentUri,
            MIME_TYPE,
            name
        ) ?: throw IOException("Could not create document in $folderUri")
        context.contentResolver.openOutputStream(documentUri, "w")?.use { output ->
            cacheFile.inputStream().use { input ->
                input.copyTo(output)
            }
        } ?: run {
            context.contentResolver.delete(documentUri, null, null)
            throw IOException("Could not open output stream for $documentUri")
        }
        return documentUri
    }

    private companion object {
        const val FILE_EXTENSION = ".m4a"
        const val MIME_TYPE = "audio/mp4"

        /** Transformer ExportException codes 2000-2008: the I/O error family. */
        val IO_ERROR_CODES = 2000..2008
    }
}

/** Short technical cause for snackbars/telemetry, e.g. "I/O error 2005". */
fun exportErrorReason(e: Throwable): String? = when (e) {
    is ExportException -> {
        val category = when (e.errorCode) {
            in 2000..2099 -> "I/O error"
            in 3000..3999 -> "decoder error"
            in 4000..4999 -> "encoder error"
            in 5000..6999 -> "processing error"
            in 7000..7999 -> "muxer error"
            else -> "transformer error"
        }
        "$category ${e.errorCode}"
    }
    is IOException -> "I/O error"
    else -> null
}

/** "45m30s" style timestamp for clip file names. */
fun formatClipFileTime(timeMs: Long): String {
    val totalSeconds = timeMs / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return buildString {
        if (hours > 0) append("${hours}h")
        if (hours > 0 || minutes > 0) append("${minutes}m")
        append("${seconds}s")
    }
}

/** File-name-safe version of a title, used as the clip file name prefix. */
fun sanitizeFileNamePart(name: String): String {
    val sanitized = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
    return sanitized.ifEmpty { "clip" }
}

/** Default clip file name: "<episode title> <start>-<end>". */
fun defaultClipFileName(episodeTitle: String, startMs: Long, endMs: Long?): String {
    val end = endMs?.let { "-${formatClipFileTime(it)}" } ?: ""
    return "${sanitizeFileNamePart(episodeTitle)} ${formatClipFileTime(startMs)}$end"
}
