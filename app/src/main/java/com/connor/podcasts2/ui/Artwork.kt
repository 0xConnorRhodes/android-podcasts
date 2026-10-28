package com.connor.podcasts2.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlin.math.abs

/** Placeholder tint for feeds without (or while loading) cover art — stable
 *  per title so a feed keeps the same color across screens. */
private fun artColor(title: String): Color {
    val hues = listOf(0xFF3F6B4F, 0xFF4F6B8F, 0xFF6B4F8F, 0xFF8F6B4F, 0xFF4F8F6B, 0xFF8F4F6B)
    return Color(hues[abs(title.hashCode()) % hues.size])
}

/**
 * Cover art with a rounded-corner clip and a lettered placeholder, used by
 * the subscriptions grid/list, the miniplayer, and the player screen.
 */
@Composable
fun PodcastArtwork(
    coverUrl: String?,
    title: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp
) {
    var failed by remember(coverUrl) { mutableStateOf(false) }
    val showImage = coverUrl != null && !failed
    Box(
        modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(artColor(title))
    ) {
        if (showImage) {
            AsyncImage(
                model = coverUrl,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onError = { failed = true }
            )
        } else {
            Text(
                title.trim().take(1).ifBlank { "?" }.uppercase(),
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}
