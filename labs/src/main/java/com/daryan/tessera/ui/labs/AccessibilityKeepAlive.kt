// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * What the accessibility keep-alive remembers: whether it is armed, and which services were
 * locked. The ids are the colon-separated flattened components the system itself uses, so a
 * pinned entry can be compared with an enabled one directly.
 */
object AccessibilityKeepAlive {
    private const val FILE = "accessibility_keep_alive"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PINNED = "pinned"
    private const val KEY_AUTO_BOOT = "auto_boot"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Whether the keep-alive comes back by itself after a reboot. On until somebody says no. */
    fun isAutoBoot(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_BOOT, true)

    fun setAutoBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_BOOT, enabled).apply()
    }

    fun pinned(context: Context): Set<String> =
        prefs(context).getString(KEY_PINNED, null)
            ?.split(':')?.filter { it.isNotBlank() }?.toSet().orEmpty()

    fun isPinned(context: Context, id: String): Boolean = id in pinned(context)

    fun pin(context: Context, id: String) = write(context, pinned(context) + id)

    fun unpin(context: Context, id: String) = write(context, pinned(context) - id)

    /** Locks every service that is on now, which is what the single switch promises. */
    fun pinAll(context: Context, ids: Set<String>) = write(context, ids)

    fun clearPinned(context: Context) = write(context, emptySet())

    private fun write(context: Context, ids: Set<String>) {
        prefs(context).edit().putString(KEY_PINNED, ids.joinToString(":")).apply()
    }

    /** Starts the daemon when there is something to keep on, and stops it when there is not. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, AccessibilityKeepAliveService::class.java)
        if (!isEnabled(app) || pinned(app).isEmpty()) {
            runCatching { app.stopService(intent) }
            return
        }
        runCatching { ContextCompat.startForegroundService(app, intent) }
    }
}

/**
 * Keeps pinned accessibility services switched on.
 *
 * Android, and battery savers in particular, can drop a service out of the enabled list without
 * asking. A service that was locked is put back the next time anything looks. Three triggers
 * rather than a poll alone: the content observer catches a change as it happens, the screen-on
 * broadcast catches the moment a service is most likely to have been killed in the background,
 * and the minute heartbeat catches changes that produce neither.
 */
class AccessibilityKeepAliveService : Service() {
    companion object {
        private const val CHANNEL = "accessibility-keep-alive"
        private const val NOTIFICATION_ID = 1453
        private const val CHECK_MS = 60_000L
        private const val MIN_GAP_MS = 3_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var heartbeat: Job? = null
    private var observer: ContentObserver? = null
    private var lastCheck = 0L

    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_USER_PRESENT) {
                schedule(1_500L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        channel()
        startForeground(NOTIFICATION_ID, notification())

        observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                schedule(500L)
            }
        }
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false,
            observer!!,
        )

        ContextCompat.registerReceiver(
            this,
            screenOn,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        schedule(0L)
        heartbeat = scope.launch {
            while (isActive) {
                delay(CHECK_MS)
                check()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (heartbeat?.isActive != true) {
            heartbeat = scope.launch {
                while (isActive) {
                    delay(CHECK_MS)
                    check()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        observer = null
        runCatching { unregisterReceiver(screenOn) }
        heartbeat?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun schedule(delayMs: Long) {
        scope.launch {
            if (delayMs > 0) delay(delayMs)
            check()
        }
    }

    private fun check() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheck < MIN_GAP_MS) return
        lastCheck = now

        if (!AccessibilityKeepAlive.isEnabled(this) || AccessibilityKeepAlive.pinned(this).isEmpty()) {
            stopSelf()
            return
        }

        // Hiding accessibility for a listed app empties this list on purpose. Putting pinned
        // services straight back would be the keep-alive undoing that hide, which the watch then
        // repeats a second later - a fight that leaves the master switch wherever the last write
        // landed. Only a running watch can be holding the list down.
        if (LabWatch.isRunning() && LabWatch.hidingAccessibility) return

        val current = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty().split(':').filter { it.isNotBlank() }.toSet()
        val missing = AccessibilityKeepAlive.pinned(this) - current
        if (missing.isEmpty()) return

        val next = (current + missing).joinToString(":")
        val script = "settings put secure enabled_accessibility_services ${Lab.quote(next)}; " +
            "settings put secure accessibility_enabled 1"
        scope.launch { Lab.exec(this@AccessibilityKeepAliveService, LabWatch.su(this@AccessibilityKeepAliveService), script) }
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Accessibility keep-alive", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(com.daryan.tessera.container.R.drawable.ic_stat_terminal)
        .setContentTitle("Accessibility")
        .setContentText("Keeping pinned services switched on")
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
        .build()
}

/** Brings the Labs watch and the accessibility keep-alive back after a reboot. */
class LabsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        LabWatch.refresh(context)
        if (AccessibilityKeepAlive.isAutoBoot(context)) AccessibilityKeepAlive.refresh(context)
    }
}
