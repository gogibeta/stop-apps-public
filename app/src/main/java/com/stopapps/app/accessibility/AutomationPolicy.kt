package com.stopapps.app.accessibility

/**
 * Pure, platform-independent automation policy for the force-stop run.
 *
 * The timing and sequencing values below mirror the publicly observable
 * behavior of the reference app (AppSleep 2.4, reverse-engineered for
 * interoperability):
 *
 * - Per-package watchdog: 8 seconds.
 * - Inter-package delay: 1000 ms normally, 0 ms in turbo mode.
 * - Delay before clicking the confirmation ("OK") button: 100 ms normally,
 *   0 ms in turbo mode.
 * - Delay before clicking "Force stop": 100 ms normally, 0 ms in turbo mode.
 * - `com.android.chrome` is moved to the end of the stop queue.
 *
 * Event-type handling: the service declares the full mask
 * (window-state-changed + view-scrolled + window-content-changed) statically
 * in accessibility_service_config.xml with notificationTimeout=0, so events
 * arrive immediately instead of being throttled to one batch per 100 ms.
 * The mask is never changed at runtime (runtime changes unbind the service).
 */
object AutomationPolicy {

    /** Per-package watchdog in milliseconds. */
    const val PACKAGE_TIMEOUT_MS = 8000L

    /** Inter-package delay, normal mode. */
    const val NORMAL_INTER_DELAY_MS = 1000L

    /** Inter-package delay, turbo mode. */
    const val TURBO_INTER_DELAY_MS = 0L

    /** Delay before clicking the confirmation button, normal mode. */
    const val NORMAL_PRE_CLICK_DELAY_MS = 100L

    /** Delay before clicking the confirmation button, turbo mode. */
    const val TURBO_PRE_CLICK_DELAY_MS = 0L

    /** Delay before clicking "Force stop", normal mode. */
    const val NORMAL_PRE_FORCE_STOP_DELAY_MS = 100L

    /** Delay before clicking "Force stop", turbo mode. */
    const val TURBO_PRE_FORCE_STOP_DELAY_MS = 0L

    const val EVENT_WINDOW_STATE_CHANGED = 32
    const val EVENT_WINDOW_CONTENT_CHANGED = 2048
    const val EVENT_VIEW_SCROLLED = 4096

    /** Event types the service listens to while a run is active (32 | 4096). */
    val RUN_EVENT_TYPES = EVENT_WINDOW_STATE_CHANGED or EVENT_VIEW_SCROLLED // 4128

    /** Package that is always stopped last (mirrors the reference). */
    const val DEFERRED_PACKAGE = "com.android.chrome"

    /** Inter-package delay for the current mode. */
    fun interDelayMs(turbo: Boolean): Long =
        if (turbo) TURBO_INTER_DELAY_MS else NORMAL_INTER_DELAY_MS

    /** Pre-confirmation-click delay for the current mode. */
    fun preClickDelayMs(turbo: Boolean): Long =
        if (turbo) TURBO_PRE_CLICK_DELAY_MS else NORMAL_PRE_CLICK_DELAY_MS

    /** Pre-force-stop-click delay for the current mode. */
    fun preForceStopDelayMs(turbo: Boolean): Long =
        if (turbo) TURBO_PRE_FORCE_STOP_DELAY_MS else NORMAL_PRE_FORCE_STOP_DELAY_MS

    /** Enable window-content-changed events on the given event-type mask. */
    fun withContentChanged(eventTypes: Int): Int =
        eventTypes or EVENT_WINDOW_CONTENT_CHANGED

    /** Disable window-content-changed events on the given event-type mask. */
    fun withoutContentChanged(eventTypes: Int): Int =
        eventTypes and EVENT_WINDOW_CONTENT_CHANGED.inv()

    /**
     * Honest RAM-change estimate from available-memory readings around a
     * run. The raw delta (availAfter - availBefore) is noisy: other apps
     * starting or dying during the run move it either way. Clamp to
     * [0, totalRam] so the UI never shows negative "freed" memory or more
     * than the device has. Unknown readings (<= 0) yield 0 rather than a
     * fabricated number.
     */
    fun clampRamFreedBytes(availBefore: Long, availAfter: Long, totalRam: Long): Long {
        if (availBefore <= 0 || availAfter <= 0 || totalRam <= 0) return 0L
        return (availAfter - availBefore).coerceIn(0L, totalRam)
    }

    /**
     * Orders the stop queue: [DEFERRED_PACKAGE] (Chrome) is moved to the end,
     * everything else keeps its relative order.
     */
    fun orderQueue(packages: List<String>): List<String> {
        // Dedupe defensively: a package must be attempted at most once per
        // run, so stopped+failed+skipped always sums to the queue size.
        val unique = packages.distinct()
        if (DEFERRED_PACKAGE !in unique) return unique
        return unique.filter { it != DEFERRED_PACKAGE } + DEFERRED_PACKAGE
    }
}
