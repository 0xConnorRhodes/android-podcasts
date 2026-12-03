import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Version is read from version.properties (gitignored, bumped by
// scripts/bin/android-release) so release bumps don't dirty the tracked
// build.gradle.kts. See configs/agents/skills/android-build-files.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}


apply(from = rootProject.file("../forge-secrets.gradle"))

fun forgeSecret(property: String, extract: String): String =
    (extra["forgeSecretLiteral"] as groovy.lang.Closure<*>).call(property, extract) as String


android {
    namespace = "com.connor.podcasts"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        // applicationId predates the Podcasts 2 → Podcasts rename (2026-11).
        // It is the app's on-device identity: changing it makes Android treat
        // the next APK as a brand-new app and the phone would need a fresh
        // install, losing local downloads/settings. Keep it stable.
        applicationId = "com.connor.podcasts2"
        minSdk = 26
        targetSdk = 35
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1.0"
        vectorDrawables { useSupportLibrary = true }
        // E2E builds (scripts/bin/android-e2e passes -Papp.e2e=true) point
        // sync AND telemetry at loopback, so an emulator run can never read
        // or write the real databases: a scenario that needs sync serves a
        // fake CouchDB over adb reverse tcp:5984 (17-new-page-cold.sh); the
        // rest opt out with `settings put global podcasts_disable_sync 1`.
        // The clock app tags telemetry device=e2e-* instead; here the
        // endpoint itself is loopback.
        val e2e = providers.gradleProperty("app.e2e").isPresent
        buildConfigField(
            "String",
            "COUCH_URL",
            if (e2e) "\"http://127.0.0.1:5984\"" else "\"https://db.example.com\""
        )
        // CouchDB database names. Production reads/writes podcasts-sync and
        // podcasts-telemetry; the e2etest build type (below) points
        // at test-named databases so a device run can never write real sync
        // state or real telemetry (scripts/android-e2e/podcasts/
        // 89-transition-focus-stop.sh). Read at runtime, not hardcoded:
        // net/SyncApi.kt and telemetry/Telemetry.kt build their endpoints
        // from these.
        buildConfigField("String", "SYNC_DB_NAME", "\"podcasts-sync\"")
        buildConfigField("String", "TELEMETRY_DB_NAME", "\"podcasts-telemetry\"")
        buildConfigField(
            "String",
            "COUCH_USER",
            "\"connor\""
        )
        buildConfigField(
            "String",
            "COUCH_PASSWORD",
            forgeSecret("couchPassword", """["couchdb"]["adminPassword"]""")
        )
        // api.example.com — private feed-server feeds (video channels) use
        // the same api key as the other personal apps. Playback + subscription
        // sync goes straight to CouchDB.
        buildConfigField(
            "String",
            "SERVER_API_BASE",
            "\"https://api.example.com\""
        )
        buildConfigField(
            "String",
            "SERVER_API_KEY",
            forgeSecret("apiServerKey", """["api"]["serverKey"]""")
        )
        // Content hash of the app source, passed by scripts/android-release as
        // -Papp.sourceHash. Baked into the APK so the release script can verify
        // the built APK matches the source it was invoked against.
        buildConfigField(
            "String",
            "SOURCE_HASH",
            "\"SRCHASH:" + providers.gradleProperty("app.sourceHash").getOrElse("dev") + "\""
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        // Device e2e variant: `android-e2e podcasts --serial <adb serial>
        // --build-type e2etest`. The production code under its own
        // applicationId (separate data, no production install to clobber),
        // test-named databases, and a loopback-only Couch URL reached over
        // `adb reverse` — the host's fixture proxy
        // (scripts/android-e2e/podcasts/transition-fixture.py) serves the
        // synthesized test episodes and forwards to the real CouchDB with
        // injectable latency/failures. Test-only code (command receiver,
        // audio-focus probe) lives in src/e2etest and is in no other
        // variant. Never released.
        create("e2etest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".e2etest"
            versionNameSuffix = "-e2etest"
            matchingFallbacks += listOf("debug")
            buildConfigField("String", "COUCH_URL", "\"http://127.0.0.1:5999\"")
            buildConfigField("String", "SYNC_DB_NAME", "\"podcasts-sync-test\"")
            buildConfigField(
                "String", "TELEMETRY_DB_NAME", "\"podcasts-telemetry-test\""
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // HTTP: feed fetch, enclosure downloads, direct CouchDB sync
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // cover-art loading (subscriptions grid, miniplayer, player screen)
    implementation("io.coil-kt:coil-compose:2.7.0")

    // periodic feed refresh + auto-download
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation("androidx.compose.animation:animation-graphics")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")

    // Media3 (ExoPlayer + Media session)
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-common:1.5.1")
    // Clip export (trim + transcode to m4a), same pipeline as the audiobook player
    implementation("androidx.media3:media3-transformer:1.5.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
