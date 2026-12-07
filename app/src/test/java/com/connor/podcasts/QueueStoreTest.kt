package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.QueueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: QueueStore persists through SharedPreferences + org.json,
// both of which need the Android framework.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueStoreTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): QueueStore {
        ctx.getSharedPreferences("queue", Context.MODE_PRIVATE).edit().clear().commit()
        return QueueStore(ctx)
    }

    private fun item(n: Int) = QueueItem("pod", "ep-$n")

    @Test
    fun `addLast appends in order`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.addLast(item(3))
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), q.items.value.map { it.guid })
    }

    @Test
    fun `addNext puts at head`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.addNext(item(3))
        assertEquals(listOf("ep-3", "ep-1", "ep-2"), q.items.value.map { it.guid })
    }

    @Test
    fun `queueing an existing episode repositions instead of duplicating`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.addLast(item(3))
        q.addLast(item(2))
        assertEquals(listOf("ep-1", "ep-3", "ep-2"), q.items.value.map { it.guid })
        q.addNext(item(3))
        assertEquals(listOf("ep-3", "ep-1", "ep-2"), q.items.value.map { it.guid })
    }

    // --- playReplacesCurrent: the play press keeps the outgoing current ----

    @Test
    fun `play with nothing current only removes the pressed episode`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.playReplacesCurrent(pressed = item(3), current = null)
        assertEquals(listOf("ep-1", "ep-2"), q.items.value.map { it.guid })
        // pressed WAS queued: it leaves, exactly the old remove() behavior
        q.playReplacesCurrent(pressed = item(1), current = null)
        assertEquals(listOf("ep-2"), q.items.value.map { it.guid })
    }

    @Test
    fun `play on a new episode inserts the outgoing current right after it`() {
        val q = fresh()
        q.addLast(item(2))
        // ep-1 is the loaded episode (not queued — it left when it started);
        // ep-3 is pressed: ep-1 must land at the head, ahead of ep-2.
        q.playReplacesCurrent(pressed = item(3), current = item(1))
        assertEquals(listOf("ep-1", "ep-2"), q.items.value.map { it.guid })
    }

    @Test
    fun `play moves an already-queued current to the head without duplicating`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.addLast(item(3))
        // ep-2 is loaded AND queued mid-list; ep-4 is pressed: ep-2 moves to
        // the head once, not twice.
        q.playReplacesCurrent(pressed = item(4), current = item(2))
        assertEquals(listOf("ep-2", "ep-1", "ep-3"), q.items.value.map { it.guid })
    }

    @Test
    fun `play removes a queued pressed episode ahead of the keep`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.addLast(item(3))
        // ep-2 loaded, ep-1 pressed (queued at head): ep-1 leaves, ep-2 moves
        // to the head, ep-3 stays behind it.
        q.playReplacesCurrent(pressed = item(1), current = item(2))
        assertEquals(listOf("ep-2", "ep-3"), q.items.value.map { it.guid })
    }

    @Test
    fun `replaying the loaded episode never queues it`() {
        val q = fresh()
        q.addLast(item(1))
        q.playReplacesCurrent(pressed = item(2), current = item(2))
        assertEquals(listOf("ep-1"), q.items.value.map { it.guid })
    }

    @Test
    fun `playReplacesCurrent is a no-op when nothing changes`() {
        val q = fresh()
        q.playReplacesCurrent(pressed = item(1), current = null)
        assertTrue(q.items.value.isEmpty())
        assertEquals(0, q.size)
    }

    @Test
    fun `popHead consumes in order and clears`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        assertEquals("ep-1", q.popHead()?.guid)
        assertEquals("ep-2", q.popHead()?.guid)
        assertNull(q.popHead())
        assertTrue(q.items.value.isEmpty())
    }

    @Test
    fun `remove drops only the matching entry`() {
        val q = fresh()
        q.addLast(item(1))
        q.addLast(item(2))
        q.remove("pod", "ep-1")
        assertEquals(listOf("ep-2"), q.items.value.map { it.guid })
        q.remove("pod", "nope")
        assertEquals(1, q.size)
        assertFalse(q.contains("pod", "nope"))
    }

    @Test
    fun `move reorders and clamps safely`() {
        val q = fresh()
        for (i in 1..3) q.addLast(item(i))
        q.move(0, 2)
        assertEquals(listOf("ep-2", "ep-3", "ep-1"), q.items.value.map { it.guid })
        q.move(-1, 0) // no-op
        q.move(0, 9)  // no-op
        assertEquals(listOf("ep-2", "ep-3", "ep-1"), q.items.value.map { it.guid })
    }

    @Test
    fun `clear empties`() {
        val q = fresh()
        q.addLast(item(1))
        q.clear()
        assertTrue(q.items.value.isEmpty())
    }

    @Test
    fun `persists across instances`() {
        ctx.getSharedPreferences("queue", Context.MODE_PRIVATE).edit().clear().commit()
        val q = QueueStore(ctx)
        q.addNext(item(7))
        q.addLast(item(8))
        val reloaded = QueueStore(ctx)
        assertEquals(listOf("ep-7", "ep-8"), reloaded.items.value.map { it.guid })
    }

    // --- unreadable stored blob: a visible error, never a quiet empty queue

    @Test
    fun `fresh install has no load error`() {
        val q = fresh()
        assertNull(q.loadError)
        assertTrue(q.items.value.isEmpty())
    }

    @Test
    fun `valid stored blob loads with no error`() {
        val q = fresh()
        q.addLast(item(1))
        val reloaded = QueueStore(ctx)
        assertNull(reloaded.loadError)
        assertEquals(listOf("ep-1"), reloaded.items.value.map { it.guid })
    }

    @Test
    fun `unreadable blob surfaces a load error and is preserved verbatim`() {
        val prefs = ctx.getSharedPreferences("queue", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString("queue", "this is not json").commit()
        val q = QueueStore(ctx)
        assertTrue(q.items.value.isEmpty())
        assertTrue("loadError must name the failure, was: ${q.loadError}", q.loadError != null)
        // The blob itself is untouched, and a verbatim backup exists, so
        // no later persist can silently destroy the stored queue.
        assertEquals("this is not json", prefs.getString("queue", null))
        assertEquals("this is not json", prefs.getString("queueUnreadableBackup", null))
    }

    @Test
    fun `blob with a malformed row is unreadable, not silently dropped`() {
        val prefs = ctx.getSharedPreferences("queue", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString("queue", "[{\"slug\":\"pod\",\"guid\":\"ep-1\"}, 42]").commit()
        val q = QueueStore(ctx)
        assertTrue(q.items.value.isEmpty())
        assertTrue(q.loadError != null)
        assertEquals(
            "[{\"slug\":\"pod\",\"guid\":\"ep-1\"}, 42]",
            prefs.getString("queueUnreadableBackup", null)
        )
    }
}
