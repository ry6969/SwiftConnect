package com.swiftconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.swiftconnect.comm.PendingPairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps SwiftConnect reachable (BLE server + responders) while the app is closed. */
class SwiftConnectService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var core: AppContainer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        core = AppContainer.get(this)
        createChannels()

        try {
            startForeground(
                ONGOING_ID,
                ongoingNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            Log.i(TAG, "could not start foreground service: $e")
            stopSelf()
            return
        }

        core.startListening()

        // Start/stop the BLE server as Bluetooth is switched on/off.
        scope.launch {
            core.bt.bluetoothOn.collect { on ->
                if (on) core.startListening() else core.ble.stopServer()
            }
        }
        // A phone is trying to add this one: surface the code even if the app is closed.
        scope.launch {
            core.pairingResponder.pending.collect { showPairing(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        core.ble.stopServer()
        super.onDestroy()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(ONGOING_CHANNEL, "Listening for handoffs", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(PAIRING_CHANNEL, "Pairing requests", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE
    )

    @Suppress("DEPRECATION")
    private fun ongoingNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, SwiftConnectService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, ONGOING_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("SwiftConnect is ready")
            .setContentText("Listening for earbud handoffs from your other devices")
            .setContentIntent(openAppIntent())
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun showPairing(p: PendingPairing?) {
        val nm = getSystemService(NotificationManager::class.java)
        if (p == null || AppVisibility.inForeground) {
            nm.cancel(PAIRING_ID)
            return
        }
        val code = p.code.chunked(3).joinToString(" ")
        nm.notify(
            PAIRING_ID,
            Notification.Builder(this, PAIRING_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("${p.peerName} wants to add this phone")
                .setContentText("Type $code on ${p.peerName} within 10 seconds")
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setTimeoutAfter(10_000)
                .build()
        )
    }

    private companion object {
        const val TAG = "SwiftConnect"
        const val ACTION_STOP = "com.swiftconnect.STOP"
        const val ONGOING_CHANNEL = "swiftconnect_service"
        const val PAIRING_CHANNEL = "swiftconnect_pairing"
        const val ONGOING_ID = 1
        const val PAIRING_ID = 2
    }
}