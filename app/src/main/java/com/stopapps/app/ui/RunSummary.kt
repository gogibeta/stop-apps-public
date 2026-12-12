package com.stopapps.app.ui

import java.util.Locale

/**
 * Structured summary of a finished stop run, shown as the result card.
 *
 * Pure Kotlin with no Android dependencies so it can be unit-tested on the
 * JVM. Built by the ViewModel from the service's published run outcome.
 */
data class RunSummary(
    val stopped: Int,
    val failed: Int,
    val skipped: Int,
    /** Device available-RAM delta (after minus before), in bytes. May be <= 0. */
    val ramFreedBytes: Long,
    /** Wall-clock run time, in milliseconds. */
    val durationMs: Long,
    val turbo: Boolean
)

/**
 * Whether the UI should react to a published run outcome: exactly once per
 * run. Sequences are monotonic (see RunOutcome), so an identical repeat
 * result still counts as new, dismissing the result card does not
 * re-trigger it, and the initial "no run yet" state (null) never reacts.
 */
fun shouldReactToRunOutcome(sequence: Long?, lastSeenSequence: Long): Boolean =
    sequence != null && sequence > lastSeenSequence

/**
 * Selection after a run completes: every package the run attempted is
 * deselected (stopped apps must not stay selected for an accidental second
 * run); selections made for other apps are untouched.
 */
fun selectionAfterRun(selection: Set<String>, attempted: Set<String>): Set<String> =
    selection - attempted

/** Human-friendly byte count, e.g. "42 MB", "1.50 GB". Never negative. */
fun formatBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    val gb = b / 1_073_741_824.0
    val mb = b / 1_048_576.0
    val kb = b / 1024.0
    // Promote at the rounding boundary so 999.6 MB reads "0.98 GB",
    // never "1000 MB" (same for KB -> MB).
    return when {
        mb >= 999.5 -> String.format(Locale.US, "%.2f GB", gb)
        kb >= 999.5 -> String.format(Locale.US, "%.0f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb)
    }
}
