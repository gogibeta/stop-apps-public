package com.stopapps.app.accessibility

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.stopapps.app.data.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        fun onLog(line: String)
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
        val cancelled: Boolean = false
    )

    private enum class Stage { IDLE, WAIT_FORCE_STOP, WAIT_CONFIRM }

    @Volatile
    var running = false
        private set

    @Volatile
    var currentPackage: String? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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
     * Starts a run. Returns false (and reports the failure through
     * [listener]) when the accessibility service is not connected, so the
     * caller can tell the user what to do instead of hanging on a dead run.
     */
    fun start(packages: List<String>, turbo: Boolean, listener: Listener): Boolean {
        if (running) return true
        val service = StopAccessService.instance
        FileLogger.log(
            "engine", "start requested",
            data = mapOf(
                "packages" to packages.size.toString(),
                "turbo" to turbo.toString(),
                "service_connected" to (service != null).toString(),
                "miui" to miui.toString()
            )
        )
        if (service == null) {
            listener.onLog("Accessibility service is enabled but not connected yet. Please wait a moment and try again.")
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
        for ((index, pkg) in queue.withIndex()) {
            if (!running || generation != runGeneration) break
            targetPkg = pkg
            currentPackage = pkg
            listener?.onProgress(index, queue.size, pkg)
            listener?.onLog("# ${index + 1}/${queue.size} ${appLabel(pkg)}")
            val (outcome, markInvalid) = stopOnePackage(pkg, generation)
            // Superseded by a newer run while this package was in flight:
            // report nothing and touch no shared state.
            if (generation != runGeneration) return
            if (markInvalid) invalid += pkg
            // Cancelled mid-attempt: the in-flight package neither stopped
            // nor failed — don't count it either way.
            if (generation == cancelledGeneration) break
            when (outcome) {
                PackageOutcome.STOPPED -> {
                    stopped += pkg
                    listener?.onLog("Stopped ${appLabel(pkg)}")
                }
                PackageOutcome.SKIPPED -> {
                    skipped += pkg
                    listener?.onLog("Skipped ${appLabel(pkg)}")
                }
                PackageOutcome.FAILED -> {
                    failed += pkg
                    listener?.onLog("Could not stop ${appLabel(pkg)}")
                }
            }
            currentPackage = null
            if (running && generation == runGeneration && index < queue.size - 1) {
                val delayMs = AutomationPolicy.interDelayMs(turbo)
                FileLogger.log("engine", "inter-package delay ${delayMs}ms before ${queue[index + 1]}")
                try {
                    delay(delayMs)
                } catch (_: CancellationException) {
                    // Cancel during the pause: fall through and report the
                    // partial result as cancelled, exactly like a cancel
                    // during an attempt.
                    break
                }
            }
        }
        if (generation != runGeneration) return
        val cancelled = generation == cancelledGeneration
        if (!cancelled) listener?.onProgress(queue.size, queue.size, null)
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
        FileLogger.log(
            "engine", "run finished",
            data = mapOf(
                "ram_freed_mb" to (ramFreed / 1_048_576L).toString(),
                "duration_s" to (durationMs / 1000L).toString()
            )
        )
        // Mark not-running before the callback so an immediate second run
        // is never refused as "already running".
        running = false
        currentPackage = null
        listener?.onFinished(
            RunResult(stopped, failed, skipped, invalid, ramFreed, durationMs, cancelled)
        )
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
        FileLogger.log("engine", "service unbound mid-run, waiting for rebind")
        listener?.onLog("  [dbg] service unbound mid-run, waiting for rebind")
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

    /**
     * Stops one package. Returns the outcome plus whether the package must be
     * recorded as invalid (reference `INVALID_PACK`): a disabled
     * "Force stop" button means there is nothing to stop, so the package is
     * hidden from the running list until usage events rehabilitate it.
     * Applies on all OEMs (vivo, MIUI, ...).
     */
    private suspend fun stopOnePackage(
        pkg: String,
        generation: Int
    ): Pair<PackageOutcome, Boolean> {
        var retried = false
        var invalid = false
        while (true) {
            if (!running || generation != runGeneration) return PackageOutcome.FAILED to false
            stage = Stage.WAIT_FORCE_STOP
            attemptSignal = CompletableDeferred()
            openAppDetails(pkg)
            val signal = try {
                withTimeout(AutomationPolicy.PACKAGE_TIMEOUT_MS) {
                    attemptSignal!!.await()
                }
            } catch (_: TimeoutCancellationException) {
                AttemptSignal.TIMEOUT
            } catch (_: CancellationException) {
                return PackageOutcome.FAILED to false
            }
            if (signal == AttemptSignal.FORCE_STOP_DISABLED) invalid = true
            FileLogger.log(
                "engine", "attempt signal for $pkg",
                data = mapOf(
                    "signal" to signal.toString(),
                    "retried" to retried.toString()
                )
            )
            if (signal == AttemptSignal.SERVICE_LOST) {
                // The accessibility service was torn down mid-attempt
                // (vivo battery management). Wait for the rebind, then
                // restart this package's attempt from scratch.
                val rs = rebindSignal
                val rebound = if (rs == null) {
                    false
                } else try {
                    withTimeout(REBIND_WAIT_MS) { rs.await() }
                    true
                } catch (_: TimeoutCancellationException) {
                    false
                } catch (_: CancellationException) {
                    return PackageOutcome.FAILED to false
                }
                if (generation == runGeneration) rebindSignal = null
                if (rebound && running && generation == runGeneration) {
                    listener?.onLog("  [dbg] service rebound, retrying ${appLabel(pkg)}")
                    FileLogger.log("engine", "service rebound, retrying $pkg")
                    retried = true
                    handledWindowIds.clear()
                    continue
                }
                listener?.onLog("  [dbg] service did not rebind in time, failing ${appLabel(pkg)}")
                FileLogger.log(
                    "engine", "service rebind timed out",
                    data = mapOf("pkg" to pkg)
                )
                return PackageOutcome.FAILED to false
            }
            when (val step = nextStep(signal, retried, miui)) {
                is Step.Terminal -> {
                    if (step.outcome != PackageOutcome.STOPPED) {
                        listener?.onLog("  [dbg] giving up on ${appLabel(pkg)} (signal=$signal)")
                    }
                    FileLogger.log(
                        "engine", "package terminal",
                        data = mapOf(
                            "pkg" to pkg,
                            "outcome" to step.outcome.toString(),
                            "signal" to signal.toString()
                        )
                    )
                    return step.outcome to invalid
                }
                Step.Retry -> {
                    listener?.onLog("  [dbg] retrying ${appLabel(pkg)} (signal=$signal)")
                    FileLogger.log(
                        "engine", "retrying $pkg",
                        data = mapOf("signal" to signal.toString(), "clearing_handled_windows" to handledWindowIds.size.toString())
                    )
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
        var usedService = false
        try {
            if (service != null) {
                service.startActivityForAutomation(intent)
                usedService = true
            } else {
                appContext.startActivity(intent)
            }
            FileLogger.log(
                "engine", "App info opened for $pkg",
                data = mapOf("via_a11y_service" to usedService.toString())
            )
        } catch (e: Exception) {
            FileLogger.logException("engine", "openAppDetails($pkg)", e)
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
        // Trace every monitored event: this is what diagnoses "nothing
        // happens" stalls — the log shows whether Settings events arrive
        // at all, and in which stage they are dropped.
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = try { event.className?.toString() } catch (_: Exception) { null }
            FileLogger.log(
                "engine", "window-state-changed",
                data = mapOf(
                    "pkg" to eventPkg,
                    "class" to (cls ?: "?"),
                    "stage" to stage.toString()
                )
            )
        }
        if (!isSettingsHost(eventPkg)) {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                FileLogger.log("engine", "ignoring non-Settings host: $eventPkg", level = "DEBUG")
            }
            return
        }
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
            listener?.onLog("  [dbg] app-info shown but Force-stop button not found in event tree")
            completeAttempt(AttemptSignal.FORCE_STOP_MISSING)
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
                listener?.onLog("  [dbg] Force-stop button found but DISABLED (miui=$miui)")
                completeAttempt(AttemptSignal.FORCE_STOP_DISABLED)
                return
            }
            listener?.onLog("  [dbg] Force-stop button found, clicking")
            // Content-change events are part of the static XML mask, so the
            // confirmation dialog is observed the moment it appears — no
            // runtime toggle needed (runtime toggles unbind the service).
            val generation = runGeneration
            scope.launch {
                delay(AutomationPolicy.preForceStopDelayMs(turbo))
                // Cancelled (or superseded by a newer run) during the
                // pre-click delay: do not click, and do not touch the
                // newer run's stage.
                if (!running || generation != runGeneration) {
                    try { button.recycle() } catch (_: Exception) {}
                    return@launch
                }
                val clickResult = try {
                    withContext(Dispatchers.Main) {
                        button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                } catch (_: Exception) {
                    false
                } finally {
                    try {
                        button.recycle()
                    } catch (_: Exception) {
                    }
                }
                listener?.onLog("  [dbg] Force-stop click dispatched, result=$clickResult")
                // Like the reference (p2/e): the click result is not checked
                // and there is no post-click verification. The confirm
                // handler takes over from here; the dialog's own
                // window-state-changed event drives handleConfirmWindow.
                stage = Stage.WAIT_CONFIRM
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
        listener?.onLog("  [dbg] confirmation dialog event seen")
        val ok = findConfirmButton(root)
        if (ok == null) {
            listener?.onLog("  [dbg] dialog seen but OK button not found in event tree")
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
                listener?.onLog("  [dbg] OK button found but DISABLED")
                completeAttempt(AttemptSignal.CONFIRM_DISABLED)
                return
            }
            listener?.onLog("  [dbg] OK button found, clicking")
            // Content-change events stay in the static mask for the whole
            // run; no runtime toggle (toggles unbind the service).
            stage = Stage.IDLE
            val generation = runGeneration
            scope.launch {
                delay(AutomationPolicy.preClickDelayMs(turbo))
                // Cancelled/superseded during the delay: don't click OK,
                // and never complete a newer run's attempt signal.
                if (!running || generation != runGeneration) {
                    try { ok.recycle() } catch (_: Exception) {}
                    return@launch
                }
                val clickResult = try {
                    withContext(Dispatchers.Main) {
                        ok.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                } catch (_: Exception) {
                    false
                } finally {
                    try {
                        ok.recycle()
                    } catch (_: Exception) {
                    }
                }
                listener?.onLog("  [dbg] OK click dispatched, result=$clickResult")
                // Like the reference (p2/b): the click result is not checked
                // and the stopped state is not re-verified. Once OK is
                // clicked the attempt counts as stopped.
                completeAttempt(AttemptSignal.CONFIRM_CLICK_OK)
            }
        } catch (_: Exception) {
            try {
                ok.recycle()
            } catch (_: Exception) {
            }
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
        text: String
    ): AccessibilityNodeInfo? {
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
                val hit = clickableAncestorByTextContains(child, text)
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
        while (deque.isNotEmpty()) {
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

    private fun appLabel(pkg: String): String {
        return try {
            val ai = appContext.packageManager.getApplicationInfo(pkg, 0)
            appContext.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg
        }
    }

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
    }
}
