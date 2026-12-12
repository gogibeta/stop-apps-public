package com.stopapps.app.accessibility

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Drives one stop run: for every target package it opens the system
 * "App info" screen and clicks "Force stop" -> confirmation, using the
 * [StopAccessService] accessibility events as its eyes.
 *
 * The automation mirrors the publicly observable behavior of the reference
 * app (AppSleep 2.4, reverse-engineered for interoperability):
 *
 * - Only window-state-changed (32) + view-scrolled (4096) +
 *   window-content-changed (2048) events are monitored. The full mask is
 *   declared statically in accessibility_service_config.xml and NEVER
 *   changed at runtime: calling setServiceInfo() at runtime makes the
 *   system unbind/rebind the service, which killed automation within
 *   0.1–0.6 s on the user's vivo (log analysis 2026-09-30). Events are
 *   ignored while no run is active.
 * - The node tree is scanned from `event.source` (the node that changed),
 *   exactly like the reference; `rootInActiveWindow` is only a fallback.
 * - "Force stop" is matched by the *localized* Settings strings for the
 *   resource names `force_stop` / `menu_item_force_stop`, resolved from the
 *   Settings package that raised the event; a clickable node is found either
 *   directly or via its clickable ancestor.
 * - The confirmation ("OK") button is matched by the full view ids
 *   `com.android.settings:id/button1` / `android:id/button1`, falling back
 *   to the localized system OK / Yes strings.
 * - Per-package watchdog: 8 seconds. One reopen-and-retry per package.
 * - Inter-package delay: 1000 ms normally, 0 ms in turbo mode.
 * - Pre-confirmation-click delay: 100 ms normally, 50 ms in turbo mode.
 * - `com.android.chrome` is stopped last.
 * - Window ids already handled are skipped (deduplication).
 * - A disabled "Force stop" button means the package has nothing to stop
 *   (not running / already stopped). It is recorded as invalid (reference
 *   `INVALID_PACK`), skipped, and hidden from the running list until usage
 *   events rehabilitate it — on all OEMs, not just MIUI.
 * - If the system unbinds the accessibility service mid-run (vivo battery
 *   management kills background apps), the in-flight attempt completes with
 *   SERVICE_LOST and the engine waits up to 15 s for the rebind, then
 *   retries the package instead of failing it.
 * - Both clicks are fire-and-forget like the reference: the click result is
 *   not checked and there is no post-click verification. Once "OK" is
 *   clicked the attempt counts as stopped.
 *
 * Kept deliberately:
 * - Never clicks a node after recycling it, and always clicks the
 *   *actionable* (clickable) ancestor rather than a text child.
 * - The run refuses to start when the accessibility service is enabled but
 *   not connected, instead of hanging on a dead run.
 */
class ForceStopEngine(private val appContext: Context) {

    interface Listener {
        fun onProgress(done: Int, total: Int, currentPackage: String?)
        fun onFinished(result: RunResult)
    }

    data class RunResult(
        val stopped: List<String>,
        val failed: List<String>,
        val skipped: List<String>,
        /** Packages recorded as invalid (disabled Force-stop button; hidden from the running list). */
        val invalid: List<String> = emptyList(),
        /**
         * Device available-RAM delta (after minus before the run), in bytes.
         * A best-effort "freed" estimate from ActivityManager; may be <= 0
         * when the system immediately reuses the memory.
         */
        val ramFreedBytes: Long = 0L,
        /** Wall-clock time the run took, in milliseconds. */
        val durationMs: Long = 0L,
        /** True when the user cancelled; lists hold partial results. */
        val cancelled: Boolean = false,
        /**
         * True when the run aborted because the accessibility service
         * died and never rebound (phone killed/disabled it). Remaining
         * packages are counted as failed; the UI shows a re-enable
         * banner instead of pretending the run completed normally.
         */
        val serviceLost: Boolean = false
    )

    private enum class Stage { IDLE, WAIT_FORCE_STOP, WAIT_CONFIRM }

    @Volatile
    var running = false
        private set

    @Volatile
    var currentPackage: String? = null
        private set

    // Crash-proof: an uncaught exception in any engine coroutine would
    // crash the process, which tears down the accessibility service and
    // forces the user to re-enable it manually. The handler is the last
    // line of defense; runQueue also catches and reports partial results.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ ->
            running = false
            currentPackage = null
            stage = Stage.IDLE
        }
    )
    private var job: kotlinx.coroutines.Job? = null
    private var listener: Listener? = null
    private var turbo = false

    /**
     * Incremented on every [start]. A cancelled run's job can still be
     * unwinding when the user immediately starts a new run; without this
     * guard the old job's finish/reporting would clobber the new run's
     * state (running=false, stage, attempt signal) and fire the new
     * listener with the old run's results.
     */
    @Volatile
    private var runGeneration = 0

    /** Generation cancelled via [cancel], so its partial result is reported as cancelled. */
    @Volatile
    private var cancelledGeneration = -1

    private var stage = Stage.IDLE
    private var targetPkg = ""
    private var attemptSignal: CompletableDeferred<AttemptSignal>? = null
    /**
     * Signalled by [onServiceRebound] when the accessibility service
     * rebinds after an [onServiceUnbound] mid-run. Created fresh for each
     * unbind so a stale completion can never fake a rebind.
     */
    @Volatile
    private var rebindSignal: CompletableDeferred<Unit>? = null

    private val handledWindowIds = mutableSetOf<Int>()
    private val forceStopTextCache = mutableMapOf<String, Set<String>>()
    // MIUI detection mirrors the reference's `u.w()`: the
    // `ro.miui.ui.version.name` system property, not the manufacturer.
    private val miui: Boolean = detectMiui()

    private fun detectMiui(): Boolean {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val method = cls.getMethod("get", String::class.java)
            val raw = method.invoke(cls, "ro.miui.ui.version.name")
            val value = raw as? String
            value != null && value.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ run

    /**
     * Starts a run. Returns false when the accessibility service is not
     * connected (the failure is still reported through
     * [Listener.onFinished] with every package failed), so the caller can
     * tell the user what to do instead of hanging on a dead run.
     */
    fun start(packages: List<String>, turbo: Boolean, listener: Listener): Boolean {
        if (running) return true
        val service = StopAccessService.instance
        if (service == null) {
            listener.onFinished(RunResult(emptyList(), packages.toList(), emptyList()))
            return false
        }
        this.listener = listener
        this.turbo = turbo
        running = true
        handledWindowIds.clear()
        forceStopTextCache.clear()
        stage = Stage.IDLE
        // Event monitoring is static (see StopAccessService): the full mask
        // is declared in XML and never toggled, because runtime
        // setServiceInfo() unbinds the service. Events are ignored here
        // while running == false.
        val queue = AutomationPolicy.orderQueue(packages.toList())
        val generation = ++runGeneration
        job = scope.launch {
            try {
                runQueue(queue, generation)
            } finally {
                finish(generation)
            }
        }
        return true
    }

    fun cancel() {
        cancelledGeneration = runGeneration
        running = false
        try {
            job?.cancel()
        } catch (_: Exception) {
        }
    }

    private suspend fun runQueue(queue: List<String>, generation: Int) {
        val t0 = System.currentTimeMillis()
        val memBefore = availMemBytes()
        val stopped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val invalid = mutableListOf<String>()
        var serviceLost = false
        var nextIndex = 0
        try {
            for ((index, pkg) in queue.withIndex()) {
                nextIndex = index
                if (!running || generation != runGeneration) break
                // Service died between packages (no attempt in flight to
                // notice): wait once for a rebind, else abort the run
                // gracefully instead of grinding through every remaining
                // package with 8 s timeouts against a dead service.
                if (StopAccessService.instance == null) {
                    if (!awaitRebind(generation)) {
                        serviceLost = true
                        failed += queue.subList(index, queue.size)
                        nextIndex = queue.size
                        break
                    }
                    if (!running || generation != runGeneration) break
                }
                targetPkg = pkg
                currentPackage = pkg
                safeOnProgress(index, queue.size, pkg)
                val attempt = stopOnePackage(pkg, generation)
                // Superseded by a newer run while this package was in
                // flight: report nothing and touch no shared state.
                if (generation != runGeneration) return
                if (attempt.markInvalid) invalid += pkg
                // Cancelled mid-attempt: the in-flight package neither
                // stopped nor failed — don't count it either way.
                if (generation == cancelledGeneration) break
                when (attempt.outcome) {
                    PackageOutcome.STOPPED -> stopped += pkg
                    PackageOutcome.SKIPPED -> skipped += pkg
                    PackageOutcome.FAILED -> failed += pkg
                }
                nextIndex = index + 1
                if (attempt.serviceLost) {
                    // Service died and never rebound: count everything
                    // not yet attempted as failed and finish now.
                    serviceLost = true
                    failed += queue.subList(index + 1, queue.size)
                    nextIndex = queue.size
                    break
                }
                currentPackage = null
                if (running && generation == runGeneration && index < queue.size - 1) {
                    val delayMs = AutomationPolicy.interDelayMs(turbo)
                    // Turbo: no pause at all — skip the delay call instead
                    // of yielding to the looper for delay(0).
                    if (delayMs > 0) {
                        try {
                            delay(delayMs)
                        } catch (_: CancellationException) {
                            // Cancel during the pause: fall through and
                            // report the partial result as cancelled,
                            // exactly like a cancel during an attempt.
                            break
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // Job cancelled (user cancel path reports below via the
            // cancelled-generation flag); never let it escape as a crash.
            if (generation != cancelledGeneration) throw e
        } catch (_: Exception) {
            // Crash-proof: an unexpected engine failure must finish the
            // run with partial results, never crash the process (which
            // would kill the accessibility service).
            if (generation == runGeneration && nextIndex < queue.size) {
                failed += queue.subList(nextIndex, queue.size)
            }
        }
        if (generation != runGeneration) return
        val cancelled = generation == cancelledGeneration
        if (!cancelled) safeOnProgress(queue.size, queue.size, null)
        // Let the system actually reclaim the stopped processes before the
        // after-reading; measuring in the same instant as the last OK tap
        // systematically undercounts. Same in both modes.
        if (stopped.isNotEmpty()) {
            try {
                delay(RAM_SETTLE_MS)
            } catch (_: CancellationException) {
                // Cancelled while settling: still report partial results.
            }
        }
        val ramFreed = AutomationPolicy.clampRamFreedBytes(
            availBefore = memBefore,
            availAfter = availMemBytes(),
            totalRam = totalMemBytes()
        )
        val durationMs = System.currentTimeMillis() - t0
        // Mark not-running before the callback so an immediate second run
        // is never refused as "already running".
        running = false
        currentPackage = null
        safeOnFinished(
            RunResult(
                stopped, failed, skipped, invalid, ramFreed, durationMs,
                cancelled, serviceLost
            )
        )
    }

    /** Listener callbacks must never throw back into the engine. */
    private fun safeOnProgress(done: Int, total: Int, currentPackage: String?) {
        try {
            listener?.onProgress(done, total, currentPackage)
        } catch (_: Exception) {
        }
    }

    private fun safeOnFinished(result: RunResult) {
        try {
            listener?.onFinished(result)
        } catch (_: Exception) {
        }
    }

    /**
     * Bounded wait for the accessibility service to rebind after it died
     * between packages. Returns true when a live instance is back.
     */
    private suspend fun awaitRebind(generation: Int): Boolean {
        if (StopAccessService.instance != null) return true
        val signal = CompletableDeferred<Unit>()
        rebindSignal = signal
        // It may have rebound between the check and arming the signal.
        if (StopAccessService.instance != null) {
            rebindSignal = null
            return true
        }
        val rebound = try {
            withTimeout(REBIND_WAIT_MS) { signal.await() }
            true
        } catch (_: TimeoutCancellationException) {
            false
        }
        if (generation == runGeneration) rebindSignal = null
        return rebound && StopAccessService.instance != null
    }

    /** Current device available RAM in bytes, or 0 when unreadable. */
    private fun availMemBytes(): Long = memInfo()?.availMem ?: 0L

    /** Total device RAM in bytes, or 0 when unreadable. */
    private fun totalMemBytes(): Long = memInfo()?.totalMem ?: 0L

    private fun memInfo(): ActivityManager.MemoryInfo? {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun finish(generation: Int) {
        // A superseded run must not clear the newer run's state.
        if (generation != runGeneration) return
        running = false
        currentPackage = null
        stage = Stage.IDLE
        attemptSignal = null
        rebindSignal = null
        // No runtime service-info toggle (see start()).
    }

    // ------------------------------------------- accessibility-service state

    /**
     * Called by [StopAccessService.onUnbind] when the system unbinds the
     * accessibility service (vivo battery management kills background apps,
     * which tears the service down mid-run). If a package attempt is in
     * flight, the attempt is completed with [AttemptSignal.SERVICE_LOST] so
     * the run loop waits for the rebind instead of failing the package on a
     * dead attempt. Runs on the main thread, like all service callbacks.
     */
    fun onServiceUnbound() {
        val s = attemptSignal
        if (!running || s == null || s.isCompleted) return
        rebindSignal = CompletableDeferred()
        s.complete(AttemptSignal.SERVICE_LOST)
    }

    /**
     * Called by [StopAccessService.onServiceConnected] when the service
     * (re)binds. Wakes the [onServiceUnbound] wait in the run loop, if any.
     */
    fun onServiceRebound() {
        val rs = rebindSignal ?: return
        if (!rs.isCompleted) rs.complete(Unit)
    }

    // ------------------------------------------------------------ one package

    /** Result of one package attempt. */
    private data class Attempt(
        val outcome: PackageOutcome,
        /** Record as invalid (disabled Force-stop button; see below). */
        val markInvalid: Boolean = false,
        /** Service died and never rebound: abort the whole run. */
        val serviceLost: Boolean = false
    )

    /**
     * Stops one package. A disabled "Force stop" button means there is
     * nothing to stop, so the package is recorded as invalid (reference
     * `INVALID_PACK`), skipped, and hidden from the running list until
     * usage events rehabilitate it. Applies on all OEMs (vivo, MIUI, ...).
     */
    private suspend fun stopOnePackage(pkg: String, generation: Int): Attempt {
        var retried = false
        var invalid = false
        while (true) {
            if (!running || generation != runGeneration) return Attempt(PackageOutcome.FAILED)
            stage = Stage.WAIT_FORCE_STOP
            attemptSignal = CompletableDeferred()
            openAppDetails(pkg)
            val poller = scope.launch { pollAttempt(pkg, generation) }
            val signal = try {
                withTimeout(AutomationPolicy.PACKAGE_TIMEOUT_MS) {
                    attemptSignal!!.await()
                }
            } catch (_: TimeoutCancellationException) {
                AttemptSignal.TIMEOUT
            } catch (_: CancellationException) {
                poller.cancel()
                return Attempt(PackageOutcome.FAILED)
            }
            poller.cancel()
            if (signal == AttemptSignal.FORCE_STOP_DISABLED) invalid = true
            if (signal == AttemptSignal.SERVICE_LOST) {
                // The accessibility service was torn down mid-attempt
                // (vivo battery management). Wait for the rebind, then
                // restart this package's attempt from scratch.
                // onServiceUnbound arms rebindSignal when it interrupts
                // an attempt; when SERVICE_LOST came from openAppDetails
                // finding no live instance, arm the wait here instead.
                val rebound = try {
                    awaitRebind(generation)
                } catch (_: CancellationException) {
                    return Attempt(PackageOutcome.FAILED)
                }
                if (rebound && running && generation == runGeneration) {
                    retried = true
                    handledWindowIds.clear()
                    continue
                }
                // Never rebound and still no live instance: the phone
                // killed/disabled the service for good. Abort the run
                // gracefully (caller counts the rest as failed and the
                // UI shows the re-enable banner) instead of timing out
                // on every remaining package.
                val lost = StopAccessService.instance == null &&
                    generation != cancelledGeneration
                return Attempt(PackageOutcome.FAILED, serviceLost = lost)
            }
            when (val step = nextStep(signal, retried, miui)) {
                is Step.Terminal -> {
                    return Attempt(step.outcome, markInvalid = invalid)
                }
                Step.Retry -> {
                    retried = true
                    // The reopened App info screen may reuse the previous
                    // window (CLEAR_TOP): without clearing, its events would
                    // be dropped as already-handled and the retry could
                    // never see the button.
                    handledWindowIds.clear()
                    // Loop re-opens the App info screen and tries again.
                }
            }
        }
    }

    /**
     * Polls the active window while an attempt is in flight and feeds
     * the same handlers the event path uses. Events alone are racy:
     * the first event after opening App info can come from the previous
     * screen, and content-changed floods can be deduplicated away.
     * Polling makes each attempt deterministic. FORCE_STOP_MISSING is
     * only completed on sustained evidence: the target app's App-info
     * screen is visible (its label is on screen) yet no Force-stop
     * button exists for over [MISSING_EVIDENCE_MS].
     */
    private suspend fun pollAttempt(pkg: String, generation: Int) {
        val label = appLabel(pkg)
        var missingSinceMs = 0L
        while (running && generation == runGeneration &&
            attemptSignal?.isCompleted == false
        ) {
            delay(if (turbo) 100L else 200L)
            if (!running || generation != runGeneration) return
            val service = StopAccessService.instance ?: continue
            val root = try {
                service.rootInActiveWindow
            } catch (_: Exception) {
                null
            } ?: continue
            try {
                val rootPkg = root.packageName?.toString() ?: ""
                if (!isSettingsHost(rootPkg)) continue
                when (stage) {
                    Stage.WAIT_FORCE_STOP -> {
                        val button = findForceStopButton(root, rootPkg)
                        if (button != null) {
                            missingSinceMs = 0L
                            handleForceStopWindow(root, rootPkg)
                        } else if (label.isNotEmpty() &&
                            treeContainsExactText(root, label)
                        ) {
                            val now = System.currentTimeMillis()
                            if (missingSinceMs == 0L) missingSinceMs = now
                            if (now - missingSinceMs >= MISSING_EVIDENCE_MS) {
                                completeAttempt(
                                    AttemptSignal.FORCE_STOP_MISSING
                                )
                                return
                            }
                        } else {
                            missingSinceMs = 0L
                        }
                    }
                    Stage.WAIT_CONFIRM -> handleConfirmWindow(root)
                    Stage.IDLE -> Unit
                }
            } catch (_: Exception) {
            } finally {
                try { root.recycle() } catch (_: Exception) {}
            }
        }
    }

    private fun appLabel(pkg: String): String = try {
        val ai = appContext.packageManager.getApplicationInfo(pkg, 0)
        appContext.packageManager.getApplicationLabel(ai).toString()
    } catch (_: Exception) {
        ""
    }

    /** True when any node text indicates a delete-app-data dialog. */
    private fun treeContainsDeleteDataText(
        node: AccessibilityNodeInfo,
        budget: IntArray = intArrayOf(MAX_NODE_VISITS)
    ): Boolean {
        if (budget[0]-- <= 0) return false
        try {
            val t = ((node.text?.toString() ?: "") + " " +
                (node.contentDescription?.toString() ?: "")).lowercase()
            // Only delete-confirmation phrases, never button labels
            // like "Clear storage" that appear on normal screens.
            if ("delete app data" in t || "permanently deleted" in t ||
                "erase all data" in t ||
                "all app data will be deleted" in t
            ) return true
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (treeContainsDeleteDataText(child, budget)) return true
            }
        } catch (_: Exception) {
        }
        return false
    }

    /** Bounded exact-text search over the node tree. */
    private fun treeContainsExactText(
        node: AccessibilityNodeInfo,
        text: String,
        budget: IntArray = intArrayOf(MAX_NODE_VISITS)
    ): Boolean {
        if (budget[0]-- <= 0) return false
        try {
            if (node.text?.toString()?.trim()
                    .equals(text.trim(), ignoreCase = true)
            ) return true
            if (node.contentDescription?.toString()?.trim()
                    .equals(text.trim(), ignoreCase = true)
            ) return true
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (treeContainsExactText(child, text, budget)) return true
            }
        } catch (_: Exception) {
        }
        return false
    }

    private fun openAppDetails(pkg: String) {
        // Flags mirror the reference exactly: NEW_TASK | CLEAR_TOP |
        // EXCLUDE_FROM_RECENTS | NO_HISTORY (1417707520). CLEAR_TOP is
        // essential: without it, consecutive opens for different packages
        // can reuse a stale App info screen.
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg")
        ).setFlags(1417707520)
        // Mid-run our app is in the background (a Settings screen is
        // foreground). On Android 10+ a background app cannot start
        // activities — with a long inter-package delay the start for the
        // next package gets silently dropped and the run stalls. Opening
        // through the system-bound accessibility service does not have
        // this problem.
        val service = StopAccessService.instance
        if (service == null) {
            // Died between the queue check and here: report SERVICE_LOST
            // so the run waits for a rebind / aborts gracefully. A
            // background startActivity from our own context would be
            // silently dropped and burn the full attempt timeout.
            completeAttempt(AttemptSignal.SERVICE_LOST)
            return
        }
        try {
            service.startActivityForAutomation(intent)
        } catch (_: Exception) {
            attemptSignal?.complete(AttemptSignal.TIMEOUT)
        }
    }

    // ----------------------------------------------------------------- events

    /**
     * Called on the main thread by [StopAccessService] for every
     * accessibility event while monitoring is aggressive.
     *
     * Mirrors the reference's `u2/i` dispatcher exactly:
     * - the tree is ALWAYS `event.source` (never `rootInActiveWindow`);
     * - the source must be a container (`childCount != 0`) with a valid
     *   window id;
     * - windows already handled (a button was found and clicked in them)
     *   are skipped via [handledWindowIds].
     */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!running) return
        val type = event.eventType
        // The static XML mask delivers window-state-changed (32) +
        // view-scrolled (4096) + window-content-changed (2048); the
        // content-changed events let the confirmation dialog be observed
        // the moment it appears.
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val eventPkg = event.packageName?.toString() ?: return
        if (!isSettingsHost(eventPkg)) return
        // Like the reference: only the event's own source node, which must
        // be a container from a real window. Leaf sources (a single
        // TextView etc.) cannot contain the button and are dropped.
        val source: AccessibilityNodeInfo = try {
            event.source
        } catch (_: Exception) {
            null
        } ?: return
        try {
            if (source.childCount == 0) return
            val winId = source.windowId
            if (winId <= 0) return
            // Like the reference's f18183h: skip windows where a button was
            // already found and clicked. The id is added only when a button
            // is found (in the handlers below), not on first sight, so a
            // window that is still loading gets retried on later events.
            if (winId in handledWindowIds) return
            when (stage) {
                Stage.WAIT_FORCE_STOP -> handleForceStopWindow(source, eventPkg)
                Stage.WAIT_CONFIRM -> handleConfirmWindow(source)
                Stage.IDLE -> Unit
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------- force-stop stage

    private fun handleForceStopWindow(root: AccessibilityNodeInfo, eventPkg: String) {
        if (stage != Stage.WAIT_FORCE_STOP) return
        val service = StopAccessService.instance ?: return
        val button = findForceStopButton(root, eventPkg)
        if (button == null) {
            // Transient window (previous screen, still loading, dialog
            // dismissing): no button here does NOT mean the button is
            // missing. Completing the attempt now was the bug where
            // every app reported FAILED while actually being stopped:
            // the first event after opening App info often comes from a
            // window without the button, the attempt completed as
            // missing, and the real clicks landed afterwards into a
            // dead signal. Wait for later events / the attempt poller;
            // only sustained App-info evidence without a button (see
            // pollAttempt) or the watchdog ends the attempt.
            return
        }
        // Like the reference (p2/e): the window is marked handled as soon as
        // its button is found, so later events from it are ignored.
        try {
            handledWindowIds.add(button.windowId)
        } catch (_: Exception) {
        }
        try {
            if (!button.isEnabled) {
                // Disabled "Force stop": nothing to stop. The package is
                // recorded as invalid (reference INVALID_PACK) so it is
                // hidden from the running list until usage events show the
                // user launched it again. One reopen-and-retry first, in
                // case the button state was transient.
                completeAttempt(AttemptSignal.FORCE_STOP_DISABLED)
                return
            }
            // Content-change events are part of the static XML mask, so the
            // confirmation dialog is observed the moment it appears — no
            // runtime toggle needed (runtime toggles unbind the service).
            val generation = runGeneration
            val delayMs = AutomationPolicy.preForceStopDelayMs(turbo)
            if (delayMs <= 0L) {
                // Turbo: we are already on the main thread inside the
                // event callback. Click inline instead of paying a
                // launch + delay(0) + withContext looper round-trip.
                clickForceStop(button, generation)
            } else {
                scope.launch {
                    delay(delayMs)
                    clickForceStop(button, generation)
                }
            }
        } catch (_: Exception) {
            try {
                button.recycle()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------ confirmation stage

    private fun handleConfirmWindow(root: AccessibilityNodeInfo) {
        if (stage != Stage.WAIT_CONFIRM) return
        // Never confirm a delete-app-data dialog: its positive button
        // (DELETE) shares android:id/button1 with the force-stop OK.
        if (treeContainsDeleteDataText(root)) {
            try {
                StopAccessService.instance?.pressBack()
            } catch (_: Exception) {
            }
            completeAttempt(AttemptSignal.CONFIRM_CLICK_FAILED)
            return
        }
        val ok = findConfirmButton(root)
        if (ok == null) {
            return
        }
        // Like the reference (p2/b): mark the dialog window handled when its
        // button is found.
        try {
            handledWindowIds.add(ok.windowId)
        } catch (_: Exception) {
        }
        clickConfirmButton(ok)
    }

    private fun clickConfirmButton(ok: AccessibilityNodeInfo) {
        try {
            if (!ok.isEnabled) {
                completeAttempt(AttemptSignal.CONFIRM_DISABLED)
                return
            }
            // Content-change events stay in the static mask for the whole
            // run; no runtime toggle (toggles unbind the service).
            stage = Stage.IDLE
            val generation = runGeneration
            val delayMs = AutomationPolicy.preClickDelayMs(turbo)
            if (delayMs <= 0L) {
                // Turbo: click inline on the event thread (see
                // handleForceStopWindow).
                clickConfirmOk(ok, generation)
            } else {
                scope.launch {
                    delay(delayMs)
                    clickConfirmOk(ok, generation)
                }
            }
        } catch (_: Exception) {
            try {
                ok.recycle()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Clicks "Force stop" (after any pre-click delay). Runs on the main
     * thread. Cancelled/superseded runs never click and never touch the
     * newer run's stage. Like the reference (p2/e) the click result is
     * not checked and there is no post-click verification; the dialog's
     * own window event drives [handleConfirmWindow].
     */
    private fun clickForceStop(button: AccessibilityNodeInfo, generation: Int) {
        if (!running || generation != runGeneration) {
            try { button.recycle() } catch (_: Exception) {}
            return
        }
        try {
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
        } finally {
            try {
                button.recycle()
            } catch (_: Exception) {
            }
        }
        if (generation == runGeneration) stage = Stage.WAIT_CONFIRM
    }

    /**
     * Clicks the confirmation OK (after any pre-click delay). Like the
     * reference (p2/b) the click result is not checked and the stopped
     * state is not re-verified; once OK is clicked the attempt counts
     * as stopped.
     */
    private fun clickConfirmOk(ok: AccessibilityNodeInfo, generation: Int) {
        if (!running || generation != runGeneration) {
            try { ok.recycle() } catch (_: Exception) {}
            return
        }
        try {
            ok.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
        } finally {
            try {
                ok.recycle()
            } catch (_: Exception) {
            }
        }
        if (generation == runGeneration) {
            completeAttempt(AttemptSignal.CONFIRM_CLICK_OK)
        }
    }

    private fun completeAttempt(signal: AttemptSignal) {
        val s = attemptSignal ?: return
        if (!s.isCompleted) s.complete(signal)
    }

    // -------------------------------------------------------------- node find

    private fun findForceStopButton(
        root: AccessibilityNodeInfo,
        eventPkg: String
    ): AccessibilityNodeInfo? {
        // 1. Localized Settings strings for the known resource names.
        for (text in localizedForceStopTexts(eventPkg)) {
            findClickableByText(root, text)?.let { return it }
        }
        // 2. English fallback (also used by the reference on MIUI).
        findClickableByText(root, "Force stop")?.let { return it }
        // 3. View-id fallback for OEM Settings variants.
        return findClickableByViewIdSuffix(root)
    }

    private fun findConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // 1. Exact view ids, like the reference.
        for (id in CONFIRM_VIEW_IDS) {
            findClickableByViewId(root, id)?.let { return it }
        }
        // 2. Localized system OK / Yes strings.
        for (resId in intArrayOf(android.R.string.ok, android.R.string.yes)) {
            val text = try {
                appContext.getString(resId)
            } catch (_: Exception) {
                null
            }
            if (text.isNullOrEmpty()) continue
            findClickableByText(root, text)?.let { return it }
        }
        return null
    }

    /**
     * Finds a clickable node by exact text, or the clickable ancestor of a
     * node whose text *contains* it (case-insensitive), skipping summary
     * nodes — mirroring the reference's recursive matcher. Always returns
     * the actionable (clickable) node, never a text child.
     */
    // --- node finders ---
    //
    // These deliberately do NOT recycle the nodes they walk. Buttons found
    // here are clicked after a short delay, so the search tree must stay
    // valid until the click lands; recycling it first would be a
    // use-after-recycle bug. Search trees are small and short-lived — the
    // garbage collector reclaims them. Only the button that was actually
    // clicked is recycled, after performAction() returns.

    private fun findClickableByText(
        root: AccessibilityNodeInfo,
        text: String
    ): AccessibilityNodeInfo? {
        if (text.isEmpty()) return null
        // Fast path: exact-text search, like the reference.
        val exact = try {
            root.findAccessibilityNodeInfosByText(text)
        } catch (_: Exception) {
            emptyList()
        }
        for (n in exact) {
            try {
                if (n.isClickable) return n
                val ancestor = n.clickableAncestor()
                if (ancestor != null) return ancestor
            } catch (_: Exception) {
            }
        }
        // Slow path: recursive contains-match with clickable-ancestor walk.
        return clickableAncestorByTextContains(root, text)
    }

    private fun clickableAncestorByTextContains(
        node: AccessibilityNodeInfo,
        text: String,
        budget: IntArray = intArrayOf(MAX_NODE_VISITS)
    ): AccessibilityNodeInfo? {
        // Bounded walk: this runs on the main thread inside the event
        // callback, and content-changed events can flood in. An unbounded
        // walk of a huge Settings tree risks an ANR, which gets the
        // accessibility service killed.
        if (budget[0]-- <= 0) return null
        try {
            val id = node.viewIdResourceName
            if (id != null && id.endsWith("/summary")) return null
            val nodeText = node.text?.toString()
            if (!nodeText.isNullOrEmpty() &&
                nodeText.contains(text, ignoreCase = true)
            ) {
                return node.clickableAncestor()
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                val hit = clickableAncestorByTextContains(child, text, budget)
                if (hit != null) return hit
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun findClickableByViewId(
        root: AccessibilityNodeInfo,
        fullId: String
    ): AccessibilityNodeInfo? {
        val nodes = try {
            root.findAccessibilityNodeInfosByViewId(fullId)
        } catch (_: Exception) {
            emptyList()
        }
        for (n in nodes) {
            try {
                if (n.isClickable) return n
                val ancestor = n.clickableAncestor()
                if (ancestor != null) return ancestor
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Fallback: breadth-first scan for any view id shaped like *force_stop*.
     */
    private fun findClickableByViewIdSuffix(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val deque = ArrayDeque<AccessibilityNodeInfo>()
        deque.add(root)
        var visits = 0
        while (deque.isNotEmpty() && visits++ < MAX_NODE_VISITS) {
            val n = deque.removeFirst()
            try {
                if (NodeMatchers.isForceStopId(n.viewIdResourceName)) {
                    val hit = if (n.isClickable) n else n.clickableAncestor()
                    if (hit != null) return hit
                }
                for (i in 0 until n.childCount) {
                    try {
                        n.getChild(i)?.let { deque.add(it) }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun AccessibilityNodeInfo.clickableAncestor(): AccessibilityNodeInfo? {
        var p: AccessibilityNodeInfo? = this
        return try {
            while (p != null && !p.isClickable) p = p.parent
            p
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------ localized strings

    /**
     * The localized "Force stop" strings from the Settings package that
     * raised the event, for the resource names the reference uses. Cached
     * per run.
     */
    private fun localizedForceStopTexts(eventPkg: String): Set<String> {
        return forceStopTextCache.getOrPut(eventPkg) {
            val out = mutableSetOf<String>()
            try {
                val res = appContext.packageManager.getResourcesForApplication(eventPkg)
                for (name in FORCE_STOP_RES_NAMES) {
                    val id = res.getIdentifier(name, "string", eventPkg)
                    if (id != 0) {
                        try {
                            out += res.getString(id)
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
            out
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun isSettingsHost(pkg: String): Boolean =
        pkg == "com.android.settings" || pkg == "com.miui.securitycenter"

    companion object {
        private val FORCE_STOP_RES_NAMES = arrayOf("force_stop", "menu_item_force_stop")
        private val CONFIRM_VIEW_IDS = arrayOf(
            "com.android.settings:id/button1",
            "android:id/button1"
        )
        /**
         * How long to wait for the accessibility service to rebind after a
         * mid-run unbind. Phone logs show vivo rebinds in 6-56 s; 60 s
         * covers the observed range without hanging forever.
         */
        private const val REBIND_WAIT_MS = 60000L

        /** Settle time before the after-run available-RAM reading. */
        private const val RAM_SETTLE_MS = 600L

        /**
         * Max nodes visited per button search. Settings App-info trees
         * are a few hundred nodes; the cap only bites on pathological
         * trees, where it keeps the main-thread event callback short.
         */
        private const val MAX_NODE_VISITS = 800

        /**
         * How long the target's App-info screen must be visible without
         * a Force-stop button before the attempt completes as missing.
         */
        private const val MISSING_EVIDENCE_MS = 2500L
    }
}
