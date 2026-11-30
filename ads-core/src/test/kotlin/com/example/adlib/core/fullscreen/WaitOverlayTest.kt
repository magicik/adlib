package com.example.adlib.core.fullscreen

import android.app.Activity
import com.example.adlib.core.config.AdTiers
import com.example.adlib.core.config.AdUnitTier
import com.example.adlib.core.config.PlacementConfig
import com.example.adlib.core.events.AdsEventBus
import com.example.adlib.core.events.AdsEventListener
import com.example.adlib.core.fullscreen.interstitial.InterstitialCaps
import com.example.adlib.core.fullscreen.interstitial.InterstitialController
import com.example.adlib.core.fullscreen.interstitial.InterstitialOptions
import com.example.adlib.core.fullscreen.rewarded.RewardedController
import com.example.adlib.core.fullscreen.rewarded.RewardedOptions
import com.example.adlib.core.gateway.AdFormat
import com.example.adlib.core.gateway.MainSerialDispatcher
import com.example.adlib.core.placement.Placement
import com.example.adlib.core.pool.AdPool
import com.example.adlib.core.state.AdsState
import com.example.adlib.core.testmode.TestMode
import com.example.adlib.testing.FakeActivityTracker
import com.example.adlib.testing.FakeAdGateway
import com.example.adlib.testing.FakeAppOpenOverlay
import com.example.adlib.testing.FakeBehavior
import com.example.adlib.testing.FakeCapStore
import com.example.adlib.testing.FakeClock
import com.example.adlib.testing.FakeRevenueStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

/** T30: the optional wait overlay of interstitial / rewarded. */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitOverlayTest {
    private val config = PlacementConfig(tiers = AdTiers(normal = listOf(AdUnitTier("n1", 10_000))))
    private val inter = Placement("inter", AdFormat.INTERSTITIAL, default = config)
    private val rew = Placement("rew", AdFormat.REWARDED, default = config)

    private inner class Env(scope: TestScope, val overlayOn: Boolean) {
        val serial = MainSerialDispatcher(StandardTestDispatcher(scope.testScheduler))
        val clock = FakeClock()
        val bus = AdsEventBus(serial, AdsEventListener { })
        val state = AdsState(false, { null }, bus) { true }
        val testMode = TestMode(FakeRevenueStore(), bus)
        val gateway = FakeAdGateway(scope.backgroundScope, serial, clock)
        val tracker = FakeActivityTracker()
        val pool = AdPool(gateway, state, testMode, { true }, bus, clock, scope.backgroundScope)
        private val gateOptions = FullScreenGateOptions(minGapAfterFullScreenMs = 0)
        val gate = FullScreenGate(state.isPremium, tracker, bus, clock, scope.backgroundScope, gateOptions)
        val overlay = FakeAppOpenOverlay()
        val activity = mockk<Activity>(relaxed = true)
        private val interOptions = InterstitialOptions(waitOverlay = overlayOn)
        val interstitial = InterstitialController(
            pool, gate, gateway, state, testMode,
            InterstitialCaps(interOptions, clock, FakeCapStore(), TimeZone.getTimeZone("UTC")),
            tracker, bus, clock, scope.backgroundScope, interOptions, overlay,
        )
        private val rewardedOptions = RewardedOptions(waitOverlay = overlayOn)
        val rewarded = RewardedController(
            pool, gate, gateway, state, bus, testMode, clock, scope.backgroundScope, rewardedOptions, overlay,
        )
    }

    private fun TestScope.env(on: Boolean = true) = Env(this, on).also { runCurrent() }

    @Test
    fun `overlay appears after the delay and is gone on every exit of the wait`() = runTest {
        class Case(val name: String, val behavior: FakeBehavior, val cancelAtMs: Long? = null)

        val cases = listOf(
            Case("ad ready", FakeBehavior.Load(delayMs = 1_000)),
            Case("load failed", FakeBehavior.Fail(delayMs = 1_000)),
            Case("timeout", FakeBehavior.Never),
            Case("flow cancelled", FakeBehavior.Never, cancelAtMs = 600),
        )
        for (c in cases) {
            val e = env()
            e.gateway.script(AdFormat.INTERSTITIAL, c.behavior)
            var overlayAtAction = -1
            val job = e.interstitial.showThen(e.activity, inter) { overlayAtAction = e.overlay.visible }
            advanceTimeBy(299); runCurrent()
            assertEquals("${c.name}: nothing before the delay", 0, e.overlay.hosts.size)
            advanceTimeBy(2); runCurrent()
            assertEquals("${c.name}: shown after the delay", 1, e.overlay.visible)
            c.cancelAtMs?.let { advanceTimeBy(it - 301); runCurrent(); job.cancel() }
            advanceTimeBy(10_000); runCurrent()
            assertEquals("${c.name}: removed", 0, e.overlay.visible)
            // A shown ad runs the action after it closes.
            e.gateway.handles.firstOrNull()?.let { e.gateway.dismiss(it); runCurrent() }
            assertEquals("${c.name}: nothing left behind when the action ran", 0, overlayAtAction)
        }
    }

    @Test
    fun `overlay is hidden before the ad is shown`() = runTest {
        val e = env()
        e.gateway.script(AdFormat.INTERSTITIAL, FakeBehavior.Load(delayMs = 1_000))
        e.interstitial.showThen(e.activity, inter) { }
        advanceTimeBy(1_001); runCurrent()
        assertEquals(1, e.gateway.shown.size)
        assertEquals(0, e.overlay.visible)
    }

    @Test
    fun `no overlay for a ready ad, a dead host, or with the option off`() = runTest {
        val ready = env()
        ready.interstitial.preload(inter); runCurrent()
        ready.interstitial.showThen(ready.activity, inter) { }
        advanceTimeBy(10_000); runCurrent()
        assertEquals("ready ad", 0, ready.overlay.hosts.size)

        val dead = env()
        dead.gateway.script(AdFormat.INTERSTITIAL, FakeBehavior.Never)
        dead.interstitial.showThen(dead.activity, inter) { }
        runCurrent()
        every { dead.activity.isDestroyed } returns true
        advanceTimeBy(10_000); runCurrent()
        assertEquals("host gone before the delay", 0, dead.overlay.hosts.size)

        val off = env(on = false)
        off.gateway.script(AdFormat.INTERSTITIAL, FakeBehavior.Never)
        off.interstitial.showThen(off.activity, inter) { }
        advanceTimeBy(10_000); runCurrent()
        assertEquals("option off", 0, off.overlay.hosts.size)
    }

    @Test
    fun `rewarded shows the overlay while waiting and removes it before onUnavailable`() = runTest {
        val e = env()
        e.gateway.script(AdFormat.REWARDED, FakeBehavior.Never)
        var overlayAtEnd = -1
        e.rewarded.request(e.activity, rew, { }, { }, { overlayAtEnd = e.overlay.visible })
        advanceTimeBy(301); runCurrent()
        assertEquals(1, e.overlay.visible)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(0, overlayAtEnd)
        assertEquals(0, e.overlay.visible)
    }
}
