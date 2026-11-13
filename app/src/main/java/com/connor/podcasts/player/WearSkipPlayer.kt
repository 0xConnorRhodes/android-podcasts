package com.connor.podcasts.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player

/**
 * Session player wrapper that remaps the media session's skip-to-next /
 * skip-to-previous actions to the app's ±30 s skip — what the Wear OS media
 * controls' forward/back arrows dispatch — instead of the default
 * media-item navigation (a no-op on the one-item-per-episode timeline).
 *
 * Why a wrapper: the session player's command set IS the advertised
 * PlaybackStateCompat action set (COMMAND_SEEK_TO_NEXT / NEXT_MEDIA_ITEM →
 * ACTION_SKIP_TO_NEXT, PREVIOUS variants → ACTION_SKIP_TO_PREVIOUS), and a
 * single-item ExoPlayer timeline advertises neither pair, so the Wear arrows
 * render dead. The compat path additionally refuses to dispatch unless
 * COMMAND_SEEK_TO_NEXT / PREVIOUS report available (MediaSessionLegacyStub
 * checks isCommandAvailable before invoking onSkipToNext), so both halves —
 * advertising in the override of [isCommandAvailable]/[getAvailableCommands]
 * and the mapping in the seek overrides — are load-bearing.
 *
 * Compat ACTION_SKIP_TO_NEXT lands on [seekToNext] (not the MediaItem
 * variant); media3 controllers and media-key paths use the MediaItem
 * variants — all four are mapped, so every dispatch path hits the same
 * ±30 s skip through the app's own PlayerConnection.skip() (position
 * tracking + persistence included). Episode navigation is NOT remapped here:
 * the in-app "Next episode" button and the end-of-episode auto-advance run
 * through PlayerConnection directly and are untouched.
 */
class WearSkipPlayer(
    player: Player,
    private val skipSec: (Int) -> Unit
) : ForwardingPlayer(player) {

    override fun seekToNext() = skipSec(30)

    override fun seekToNextMediaItem() = skipSec(30)

    override fun seekToPrevious() = skipSec(-30)

    override fun seekToPreviousMediaItem() = skipSec(-30)

    override fun hasNextMediaItem(): Boolean = true

    override fun hasPreviousMediaItem(): Boolean = true

    override fun isCommandAvailable(command: Int): Boolean =
        when (command) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
            else -> super.isCommandAvailable(command)
        }

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
}
