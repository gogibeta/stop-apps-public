package com.stopapps.app.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.stopapps.app.accessibility.ForceStopEngineHolder
import com.stopapps.app.accessibility.StopAccessService
import com.stopapps.app.data.AppEntry
import com.stopapps.app.data.AppRepository
import com.stopapps.app.data.FileLogger
import com.stopapps.app.data.PrefsStore
import com.stopapps.app.data.RamInfo
import com.stopapps.app.service.RunLog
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

    private val _logVersion = MutableStateFlow(0L)
    val logVersion: StateFlow<Long> = _logVersion.asStateFlow()

    private val _hasUsageAccess = MutableStateFlow(false)
    val hasUsageAccess: StateFlow<Boolean> = _hasUsageAccess.asStateFlow()

    private val _a11yEnabled = MutableStateFlow(false)
    val a11yEnabled: StateFlow<Boolean> = _a11yEnabled.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Last finished-run summary, shown as the success card. */
    private val _lastSummary = MutableStateFlow<RunSummary?>(null)
    val lastSummary: StateFlow<RunSummary?> = _lastSummary.asStateFlow()

    /** One-shot toast message for log export results. */
    private val _toastMsg = MutableStateFlow<String?>(null)
    val toastMsg: StateFlow<String?> = _toastMsg.asStateFlow()

    /** Number of lines currently in the persistent log.json. */
    private val _logLines = MutableStateFlow(0L)
    val logLines: StateFlow<Long> = _logLines.asStateFlow()

    private var monitorJob: Job? = null

    /**
     * The last run-finished marker the monitor already reacted to. Tracking
     * the marker itself (instead of comparing summaries) means dismissing
     * the result card does not make it reappear on the next monitor tick,
     * and a repeat run with identical numbers still reloads the list.
     */
    private var lastSeenRunMarker: String? = null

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
            prefs.includeSystemApps.collect { _includeSystemApps.value = it }
        }
        viewModelScope.launch {
            prefs.accessibilityConsent.collect { _accessibilityConsent.value = it }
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
        _a11yEnabled.value = withContext(Dispatchers.IO) {
            StopAccessService.isEnabled(getApplication())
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
                val v = RunLog.version
                if (v != _logVersion.value) {
                    _logVersion.value = v
                    // Pick up the finished-run marker as a success summary.
                    val marker = RunLog.snapshot()
                        .lastOrNull { it.startsWith("[dbg] run finished:") }
                    val summary = marker?.removePrefix("[dbg] ")?.let { parseRunSummary(it) }
                    if (summary != null && shouldReactToRunMarker(marker, lastSeenRunMarker)) {
                        lastSeenRunMarker = marker
                        _lastSummary.value = summary
                        // Attempted apps are deselected so a second tap
                        // never re-runs the same set by accident.
                        _selection.value =
                            selectionAfterRun(_selection.value, pendingRunPackages)
                        pendingRunPackages = emptySet()
                        // A run just finished: reload the app list so the
                        // running counts and rows refresh without a manual
                        // pull. Separate launch so the monitor keeps ticking.
                        viewModelScope.launch { loadApps() }
                    } else if (marker == null) {
                        // Log was cleared for a new run: forget the old
                        // marker so even an identical result counts as new.
                        lastSeenRunMarker = null
                    }
                }
                _logLines.value = withContext(Dispatchers.IO) { FileLogger.lineCount() }
                // Refresh BOTH permission states while visible, so granting
                // or revoking in system Settings shows up live on return.
                // isEnabled() is a Settings.Secure binder IPC to
                // system_server: it must NOT run on the main thread.
                _a11yEnabled.value = withContext(Dispatchers.IO) {
                    StopAccessService.isEnabled(getApplication())
                }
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
        // A run is already in flight: a second start would be ignored by
        // the engine but would still clear the live run's log.
        if (ForceStopEngineHolder.engine?.running == true) return
        if (RunProgress.state.value != null) return
        pendingRunPackages = pkgs.toSet()
        _lastSummary.value = null
        RunLog.clear()
        StopRunnerService.start(getApplication(), pkgs, _turbo.value)
    }

    fun cancelRun() {
        StopRunnerService.cancel(getApplication())
        ForceStopEngineHolder.engine?.cancel()
    }

    fun openUsageSettings() = repo.openUsageAccessSettings()

    fun logLines(): List<String> = RunLog.snapshot()

    fun clearSummary() {
        _lastSummary.value = null
    }

    fun consumeToast() {
        _toastMsg.value = null
    }

    /** Copies the persistent log.json into the public Downloads folder. */
    fun downloadLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val name = FileLogger.copyToDownloads(getApplication())
            _toastMsg.value = if (name != null)
                "Log saved to Downloads/$name"
            else
                "Could not save the log — nothing recorded yet?"
        }
    }

    /** Returns a share intent for log.json (FileProvider), or null. */
    fun shareLogIntent(): android.content.Intent? {
        return FileLogger.shareIntent(getApplication())
    }

    override fun onCleared() {
        monitorJob?.cancel()
        super.onCleared()
    }
}
