package com.connor.podcasts2.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.connor.podcasts2.BuildConfig
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.FeedSnapshot
import com.connor.podcasts2.data.RssParser
import com.connor.podcasts2.telemetry.Telemetry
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

    private val _online = MutableStateFlow(currentlyOnline())
    val online: StateFlow<Boolean> = _online

    fun refresh() {
        _online.value = currentlyOnline()
    }

    fun unmetered(): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun currentlyOnline(): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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

    private fun fail(reason: String, feedUrl: String, via: String): Boolean {
        lastFailure = reason
        Log.w(TAG, "fetch $feedUrl: $reason (via $via)")
        Telemetry.event("fetch_failed", mapOf(
            "host" to runCatching { feedUrl.toHttpUrlOrNull()?.host }.getOrNull(),
            "via" to via,
            "reason" to reason,
        ))
        return false
    }

    /** Fetch + parse a feed. Returns null on any failure (offline, HTTP
     *  error, bad XML) — callers keep the cached snapshot. When the phone's
     *  own network path can't reach the host (blocked DNS, bot challenges
     *  on the phone's IP — example extras, 2026-11), retries once through
     *  GET /feeds/fetch on the api server. Failures are logged AND sent to
     *  telemetry: a silent null made add-feed failures undebuggable. */
    suspend fun fetch(feedUrl: String): FeedSnapshot? = withContext(Dispatchers.IO) {
        lastFailure = null
        if (!net.online.value) {
            fail("offline", feedUrl, "direct")
            return@withContext null
        }
        val direct = try {
            fetchDirect(feedUrl)
        } catch (e: Exception) {
            fail("error: ${e.javaClass.simpleName}: ${e.message?.take(120)}", feedUrl, "direct")
            null
        }
        direct ?: if (isApiUrl(feedUrl)) {
            null // the api host IS the server; proxying it through itself adds nothing
        } else try {
            fetchViaServer(feedUrl)
        } catch (e: Exception) {
            fail("error: ${e.javaClass.simpleName}: ${e.message?.take(120)}", feedUrl, "server")
            null
        }
    }

    private fun fetchDirect(feedUrl: String): FeedSnapshot? {
        return try {
            val builder = Request.Builder().url(feedUrl).get()
            if (isApiUrl(feedUrl)) builder.header("x-api-key", BuildConfig.SERVER_API_KEY)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    fail("HTTP ${resp.code}", feedUrl, "direct")
                    return null
                }
                val body = resp.body?.string()
                if (body == null) {
                    fail("null body", feedUrl, "direct")
                    return null
                }
                parseOrReport(body, feedUrl, "direct")
            }
        } catch (e: Exception) {
            fail("error: ${e.javaClass.simpleName}: ${e.message?.take(120)}", feedUrl, "direct")
            null
        }
    }

    /** Same url through our api server (server IP/DNS reaches the host
     *  even when the phone can't). Carries the api key like /feeds/channels. */
    private fun fetchViaServer(feedUrl: String): FeedSnapshot? {
        val via = "server"
        return try {
            val encoded = java.net.URLEncoder.encode(feedUrl, "UTF-8")
            val req = Request.Builder()
                .url("${BuildConfig.SERVER_API_BASE}/feeds/fetch?url=$encoded")
                .header("x-api-key", BuildConfig.SERVER_API_KEY)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    fail("HTTP ${resp.code}", feedUrl, via)
                    return null
                }
                val body = resp.body?.string()
                if (body == null) {
                    fail("null body", feedUrl, via)
                    return null
                }
                parseOrReport(body, feedUrl, via)
            }
        } catch (e: Exception) {
            fail("error: ${e.javaClass.simpleName}: ${e.message?.take(120)}", feedUrl, via)
            null
        }
    }

    private fun parseOrReport(body: String, feedUrl: String, via: String): FeedSnapshot? {
        val snapshot = RssParser.parse(body.reader())
        // keep the subscription's title stable across title-less fetches
        if (snapshot.title.isBlank()) {
            fail("blank title (${snapshot.episodes.size} eps, ${body.length} chars)", feedUrl, via)
            return null
        }
        lastFailure = null
        return snapshot
    }

    /** Resolve an episode's play/download URL: same URL, plus the api key
     *  header when it points at the private api. Returns (url, apiKeyHeader). */
    fun enclosureRequestInfo(episode: Episode): Pair<String, String?> {
        val url = com.connor.podcasts2.data.enclosureTransportUrl(episode.enclosureUrl)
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

fun podcasts2HttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()
