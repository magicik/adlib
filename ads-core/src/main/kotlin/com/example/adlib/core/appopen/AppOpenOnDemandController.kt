package com.example.adlib.core.appopen

import android.app.Activity
import com.example.adlib.core.events.AdsEvent
import com.example.adlib.core.events.AdsEventBus
import com.example.adlib.core.events.DropReason
import com.example.adlib.core.fullscreen.ActivityTracker
import com.example.adlib.core.fullscreen.FullScreenGate
import com.example.adlib.core.fullscreen.GateOwner
import com.example.adlib.core.fullscreen.withWaitOverlay
import com.example.adlib.core.gateway.AdFormat
import com.example.adlib.core.gateway.AdGateway
import com.example.adlib.core.gateway.AdHandle
import com.example.adlib.core.gateway.AdPaid
import com.example.adlib.core.gateway.AppOpenHandle
import com.example.adlib.core.gateway.FullScreenAdListener
import com.example.adlib.core.placement.Placement
import com.example.adlib.core.pool.AdPool
import com.example.adlib.core.state.AdsState
import com.example.adlib.core.testmode.TestMode
import com.example.adlib.core.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/** T32 knobs: default wait of `showThen` and the wait overlay (same values as the interstitial ones). */
internal data class AppOpenOnDemandOptions(
    val waitForAdMs: Long = 3_000L,
    val waitOverlay: Boolean = false,
    val waitOverlayDelayMs: Long = 300L,
)

/**
 * App Open on demand (T32, splash): `showThen` with the interstitial semantics of T31 (one budget that includes
 * waiting for consent / init / config, [action] exactly once, wait overlay) but for an `APP_OPEN` placement.
 * No dailyCap / oneInN (Q-A). Shares the full-screen gate and gap with everything else: the closed ad starts the
 * gap, so the resume controller skips the next return. Everything runs on the serial scope (v3 6.7).
 */
@Suppress("LongParameterList")
internal class AppOpenOnDemandController(
    private val pool: AdPool,
    private val gate: FullScreenGate,
    private val gateway: AdGateway,
    private val state: AdsState,
    private val testMode: TestMode,
    private val tracker: ActivityTracker,
    private val events: AdsEventBus,
    private val clock: Clock,
    serialScope: CoroutineScope,
    private val options: AppOpenOnDemandOptions = AppOpenOnDemandOptions(),
    private val waitOverlay: AppOpenOverlay? = null,
    private val awaitReadyWithin: suspend (Long) -> Boolean = { true },
) {
    private val scope = CoroutineScope(serialScope.coroutineContext + SupervisorJob(serialScope.coroutineContext[Job]))

    /** Returns the flow's Job; cancelling it still runs [action] once. */
    fun showThen(activity: Activity, placement: Placement, waitForAdMs: Long? = null, action: () -> Unit): Job {
        require(placement.format == AdFormat.APP_OPEN) { "not an app open placement: ${placement.name}" }
        require(waitForAdMs == null || waitForAdMs > 0) { "waitForAdMs must be > 0" }
        val host = WeakReference(activity)
        val ended = CompletableDeferred<Unit>()
        return scope.launch {
            try {
                tryShow(host, placement, waitForAdMs ?: options.waitForAdMs, ended)
            } finally {
                withContext(NonCancellable) {
                    ended.await()
                    awaitLiveHost(host)
                    action()
                }
            }
        }
    }

    private suspend fun tryShow(
        host: WeakReference<Activity>,
        placement: Placement,
        requestedWaitMs: Long,
        ended: CompletableDeferred<Unit>,
    ) {
        var taking: Job? = null
        val owner = GateOwner(placement.name) {
            taking?.cancel()
            ended.complete(Unit)
        }
        var showing = false
        try {
            if (!isAlive(host.get())) return
            if (!isAllowed(placement, ignoreConsent = true)) return
            if (gate.isWithinGap() || !gate.reserve(owner)) return
            val waitMs = minOf(requestedWaitMs, state.config(placement).totalTimeoutMs)
            val handle = awaitAd(host, placement, waitMs) { taking = it } ?: return

            val activity = host.get()
            val expired = clock.nowMs() - handle.loadedAt >= AdPool.ttlMs(AdFormat.APP_OPEN)
            if (expired) events.emit(AdsEvent.Dropped(placement.name, DropReason.EXPIRED))
            val usable = !expired && isAlive(activity) && isAllowed(placement) && handle is AppOpenHandle
            if (!usable || !gate.show(owner)) {
                gateway.destroy(handle)
                return
            }
            showing = true
            val adListener = listener(owner, placement, handle, ended)
            try {
                gateway.showAppOpen(handle, activity!!, adListener)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                adListener.onFailedToShow(SHOW_THREW, e.toString())
            }
            ended.await()
        } finally {
            if (!showing) {
                gate.release(owner)
                ended.complete(Unit)
            }
        }
    }

    /** Readiness and the ad load share ONE budget [waitMs]; null = no ad. */
    private suspend fun awaitAd(host: WeakReference<Activity>, placement: Placement, waitMs: Long, onTaking: (Job) -> Unit): AdHandle? {
        val startedAt = clock.nowMs()
        return withWaitOverlay(waitOverlay.takeIf { options.waitOverlay }, options.waitOverlayDelayMs, host) {
            if (!awaitReadyWithin(waitMs) || !isAllowed(placement)) return@withWaitOverlay null
            val remainingMs = waitMs - (clock.nowMs() - startedAt)
            if (remainingMs <= 0) null else pool.takeOwned(placement, remainingMs, onTaking)
        }
    }

    private fun listener(owner: GateOwner, placement: Placement, handle: AdHandle, ended: CompletableDeferred<Unit>) =
        object : FullScreenAdListener {
            override fun onShowed() = events.emit(AdsEvent.Shown(placement.name))

            override fun onDismissed() {
                gate.closed(owner)
                events.emit(AdsEvent.Dismissed(placement.name))
                gateway.destroy(handle)
                ended.complete(Unit)
            }

            override fun onFailedToShow(code: String, message: String) {
                gate.release(owner)
                gateway.destroy(handle)
                ended.complete(Unit)
            }

            override fun onClicked() = events.emit(AdsEvent.Clicked(placement.name))

            override fun onPaid(paid: AdPaid) {
                testMode.onPaid(paid)
                events.emit(AdsEvent.Paid(placement.name, paid))
            }
        }

    private fun isAllowed(placement: Placement, ignoreConsent: Boolean = false): Boolean {
        val config = state.config(placement)
        val allowed = if (ignoreConsent) state.isAdAllowedIgnoringConsent(config) else state.isAdAllowed(config)
        return allowed && !testMode.isGone(AdFormat.APP_OPEN, config)
    }

    private fun isAlive(activity: Activity?): Boolean = activity != null && !activity.isFinishing && !activity.isDestroyed

    private suspend fun awaitLiveHost(host: WeakReference<Activity>) {
        if (!isAlive(host.get()) || tracker.startedAppActivities.value == 0) {
            tracker.startedAppActivities.first { it > 0 }
        }
    }

    private companion object {
        const val SHOW_THREW = "SHOW_THREW"
    }
}
