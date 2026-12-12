package com.stopapps.app.accessibility

/**
 * How usable the accessibility service is right now.
 *
 * The distinction that matters on vivo/OriginOS: the user enabled the
 * service, then the phone silently killed/unbound it (battery management,
 * crash, update). Settings still lists it as enabled, but no instance is
 * connected, so automation cannot run. That state must be surfaced with a
 * "tap to re-enable" recovery path instead of silently failing runs.
 */
enum class AccessibilityState {
    /** Enabled and bound: automation can run. */
    CONNECTED,

    /** Enabled in Settings but no live instance: it stopped by itself. */
    ENABLED_NOT_CONNECTED,

    /** Not enabled in Settings. */
    DISABLED
}

/** Pure classification, unit-tested on the JVM. */
fun classifyAccessibility(enabled: Boolean, connected: Boolean): AccessibilityState = when {
    connected -> AccessibilityState.CONNECTED
    enabled -> AccessibilityState.ENABLED_NOT_CONNECTED
    else -> AccessibilityState.DISABLED
}
