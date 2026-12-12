package com.stopapps.app.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.stopapps.app.StopApps
import com.stopapps.app.accessibility.AccessibilityState
import com.stopapps.app.accessibility.ForceStopEngineHolder
import com.stopapps.app.accessibility.StopAccessService
import com.stopapps.app.data.AppEntry
import com.stopapps.app.data.AppRepository
import com.stopapps.app.data.PrefsStore
import com.stopapps.app.data.RamInfo
import com.stopapps.app.service.RunOutcome
import com.stopapps.app.service.RunProgress
import com.stopapps.app.service.StopRunnerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = AppRepository(app.applicationContext)
    private val prefs = PrefsStore(app.applicationContext)

    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps.asStateFlow()

    private val _ram = MutableStateFlow<RamInfo?>(null)
    val ram: StateFlow<RamInfo?> = _ram.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection.asStateFlow()

    private val _whitelist = MutableStateFlow<Set<String>>(emptySet())
    val whitelist: StateFlow<Set<String>> = _whitelist.asStateFlow()

    private val _turbo = MutableStateFlow(false)
    val turbo: StateFlow<Boolean> = _turbo.asStateFlow()

    /** Appearance choice: "system" (default), "light", or "dark". */
    private val _themeMode = MutableStateFlow("system")
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    /** "Include system apps" toggle; defaults on (pre-toggle behavior). */
    private val _includeSystemApps = MutableStateFlow(true)
    val includeSystemApps: StateFlow<Boolean> = _includeSystemApps.asStateFlow()

    /** Whether the user agreed to the accessibility disclosure. */
    private val _accessibilityConsent = MutableStateFlow(false)
    val accessibilityConsent: StateFlow<Boolean> = _accessibilityConsent.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Live run progress for the on-screen "X of Y" overlay; null when idle. */
    val progress: StateFlow<RunProgress.State?> = RunProgress.state

    private val _hasUsageAccess = MutableStateFlow(false)
    val hasUsageAccess: StateFlow<Boolean> = _hasUsageAccess.asStateFlow()

    /**
     * True only when the accessibility service is enabled AND connected
     * (a run can actually start). Enabled-but-killed-by-the-phone reads
     * as false here and as ENABLED_NOT_CONNECTED in [a11yState].
     */
    private val _a11yEnabled = MutableStateFlow(false)
    val a11yEnabled: StateFlow<Boolean> = _a11yEnabled.asStateFlow()

    private val _a11yState = MutableStateFlow(AccessibilityState.DISABLED)
    val a11yState: StateFlow<AccessibilityState> = _a11yState.asStateFlow()

    /**
     * "Service stopped" banner visibility, with a grace period: right
     * after enabling (or a system rebind) enabled-but-not-connected is
     * normal for a few seconds and must not flash a scary banner.
     */
    private val _showServiceStoppedBanner = MutableStateFlow(false)
    val showServiceStoppedBanner: StateFlow<Boolean> =
        _showServiceStoppedBanner.asStateFlow()

    private var a11yNotConnectedSinceMs = 0L

    /** True when the phone exempts us from battery optimization. */
    private val _batteryExempt = MutableStateFlow(false)
    val batteryExempt: StateFlow<Boolean> = _batteryExempt.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Last finished-run summary, shown as the success card. */
    private val _lastSummary = MutableStateFlow<RunSummary?>(null)
    val lastSummary: StateFlow<RunSummary?> = _lastSummary.asStateFlow()

    private var monitorJob: Job? = null

    /**
     * Sequence of the last published run outcome already reacted to.
     * Sequences are monotonic, so dismissing the result card does not make
     * it reappear, and a repeat run with identical numbers still reloads
     * the list.
     */
    private var lastSeenOutcomeSequence = 0L

    /** Packages in the run most recently started from this UI. */
    private var pendingRunPackages: Set<String> = emptySet()

    init {
        viewModelScope.launch {
            prefs.whitelist.collect { _whitelist.value = it }
        }
        viewModelScope.launch {
            prefs.turbo.collect { _turbo.value = it }
        }
        viewModelScope.launch {
            prefs.themeMode.collect { _themeMode.value = it }
        }
        viewModelScope.launch {
            prefs.includeSystemApps.collect { _includeSystemApps.value = it }
        }
        viewModelScope.launch {
            prefs.accessibilityConsent.collect { _accessibilityConsent.value = it }
        }
        viewModelScope.launch {
            RunOutcome.state.collect { outcome ->
                if (outcome != null &&
                    shouldReactToRunOutcome(outcome.sequence, lastSeenOutcomeSequence)
                ) {
                    lastSeenOutcomeSequence = outcome.sequence
                    _lastSummary.value = RunSummary(
                        stopped = outcome.stopped,
                        failed = outcome.failed,
                        skipped = outcome.skipped,
                        ramFreedBytes = outcome.ramFreedBytes,
                        durationMs = outcome.durationMs,
                        turbo = outcome.turbo
                    )
                    // Attempted apps are deselected so a second tap never
                    // re-runs the same set by accident.
                    _selection.value =
                        selectionAfterRun(_selection.value, pendingRunPackages)
                    pendingRunPackages = emptySet()
                    // A run just finished: reload the app list so the
                    // running counts and rows refresh without a manual
                    // pull. The service persisted what it learned before
                    // publishing, so learned-invalid apps stay hidden.
                    loadApps()
                }
            }
        }
        refreshAll()
        startMonitors()
    }

    fun refreshAll() {
        viewModelScope.launch { refreshAccessStates() }
        // Manual refresh during a run must not churn the list/selection
        // under the engine; the list auto-refreshes once when the run
        // finishes. RAM/access states are safe to refresh anytime.
        if (ForceStopEngineHolder.engine?.running != true &&
            RunProgress.state.value == null
        ) {
            viewModelScope.launch { loadApps() }
        }
        viewModelScope.launch { refreshRam() }
    }

    private suspend fun refreshAccessStates() {
        _hasUsageAccess.value = withContext(Dispatchers.IO) { repo.hasUsageAccess() }
        refreshA11yAndBattery()
    }

    private suspend fun refreshA11yAndBattery() {
        val app = getApplication<StopApps>()
        val state = withContext(Dispatchers.IO) { StopAccessService.state(app) }
        _a11yState.value = state
        _a11yEnabled.value = state == AccessibilityState.CONNECTED
        val now = android.os.SystemClock.uptimeMillis()
        if (state == AccessibilityState.ENABLED_NOT_CONNECTED) {
            if (a11yNotConnectedSinceMs == 0L) a11yNotConnectedSinceMs = now
            _showServiceStoppedBanner.value =
                now - a11yNotConnectedSinceMs >= 4000L
        } else {
            a11yNotConnectedSinceMs = 0L
            _showServiceStoppedBanner.value = false
        }
        _batteryExempt.value = withContext(Dispatchers.IO) {
            try {
                val pm = app.getSystemService(android.content.Context.POWER_SERVICE)
                    as? android.os.PowerManager
                pm?.isIgnoringBatteryOptimizations(app.packageName) == true
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Monotonic load counter. Several loads can be in flight at once
     * (refresh, whitelist toggle, system-apps toggle, run-finished
     * reload); only the newest may publish its result, otherwise a slow
     * stale load finishing last would resurrect the previous list (e.g.
     * system apps reappearing right after toggling them off).
     */
    private var loadGeneration = 0

    private suspend fun loadApps() {
        val generation = ++loadGeneration
        _loading.value = true
        try {
            val wl = prefs.whitelist.first()
            val includeSystem = prefs.includeSystemApps.first()
            val list = withContext(Dispatchers.IO) { repo.loadApps(wl, includeSystem) }
            if (generation != loadGeneration) return // superseded by a newer load
            _apps.value = list
            // Drop selection entries that no longer exist (including apps
            // hidden by turning "Include system apps" off).
            val pkgs = list.map { it.packageName }.toSet()
            _selection.value = _selection.value.intersect(pkgs)
        } finally {
            if (generation == loadGeneration) _loading.value = false
        }
    }

    private suspend fun refreshRam() {
        _ram.value = withContext(Dispatchers.IO) { repo.ramInfo() }
    }

    private fun startMonitors() {
        monitorJob?.cancel()
        monitorJob = viewModelScope.launch {
            while (isActive) {
                _running.value = ForceStopEngineHolder.engine?.running == true
                // Refresh permission/service states while visible, so
                // granting, revoking, or the phone killing the service
                // shows up live. These are binder IPCs to system_server:
                // they must NOT run on the main thread.
                refreshA11yAndBattery()
                _hasUsageAccess.value = withContext(Dispatchers.IO) {
                    repo.hasUsageAccess()
                }
                delay(1500)
            }
        }
    }

    // ---------- selection ----------

    fun setQuery(q: String) {
        _query.value = q
    }

    fun toggleSelect(pkg: String) {
        _selection.value = _selection.value.toMutableSet().also { s ->
            if (!s.add(pkg)) s.remove(pkg)
        }
    }

    fun selectAllRunning(visible: List<AppEntry>) {
        _selection.value = _selection.value + visible.filter { it.isRunning }.map { it.packageName }
    }

    fun selectAllVisible(visible: List<AppEntry>) {
        _selection.value = _selection.value + visible.map { it.packageName }
    }

    fun clearSelection() {
        _selection.value = emptySet()
    }

    // ---------- whitelist / turbo ----------

    fun toggleWhitelist(pkg: String) {
        viewModelScope.launch {
            if (prefs.isWhitelisted(pkg)) prefs.removeFromWhitelist(pkg)
            else prefs.addToWhitelist(pkg)
            loadApps()
        }
    }

    fun unwhitelist(pkg: String) {
        viewModelScope.launch {
            prefs.removeFromWhitelist(pkg)
            loadApps()
        }
    }

    fun setTurbo(enabled: Boolean) {
        viewModelScope.launch { prefs.setTurbo(enabled) }
    }

    fun setThemeMode(mode: String) {
        // Reflect immediately so the theme flips without waiting on disk.
        _themeMode.value = mode
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun setIncludeSystemApps(enabled: Boolean) {
        // Reflect immediately; persist then reload so the list (and the
        // selection, via loadApps' intersection) matches the toggle.
        _includeSystemApps.value = enabled
        viewModelScope.launch {
            prefs.setIncludeSystemApps(enabled)
            loadApps()
        }
    }

    /** Records agreement to the accessibility disclosure (Play policy). */
    fun agreeAccessibilityDisclosure() {
        _accessibilityConsent.value = true
        viewModelScope.launch { prefs.setAccessibilityConsent(true) }
    }

    // ---------- run ----------

    fun stopSelected() {
        val pkgs = _selection.value.toList()
        if (pkgs.isEmpty()) return
        // A run is already in flight: ignore the second start.
        if (ForceStopEngineHolder.engine?.running == true) return
        if (RunProgress.state.value != null) return
        pendingRunPackages = pkgs.toSet()
        _lastSummary.value = null
        StopRunnerService.start(getApplication(), pkgs, _turbo.value)
    }

    fun cancelRun() {
        StopRunnerService.cancel(getApplication())
        ForceStopEngineHolder.engine?.cancel()
    }

    fun openUsageSettings() = repo.openUsageAccessSettings()

    /**
     * Opens the system battery-optimization list so the user can exempt
     * Stop Apps. Uses the settings-list intent only — never the
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission (Play restricts it).
     */
    fun openBatterySettings() {
        val app = getApplication<StopApps>()
        val intent = android.content.Intent(
            android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        ).addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        try {
            app.startActivity(intent)
        } catch (_: Exception) {
            try {
                app.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                        .addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
                )
            } catch (_: Exception) {
            }
        }
    }

    fun clearSummary() {
        _lastSummary.value = null
    }

    override fun onCleared() {
        monitorJob?.cancel()
        super.onCleared()
    }
}
