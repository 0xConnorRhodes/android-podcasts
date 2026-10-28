package com.connor.podcasts2.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.connor.podcasts2.BuildConfig
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.FeedSnapshot
import com.connor.podcasts2.data.RssParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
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

    /** Fetch + parse a feed. Returns null on any failure (offline, HTTP
     *  error, bad XML) — callers keep the cached snapshot. */
    suspend fun fetch(feedUrl: String): FeedSnapshot? = withContext(Dispatchers.IO) {
        if (!net.online.value) return@withContext null
        try {
            val builder = Request.Builder().url(feedUrl).get()
            if (isApiUrl(feedUrl)) builder.header("x-api-key", BuildConfig.SERVER_API_KEY)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val snapshot = RssParser.parse(body.reader())
                // keep the subscription's title stable across title-less fetches
                if (snapshot.title.isBlank()) null else snapshot
            }
        } catch (_: Exception) {
            null
        }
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

    companion object {
        fun isApiUrl(url: String): Boolean = url.startsWith(BuildConfig.SERVER_API_BASE)
    }
}

fun podcasts2HttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()
