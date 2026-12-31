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
        // 24 = the MediaPad M3 (Android 7). API 26+ calls are version-guarded
        // with real pre-26 paths; java.time is core-library-desugared.
        minSdk = 24
        targetSdk = 35
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1.0"
        vectorDrawables { useSupportLibrary = true }

        // All server settings (CouchDB sync, the private feed server) are
        // user-entered on device and Keystore-encrypted at rest; sync stays
        // off and video channel registration stays hidden until configured. Local
        // diagnostics record to a file on the device only, behind an
        // off-by-default Settings toggle. Nothing is baked into the build.
        // Content hash of the app source, passed by the release tooling as
        // -Papp.sourceHash. Baked into the APK so the release script can
        // verify the built APK matches the source it was invoked against.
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
        // applicationId (separate data, no production install to clobber).
        // Sync and diagnostics are configured on the device under test (the
        // sync-settings scenario drives the real Settings UI; the device
        // command receiver writes the store directly); the fixture server
        // is reached over `adb reverse`. Test-only code (command receiver,
        // audio-focus probe) lives in src/e2etest and is in no other
        // variant. Never released.
        create("e2etest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".e2etest"
            versionNameSuffix = "-e2etest"
            matchingFallbacks += listOf("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // java.time (Models date parsing is perf-critical and the sync
        // guard compares its timestamps — semantics must not change), so
        // desugaring over hand-rolled Date/Calendar rewrites.
        isCoreLibraryDesugaringEnabled = true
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

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
