package com.github.kusl.meshnotes.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.github.kusl.meshnotes.MainActivity
import com.github.kusl.meshnotes.MeshNotesApp
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the mesh running while the app is in the background (Settings → Foreground relay).
 * It does no work itself: the mesh lives in the application. A `connectedDevice` foreground
 * service with an ongoing notification and a Stop button; started only while the app is on
 * screen, because Android refuses foreground-service starts from the background.
 */
class RelayService : Service() {
    private val log = Logger("RelayService")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container get() = (application as MeshNotesApp).container

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification(container.mesh.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification(container.mesh.state.value))
            }
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException, or a SecurityException for the service type.
            log.w(e) { "The relay couldn't enter the foreground; sharing continues while the app is open" }
            stopSelf()
            return
        }
        container.mesh.setServiceRunning(true)
        log.i { "Foreground relay on" }
        scope.launch {
            container.mesh.state.map { Triple(it.running, it.peers.size, it.received + it.sent) }.distinctUntilChanged().collect {
                notify(this@RelayService, notification(container.mesh.state.value))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == actionStop(this)) {
            log.i { "Stop pressed in the notification" }
            container.settings.edit { it.copy(foregroundRelay = false) }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        container.mesh.setServiceRunning(false)
        scope.cancel()
        log.i { "Foreground relay off" }
        super.onDestroy()
    }

    private fun notification(state: MeshState): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_hub)
        .setContentTitle(if (state.running) "Mesh Notes is relaying" else "Mesh Notes relay is waiting")
        .setContentText(
            when {
                state.blockedReason != null -> state.blockedReason
                !state.running -> "Sharing is paused"
                else -> "${state.peers.size} ${if (state.peers.size == 1) "peer" else "peers"} nearby · ${state.received} received · ${state.sent} sent"
            },
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .addAction(
            R.drawable.ic_stop,
            "Stop",
            PendingIntent.getService(
                this,
                1,
                Intent(this, RelayService::class.java).setAction(actionStop(this)),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    companion object {
        private const val CHANNEL = "relay"
        private const val NOTIFICATION_ID = 1

        /** Derived from the application ID, so debug and release builds never act on each other. */
        private fun actionStop(context: Context) = "${context.packageName}.action.STOP_RELAY"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, RelayService::class.java))
            } catch (e: Exception) {
                Logger("RelayService").w(e) { "Could not start the foreground relay" }
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RelayService::class.java))
        }

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Foreground relay", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Mesh Notes keeps relaying notes in the background"
                    setShowBadge(false)
                },
            )
        }

        @SuppressLint("MissingPermission") // Checked on the first line.
        private fun notify(context: Context, notification: Notification) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            try {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            } catch (e: SecurityException) {
                Logger("RelayService").w(e) { "Notification refused" }
            }
        }
    }
}
