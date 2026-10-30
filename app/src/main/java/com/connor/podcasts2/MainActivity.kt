package com.connor.podcasts2

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.runtime.Composable
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.connor.podcasts2.ui.HomeScreen
import com.connor.podcasts2.ui.PlayerScreen
import com.connor.podcasts2.ui.PodcastScreen
import com.connor.podcasts2.ui.SettingsScreen
import com.connor.podcasts2.ui.theme.PodcastsTheme

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RefreshWorker.schedule(this)
        requestNotificationPermissionIfNeeded()
        setContent {
            PodcastsTheme {
                AppNav()
            }
        }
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
    // Quick crossfade between the list screens; the player overrides its own
    // enter with a slide up from the bottom edge (it draws on top during the
    // transition). The dismiss slide lives in PlayerScreen itself, which
    // animates the pane down and then pops back.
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
                onOpenPlayer = { nav.navigate("player") }
            )
        }
        composable("pod/{slug}") { entry ->
            val slug = entry.arguments?.getString("slug") ?: return@composable
            PodcastScreen(
                slug = slug,
                onBack = { nav.popBackStack() },
                onOpenPlayer = { nav.navigate("player") }
            )
        }
        composable(
            "player",
            enterTransition = {
                slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it }
            }
        ) {
            PlayerScreen(onBack = { nav.popBackStack() })
        }
        composable("settings") {
            SettingsScreen(onBack = { nav.popBackStack() })
        }
    }
}
