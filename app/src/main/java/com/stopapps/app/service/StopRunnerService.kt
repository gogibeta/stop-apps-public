package com.stopapps.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.stopapps.app.MainActivity
import com.stopapps.app.R
import com.stopapps.app.accessibility.ForceStopEngine
import com.stopapps.app.accessibility.ForceStopEngineHolder
import com.stopapps.app.accessibility.StopAccessService
import com.stopapps.app.data.FileLogger
import com.stopapps.app.data.FileLog
import com.stopapps.app.data.PrefsStore
import com.stopapps.app.ui.formatBytes
import com.stopapps.app.ui.formatRunMarker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that hosts a stop run so the automation survives while
 * the Settings app is in the foreground. Shows live progress in its
 * notification and a summary when done.
 */
class StopRunnerService : Service() {

    companion object {
        const val ACTION_START = "com.stopapps.app.action.START"
        const val ACTION_CANCEL = "com.stopapps.app.action.CANCEL"
        const val EXTRA_PACKAGES = "packages"
        const val EXTRA_TURBO = "turbo"

        private const val CHANNEL_ID = "stop_run"
        private const val NOTIF_ID = 1001

        fun start(context: Context, packages: List<String>, turbo: Boolean) {
            val intent = Intent(context, StopRunnerService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(packages))
                putExtra(EXTRA_TURBO, turbo)
            }
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        fun cancel(context: Context) {
            try {
                context.startService(
                    Intent(context, StopRunnerService::class.java).apply { action = ACTION_CANCEL }
                )
            } catch (_: Exception) {
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: ForceStopEngine? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        FileLogger.log(
            "service", "onStartCommand",
            data = mapOf("action" to (intent?.action ?: "null"))
        )
        when (intent?.action) {
            ACTION_CANCEL -> {
                if (engine?.running == true) {
                    // Let the engine report its partial (cancelled) result:
                    // onFinished persists learned-invalid apps, returns the
                    // user to the app, and stops this service. Stopping
                    // here would cancel that work mid-flight.
                    engine?.cancel()
                    RunProgress.clear()
                } else {
                    RunProgress.clear()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val packages =
                    intent.getStringArrayListExtra(EXTRA_PACKAGES)?.toList() ?: emptyList()
                val turbo = intent.getBooleanExtra(EXTRA_TURBO, false)
                if (packages.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!StopAccessService.isEnabled(this)) {
                    notifySummary(
                        getString(R.string.notif_accessibility_needed_title),
                        getString(R.string.notif_accessibility_needed_text)
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                startAsForeground(getString(R.string.notif_starting))
                beginRun(packages, turbo)
            }
        }
        return START_NOT_STICKY
    }

    private fun beginRun(packages: List<String>, turbo: Boolean) {
        val eng = ForceStopEngineHolder.engine
            ?: ForceStopEngine(applicationContext).also { ForceStopEngineHolder.engine = it }
        engine = eng
        // Set after eng.start() returns; read by onFinished to decide whether
        // a genuine run happened (a refused start must not shrink the
        // running-app detection window).
        var genuineRun = false
        val started = eng.start(packages, turbo, object : ForceStopEngine.Listener {
            override fun onLog(line: String) {
                RunLog.append(line)
            }

            override fun onProgress(done: Int, total: Int, currentPackage: String?) {
                updateProgress(done, total, currentPackage)
            }

            override fun onFinished(result: ForceStopEngine.RunResult) {
                // Run over: drop the progress overlay.
                RunProgress.clear()
                scope.launch {
                    // Persist learning FIRST, before the completion marker:
                    // the UI reloads the list when it sees the marker, and
                    // learned-invalid apps must already be recorded or they
                    // would briefly resurrect in the Running list.
                    // Packages the engine marked invalid (disabled
                    // "Force stop", reference `INVALID_PACK`) stay hidden
                    // from the running list until usage events
                    // rehabilitate them. last_stopped_time anchors that
                    // rehabilitation window. Only for a genuine run; a
                    // cancelled run still persists what it learned.
                    if (genuineRun) {
                        try {
                            val store = PrefsStore(applicationContext)
                            store.setLastStoppedTime(System.currentTimeMillis())
                            store.addMiInvalidPacks(result.invalid)
                        } catch (_: Exception) {
                        }
                    }
                    FileLogger.log(
                        "service", "run finished",
                        data = mapOf(
                            "stopped" to result.stopped.size.toString(),
                            "failed" to result.failed.size.toString(),
                            "skipped" to result.skipped.size.toString(),
                            "invalid" to result.invalid.size.toString(),
                            "cancelled" to result.cancelled.toString(),
                            "ram_freed_mb" to (result.ramFreedBytes / 1_048_576L).toString(),
                            "duration_s" to (result.durationMs / 1000L).toString()
                        )
                    )
                    if (!result.cancelled) {
                        val text = getString(
                            R.string.notif_done_text,
                            result.stopped.size,
                            result.failed.size,
                            result.skipped.size,
                            formatBytes(result.ramFreedBytes)
                        )
                        notifySummary(getString(R.string.notif_done_title), text)
                        // Machine-readable completion marker for the UI card
                        // and logcat-based testing. Appended only after
                        // persistence above, and never for a cancelled run
                        // (no success card for a run the user stopped).
                        RunLog.append(
                            "[dbg] " + formatRunMarker(
                                result.stopped.size,
                                result.failed.size,
                                result.skipped.size,
                                result.ramFreedBytes,
                                result.durationMs,
                                turbo
                            )
                        )
                    }
                    // Return the user to the app. After the last OK click we are
                    // sitting on the last App info screen, so without this
                    // the user is left staring at Settings with no success
                    // message. BACK closes the App info screen (it was
                    // opened NO_HISTORY) and reveals our MainActivity; the
                    // explicit launch is a fallback.
                    // Runs in NonCancellable: the service scope can be
                    // cancelled under us (e.g. the system destroying the
                    // service right as the run ends), which used to abort
                    // the return with a JobCancellationException and leave
                    // the user stuck on the Settings screen.
                    try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            kotlinx.coroutines.delay(800) // let the last OK click land
                            val svc = StopAccessService.instance
                            if (svc != null) {
                                svc.pressBack()
                                kotlinx.coroutines.delay(600)
                            }
                            try {
                                val home = Intent(applicationContext, MainActivity::class.java)
                                    .setFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    )
                                startActivity(home)
                                FileLogger.log("service", "returned to MainActivity after run")
                            } catch (e: Exception) {
                                FileLogger.logException("service", "return to MainActivity", e)
                            }
                        }
                    } catch (e: Exception) {
                        FileLogger.logException("service", "return-to-app", e)
                    }
                    // Keep the summary visible briefly, then stop.
                    try {
                        kotlinx.coroutines.delay(4000)
                    } catch (_: Exception) {
                    }
                    engine = null
                    stopSelf()
                }
            }
        })
        genuineRun = started
    }

    private fun startAsForeground(text: String) {
        val notification = buildNotification(text, null, 0, 0)
        try {
            // FOREGROUND_SERVICE_TYPE_SPECIAL_USE exists only on API 34+;
            // passing its (unknown) type bit on older releases is undefined
            // behavior, so use the untyped overload there.
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            // As a last resort keep the service running without foreground
            // state; the run itself does not depend on it.
        }
    }

    private fun updateProgress(done: Int, total: Int, currentPackage: String?) {
        val label = currentPackage?.let { pkg ->
            try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                pkg
            }
        }
        // Mirror to the UI overlay.
        RunProgress.update(done, total, label)
        val text = if (label != null) {
            getString(R.string.notif_progress_text, done + 1, total, label)
        } else {
            getString(R.string.notif_finishing)
        }
        notifyProgress(buildNotification(text, label, done, total))
    }

    private fun buildNotification(
        text: String,
        label: String?,
        done: Int,
        total: Int
    ): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, StopRunnerService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                R.drawable.ic_notification,
                getString(R.string.cancel),
                cancelIntent
            )
        if (total > 0) builder.setProgress(total, done.coerceIn(0, total), false)
        return builder.build()
    }

    private fun notifyProgress(notification: Notification) {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun notifySummary(title: String, text: String) {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = getString(R.string.notif_channel_desc)
                    }
                )
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        try {
            engine?.cancel()
        } catch (_: Exception) {
        }
        RunProgress.clear()
        scope.cancel()
        super.onDestroy()
    }
}

/** In-memory ring buffer of the current/last run's log lines for the UI. */
object RunLog {
    private const val MAX = 400
    private val lock = Any()
    private val lines = ArrayDeque<String>()

    @Volatile
    var version: Long = 0
        private set

    fun append(line: String) {
        // Mirror every run-log line (including [dbg] engine diagnostics) to
        // logcat so `adb logcat` captures the full automation trace.
        try {
            Log.d("StopApps", line)
        } catch (_: Exception) {
        }
        // …and to the persistent log.json so the whole history survives
        // app restarts and can be downloaded from the app.
        try {
            FileLogger.log("run", line)
        } catch (_: Exception) {
        }
        // …and to the diag runlog-*.txt in the app's external files dir so
        // the user can pull the full trace off the phone without adb.
        try {
            FileLog.append(line)
        } catch (_: Exception) {
        }
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
            version++
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            version++
        }
    }
}
