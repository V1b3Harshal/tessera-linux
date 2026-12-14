// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.Privilege
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The per-app rules that only work while somebody is watching: hiding. The rule is about the app
 * in front, so it is driven by a poll.
 *
 * The service is sticky because it is the only thing that knows a setting is being held down. A
 * process the platform kills for memory leaves the phone lying about itself, and a watch that did
 * not come back would leave it that way until Tessera was opened again.
 */
class LabWatchService : Service() {
    companion object {
        const val ACTION_RESTORE = "com.daryan.tessera.action.LABS_RESTORE"
        const val ACTION_RESUME = "com.daryan.tessera.action.LABS_RESUME"
        private const val CHANNEL = "labs-watch"
        private const val NOTIFICATION_ID = 1454
        private const val POLL_MS = 1_200L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        LabWatch.setRunning(true)
        channel()
        startForeground(NOTIFICATION_ID, notification(null, paused = false))
        scope.launch { watch() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RESTORE -> {
                Lab.setPaused(this, true)
                scope.launch {
                    val su = LabWatch.su(this@LabWatchService)
                    Lab.restoreAll(this@LabWatchService, su)
                    notify(notification(null, paused = true))
                }
            }
            ACTION_RESUME -> {
                Lab.setPaused(this, false)
                notify(notification(null, paused = false))
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        LabWatch.setRunning(false)
        LabWatch.holdingFor = null
        LabWatch.hidingAccessibility = false
        // Leaving a setting hidden with nothing watching is the one outcome this feature must
        // not have.
        runBlocking {
            withTimeoutOrNull(6_000) {
                val su = LabWatch.su(this@LabWatchService)
                Lab.restoreAll(this@LabWatchService, su)
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun watch() {
        var restoredWhilePaused = false
        // The grants are asked for when the watch starts, the same place Shizuku-Next asks: a
        // list that is already on when the phone boots is a list that must be able to read the
        // foreground and write a setting without anybody opening a screen.
        runCatching { LabsGrants.ensure(this, LabWatch.su(this)) }
        while (scope.isActive) {
            val su = LabWatch.su(this)
            if (!Lab.hasRules(this)) {
                stopSelf()
                return
            }
            // With no identity that can write a setting, a watch that keeps running only keeps
            // the phone lying to itself. Everything goes back and it stands down.
            if (!Privilege.status(this, su).available) {
                Lab.restoreAll(this, su)
                stopSelf()
                return
            }

            val foreground = runCatching { Lab.foregroundPackage(this, su) }.getOrNull()

            if (Lab.isPaused(this)) {
                if (!restoredWhilePaused) {
                    LabWatch.holdingFor = null
                    Lab.restoreAll(this, su)
                    notify(notification(null, paused = true))
                    restoredWhilePaused = true
                }
            } else {
                restoredWhilePaused = false
                LabWatch.holdingFor = runCatching { Lab.reconcile(this, su, foreground) }.getOrNull()
                notify(notification(LabWatch.holdingFor, paused = false))
            }

            delay(POLL_MS)
        }
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Labs watch", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
    }

    private fun notification(hidingFor: String?, paused: Boolean) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(com.daryan.tessera.container.R.drawable.ic_stat_terminal)
        .setContentTitle("Labs")
        .setContentText(
            when {
                paused -> "Hiding paused. The lists are kept."
                hidingFor != null -> "Hiding the settings for $hidingFor"
                else -> "Watching for the apps on the lists"
            },
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                // The app's own screen, without this module knowing its class.
                packageManager.getLaunchIntentForPackage(packageName) ?: Intent(),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .addAction(
            0,
            if (paused) "Resume" else "Restore now",
            PendingIntent.getService(
                this,
                1,
                Intent(this, LabWatchService::class.java)
                    .setAction(if (paused) ACTION_RESUME else ACTION_RESTORE),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    private fun notify(notification: android.app.Notification) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }
}

/** What the rest of the app asks of the watch, and the one piece of its state they can read. */
object LabWatch {
    private val running = AtomicBoolean(false)

    /** True while accessibility is hidden for the app in front, so the keep-alive stands down. */
    @Volatile
    var hidingAccessibility: Boolean = false

    /** The app hiding is being held for right now, or null. */
    @Volatile
    var holdingFor: String? = null

    fun isRunning(): Boolean = running.get()

    internal fun setRunning(value: Boolean) {
        running.set(value)
    }

    /** The su this phone has, found the same way the container backends find it. */
    fun su(context: Context): String? = runCatching {
        HostProbe(HostProbe.pathsFor(context)).probe().su
    }.getOrNull()

    /** Starts the watch when there is a rule to run, and stops it when the last one is removed. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, LabWatchService::class.java)
        val su = su(app)
        val work = Lab.hasRules(app)
        if (!work || !Privilege.status(app, su).available) {
            runCatching { app.stopService(intent) }
            return
        }
        runCatching { ContextCompat.startForegroundService(app, intent) }
    }
}
