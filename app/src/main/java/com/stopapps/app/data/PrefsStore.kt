package com.stopapps.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.prefs by preferencesDataStore(name = "stop_apps_prefs")

/**
 * Persisted user preferences: whitelisted packages + turbo mode.
 */
class PrefsStore(private val context: Context) {

    companion object {
        private val KEY_WHITELIST = stringSetPreferencesKey("whitelist")
        private val KEY_TURBO = booleanPreferencesKey("turbo")
        private val KEY_INCLUDE_SYSTEM_APPS = booleanPreferencesKey("include_system_apps")
        private val KEY_ACCESSIBILITY_CONSENT = booleanPreferencesKey("accessibility_consent")
        private val KEY_LAST_STOPPED = longPreferencesKey("last_stopped_time")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")

        /**
         * Packages whose stop attempt found a disabled "Force stop" button
         * (the reference's `mi_invalid_packs`; kept the historical key name,
         * now used on all OEMs — e.g. vivo showing a disabled button for
         * apps with nothing to stop). They are hidden from the running
         * list until usage events rehabilitate them.
         */
        private val KEY_MI_INVALID = stringSetPreferencesKey("mi_invalid_packs")
    }

    val whitelist: Flow<Set<String>> =
        context.prefs.data.map { it[KEY_WHITELIST] ?: emptySet() }

    val turbo: Flow<Boolean> =
        context.prefs.data.map { it[KEY_TURBO] ?: false }

    /** Appearance choice: "system" (default), "light", or "dark". */
    val themeMode: Flow<String> =
        context.prefs.data.map { it[KEY_THEME_MODE] ?: "system" }

    /**
     * Whether launchable system apps appear in the list. Defaults to true,
     * preserving the pre-toggle behavior and counts.
     */
    val includeSystemApps: Flow<Boolean> =
        context.prefs.data.map { it[KEY_INCLUDE_SYSTEM_APPS] ?: true }

    /**
     * Whether the user agreed to the in-app accessibility disclosure.
     * Recorded on agreement; the disclosure is still shown again whenever
     * the service is off and the user goes to enable it.
     */
    val accessibilityConsent: Flow<Boolean> =
        context.prefs.data.map { it[KEY_ACCESSIBILITY_CONSENT] ?: false }

    /**
     * When the last stop run finished (epoch millis). The reference default
     * is -1L ("never"); usage-event rehabilitation of MIUI-invalid packages
     * only runs when this differs from -1L.
     */
    val lastStoppedTime: Flow<Long> =
        context.prefs.data.map { it[KEY_LAST_STOPPED] ?: RunningClassifier.LAST_STOPPED_NEVER }

    suspend fun setLastStoppedTime(t: Long) {
        context.prefs.edit { it[KEY_LAST_STOPPED] = t }
    }

    /** Packages currently recorded as MIUI-invalid (stop attempt failed). */
    suspend fun miInvalidPacks(): Set<String> =
        context.prefs.data.map { it[KEY_MI_INVALID] ?: emptySet() }.first()

    /** Records packages whose stop attempt failed (reference `l2.b`). */
    suspend fun addMiInvalidPacks(pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        context.prefs.edit { prefs ->
            prefs[KEY_MI_INVALID] = (prefs[KEY_MI_INVALID] ?: emptySet()) + pkgs
        }
    }

    /** Removes rehabilitated packages from the MIUI-invalid set (`l2.h`). */
    suspend fun removeMiInvalidPacks(pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        context.prefs.edit { prefs ->
            prefs[KEY_MI_INVALID] = (prefs[KEY_MI_INVALID] ?: emptySet()) - pkgs.toSet()
        }
    }

    suspend fun setTurbo(enabled: Boolean) {
        context.prefs.edit { it[KEY_TURBO] = enabled }
    }

    suspend fun setThemeMode(mode: String) {
        context.prefs.edit { it[KEY_THEME_MODE] = mode }
    }

    suspend fun setIncludeSystemApps(enabled: Boolean) {
        context.prefs.edit { it[KEY_INCLUDE_SYSTEM_APPS] = enabled }
    }

    suspend fun setAccessibilityConsent(agreed: Boolean) {
        context.prefs.edit { it[KEY_ACCESSIBILITY_CONSENT] = agreed }
    }

    suspend fun addToWhitelist(pkg: String) {
        context.prefs.edit { prefs ->
            prefs[KEY_WHITELIST] = (prefs[KEY_WHITELIST] ?: emptySet()) + pkg
        }
    }

    suspend fun removeFromWhitelist(pkg: String) {
        context.prefs.edit { prefs ->
            prefs[KEY_WHITELIST] = (prefs[KEY_WHITELIST] ?: emptySet()) - pkg
        }
    }

    suspend fun isWhitelisted(pkg: String): Boolean =
        context.prefs.data.map { pkg in (it[KEY_WHITELIST] ?: emptySet()) }.first()
}
