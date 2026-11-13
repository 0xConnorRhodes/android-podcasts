package com.connor.podcasts.player

import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The Wear OS media controls' forward/back arrows dispatch the session's
 * skip-to-next/previous actions (compat ACTION_SKIP_TO_NEXT/PREVIOUS). The
 * contract under test, against a delegate that advertises NEITHER command
 * (what a single-item ExoPlayer timeline looks like — the reason the Wear
 * arrows were dead):
 *
 *  1. the wrapper advertises all four seek-to-next/previous commands, so
 *     they land in the PlaybackStateCompat actions and the compat stub will
 *     actually dispatch them;
 *  2. every seek dispatch path (seekToNext from the compat stub,
 *     seekToNextMediaItem from media3 controllers / media keys, and the
 *     previous counterparts) maps to the ±30 s skip;
 *  3. everything else still forwards to the delegate.
 *
 * Robolectric (not plain JUnit): Player.Commands builds on
 * android.util.SparseBooleanArray, whose stub in the mockable jar silently
 * no-ops, so an EMPTY-based buildUpon().add(...).build() would come back
 * empty under plain JUnit and lie about the advertising half.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WearSkipPlayerTest {

    /** Proxy fake in the PlaybackFocusTest style: never advertises the
     *  skip commands, but stores the state the forwarding tests read back. */
    private fun unavailableSkipPlayer(): Player {
        var playWhenReady = false
        return java.lang.reflect.Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> { /* ignore */ }
                "removeListener" -> { /* ignore */ }
                "getAvailableCommands" -> Player.Commands.EMPTY
                "play" -> { playWhenReady = true; null }
                "pause" -> { playWhenReady = false; null }
                "getPlayWhenReady" -> playWhenReady
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as Player
    }

    @Test
    fun `skip commands are advertised even though the delegate lacks them`() {
        val delegate = unavailableSkipPlayer()
        val player = WearSkipPlayer(delegate) {}
        val skipCommands = intArrayOf(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        )
        for (c in skipCommands) {
            assertTrue("command $c not available", player.isCommandAvailable(c))
            assertTrue(
                "command $c not in availableCommands",
                player.availableCommands.contains(c)
            )
            assertFalse("delegate unexpectedly has $c", delegate.isCommandAvailable(c))
        }
    }

    @Test
    fun `every skip dispatch path maps to plus-minus 30 seconds`() {
        val skips = mutableListOf<Int>()
        val mapped = WearSkipPlayer(unavailableSkipPlayer()) { skips += it }
        mapped.seekToNext()
        mapped.seekToNextMediaItem()
        mapped.seekToPrevious()
        mapped.seekToPreviousMediaItem()
        assertEquals(listOf(30, 30, -30, -30), skips)
    }

    @Test
    fun `hasNext and hasPrevious are true so wear keeps the arrows enabled`() {
        val player = WearSkipPlayer(unavailableSkipPlayer()) {}
        assertTrue(player.hasNextMediaItem())
        assertTrue(player.hasPreviousMediaItem())
    }

    @Test
    fun `other commands and calls still forward to the delegate`() {
        val player = WearSkipPlayer(unavailableSkipPlayer()) {}
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_BACK))
        assertFalse(player.isPlaying)
        player.play()
        assertTrue(player.playWhenReady)
    }
}
