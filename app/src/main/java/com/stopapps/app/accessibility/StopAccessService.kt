package com.stopapps.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility service that powers the force-stop automation.
 *
 * It does nothing on its own: [ForceStopEngine] enables aggressive event
 * monitoring only for the duration of a stop run ([setAggressiveMonitoring])
 * and every relevant event is forwarded to the engine, which performs the
 * actual Force stop -> OK clicks. Outside a run the service is idle.
 */
class StopAccessService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: StopAccessService? = null
            private set

        /** True if the user has enabled this service in system Settings. */
        fun isEnabled(context: android.content.Context): Boolean =
            state(context) != AccessibilityState.DISABLED

        /**
         * Current service state. "Enabled" is read from two sources —
         * the AccessibilityManager's enabled-services list and the
         * Settings.Secure string — because OEM builds (vivo/OriginOS)
         * do not always keep both in sync when they kill the service.
         * "Connected" means a live bound instance exists. Enabled but
         * not connected is the "it stopped by itself" state the UI
         * surfaces with a re-enable action.
         */
        fun state(context: android.content.Context): AccessibilityState {
            val connected = instance != null
            if (connected) return AccessibilityState.CONNECTED
            return classifyAccessibility(isEnabledInSettings(context), connected = false)
        }

        private fun isEnabledInSettings(context: android.content.Context): Boolean {
            val expected = "${context.packageName}/${StopAccessService::class.java.name}"
            // Source 1: AccessibilityManager's enabled list.
            try {
                val am = context.getSystemService(
                    android.content.Context.ACCESSIBILITY_SERVICE
                ) as? android.view.accessibility.AccessibilityManager
                val services = am?.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).orEmpty()
                if (services.any { it.id.equals(expected, ignoreCase = true) }) return true
            } catch (_: Exception) {
            }
            // Source 2: the Settings.Secure enabled-services string.
            return try {
                val enabled = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(':').any { it.equals(expected, ignoreCase = true) }
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
        } catch (_: Throwable) {
        }
        instance = this
        // Wake the engine: it may be waiting for this rebind after a
        // mid-run unbind (vivo battery management).
        try {
            ForceStopEngineHolder.engine?.onServiceRebound()
        } catch (_: Throwable) {
        }
        // NOTE: the event types / flags / notification timeout are declared
        // statically in accessibility_service_config.xml and are NEVER
        // changed at runtime. Calling setServiceInfo() at runtime makes the
        // system unbind (then rebind) the service, which killed automation
        // on the user's device within a second of every toggle.
        // The engine ignores events while no run is active, so the static
        // mask costs nothing when idle.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        // Tell the engine so a mid-run attempt waits for the rebind instead
        // of failing on a dead attempt.
        try {
            ForceStopEngineHolder.engine?.onServiceUnbound()
        } catch (_: Throwable) {
        }
        return try {
            super.onUnbind(intent)
        } catch (_: Throwable) {
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Crash-proof: an exception escaping this callback can get the
        // service disabled by the system. The engine does bounded,
        // non-blocking work per event; anything unexpected is dropped.
        try {
            ForceStopEngineHolder.engine?.onAccessibilityEvent(event)
        } catch (_: Throwable) {
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt: the engine owns all run state.
    }

    /**
     * No-op kept for API compatibility. Event monitoring is configured
     * statically in accessibility_service_config.xml and never toggled at
     * runtime: changing AccessibilityService info via setServiceInfo() makes
     * the system unbind/rebind the service (observed killing automation
     * within 0.1–0.6 s on the user's vivo). The engine already ignores
     * events while no run is active.
     */
    fun setAggressiveMonitoring(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Intentionally does nothing; see above.
    }

    /**
     * No-op kept for API compatibility. See [setAggressiveMonitoring].
     */
    fun updateEventTypes(@Suppress("UNUSED_PARAMETER") transform: (Int) -> Int) {
        // Intentionally does nothing; see above.
    }

    /** Best-effort global BACK press (used to leave Settings after a run). */
    fun pressBack(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_BACK)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Opens the given intent from the accessibility-service context.
     * A system-bound accessibility service is not subject to the background
     * activity-start restriction the same way a background app is, so this
     * is the reliable way to open the next App info screen mid-run.
     */
    fun startActivityForAutomation(intent: Intent) {
        startActivity(intent)
    }
}

/**
 * Process-wide holder so the engine (created with an application context) and
 * the service can find each other without leaks.
 */
object ForceStopEngineHolder {
    @Volatile
    var engine: ForceStopEngine? = null
}
