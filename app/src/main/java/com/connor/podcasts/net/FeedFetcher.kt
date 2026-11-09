package com.connor.podcasts.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.connor.podcasts.BuildConfig
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.FeedSnapshot
import com.connor.podcasts.data.RssParser
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Watches connectivity so sync/downloads can pause while offline. */
class NetworkMonitor(context: Context) {
    private val cm = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _online = MutableStateFlow(false)
    val online: StateFlow<Boolean> = _online

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refresh() }
        override fun onLost(network: Network) { refresh() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { refresh() }
    }

    init {
        refresh()
        // Track the default network for the whole process. The monitor used
        // to sample connectivity exactly once, at process start: WorkManager
        // wakes this app while the phone is in doze, one read saw an
        // unvalidated network, and every fetch/sync in that process then
        // failed as "offline" all day on a working Wi-Fi — the 2026-11-09
        // add-by-Apple-URL bug (telemetry: every fetch_failed that day is
        // reason=offline, all hosts, one long-lived session).
        cm.registerDefaultNetworkCallback(callback)
    }

    fun refresh() {
        _online.value = currentlyOnline()
    }

    fun unmetered(): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Usable default network. Deliberately NOT NET_CAPABILITY_VALIDATED:
     *  that flag only means Android's connectivitycheck probe succeeded,
     *  which fails on DNS-filtered LANs while real HTTPS works fine —
     *  treating it as offline made the app refuse fetches on a working
     *  network. The fetch itself is the real connectivity test; on a
     *  genuinely dead network it fails with a concrete reason instead of
     *  a false "offline". */
    private fun currentlyOnline(): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

/**
 * Fetches RSS feeds and registers video channels for the /feeds private
 * feeds. Requests to api.example.com carry the api key; requests to
 * public hosts are sent clean (never leak the key off-box).
 */
class FeedFetcher(
    private val client: OkHttpClient,
    network: NetworkMonitor
) {
    private val net = network

    /** Why the last fetch() failed — the add-feed dialog shows this so
     *  "Couldn't fetch that feed" isn't a dead end. Null after success. */
    @Volatile var lastFailure: String? = null
        private set

    private fun fail(reason: String, feedUrl: String): Boolean {
        lastFailure = reason
        Log.w(TAG, "fetch $feedUrl: $reason")
        Telemetry.event("fetch_failed", mapOf(
            "host" to runCatching { feedUrl.toHttpUrlOrNull()?.host }.getOrNull(),
            "reason" to reason,
        ))
        return false
    }

    /** Fetch + parse a feed. Returns null on any failure (offline, HTTP
     *  error, bad XML) — callers keep the cached snapshot. Failures are
     *  logged AND sent to telemetry with the concrete reason: a silent
     *  null here made add-feed failures undebuggable (example extras
     *  failed on the phone for days with no way to see why, 2026-11). */
    suspend fun fetch(feedUrl: String): FeedSnapshot? = withContext(Dispatchers.IO) {
        lastFailure = null
        // Decide on a fresh read, not the last callback's snapshot: a fetch
        // can run before NetworkMonitor's first callback fires (process wake
        // from doze), and a stale snapshot here fails live networks.
        net.refresh()
        if (!net.online.value) {
            fail("offline", feedUrl)
            return@withContext null
        }
        try {
            val builder = Request.Builder().url(feedUrl).get()
            if (isApiUrl(feedUrl)) builder.header("x-api-key", BuildConfig.SERVER_API_KEY)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    fail("HTTP ${resp.code}", feedUrl)
                    return@use null
                }
                val body = resp.body?.string()
                if (body == null) {
                    fail("null body", feedUrl)
                    return@use null
                }
                parseOrReport(body, feedUrl)
            }
        } catch (e: Exception) {
            fail("error: ${e.javaClass.simpleName}: ${e.message?.take(140)}", feedUrl)
            null
        }
    }

    private fun parseOrReport(body: String, feedUrl: String): FeedSnapshot? {
        val snapshot = RssParser.parse(body.reader())
        // keep the subscription's title stable across title-less fetches
        if (snapshot.title.isBlank()) {
            fail("blank title (${snapshot.episodes.size} eps, ${body.length} chars)", feedUrl)
            return null
        }
        lastFailure = null
        return snapshot
    }

    /** Resolve an episode's play/download URL: same URL, plus the api key
     *  header when it points at the private api. Returns (url, apiKeyHeader). */
    fun enclosureRequestInfo(episode: Episode): Pair<String, String?> {
        val url = com.connor.podcasts.data.enclosureTransportUrl(episode.enclosureUrl)
        return url to if (isApiUrl(url)) BuildConfig.SERVER_API_KEY else null
    }

    /** POST /feeds/channels — register a video channel, get its feed path. */
    suspend fun addChannelFeed(url: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().put("url", url).toString()
            val req = Request.Builder()
                .url("${BuildConfig.SERVER_API_BASE}/feeds/channels")
                .header("x-api-key", BuildConfig.SERVER_API_KEY)
                .post(okhttp3.RequestBody.create(null, body))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(RuntimeException("HTTP ${resp.code}"))
                }
                val data = JSONObject(resp.body?.string() ?: "{}")
                val path = data.optString("feed_path", "")
                if (path.isBlank()) {
                    return@withContext Result.failure(RuntimeException("no feed_path in response"))
                }
                Result.success("${BuildConfig.SERVER_API_BASE}$path")
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Resolve an Apple Podcasts show link (podcasts.apple.com/…/id123)
     *  to the show's RSS feed URL via the public iTunes lookup API. The
     *  phone does this itself — it's a plain public GET, no server hop
     *  and no api key, like fetching any other feed. */
    suspend fun resolveApplePodcast(url: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val id = extractApplePodcastId(url)
                ?: return@withContext Result.failure(RuntimeException("no podcast id in url"))
            val req = Request.Builder().url("https://itunes.apple.com/lookup?id=$id").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@use Result.failure(RuntimeException("HTTP ${resp.code}"))
                }
                val data = JSONObject(resp.body?.string() ?: "{}")
                val feed = data.optJSONArray("results")?.optJSONObject(0)
                    ?.optString("feedUrl", "") ?: ""
                if (feed.isBlank()) {
                    Result.failure(RuntimeException("no feedUrl in lookup response"))
                } else {
                    Result.success(feed)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "FeedFetcher"

        fun isApiUrl(url: String): Boolean = url.startsWith(BuildConfig.SERVER_API_BASE)

        /** Podcast id from an Apple Podcasts URL: path style
         *  `/podcast/the-vergecast/id430333725` or query style `?id=430333725`. */
        fun extractApplePodcastId(url: String): String? =
            Regex("""[?&]id=(\d+)""").find(url)?.groupValues?.get(1)
                ?: Regex("""/id(\d+)""").find(url)?.groupValues?.get(1)
    }
}

fun podcastsHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()
