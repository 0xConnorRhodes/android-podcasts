package com.connor.podcasts.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The settings bundle: parse (format, app-id rejection, scalar
 * coercion), apply through the same store the settings page uses
 * (secrets encrypted at rest), and the field-to-section map the
 * summary and the per-section probes are driven from.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SettingsImportTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun store() = SettingsStore(context, PlainCipher())

    private fun bundle(fields: String, appId: String = SettingsImport.APP_ID) = """
        {"appId": "$appId", "formatVersion": 1, "fields": {$fields}}
    """.trimIndent()

    @Test
    fun parseValidBundle() {
        val parsed = SettingsImport.parse(
            bundle("\"Server URL\": \"https://db.example.com\", \"Database\": \"podcasts-db\"")
        )
        assertEquals(SettingsImport.APP_ID, parsed.appId)
        assertEquals(1, parsed.formatVersion)
        assertEquals("https://db.example.com", parsed.fields["Server URL"])
        assertEquals("podcasts-db", parsed.fields["Database"])
    }

    @Test
    fun wrongAppIsRejectedByName() {
        try {
            SettingsImport.parse(
                bundle("\"Server URL\": \"x\"", appId = "com.connor.notes")
            )
            fail("expected WrongAppException")
        } catch (e: WrongAppException) {
            assertEquals("com.connor.notes", e.bundleAppId)
            assertTrue(e.message!!.contains("com.connor.notes"))
        }
    }

    @Test
    fun malformedAndUnversionedFilesAreRefused() {
        for (text in listOf(
            "not json at all",
            "{\"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\"}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 2, \"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1, " +
                "\"fields\": {\"Server URL\": {\"nested\": true}}}",
        )) {
            try {
                SettingsImport.parse(text)
                fail("expected InvalidBundleException for: $text")
            } catch (expected: InvalidBundleException) {
                // one of the six malformed shapes above
            } catch (wrong: WrongAppException) {
                fail("wrong-app rejection must not fire for: $text")
            }
        }
    }

    @Test
    fun applyWritesTheSameStoreTheSettingsPageUses(): Unit = runBlocking {
        val s = store()
        val parsed = SettingsImport.parse(
            bundle(
                "\"Server URL\": \"https://db.example.com\"," +
                    "\"Database\": \"podcasts-db\"," +
                    "\"CouchDB username\": \"podcasts-app\"," +
                    "\"CouchDB password\": \"pw-123\"," +
                    "\"Feed server base URL\": \"https://api.example.com\"," +
                    "\"Feed server API key\": \"key-1\"," +
                    "\"futureField\": \"ignored\""
            )
        )
        val applied = SettingsImport.apply(parsed, s)
        assertEquals(
            listOf(
                "Server URL", "Database", "CouchDB username", "CouchDB password",
                "Feed server base URL", "Feed server API key",
            ),
            applied,
        )
        assertEquals("https://db.example.com", s.couchUrl.value)
        assertEquals("podcasts-db", s.couchDbName.value)
        assertEquals("podcasts-app", s.couchUser.value)
        assertEquals("pw-123", s.couchPassword.value)
        assertEquals("https://api.example.com", s.feedServerBase.value)
        assertEquals("key-1", s.feedServerKey.value)
        assertTrue(s.syncConfigured())
        assertTrue(s.feedServerConfigured())
    }

    @Test
    fun importedSecretsSurviveARebuild(): Unit = runBlocking {
        val parsed = SettingsImport.parse(
            bundle("\"CouchDB password\": \"pw-123\", \"Feed server API key\": \"key-1\"")
        )
        SettingsImport.apply(parsed, store())
        val rebuilt = store()
        assertEquals("pw-123", rebuilt.couchPassword.value)
        assertEquals("key-1", rebuilt.feedServerKey.value)
    }

    @Test
    fun fieldSectionsCoverEveryKnownField() {
        assertEquals(
            setOf(
                "Server URL", "Database", "CouchDB username", "CouchDB password",
                "Feed server base URL", "Feed server API key",
            ),
            SettingsImport.FIELD_SECTIONS.keys,
        )
        assertEquals(
            setOf("Sync (CouchDB)", "Feed server"),
            SettingsImport.FIELD_SECTIONS.values.toSet(),
        )
    }
}
