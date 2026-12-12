package com.stopapps.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.stopapps.app.R
import com.stopapps.app.data.AppEntry
import com.stopapps.app.data.AppLinks
import com.stopapps.app.service.RunProgress

/**
 * Home screen, redesigned on HIG principles translated to Material 3:
 * large title hierarchy, grouped inset sections with quiet section
 * headers, one accent color, 8dp spacing grid, >=48dp touch targets,
 * calm determinate progress and success feedback. Android conventions
 * (Material switches/chips/buttons, top app bar actions) are kept —
 * no imitation iOS chrome.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    vm: HomeViewModel = viewModel(),
    onOpenWhitelist: () -> Unit
) {
    val context = LocalContext.current
    val apps by vm.apps.collectAsState()
    val ram by vm.ram.collectAsState()
    val loading by vm.loading.collectAsState()
    val selection by vm.selection.collectAsState()
    val turbo by vm.turbo.collectAsState()
    val includeSystemApps by vm.includeSystemApps.collectAsState()
    val running by vm.running.collectAsState()
    val progress by vm.progress.collectAsState()
    val hasUsage by vm.hasUsageAccess.collectAsState()
    val a11y by vm.a11yEnabled.collectAsState()
    val query by vm.query.collectAsState()
    val logVersion by vm.logVersion.collectAsState()
    val lastSummary by vm.lastSummary.collectAsState()
    val toastMsg by vm.toastMsg.collectAsState()
    val logLineCount by vm.logLines.collectAsState()
    var showLog by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(AppFilter.RUNNING) }
    var showDisclosure by rememberSaveable { mutableStateOf(false) }

    // One-shot toast for diagnostics export results. In a LaunchedEffect,
    // not the composition body, so recompositions cannot show it twice.
    LaunchedEffect(toastMsg) {
        toastMsg?.let { msg ->
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            vm.consumeToast()
        }
    }

    fun openAccessibilitySettings() {
        try {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
        }
    }

    // Prominent disclosure (Play policy): always shown before sending the
    // user to system Settings to enable the service — including when the
    // service was enabled before and later turned off.
    if (showDisclosure) {
        AccessibilityDisclosureDialog(
            onAgree = {
                showDisclosure = false
                vm.agreeAccessibilityDisclosure()
                openAccessibilitySettings()
            },
            onNotNow = { showDisclosure = false }
        )
    }

    val visible = remember(apps, query, filter) {
        apps.filter { e ->
            (filter == AppFilter.ALL || (filter == AppFilter.RUNNING && e.isRunning)) &&
                (query.isBlank() ||
                    e.label.contains(query, ignoreCase = true) ||
                    e.packageName.contains(query, ignoreCase = true))
        }
    }
    @Suppress("UNUSED_VARIABLE")
    val logTick = logVersion
    val logLines = remember(logTick) { vm.logLines() }
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {},
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                actions = {
                    IconButton(onClick = { vm.refreshAll() }, enabled = !running) {
                        Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.refresh))
                    }
                    IconButton(onClick = onOpenWhitelist) {
                        Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.whitelist_title))
                    }
                }
            )
        }
    ) { inner ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner),
            contentAlignment = Alignment.TopCenter
        ) {
            // Cap content width on large screens / foldables (layout adapts
            // to available space; nothing is orientation-locked).
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 640.dp)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // ---- large title ----
                item {
                    Column(Modifier.padding(top = 8.dp, bottom = 8.dp)) {
                        Text(
                            stringResource(R.string.app_name),
                            style = MaterialTheme.typography.displaySmall
                        )
                        Text(
                            stringResource(R.string.home_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // ---- memory ----
                item { SectionHeader(stringResource(R.string.section_memory)) }
                item { RamCard(ram = ram) }

                // ---- setup checklist ----
                if (!hasUsage || !a11y) {
                    item { Spacer(Modifier.height(16.dp)) }
                    item { SectionHeader(stringResource(R.string.section_setup)) }
                    item {
                        SetupCard(
                            hasUsage = hasUsage,
                            a11y = a11y,
                            onGrantUsage = { vm.openUsageSettings() },
                            onOpenA11y = { showDisclosure = true }
                        )
                    }
                }

                // ---- settings (grouped) ----
                item { Spacer(Modifier.height(16.dp)) }
                item { SectionHeader(stringResource(R.string.section_settings)) }
                item {
                    SettingsGroup(
                        running = running,
                        turbo = turbo,
                        includeSystemApps = includeSystemApps,
                        onTurboChange = vm::setTurbo,
                        onIncludeSystemAppsChange = vm::setIncludeSystemApps
                    )
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    RunButton(
                        running = running,
                        selectedCount = selection.size,
                        canRun = a11y && selection.isNotEmpty(),
                        onStop = vm::stopSelected,
                        onCancel = vm::cancelRun
                    )
                }

                // ---- success card (last finished run) ----
                if (!running && lastSummary != null) {
                    item { Spacer(Modifier.height(16.dp)) }
                    item {
                        ResultCard(
                            summary = lastSummary!!,
                            onDismiss = vm::clearSummary
                        )
                    }
                }

                // ---- diagnostics ----
                if (logLines.isNotEmpty() || running) {
                    item { Spacer(Modifier.height(16.dp)) }
                    item { SectionHeader(stringResource(R.string.section_diagnostics)) }
                    item {
                        LogPanel(
                            lines = logLines,
                            expanded = showLog,
                            onToggle = { showLog = !showLog },
                            persistentCount = logLineCount,
                            onDownload = vm::downloadLog,
                            onShare = {
                                try {
                                    vm.shareLogIntent()?.let {
                                        context.startActivity(
                                            Intent.createChooser(it, "Share diagnostics log").apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        )
                    }
                }

                // ---- apps ----
                item { Spacer(Modifier.height(16.dp)) }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SectionHeader(stringResource(R.string.section_apps))
                        Spacer(Modifier.weight(1f))
                        Text(
                            if (loading) ""
                            else stringResource(R.string.apps_count, visible.size) +
                                if (selection.isNotEmpty())
                                    " • " + stringResource(R.string.selected_count, selection.size)
                                else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = vm::setQuery,
                        modifier = Modifier.fillMaxWidth(),
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        placeholder = { Text(stringResource(R.string.search_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                }
                item {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = filter == AppFilter.ALL,
                            onClick = { filter = AppFilter.ALL },
                            label = { Text(stringResource(R.string.filter_all)) }
                        )
                        FilterChip(
                            selected = filter == AppFilter.RUNNING,
                            onClick = { filter = AppFilter.RUNNING },
                            label = { Text(stringResource(R.string.filter_running)) }
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { vm.selectAllVisible(visible) }) {
                            Text(stringResource(R.string.select_all))
                        }
                        TextButton(onClick = vm::clearSelection) {
                            Text(stringResource(R.string.clear))
                        }
                    }
                }

                if (loading) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (visible.isEmpty()) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (filter == AppFilter.RUNNING && !hasUsage)
                                    stringResource(R.string.no_running_no_usage)
                                else
                                    stringResource(R.string.no_apps),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    // Grouped inset list: one surface group, hairline
                    // separators inset past the icon, rounded outer corners.
                    itemsIndexed(visible, key = { _, e -> e.packageName }) { index, entry ->
                        AppRow(
                            entry = entry,
                            checked = entry.packageName in selection,
                            isFirst = index == 0,
                            isLast = index == visible.lastIndex,
                            onToggle = { vm.toggleSelect(entry.packageName) },
                            onWhitelist = { vm.toggleWhitelist(entry.packageName) }
                        )
                    }
                }

                // ---- about ----
                item { Spacer(Modifier.height(16.dp)) }
                item { SectionHeader(stringResource(R.string.section_about)) }
                item {
                    AboutGroup(
                        versionName = versionName,
                        onPrivacyPolicy = {
                            if (AppLinks.isPrivacyPolicyConfigured) {
                                try {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(AppLinks.PRIVACY_POLICY_URL))
                                            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                    )
                                } catch (_: Exception) {
                                }
                            } else {
                                android.widget.Toast.makeText(
                                    context,
                                    R.string.privacy_policy_not_set,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    )
                }
                item { Spacer(Modifier.height(32.dp)) }
            }

            // ---- live run progress overlay (determinate, calm) ----
            progress?.let { p ->
                RunProgressOverlay(
                    progress = p,
                    title = stringResource(R.string.progress_title_stopping),
                    onCancel = vm::cancelRun
                )
            }
        }
    }
}

private enum class AppFilter { ALL, RUNNING }

/** Quiet uppercase section header above a grouped section. */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, bottom = 4.dp)
    )
}

/** Grouped inset container: raised surface, 16dp corners, no shadow. */
@Composable
private fun GroupSurface(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column { content() }
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

/**
 * Prominent accessibility disclosure shown before opening system Settings.
 * Plain language, explicit agreement — Play policy requirement.
 */
@Composable
private fun AccessibilityDisclosureDialog(
    onAgree: () -> Unit,
    onNotNow: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onNotNow,
        title = {
            Text(
                stringResource(R.string.a11y_disclosure_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    stringResource(R.string.a11y_disclosure_intro),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.a11y_disclosure_does_title),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    stringResource(R.string.a11y_disclosure_does),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.a11y_disclosure_never_title),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    stringResource(R.string.a11y_disclosure_never),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.a11y_disclosure_control),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = onAgree) {
                Text(stringResource(R.string.a11y_disclosure_agree))
            }
        },
        dismissButton = {
            TextButton(onClick = onNotNow) {
                Text(stringResource(R.string.a11y_disclosure_not_now))
            }
        }
    )
}

/**
 * Full-screen overlay shown during a run: determinate progress, the app
 * currently being processed, and a cancel button.
 */
@Composable
private fun RunProgressOverlay(
    progress: RunProgress.State,
    title: String,
    onCancel: () -> Unit
) {
    val total = progress.total.coerceAtLeast(1)
    val done = progress.done.coerceIn(0, total)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f)),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 32.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.progress_apps_done, done, total),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    progress.currentLabel ?: "",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { done.toFloat() / total.toFloat() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                )
                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        stringResource(R.string.cancel_run),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun RamCard(ram: com.stopapps.app.data.RamInfo?) {
    GroupSurface {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painterResource(R.drawable.ic_memory),
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.ram_title),
                    style = MaterialTheme.typography.titleMedium
                )
                if (ram == null) {
                    Text(
                        stringResource(R.string.ram_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        stringResource(
                            R.string.ram_stats,
                            formatBytes(ram.usedBytes),
                            formatBytes(ram.totalBytes),
                            ram.usedPercent,
                            formatBytes(ram.availBytes)
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { ram.usedPercent / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupCard(
    hasUsage: Boolean,
    a11y: Boolean,
    onGrantUsage: () -> Unit,
    onOpenA11y: () -> Unit
) {
    GroupSurface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.setup_title),
                style = MaterialTheme.typography.titleMedium
            )
            SetupRow(
                done = hasUsage,
                text = stringResource(R.string.setup_usage),
                actionText = stringResource(R.string.grant),
                onAction = onGrantUsage
            )
            SetupRow(
                done = a11y,
                text = stringResource(R.string.setup_a11y),
                actionText = stringResource(R.string.open_settings),
                onAction = onOpenA11y
            )
        }
    }
}

@Composable
private fun SetupRow(done: Boolean, text: String, actionText: String, onAction: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.heightIn(min = 48.dp)
    ) {
        Icon(
            if (done) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = stringResource(
                if (done) R.string.setup_done else R.string.setup_needed
            ),
            tint = if (done) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.width(12.dp))
        Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (!done) {
            TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(actionText)
            }
        }
    }
}

/** Grouped settings rows: whole row toggles, switch shows state. */
@Composable
private fun SettingsGroup(
    running: Boolean,
    turbo: Boolean,
    includeSystemApps: Boolean,
    onTurboChange: (Boolean) -> Unit,
    onIncludeSystemAppsChange: (Boolean) -> Unit
) {
    GroupSurface {
        SettingToggleRow(
            title = stringResource(R.string.turbo_title),
            description = stringResource(R.string.turbo_desc),
            checked = turbo,
            enabled = !running,
            onCheckedChange = onTurboChange
        )
        GroupDivider()
        SettingToggleRow(
            title = stringResource(R.string.include_system_apps_title),
            description = stringResource(R.string.include_system_apps_desc),
            checked = includeSystemApps,
            enabled = !running,
            onCheckedChange = onIncludeSystemAppsChange
        )
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun RunButton(
    running: Boolean,
    selectedCount: Int,
    canRun: Boolean,
    onStop: () -> Unit,
    onCancel: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (running) {
            Button(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                )
            ) {
                Icon(painterResource(R.drawable.ic_stop), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.cancel_run))
            }
        } else {
            Button(
                onClick = onStop,
                enabled = canRun,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (selectedCount > 0)
                        stringResource(R.string.stop_n_apps, selectedCount)
                    else
                        stringResource(R.string.stop_apps)
                )
            }
            if (selectedCount == 0) {
                Text(
                    stringResource(R.string.select_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp)
                )
            }
        }
    }
}

@Composable
private fun AboutGroup(versionName: String, onPrivacyPolicy: () -> Unit) {
    GroupSurface {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable(onClick = onPrivacyPolicy)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                stringResource(R.string.privacy_policy),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        GroupDivider()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                stringResource(R.string.version),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Text(
                versionName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ResultCard(summary: RunSummary, onDismiss: () -> Unit) {
    GroupSurface {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (summary.stopped == 1) "1 app stopped"
                        else "${summary.stopped} apps stopped",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        "in ${summary.durationMs / 1000}s" +
                            if (summary.turbo) " • Turbo mode" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.result_dismiss),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ResultStat("${summary.stopped}", stringResource(R.string.result_stopped))
                ResultStat(
                    "≈${formatBytes(summary.ramFreedBytes)}",
                    stringResource(R.string.result_ram_change)
                )
                ResultStat("${summary.durationMs / 1000}s", stringResource(R.string.result_time))
            }
            if (summary.failed > 0 || summary.skipped > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${summary.failed} failed • ${summary.skipped} skipped",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.ram_estimate_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ResultStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1
        )
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LogPanel(
    lines: List<String>,
    expanded: Boolean,
    onToggle: () -> Unit,
    persistentCount: Long,
    onDownload: () -> Unit,
    onShare: () -> Unit
) {
    GroupSurface {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.run_log, lines.size),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        stringResource(R.string.diagnostics_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (persistentCount > 0) {
                        Text(
                            stringResource(R.string.diagnostics_saved, persistentCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Icon(
                    if (expanded) Icons.Filled.KeyboardArrowUp
                    else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onDownload,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.diagnostics_download))
                }
                OutlinedButton(
                    onClick = onShare,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.diagnostics_share))
                }
            }
            Spacer(Modifier.height(12.dp))
            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (line in lines.takeLast(60)) {
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRow(
    entry: AppEntry,
    checked: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onToggle: () -> Unit,
    onWhitelist: () -> Unit
) {
    val shape = RoundedCornerShape(
        topStart = if (isFirst) 16.dp else 0.dp,
        topEnd = if (isFirst) 16.dp else 0.dp,
        bottomStart = if (isLast) 16.dp else 0.dp,
        bottomEnd = if (isLast) 16.dp else 0.dp
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = if (checked) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surface
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .toggleable(
                        value = checked,
                        role = Role.Checkbox,
                        onValueChange = { onToggle() }
                    )
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIcon(drawable = entry.icon)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        entry.label,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        statusText(entry),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (entry.isRunning) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onWhitelist) {
                    Icon(
                        Icons.Filled.Lock,
                        contentDescription = stringResource(R.string.whitelist_action),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Checkbox(checked = checked, onCheckedChange = null)
            }
            if (!isLast) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = 72.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }
        }
    }
}

@Composable
private fun statusText(entry: AppEntry): String {
    val ram = if (entry.ramKb > 0)
        " • " + formatBytes(entry.ramKb * 1024)
    else ""
    val state = if (entry.isRunning)
        stringResource(R.string.status_running)
    else
        stringResource(R.string.status_not_running)
    return state + ram
}

@Composable
private fun AppIcon(drawable: Drawable?) {
    val bitmap = remember(drawable) { drawable?.toBitmap() }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

private fun Drawable.toBitmap(): Bitmap? {
    return try {
        if (this is BitmapDrawable && bitmap != null) return bitmap
        val w = intrinsicWidth.takeIf { it > 0 } ?: 96
        val h = intrinsicHeight.takeIf { it > 0 } ?: 96
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        setBounds(0, 0, w, h)
        draw(canvas)
        bmp
    } catch (_: Exception) {
        null
    }
}
