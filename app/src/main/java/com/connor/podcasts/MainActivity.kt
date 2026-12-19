package com.connor.podcasts

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.navArgument
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.connor.podcasts.ui.ArchiveScreen
import com.connor.podcasts.ui.HomeScreen
import com.connor.podcasts.ui.NewScreen
import com.connor.podcasts.ui.PlayerOpenDrag
import com.connor.podcasts.ui.PlayerScreen
import com.connor.podcasts.ui.PodcastScreen
import com.connor.podcasts.ui.SettingsScreen
import com.connor.podcasts.ui.theme.PodcastsTheme

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RefreshWorker.schedule(this)
        requestNotificationPermissionIfNeeded()
        captureImportIntent(intent)
        setContent {
            PodcastsTheme {
                AppNav()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureImportIntent(intent)
    }

    /** A settings bundle opened from the synced settings folder (a
     *  VIEW intent for a JSON file): park it on the app container for
     *  the settings screen, which the nav pushes for the one
     *  approval tap. */
    private fun captureImportIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.type == "application/json") {
            intent.data?.let { App.get().pendingImportUri.value = it }
        }
    }

    override fun onResume() {
        super.onResume()
        App.get().onActivityResumed()
        // Foreground pull: whatever the web player (or another device)
        // changed lands here, not only on the next cold open.
        App.get().onForeground()
    }

    override fun onPause() {
        App.get().onActivityPaused()
        super.onPause()
        // Queue-only on the caller; the telemetry thread handles the rest.
        com.connor.podcasts.telemetry.Telemetry.event(
            "app_background", mapOf("screenInteractive" to App.get().screenInteractive())
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun AppNav() {
    val nav = rememberNavController()
    // A settings bundle opened from outside pushes Settings to the top
    // so the import section is front and center with its approval tap.
    val pendingImportUri = App.get().pendingImportUri.value
    LaunchedEffect(pendingImportUri) {
        if (pendingImportUri != null) nav.navigate("settings?importUri=" +
            android.net.Uri.encode(pendingImportUri.toString()))
    }
    // The player is NOT a nav destination: it is an overlay drawn on top of
    // the current screen, so the swipe-down dismiss reveals the live page
    // (with the mini player bar) mid-gesture instead of the window
    // background. List screens crossfade quickly between each other.
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    // What the player opens with: 0 = just the player, 1 = the queue
    // sheet already up. The miniplayer's queue button lands on the sheet.
    var playerOpenPage by rememberSaveable { mutableIntStateOf(0) }
    // Set at open time (read once inside the callback, no per-frame
    // subscription): the mini bar's swipe-up expand births the player AT
    // the finger's position, so the entry slide-in must not run — the
    // player's own offset (dragY) starts at the drag and the bar's settle
    // animates it from there. A tap open keeps the slide.
    var playerOpenFromDrag by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = nav,
            startDestination = "home",
            enterTransition = { fadeIn(tween(220)) },
            exitTransition = { fadeOut(tween(220)) },
            popEnterTransition = { fadeIn(tween(220)) },
            popExitTransition = { fadeOut(tween(220)) }
        ) {
            composable("home") {
                HomeScreen(
                    onOpenPodcast = { slug -> nav.navigate("pod/$slug") },
                    onOpenSettings = { nav.navigate("settings") },
                    onOpenPlayer = {
                        playerOpenFromDrag = PlayerOpenDrag.fraction.value != null
                        playerOpenPage = 0; playerOpen = true
                    },
                    onOpenQueue = { playerOpenPage = 1; playerOpen = true },
                    onOpenNew = { nav.navigate("new") },
                    onOpenArchive = { nav.navigate("archive") }
                )
            }
            composable("new") {
                NewScreen(
                    onBack = { nav.popBackStack() },
                    onOpenSettings = { nav.navigate("settings") },
                    onOpenPlayer = {
                        playerOpenFromDrag = PlayerOpenDrag.fraction.value != null
                        playerOpenPage = 0; playerOpen = true
                    },
                    onOpenQueue = { playerOpenPage = 1; playerOpen = true }
                )
            }
            composable("pod/{slug}") { entry ->
                val slug = entry.arguments?.getString("slug") ?: return@composable
                PodcastScreen(
                    slug = slug,
                    onBack = { nav.popBackStack() },
                    onOpenPlayer = {
                        playerOpenFromDrag = PlayerOpenDrag.fraction.value != null
                        playerOpenPage = 0; playerOpen = true
                    },
                    onOpenQueue = { playerOpenPage = 1; playerOpen = true }
                )
            }
            composable("archive") {
                ArchiveScreen(
                    onBack = { nav.popBackStack() },
                    onOpenPodcast = { slug -> nav.navigate("pod/$slug") },
                    onOpenPlayer = {
                        playerOpenFromDrag = PlayerOpenDrag.fraction.value != null
                        playerOpenPage = 0; playerOpen = true
                    },
                    onOpenQueue = { playerOpenPage = 1; playerOpen = true }
                )
            }
            composable(
                route = "settings?importUri={importUri}",
                arguments = listOf(navArgument("importUri") { defaultValue = "" }),
            ) { entry ->
                SettingsScreen(
                    onBack = { nav.popBackStack() },
                    pendingImportUri = entry.arguments?.getString("importUri"),
                )
            }
        }
        AnimatedVisibility(
            visible = playerOpen,
            // Drag births skip the slide-in entirely: the player is already
            // positioned at the finger (dragY), and a slide running under it
            // would fight the mirror. EnterTransition.None places it
            // immediately; the mini bar's settle does the motion.
            enter = if (playerOpenFromDrag) EnterTransition.None
            else slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it },
            // Closing is choreographed inside PlayerScreen (the pane slides
            // itself off-screen, then clears the flag): unmount instantly.
            exit = ExitTransition.None
        ) {
            // key() by the requested page: PlayerScreen's rememberSaveable
            // state (queue sheet open, panels) would restore stale values on
            // re-entry and ignore initialPage. A new key forces fresh state
            // that honors it (0 = player, 1 = queue sheet open).
            key(playerOpenPage) {
                PlayerScreen(
                    onBack = {
                        playerOpen = false
                        playerOpenFromDrag = false
                    },
                    initialPage = playerOpenPage
                )
            }
        }
    }
}
