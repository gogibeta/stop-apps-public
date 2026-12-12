package com.stopapps.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide result of the most recently finished stop run, published by
 * [StopRunnerService] after it has persisted what the run learned
 * (learned-invalid packages, last-stopped time).
 *
 * The UI collects [state] to show the result card and auto-refresh the app
 * list exactly once per run: [Finished.sequence] increases monotonically,
 * so a repeat run with identical numbers still counts as new, and
 * dismissing the card never re-triggers it. Cancelled runs publish
 * nothing (no success card for a run the user stopped).
 */
object RunOutcome {

    data class Finished(
        /** Monotonic run number; 0 is never published. */
        val sequence: Long,
        val stopped: Int,
        val failed: Int,
        val skipped: Int,
        /** Device available-RAM delta (after minus before), in bytes. */
        val ramFreedBytes: Long,
        /** Wall-clock run time, in milliseconds. */
        val durationMs: Long,
        val turbo: Boolean
    )

    private val nextSequence = AtomicLong(0L)
    private val _state = MutableStateFlow<Finished?>(null)
    val state: StateFlow<Finished?> = _state.asStateFlow()

    fun publish(
        stopped: Int,
        failed: Int,
        skipped: Int,
        ramFreedBytes: Long,
        durationMs: Long,
        turbo: Boolean
    ) {
        _state.value = Finished(
            sequence = nextSequence.incrementAndGet(),
            stopped = stopped,
            failed = failed,
            skipped = skipped,
            ramFreedBytes = ramFreedBytes,
            durationMs = durationMs,
            turbo = turbo
        )
    }
}
