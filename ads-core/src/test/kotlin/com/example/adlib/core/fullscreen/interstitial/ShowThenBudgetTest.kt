package com.example.adlib.core.fullscreen.interstitial

import android.app.Activity
import com.example.adlib.core.bootstrap.AdsBootstrap
import com.example.adlib.core.config.AdTiers
import com.example.adlib.core.config.AdUnitTier
import com.example.adlib.core.config.PlacementConfig
import com.example.adlib.core.events.AdsEventBus
import com.example.adlib.core.events.AdsEventListener
import com.example.adlib.core.fullscreen.FullScreenGate
import com.example.adlib.core.fullscreen.FullScreenGateOptions
import com.example.adlib.core.gateway.AdFormat
import com.example.adlib.core.gateway.MainSerialDispatcher
import com.example.adlib.core.placement.Placement
import com.example.adlib.core.pool.AdPool
import com.example.adlib.core.state.AdsState
import com.example.adlib.core.testmode.TestMode
import com.example.adlib.testing.FakeActivityTracker
import com.example.adlib.testing.FakeAdGateway
import com.example.adlib.testing.FakeBehavior.Load
import com.example.adlib.testing.FakeCapStore
import com.example.adlib.testing.FakeClock
import com.example.adlib.testing.FakeRevenueStore
import com.example.adlib.testing.FakeSdkInitializer
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/** T31: `showThen(waitForAdMs)` = one budget that includes waiting for consent / SDK init / config. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShowThenBudgetTest {
    private val placement = Placement(
        "splash",
        AdFormat.INTERSTITIAL,
        default = PlacementConfig(totalTimeoutMs = 15_000, tiers = AdTiers(normal = listOf(AdUnitTier("n1", 10_000)))),
    )

    private inner class Env(val scope: TestScope, options: InterstitialOptions, canRequestAtStart: Boolean) {
        val serial = MainSerialDispatcher(StandardTestDispatcher(scope.testScheduler))
        val clock = FakeClock()
        val canRequest = MutableStateFlow(canRequestAtStart)
        val consentKnown = MutableStateFlow(canRequestAtStart)
        val initializer = FakeSdkInitializer()
        val bus = AdsEventBus(serial, AdsEventListener { })
        val state = AdsState(false, { null }, bus) { canRequest.value }
        val testMode = TestMode(FakeRevenueStore(), bus)
        val gateway = FakeAdGateway(scope.backgroundScope, serial, clock)
        val tracker = FakeActivityTracker()
        val bootstrap = AdsBootstrap(canRequest, initializer, scope.backgroundScope, consentKnown = consentKnown)
        val pool = AdPool(gateway, state, testMode, bootstrap::awaitReadyToLoad, bus, clock, scope.backgroundScope)
        val gateOptions = FullScreenGateOptions(minGapAfterFullScreenMs = 0)
        val gate = FullScreenGate(state.isPremium, tracker, bus, clock, scope.backgroundScope, gateOptions)
        val capStore = FakeCapStore()
        val controller = InterstitialController(
            pool, gate, gateway, state, testMode,
            InterstitialCaps(options, clock, capStore, TimeZone.getTimeZone("UTC")),
            tracker, bus, clock, scope.backgroundScope, options, null, bootstrap::awaitReadyWithin,
        )
        val actions = AtomicInteger()

        fun show(waitForAdMs: Long?) {
            controller.showThen(mockk<Activity>(relaxed = true), placement, waitForAdMs) { actions.incrementAndGet() }
        }

        /** Virtual time and the lib clock move together (the controller measures the remaining budget with the clock). */
        suspend fun pass(ms: Long) {
            advanceTimeBy(ms); clock.advanceBy(ms); scope.runCurrent()
        }

        private suspend fun advanceTimeBy(ms: Long) = scope.advanceTimeBy(ms)
    }

    private fun TestScope.env(options: InterstitialOptions = InterstitialOptions(), canRequest: Boolean = true) =
        Env(this, options, canRequest).also { runCurrent() }

    @Test
    fun `init that lands at 4s is used by a 12s call but not by the default 3s call`() = runTest {
        class Case(val name: String, val waitForAdMs: Long?, val expectedShown: Int)
        for (case in listOf(Case("per-call 12s", 12_000, 1), Case("default 3s", null, 0))) {
            val e = env()
            e.gateway.script(AdFormat.INTERSTITIAL, Load())
            e.show(case.waitForAdMs)
            e.pass(4_000)
            e.initializer.complete(); e.scope.runCurrent()
            e.pass(100)
            assertEquals(case.name, case.expectedShown, e.gateway.shown.size)
            e.pass(20_000)
            assertEquals(case.name + " action", if (case.expectedShown == 0) 1 else 0, e.actions.get())
        }
    }

    @Test
    fun `init at 10s of a 12s budget leaves 2s for the ad, a slower ad runs the action once`() = runTest {
        class Case(val name: String, val loadMs: Long, val expectedShown: Int)
        for (case in listOf(Case("fast ad", 1_500, 1), Case("slow ad", 3_000, 0))) {
            val e = env()
            e.gateway.script(AdFormat.INTERSTITIAL, Load(delayMs = case.loadMs))
            e.show(12_000)
            e.pass(10_000)
            e.initializer.complete()
            e.pass(case.loadMs + 100)
            assertEquals(case.name, case.expectedShown, e.gateway.shown.size)
            e.pass(10_000)
            if (case.expectedShown == 0) assertEquals(case.name, 1, e.actions.get())
        }
    }

    @Test
    fun `never ready runs the action once at the budget and keeps the caps`() = runTest {
        val e = env(InterstitialOptions(oneInN = 2, dailyCap = 3))
        e.show(12_000)
        e.pass(11_900)
        assertEquals(0, e.actions.get())
        e.pass(200)
        assertEquals(1, e.actions.get())
        e.pass(60_000)
        assertEquals(1, e.actions.get())
        assertEquals(0, e.capStore.load().attempts)
        assertEquals(0, e.gateway.loadRequests.size)
    }

    @Test
    fun `consent not answered yet then denied ends at once, not after the budget`() = runTest {
        val e = env(canRequest = false)
        e.show(12_000)
        e.pass(1_000)
        assertEquals(0, e.actions.get())
        e.consentKnown.value = true // UMP answered: no
        e.pass(1)
        assertEquals(1, e.actions.get())
        assertEquals(0, e.capStore.load().attempts)
    }

    @Test
    fun `consent accepted after 2s with init done shows within the budget`() = runTest {
        val e = env(canRequest = false)
        e.show(12_000)
        e.pass(2_000)
        e.canRequest.value = true; e.consentKnown.value = true
        e.pass(10)
        e.initializer.complete()
        e.pass(100)
        assertEquals(1, e.gateway.shown.size)
    }

    @Test
    fun `waitForAdMs must be positive`() = runTest {
        val e = env()
        assertThrows(IllegalArgumentException::class.java) { e.show(0) }
    }
}
