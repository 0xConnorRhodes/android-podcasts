package com.connor.podcasts2

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
    NavHost(navController = nav, startDestination = "home") {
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
        composable("player") {
            PlayerScreen(onBack = { nav.popBackStack() })
        }
        composable("settings") {
            SettingsScreen(onBack = { nav.popBackStack() })
        }
    }
}
