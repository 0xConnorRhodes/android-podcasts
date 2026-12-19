package com.connor.podcasts.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Settings "Test connection" probes: the same kind of request the real
 * features make, with the values as saved or typed, and a plain-text
 * result for the UI — the raw HTTP status and body, or the raw
 * exception. Nothing is sanitized into a friendly message.
 */
object ConnectionTest {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** GET the database info document with HTTP Basic auth, the same
     *  base URL and credentials the sync engine uses. */
    suspend fun couch(url: String, db: String, user: String, password: String): String {
        blankFailure(
            "server URL" to url, "database" to db,
            "username" to user, "password" to password,
        )?.let { return it }
        return execute {
            Request.Builder()
                .url("${url.trim().trimEnd('/')}/${db.trim()}")
                .header("Authorization", Credentials.basic(user.trim(), password))
                .header("Accept", "application/json")
                .get()
                .build()
        }
    }

    /** GET the feed server's channel route with the API key header —
     *  the same path the app's channel registration posts to, read
     *  instead of written so the probe is harmless. The channel route
     *  answers POST only, so the raw status here is a reachability
     *  answer: any HTTP status means the server answered (401/403 mean
     *  the key is refused); no answer at all is the raw exception. */
    suspend fun feedServer(base: String, key: String): String {
        blankFailure("server base URL" to base, "API key" to key)?.let { return it }
        return execute {
            Request.Builder()
                .url("${base.trim().trimEnd('/')}/feeds/channels")
                .header("x-api-key", key)
                .header("Accept", "application/json")
                .get()
                .build()
        }
    }

    /** True when the raw probe text counts as a pass: the server
     *  answered and did not refuse the key. Reachability plus key
     *  acceptance is what the probe can prove for a POST-only route. */
    fun probePassed(detail: String): Boolean =
        !detail.startsWith("Failed:") &&
            !detail.contains("HTTP 401") &&
            !detail.contains("HTTP 403")

    private fun blankFailure(vararg fields: Pair<String, String>): String? {
        val missing = fields.filter { it.second.isBlank() }.map { it.first }
        if (missing.isEmpty()) return null
        return "Failed: ${missing.joinToString(", ")} is blank. No request was sent."
    }

    private suspend fun execute(build: () -> Request): String = withContext(Dispatchers.IO) {
        try {
            httpClient.newCall(build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val shown = if (body.length > MAX_BODY_CHARS) {
                    body.take(MAX_BODY_CHARS) + "\n[body truncated at $MAX_BODY_CHARS chars]"
                } else {
                    body
                }
                val verdict = if (resp.isSuccessful) "OK" else "Failed"
                "$verdict: HTTP ${resp.code} ${resp.message}\n$shown".trimEnd()
            }
        } catch (e: Exception) {
            "Failed: ${e.javaClass.name}: ${e.message}"
        }
    }

    private const val MAX_BODY_CHARS = 2000
}
