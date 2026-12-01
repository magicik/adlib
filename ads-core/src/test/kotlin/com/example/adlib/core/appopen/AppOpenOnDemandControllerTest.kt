package com.example.adlib.core.appopen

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
import java.util.concurrent.atomic.AtomicInteger

/** T32: `Ads.appOpen.showThen` mirrors the T31 interstitial budget rules, minus caps. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppOpenOnDemandControllerTest {
    private val placement = Placement(
        "splash_app_open",
        AdFormat.APP_OPEN,
        default = PlacementConfig(totalTimeoutMs = 15_000, tiers = AdTiers(normal = listOf(AdUnitTier("n1", 10_000)))),
    )

    private inner class Env(val scope: TestScope, canRequestAtStart: Boolean, gapMs: Long) {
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
        val gateOptions = FullScreenGateOptions(minGapAfterFullScreenMs = gapMs)
        val gate = FullScreenGate(state.isPremium, tracker, bus, clock, scope.backgroundScope, gateOptions)
        val controller = AppOpenOnDemandController(
            pool, gate, gateway, state, testMode, tracker, bus, clock, scope.backgroundScope,
            AppOpenOnDemandOptions(), null, bootstrap::awaitReadyWithin,
        )
        val actions = AtomicInteger()

        fun show(waitForAdMs: Long?) {
            controller.showThen(mockk<Activity>(relaxed = true), placement, waitForAdMs) { actions.incrementAndGet() }
        }

        suspend fun pass(ms: Long) {
            scope.advanceTimeBy(ms); clock.advanceBy(ms); scope.runCurrent()
        }
    }

    private fun TestScope.env(canRequest: Boolean = true, gapMs: Long = 0) = Env(this, canRequest, gapMs).also { runCurrent() }

    @Test
    fun `init at 4s is used by a 12s call but not by the default 3s call`() = runTest {
        class Case(val name: String, val waitForAdMs: Long?, val expectedShown: Int)
        for (case in listOf(Case("per-call 12s", 12_000, 1), Case("default 3s", null, 0))) {
            val e = env()
            e.gateway.script(AdFormat.APP_OPEN, Load())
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
    fun `never ready runs the action once at the budget without loading`() = runTest {
        val e = env()
        e.show(12_000)
        e.pass(11_900)
        assertEquals(0, e.actions.get())
        e.pass(200)
        e.pass(60_000)
        assertEquals(1, e.actions.get())
        assertEquals(0, e.gateway.loadRequests.size)
    }

    @Test
    fun `consent denied or premium ends at once`() = runTest {
        val denied = env(canRequest = false)
        denied.show(12_000)
        denied.pass(1_000)
        assertEquals(0, denied.actions.get())
        denied.consentKnown.value = true
        denied.pass(1)
        assertEquals(1, denied.actions.get())

        val premium = env()
        premium.state.setPremium(true)
        premium.show(12_000)
        premium.pass(1)
        assertEquals(1, premium.actions.get())
        assertEquals(0, premium.gateway.loadRequests.size)
    }

    @Test
    fun `the closed ad starts the gap so the next call shows nothing, the action waits for the dismiss`() = runTest {
        val e = env(gapMs = 60_000)
        e.initializer.complete()
        e.gateway.script(AdFormat.APP_OPEN, Load(), Load())
        e.show(null)
        e.pass(100)
        assertEquals(1, e.gateway.shown.size)
        assertEquals(0, e.actions.get())
        e.gateway.dismiss(e.gateway.handles[0]); e.scope.runCurrent()
        assertEquals(1, e.actions.get())
        e.pass(1_000)
        e.show(null)
        e.pass(100)
        assertEquals(1, e.gateway.shown.size)
        assertEquals(2, e.actions.get())
    }

    @Test
    fun `waitForAdMs must be positive`() = runTest {
        assertThrows(IllegalArgumentException::class.java) { env().show(0) }
    }
}
