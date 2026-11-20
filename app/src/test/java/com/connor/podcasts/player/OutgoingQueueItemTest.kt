package com.connor.podcasts.player

import com.connor.podcasts.data.QueueItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Plain JVM: outgoingQueueItem is a pure decision (no Android framework).
// The queue surgery it feeds is covered in QueueStoreTest.
class OutgoingQueueItemTest {

    private fun key(slug: String, guid: String) = slug to guid

    @Test
    fun `a playing current is kept for the queue`() {
        val kept = outgoingQueueItem(
            currentKey = key("pod", "ep-1"),
            pressedKey = key("pod", "ep-2"),
            isFinished = false
        )
        assertEquals(QueueItem("pod", "ep-1"), kept)
    }

    @Test
    fun `nothing current keeps nothing`() {
        assertNull(
            outgoingQueueItem(
                currentKey = null,
                pressedKey = key("pod", "ep-2"),
                isFinished = false
            )
        )
    }

    @Test
    fun `replaying the loaded episode keeps nothing`() {
        assertNull(
            outgoingQueueItem(
                currentKey = key("pod", "ep-1"),
                pressedKey = key("pod", "ep-1"),
                isFinished = false
            )
        )
    }

    @Test
    fun `a finished current is never re-queued`() {
        // The end-of-episode advance replaced it on purpose; queueing it
        // again would replay it.
        assertNull(
            outgoingQueueItem(
                currentKey = key("pod", "ep-1"),
                pressedKey = key("pod", "ep-2"),
                isFinished = true
            )
        )
    }

    @Test
    fun `an episode missing from the store still counts as keepable`() {
        // isFinished == null (no EpisodeState row): the loaded episode is
        // keepable — the queue advance skips vanished entries gracefully.
        val kept = outgoingQueueItem(
            currentKey = key("pod", "ep-1"),
            pressedKey = key("pod", "ep-2"),
            isFinished = null
        )
        assertEquals(QueueItem("pod", "ep-1"), kept)
    }
}
