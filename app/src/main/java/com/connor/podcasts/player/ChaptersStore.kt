package com.connor.podcasts.player

import android.util.Log
import com.connor.podcasts.data.Chapter
import com.connor.podcasts.data.Id3Chapters
import com.connor.podcasts.data.enclosureTransportUrl
import com.connor.podcasts.data.parseChaptersJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Loads chapters for the currently playing episode and exposes them as a
 * StateFlow for the player screen. Preference order per episode:
 *
 *  1. Podcasting 2.0 JSON sidecar URL from the RSS (<podcast:chapters>).
 *  2. ID3v2 CHAP frames embedded in the media — read from the downloaded
 *     file when present, else a ranged HTTP fetch of the first few MB
 *     (ID3v2 tags live at the start of the stream).
 *
 * Results (including "no chapters") are cached per slug+guid so revisiting
 * an episode doesn't re-fetch anything. Failures are silent: an episode
 * without chapters just shows the stock player UI.
 */
class ChaptersStore(
    private val client: OkHttpClient,
    private val episodeOf: (slug: String, guid: String) -> com.connor.podcasts.data.Episode?,
    private val fileFor: (slug: String, guid: String) -> File?,
) {
    data class Keyed(val slug: String, val guid: String, val chapters: List<Chapter>)

    val chapters: StateFlow<List<Chapter>> get() = _chapters
    private val _chapters = MutableStateFlow(emptyList<Chapter>())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** slug+guid -> chapters; empty list is a cached negative. */
    private val cache = object : LinkedHashMap<String, List<Chapter>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Chapter>>): Boolean =
            size > 12
    }

    /** Max media prefix fetched from a stream to read the ID3 tag. Covers
     *  any sane tag (cover art included); tags past this yield partial
     *  chapters, which is acceptable for a handful of pathological files. */
    private val maxId3Scan = 6L * 1024 * 1024

    /** Start following the player: load chapters on every episode change.
     *  The cold-start card (NowPlaying.restoring) is skipped — it names the
     *  same episode the live value will, and the load (a feed read plus an
     *  ID3 probe or sidecar fetch) belongs to playback, not to launch. */
    fun attach(player: PlayerConnection) {
        scope.launch {
            player.nowPlaying
                .filter { it?.restoring != true }
                .distinctUntilChangedBy { it?.slug to it?.guid }
                .collectLatest { np ->
                    if (np == null) {
                        _chapters.value = emptyList()
                        return@collectLatest
                    }
                    val list = load(np.slug, np.guid)
                    // collectLatest cancels this block on the next episode, so a
                    // stale publish can't outlive its episode.
                    _chapters.value = list
                }
        }
    }

    suspend fun load(slug: String, guid: String): List<Chapter> = withContext(Dispatchers.IO) {
        val key = "$slug\u0000$guid"
        synchronized(cache) { cache[key] }?.let { return@withContext it }

        val episode = episodeOf(slug, guid)
        val loaded = episode?.chaptersUrl
            ?.let { fetchJson(it) }
            ?: id3Chapters(slug, guid, episode)
        synchronized(cache) { cache[key] = loaded }
        if (loaded.isEmpty()) Log.i(TAG, "no chapters for $slug/$guid")
        loaded
    }

    private fun fetchJson(url: String): List<Chapter> = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            parseChaptersJson(resp.body?.string() ?: return emptyList())
        }
    } catch (e: Exception) {
        Log.w(TAG, "chapters fetch failed: $url", e)
        emptyList()
    }

    /** ID3 chapters from the downloaded file, else a ranged fetch. */
    private fun id3Chapters(slug: String, guid: String, episode: com.connor.podcasts.data.Episode?): List<Chapter> {
        episode ?: return emptyList()
        fileFor(slug, guid)?.let { f ->
            if (f.exists()) return Id3Chapters.parse(readFilePrefix(f, maxId3Scan))
        }
        val url = enclosureTransportUrl(episode.enclosureUrl)
        return try {
            client.newCall(
                Request.Builder().url(url).header("Range", "bytes=0-${maxId3Scan - 1}").build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.i(TAG, "id3 probe ${resp.code} for $url")
                    return emptyList()
                }
                val body = resp.body ?: return emptyList()
                val buf = ByteArray(maxId3Scan.toInt())
                var n = 0
                val input = body.byteStream()
                while (n < buf.size) {
                    val r = input.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                Id3Chapters.parse(buf.copyOf(n))
            }
        } catch (e: Exception) {
            Log.w(TAG, "id3 chapters probe failed: $url", e)
            emptyList()
        }
    }

    private fun readFilePrefix(f: File, max: Long): ByteArray {
        val input = f.inputStream()
        input.use {
            val buf = ByteArray(minOf(max, f.length()).toInt())
            var n = 0
            while (n < buf.size) {
                val r = it.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            return buf.copyOf(n)
        }
    }

    companion object {
        private const val TAG = "ChaptersStore"
    }
}
