package com.connor.podcasts2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts2.data.QueueItem
import com.connor.podcasts2.data.QueueStore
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
}
