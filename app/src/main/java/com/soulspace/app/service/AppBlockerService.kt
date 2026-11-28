package com.soulspace.app.service

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.soulspace.app.data.local.SoulSpaceDatabase
import com.soulspace.app.data.preferences.UserPreferencesRepository
import com.soulspace.app.util.PaymentApps
import com.soulspace.app.util.PermissionManager
import com.soulspace.app.util.ScheduleRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Detects the foreground app through Usage Access and shows the lockout screen.
 * Replaces the old accessibility service, so payment apps no longer warn that
 * "an app is seeing your screen".
 */
class AppBlockerService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollJob: Job? = null
    private lateinit var database: SoulSpaceDatabase
    private lateinit var preferencesRepo: UserPreferencesRepository

    private var lastForeground: String? = null
    private var lastEventTime = 0L

    companion object {
        private const val CHANNEL_ID = "soulspace_blocker_service"
        private const val NOTIFICATION_ID = 4201
        private const val POLL_MS = 500L

        var temporaryAllowedPackage: String? = null
        var temporaryAllowedUntil: Long = 0L

        fun start(context: Context) {
            if (!PermissionManager.isUsageStatsPermissionGranted(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, AppBlockerService::class.java))
            } catch (_: Exception) {
                // Started from the background on a phone that forbids it; retried when the app opens.
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        database = SoulSpaceDatabase.getDatabase(applicationContext)
        preferencesRepo = UserPreferencesRepository(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground(buildNotification())
        if (pollJob == null) {
            lastEventTime = System.currentTimeMillis()
            pollJob = serviceScope.launch {
                while (isActive) {
                    pollForegroundApp()
                    delay(POLL_MS)
                }
            }
        }
        return START_STICKY
    }

    private suspend fun pollForegroundApp() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val now = System.currentTimeMillis()
        val events = try {
            usm.queryEvents(lastEventTime, now)
        } catch (_: Exception) {
            return
        }
        val event = UsageEvents.Event()
        var opened: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            ) {
                opened = event.packageName
            }
        }
        lastEventTime = now
        val packageName = opened ?: return
        if (packageName == lastForeground) return
        lastForeground = packageName
        handleAppOpened(packageName)
    }

    private suspend fun handleAppOpened(packageName: String) {
        if (packageName == applicationContext.packageName ||
            PaymentApps.isPaymentApp(packageName) ||
            packageName.contains("systemui") ||
            packageName.contains("launcher") ||
            packageName.contains("dialer") ||
            packageName.contains("emergency")
        ) return

        if (temporaryAllowedPackage == packageName && System.currentTimeMillis() < temporaryAllowedUntil) return

        checkAndEnforceBlock(packageName)
    }

    private suspend fun checkAndEnforceBlock(packageName: String) {
        val blockedApp = database.blockerDao().getBlockedApp(packageName) ?: return
        if (!blockedApp.isBlocked) return

        val userPrefs = preferencesRepo.userPreferencesFlow.first()
        val now = System.currentTimeMillis()
        var shouldBlock = false
        var reason = "Scheduled Focus"
        var remainingSeconds = 0L

        // 1. Temporary block (Focus Pomodoro or Quick Block)
        if (userPrefs.temporaryBlockEndTimeMillis > now) {
            shouldBlock = true
            reason = userPrefs.temporaryBlockLabel.ifEmpty { "Focus Session" }
            remainingSeconds = (userPrefs.temporaryBlockEndTimeMillis - now) / 1000
        }

        // 2. Active recurring schedules. Several can apply at once; show the one that ends last.
        val activeSchedules = database.blockerDao().getActiveSchedules().first()
        val calendar = Calendar.getInstance()
        for (schedule in activeSchedules) {
            if (ScheduleRules.isActiveAt(schedule, calendar)) {
                val secondsLeft = calculateSecondsUntil(schedule.endHour, schedule.endMinute)
                if (!shouldBlock || secondsLeft > remainingSeconds) {
                    shouldBlock = true
                    reason = "${schedule.title} (${schedule.modeName} Mode)"
                    remainingSeconds = secondsLeft
                }
            }
        }

        if (shouldBlock) {
            triggerLockoutScreen(packageName, blockedApp.appName, reason, remainingSeconds)
        }
    }

    private fun calculateSecondsUntil(endH: Int, endM: Int): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, endH)
            set(Calendar.MINUTE, endM)
            set(Calendar.SECOND, 0)
            if (before(now)) add(Calendar.DAY_OF_YEAR, 1)
        }
        return ((target.timeInMillis - now.timeInMillis) / 1000).coerceAtLeast(60L)
    }

    private fun triggerLockoutScreen(packageName: String, appName: String, reason: String, remainingSeconds: Long) {
        val intent = Intent(this, LockoutActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("PACKAGE_NAME", packageName)
            putExtra("APP_NAME", appName)
            putExtra("REASON", reason)
            putExtra("REMAINING_SECONDS", remainingSeconds)
        }
        mainHandler.post {
            // Stop any video or music from the blocked app, then cover it with the lockout screen
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            try {
                startActivity(intent)
            } catch (_: Exception) {
            }
        }
        // Once the lockout is on top, end the blocked app's process so nothing keeps playing
        mainHandler.postDelayed({
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.killBackgroundProcesses(packageName)
        }, 1200)
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "App blocking", NotificationManager.IMPORTANCE_MIN)
            )
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("SOULSPACE is guarding your focus")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun enterForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
