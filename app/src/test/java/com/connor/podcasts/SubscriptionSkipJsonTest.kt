package com.connor.podcasts

import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.subFromJson
import com.connor.podcasts.data.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: org.json is part of the mockable android jar, whose plain
// unit-test stubs return nulls (the same reason the SharedPreferences
// store tests use Robolectric).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubscriptionSkipJsonTest {

    @Test
    fun `skip settings round trip through sub json`() {
        val sub = Subscription(
            slug = "s", title = "t", feedUrl = "f",
            skipFirstSec = 30, skipLastSec = 60
        )
        val back = subFromJson(sub.toJson())
        assertEquals(30, back.skipFirstSec)
        assertEquals(60, back.skipLastSec)
    }

    @Test
    fun `skip settings stay out of the json when off`() {
        val json = Subscription(slug = "s", title = "t", feedUrl = "f").toJson()
        assertFalse(json.has("skipFirstSec"))
        assertFalse(json.has("skipLastSec"))
        val back = subFromJson(json)
        assertEquals(0, back.skipFirstSec)
        assertEquals(0, back.skipLastSec)
    }
}
