package com.connor.podcasts.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player

/**
 * Session player wrapper that remaps the media session's skip-to-next /
 * skip-to-previous actions to the app's ±30 s skip — what the Wear OS media
 * controls' forward/back arrows dispatch — instead of the default
 * media-item navigation (which would hop the sentinel windows around the
 * episode, see PlayerConnection.loadEpisode).
 *
 * Two halves, both load-bearing:
 *
 * 1. Advertising: the session player's command set IS the advertised
 *    PlaybackStateCompat action set (COMMAND_SEEK_TO_NEXT / NEXT_MEDIA_ITEM →
 *    ACTION_SKIP_TO_NEXT, PREVIOUS variants → ACTION_SKIP_TO_PREVIOUS), and
 *    the compat path additionally refuses to dispatch unless the command
 *    reports available (MediaSessionLegacyStub checks isCommandAvailable
 *    before invoking onSkipToNext). The overrides below add the four seek
 *    commands to every surface that reads the command set.
 *
 * 2. Mapping: compat ACTION_SKIP_TO_NEXT lands on [seekToNext] (not the
 *    MediaItem variant); media3 controllers and media-key paths use the
 *    MediaItem variants — all four are mapped, so every dispatch path hits
 *    the same ±30 s skip through the app's own PlayerConnection.skip()
 *    (position tracking + persistence included).
 *
 * Advertising alone was NOT enough for the actual Wear card (v86 shipped it
 * and the watch stayed dead): the Wear companion derives the card's arrow
 * support from TIMELINE FACTS — it recomputes native-ExoPlayer availability
 * (next/previous window exists?) over the bridged timeline instead of
 * trusting the granted command set (decoded live off the watch's
 * MediaUpdate protobuf). That is why the session timeline carries a silent
 * sentinel window on each side of the episode (PlayerConnection): it makes
 * the companion's own next/previous booleans true, the arrows enable, and
 * their taps dispatch the media-item seek variants mapped here. Episode
 * navigation is NOT remapped: the in-app "Next episode" button and the
 * end-of-episode auto-advance run through PlayerConnection directly.
 */
class WearSkipPlayer(
    player: Player,
    private val skipSec: (Int) -> Unit
) : ForwardingPlayer(player) {

    // Attribution hook (PlaybackCommands): the MediaSession drives THIS
    // player for every controller command — the app's own MediaController
    // (PlayerConnection, one binder hop after it recorded the command),
    // the media notification, headset/AVRCP, watch, assistant. Recording
    // here attributes each one; ExoPlayer's internal playWhenReady changes
    // (audio focus, becoming noisy, end of item) never pass through a
    // ForwardingPlayer and are labelled by their reason instead.
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        PlaybackCommands.onSessionPlayerCommand(if (playWhenReady) PlaybackCommands.Cmd.PLAY else PlaybackCommands.Cmd.PAUSE)
        super.setPlayWhenReady(playWhenReady)
    }

    override fun play() {
        PlaybackCommands.onSessionPlayerCommand(PlaybackCommands.Cmd.PLAY)
        super.play()
    }

    override fun pause() {
        PlaybackCommands.onSessionPlayerCommand(PlaybackCommands.Cmd.PAUSE)
        super.pause()
    }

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
