package com.example.adlib.core.fullscreen

import android.app.Activity
import com.example.adlib.core.appopen.AppOpenOverlay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * T30: runs [wait] (the bounded wait for an ad) and, only if it is still running after [delayMs], covers the host
 * with [overlay] (progress, touches and Back blocked). The overlay is always hidden when [wait] ends (ready,
 * no ad, timeout, cancel), BEFORE the caller shows the ad or runs its action. No overlay = [wait] unchanged.
 */
internal suspend fun <T> withWaitOverlay(
    overlay: AppOpenOverlay?,
    delayMs: Long,
    host: WeakReference<Activity>,
    wait: suspend () -> T,
): T {
    if (overlay == null) return wait()
    return coroutineScope {
        var shown: AppOpenOverlay.Shown? = null
        val timer = launch {
            delay(delayMs)
            val activity = host.get()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                // A broken overlay must never stop the ad flow.
                shown = runCatching { overlay.show(activity) }.getOrNull()
            }
        }
        try {
            wait()
        } finally {
            timer.cancel()
            runCatching { shown?.hide() }
        }
    }
}
