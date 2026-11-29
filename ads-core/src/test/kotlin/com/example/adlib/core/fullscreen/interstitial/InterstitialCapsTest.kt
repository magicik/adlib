package com.example.adlib.core.fullscreen.interstitial

import com.example.adlib.testing.FakeCapStore
import com.example.adlib.testing.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

class InterstitialCapsTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val clock = FakeClock()
    private val store = FakeCapStore()

    private fun caps(options: InterstitialOptions, store: CapStore = this.store) =
        InterstitialCaps(options, clock, store, utc)

    @Test
    fun `daily cap blocks after N shows and resets at the Clock day boundary`() {
        val caps = caps(InterstitialOptions(dailyCap = 2))
        clock.set(DAY_MS - 1_000)
        val before = buildList {
            repeat(3) { add(caps.tryConsume()); if (last() == CapDecision.ALLOWED) caps.recordShown() }
        }
        assertEquals(listOf(CapDecision.ALLOWED, CapDecision.ALLOWED, CapDecision.DAILY_CAP), before)

        clock.advanceBy(1_000) // 00:00:00 of the next day
        assertEquals(CapDecision.ALLOWED, caps.tryConsume())
    }

    @Test
    fun `one in N counts attempts and only those that passed the day cap`() {
        for ((n, expected) in mapOf(1 to "AAAA", 2 to "OAOA", 3 to "OOAO").mapValues {
            it.value.map { c ->
                if (c ==
                    'A'
                ) {
                    CapDecision.ALLOWED
                } else {
                    CapDecision.ONE_IN_N
                }
            }
        }) {
            val caps = caps(InterstitialOptions(oneInN = n), store = FakeCapStore())
            assertEquals("N=$n", expected, List(4) { caps.tryConsume() })
        }
    }

    @Test
    fun `counters survive a restart through the store`() {
        val options = InterstitialOptions(dailyCap = 1)
        clock.set(5_000)
        caps(options).recordShown()
        assertEquals(CapDecision.DAILY_CAP, caps(options).tryConsume())
    }

    @Test
    fun `restart keeps the count the same day and a new day resets it`() {
        val options = InterstitialOptions(dailyCap = 1)
        clock.set(DAY_MS - 5_000)
        caps(options).recordShown()
        assertEquals(1, store.current.dayCount)

        clock.advanceBy(5_000) // restarted after midnight
        assertEquals(CapDecision.ALLOWED, caps(options).tryConsume())
    }

    @Test
    fun `clock moved back keeps the stored day - count never negative, cap not dodged, no throw`() {
        val options = InterstitialOptions(dailyCap = 1)
        clock.set(3 * DAY_MS + 1_000)
        val caps = caps(options)
        caps.recordShown()

        clock.set(DAY_MS) // user moves the clock two days back
        assertEquals(CapDecision.DAILY_CAP, caps.tryConsume())
        caps.recordShown()
        assertEquals(2, store.current.dayCount)
        assertEquals(3L, store.current.dayBucket)
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
