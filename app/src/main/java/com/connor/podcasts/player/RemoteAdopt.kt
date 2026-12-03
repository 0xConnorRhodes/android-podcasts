package com.connor.podcasts.player

/** What a pulled `player:state` doc's `current` may do to the loaded
 *  episode (PlayerConnection.onRemoteStateAdopted). */
internal enum class RemoteAdoptDecision {
    /** Nothing is loaded yet / nothing playing: load the remote current. */
    ADOPT,

    /** The doc carries no current pointer: leave the local pointer alone. */
    NO_REMOTE_CURRENT,

    /** The remote current is the loaded episode. */
    SAME_EPISODE,

    /** The user intends playback (playWhenReady): never replace the
     *  episode, even when nothing is audible right now. */
    PLAYBACK_INTENDED
}

/**
 * The guard for applying a remote player:state's `current` while a live
 * player holds an episode.
 *
 * It used to test `isPlaying` ("audible playback: never yank"). That is the
 * wrong predicate: a transient audio-focus loss and a buffering stall both
 * read isPlaying=false with playWhenReady=true, so a sync pull landing in
 * that window (RefreshWorker every 6 h, a connectivity regain, the
 * foreground pull) loaded another device's episode over the one this
 * listener was about to resume — and since loadEpisode leaves playWhenReady
 * alone, the replacement started playing when focus or buffering came back.
 * The intent to play is `playWhenReady`; it is what a user pause clears and
 * what focus and buffering leave set. Unit-tested in RemoteAdoptTest.
 */
internal fun remoteAdoptDecision(
    remoteSlug: String?,
    remoteGuid: String?,
    currentKey: Pair<String, String>?,
    playWhenReady: Boolean
): RemoteAdoptDecision = when {
    remoteSlug == null || remoteGuid == null -> RemoteAdoptDecision.NO_REMOTE_CURRENT
    currentKey == (remoteSlug to remoteGuid) -> RemoteAdoptDecision.SAME_EPISODE
    playWhenReady -> RemoteAdoptDecision.PLAYBACK_INTENDED
    else -> RemoteAdoptDecision.ADOPT
}
