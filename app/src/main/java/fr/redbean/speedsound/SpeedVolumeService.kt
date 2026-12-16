package fr.redbean.speedsound

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Foreground service that adjusts the media volume according to GPS speed.
 *
 * It owns an [AutoControlState] that decides when control should be running:
 *  - manually (the "Automatic control" switch), and/or
 *  - automatically, while the chosen Bluetooth headset is connected ("armed").
 *
 * The service stays alive while it is armed or forced on. GPS is only requested while
 * control is active. All callbacks run on the main thread.
 */
class SpeedVolumeService : Service() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var audioManager: AudioManager
    private lateinit var settings: SettingsRepository
    private lateinit var state: AutoControlState
    private val volumeMapper = VolumeMapper()
    // Tracks current volume fraction for smooth ramping (-1 = not yet initialised)
    private var currentVolumeFraction = -1f

    private val handler = Handler(Looper.getMainLooper())
    private var gpsRunning = false
    private var watchingBluetooth = false
    private var alive = false

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        alive = true
        settings = SettingsRepository(this)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                // Use speed=0 when GPS has no speed (e.g. fresh fix) → applies min volume
                val speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
                applyVolume(speedKmh)
                broadcastStatus(speedKmh)
            }
        }

        // The persisted manual switch means "forced on"; armed state comes from settings
        state = AutoControlState(forcedOn = settings.isEnabled)
        rearm()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Full stop. The armed preference is kept; it is restored when the app is next opened.
                settings.isEnabled = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MANUAL_ON  -> state.onManualSwitch(true)
            ACTION_MANUAL_OFF -> state.onManualSwitch(false)
            ACTION_REARM      -> rearm()
            else -> Unit // null intent (system restart of a forced-on service): state is set from settings
        }

        val notification = buildNotification(statusText())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        applyState()

        // Only a forced-on session is restarted by the system; an armed-only service would be
        // restarted from the background, so the user re-arms by opening the app instead.
        return if (state.forcedOn) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        alive = false
        handler.removeCallbacksAndMessages(null)
        stopWatchingBluetooth()
        fusedLocationClient.removeLocationUpdates(locationCallback)
        gpsRunning = false
        volumeMapper.reset()
        currentVolumeFraction = -1f
        status = null
        headsetConnected = false
        sendBroadcast(Intent(ACTION_MODE_UPDATE).setPackage(packageName))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ── State → behaviour ─────────────────────────────────────────────────────

    /** Make GPS, notification and UI match [state]; stop the service when it has nothing to do. */
    private fun applyState() {
        if (state.status == AutoControlState.Status.IDLE) {
            stopSelf()
            return
        }
        if (state.active && !gpsRunning) startGps()
        else if (!state.active && gpsRunning) stopGps()
        publishStatus()
    }

    private fun publishStatus() {
        status = state.status
        headsetConnected = state.headsetConnected
        notificationManager.notify(NOTIFICATION_ID, buildNotification(statusText()))
        sendBroadcast(Intent(ACTION_MODE_UPDATE).setPackage(packageName))
    }

    private fun statusText(): String = when (state.status) {
        AutoControlState.Status.WAITING ->
            getString(R.string.notif_waiting, settings.headsetName ?: settings.headsetAddress ?: "")
        AutoControlState.Status.PAUSED -> getString(R.string.notif_paused)
        // ACTIVE: replaced by speed/volume text on the first GPS fix
        else -> getString(R.string.notif_starting)
    }

    // ── Location ──────────────────────────────────────────────────────────────

    private fun buildLocationRequest(): LocationRequest =
        LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS)
            .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS / 2)
            .build()

    private fun startGps() {
        try {
            fusedLocationClient.requestLocationUpdates(buildLocationRequest(), locationCallback, Looper.getMainLooper())
            gpsRunning = true
        } catch (e: SecurityException) {
            // Permission was revoked while service was running → stop gracefully
            settings.isEnabled = false
            stopSelf()
        }
    }

    private fun stopGps() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        gpsRunning = false
        // Re-initialise the ramp from the real device volume next time
        volumeMapper.reset()
        currentVolumeFraction = -1f
    }

    // ── Bluetooth headset watching ────────────────────────────────────────────

    /**
     * (Re)apply the armed preference and the chosen headset from settings. Forgets any previous
     * headset state, so it is also used when the chosen headset changes.
     */
    private fun rearm() {
        handler.removeCallbacks(disconnectRunnable)
        stopWatchingBluetooth()
        val address = settings.headsetAddress
        val wantArmed = settings.autoArmed && address != null && hasBluetoothPermission()
        state.setArmed(false) // forget previous headset state
        state.setArmed(wantArmed)
        if (wantArmed) {
            startWatchingBluetooth()
            queryAlreadyConnected(address!!)
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val s = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    // Bluetooth switched off: treat the headset as gone (after the grace period)
                    if (s == BluetoothAdapter.STATE_TURNING_OFF || s == BluetoothAdapter.STATE_OFF) {
                        onHeadsetLinkLost()
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                    ) ?: return
                    val chosen = settings.headsetAddress ?: return
                    if (!device.address.equals(chosen, ignoreCase = true)) return
                    if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) onHeadsetLinkUp()
                    else onHeadsetLinkLost()
                }
            }
        }
    }

    private fun startWatchingBluetooth() {
        if (watchingBluetooth) return
        // System-only broadcasts: no export flag is specified for these
        registerReceiver(
            bluetoothReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
        )
        watchingBluetooth = true
    }

    private fun stopWatchingBluetooth() {
        if (!watchingBluetooth) return
        unregisterReceiver(bluetoothReceiver)
        watchingBluetooth = false
    }

    private fun onHeadsetLinkUp() {
        handler.removeCallbacks(disconnectRunnable)
        state.onHeadsetConnected()
        applyState()
    }

    /** Wait for the grace period before treating the headset as disconnected. */
    private fun onHeadsetLinkLost() {
        handler.removeCallbacks(disconnectRunnable)
        handler.postDelayed(disconnectRunnable, BT_DISCONNECT_GRACE_MS)
    }

    private val disconnectRunnable = Runnable {
        state.onHeadsetDisconnected()
        applyState()
    }

    /**
     * The connect/disconnect events only fire on changes, so ask the A2DP and headset profiles
     * whether the chosen headset is already connected right now.
     */
    private fun queryAlreadyConnected(address: String) {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return
        for (profile in intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            try {
                adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                        try {
                            val stillRelevant = alive && state.armed &&
                                address.equals(settings.headsetAddress, ignoreCase = true)
                            if (stillRelevant &&
                                proxy.connectedDevices.any { it.address.equals(address, ignoreCase = true) }) {
                                onHeadsetLinkUp()
                            }
                        } catch (e: SecurityException) {
                            // Bluetooth permission revoked: nothing to do
                        } finally {
                            adapter.closeProfileProxy(profileId, proxy)
                        }
                    }

                    override fun onServiceDisconnected(profileId: Int) {}
                }, profile)
            } catch (e: SecurityException) {
                // Bluetooth permission revoked: nothing to do
            }
        }
    }

    // ── Volume ────────────────────────────────────────────────────────────────

    private fun applyVolume(speedKmh: Float) {
        val maxIndex = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetFraction = volumeMapper.computeVolume(speedKmh, settings)

        // Initialise from actual device volume on the first call so there's no jump
        if (currentVolumeFraction < 0f) {
            currentVolumeFraction =
                if (maxIndex > 0) audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxIndex
                else targetFraction
        }

        // Smooth ramp: rise instantly when accelerating, fade smoothly when slowing down
        currentVolumeFraction = when {
            targetFraction > currentVolumeFraction + MAX_VOLUME_STEP_UP   -> currentVolumeFraction + MAX_VOLUME_STEP_UP
            targetFraction < currentVolumeFraction - MAX_VOLUME_STEP_DOWN -> currentVolumeFraction - MAX_VOLUME_STEP_DOWN
            else -> targetFraction
        }

        val targetIndex = (currentVolumeFraction * maxIndex).toInt().coerceIn(0, maxIndex)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0 /* no UI flash */)
    }

    // ── Broadcast to UI ───────────────────────────────────────────────────────

    private fun broadcastStatus(speedKmh: Float) {
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volPercent = if (maxVol > 0) currentVol * 100 / maxVol else 0

        sendBroadcast(Intent(ACTION_STATUS_UPDATE).apply {
            putExtra(EXTRA_SPEED_KMH, speedKmh)
            putExtra(EXTRA_VOLUME_PERCENT, volPercent)
        })
        updateNotification(speedKmh, volPercent)
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SpeedSound",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_desc) }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        // "Stop": full stop of the service (the armed preference is kept)
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SpeedVolumeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .build()
    }

    private fun updateNotification(speedKmh: Float, volPercent: Int) {
        val text = getString(R.string.notif_status, speedKmh, volPercent)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private val notificationManager: NotificationManager
        get() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        const val ACTION_STATUS_UPDATE = "com.speedsound.STATUS_UPDATE"
        const val EXTRA_SPEED_KMH = "speed_kmh"
        const val EXTRA_VOLUME_PERCENT = "volume_percent"

        // Broadcast to the UI: the service state changed (read [status] / [headsetConnected])
        const val ACTION_MODE_UPDATE = "fr.redbean.speedsound.MODE_UPDATE"

        // Commands sent to the service by the UI
        const val ACTION_MANUAL_ON  = "fr.redbean.speedsound.MANUAL_ON"
        const val ACTION_MANUAL_OFF = "fr.redbean.speedsound.MANUAL_OFF"
        const val ACTION_REARM      = "fr.redbean.speedsound.REARM"
        const val ACTION_STOP       = "fr.redbean.speedsound.STOP"

        /** Current state while the service is running; null when it is not running. */
        @Volatile
        var status: AutoControlState.Status? = null
            private set

        /** Whether the chosen headset is currently considered connected (valid while running). */
        @Volatile
        var headsetConnected = false
            private set

        private const val CHANNEL_ID = "speedsound_channel"
        private const val NOTIFICATION_ID = 1
        private const val LOCATION_INTERVAL_MS = 500L
        // Wait this long after the headset disconnects before treating it as gone
        private const val BT_DISCONNECT_GRACE_MS = 5000L
        // Asymmetric ramp: volume rises quickly when accelerating, fades smoothly when slowing down
        private const val MAX_VOLUME_STEP_UP   = 1.00f  // no cap → instant increase
        private const val MAX_VOLUME_STEP_DOWN = 0.04f  // ~4% per 500ms → ~12s to fade full range
    }
}
