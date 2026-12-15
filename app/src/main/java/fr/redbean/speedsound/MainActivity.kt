package fr.redbean.speedsound

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import fr.redbean.speedsound.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: SettingsRepository

    // Guard flag to prevent re-entrant slider updates when loading settings programmatically
    private var updatingSliders = false

    // True while the "arm" permission dialog is showing, so onResume does not launch it twice
    private var armRequestPending = false

    // ── BroadcastReceivers (updates from the service) ─────────────────────────

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val speed = intent.getFloatExtra(SpeedVolumeService.EXTRA_SPEED_KMH, 0f)
            val vol = intent.getIntExtra(SpeedVolumeService.EXTRA_VOLUME_PERCENT, 0)
            binding.tvSpeed.text = "%.1f".format(speed)
            binding.tvVolume.text = vol.toString()
        }
    }

    // The service state changed (active / waiting / paused / stopped)
    private val modeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshModeUi()
        }
    }

    // ── Permission launchers ──────────────────────────────────────────────────

    // Manual switch: location (+ notifications on 13+)
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val locationGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
                || permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (locationGranted) {
            startSpeedService()
        } else {
            // Location denied: revert toggle (notification denial is non-blocking)
            settings.isEnabled = false
            refreshModeUi()
        }
    }

    // "Start with headset": location + Bluetooth (+ notifications on 13+)
    private val armPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        armRequestPending = false
        // Re-check actual grants rather than trusting the result map
        val locationOk = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                || hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (locationOk && hasBluetoothPermission()) {
            sendServiceCommand(SpeedVolumeService.ACTION_REARM)
        } else {
            // Not armed without the permissions it needs
            settings.autoArmed = false
            refreshModeUi()
        }
    }

    // Headset picker: Bluetooth permission only
    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) showHeadsetDialog()
        else Toast.makeText(this, R.string.headset_permission_needed, Toast.LENGTH_LONG).show()
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge: draw behind status bar and navigation bar
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Dark icons on light background + apply insets as padding
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        settings = SettingsRepository(this)
        initDefaultsOnFirstRun()
        // The manual switch mirrors the service: if the service is not running (e.g. it was
        // killed), a stored "on" would be stale
        if (SpeedVolumeService.status == null) settings.isEnabled = false
        loadSettingsIntoUI()
        setupListeners()
        refreshModeUi()
    }

    // ── First-run defaults ────────────────────────────────────────────────────

    private fun initDefaultsOnFirstRun() {
        if (settings.hasBeenInitialized) return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val curPct = if (maxIdx > 0) curIdx * 100 / maxIdx else 60
        // Min volume = current volume - 20%, rounded down to nearest 5%, min 5%
        settings.minVolumePercent = maxOf(5, ((curPct - 20) / 5) * 5)
        settings.hasBeenInitialized = true
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(SpeedVolumeService.ACTION_STATUS_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            modeReceiver,
            IntentFilter(SpeedVolumeService.ACTION_MODE_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshModeUi()

        // Restore the armed preference: if it is set but the service is not running (it was
        // stopped, killed, or the phone restarted), arm again now that the app is visible
        if (settings.autoArmed && settings.headsetAddress != null &&
            SpeedVolumeService.status == null && !armRequestPending) {
            requestPermissionsThenArm()
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(statusReceiver)
        unregisterReceiver(modeReceiver)
    }

    // ── UI setup ──────────────────────────────────────────────────────────────

    private fun loadSettingsIntoUI() {
        updatingSliders = true

        binding.sliderSensitivity.value = settings.sensitivity
        binding.tvSensitivityValue.text = "%.1f×".format(settings.sensitivity)

        binding.sliderMaxSpeed.value = settings.maxSpeedKmh
        binding.tvMaxSpeedValue.text = "${settings.maxSpeedKmh.toInt()} km/h"

        binding.sliderMinVolume.value = settings.minVolumePercent.toFloat()
        binding.tvMinVolumeValue.text = "${settings.minVolumePercent}%"

        binding.sliderMaxVolume.value = settings.maxVolumePercent.toFloat()
        binding.tvMaxVolumeValue.text = "${settings.maxVolumePercent}%"

        updatingSliders = false
    }

    private fun setupListeners() {
        // ── Main toggle (manual: forces control on; off pauses it while the headset is connected) ──
        binding.switchService.setOnCheckedChangeListener { _, checked ->
            if (updatingSliders) return@setOnCheckedChangeListener
            settings.isEnabled = checked
            if (checked) requestPermissionOrStart() else manualOff()
            updateServiceUI(checked)
        }

        // ── Headset picker ────────────────────────────────────────────────────
        binding.btnChooseHeadset.setOnClickListener { chooseHeadset() }

        // ── "Start with headset" toggle ───────────────────────────────────────
        binding.switchArm.setOnCheckedChangeListener { _, checked ->
            if (updatingSliders) return@setOnCheckedChangeListener
            settings.autoArmed = checked
            if (checked) {
                requestPermissionsThenArm()
            } else {
                // Tell a running service to disarm (it stops itself if nothing else needs it)
                if (SpeedVolumeService.status != null) sendServiceCommand(SpeedVolumeService.ACTION_REARM)
                refreshModeUi()
            }
        }

        // ── Sensitivity slider ────────────────────────────────────────────────
        binding.sliderSensitivity.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || updatingSliders) return@addOnChangeListener
            settings.sensitivity = value
            binding.tvSensitivityValue.text = "%.1f×".format(value)
        }

        // ── Max speed slider ──────────────────────────────────────────────────
        binding.sliderMaxSpeed.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || updatingSliders) return@addOnChangeListener
            settings.maxSpeedKmh = value
            binding.tvMaxSpeedValue.text = "${value.toInt()} km/h"
        }

        // ── Min volume slider (must stay below max volume) ────────────────────
        binding.sliderMinVolume.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || updatingSliders) return@addOnChangeListener
            val intVal = value.toInt()
            if (intVal >= settings.maxVolumePercent) {
                // Clamp: push back to 5% below current max
                val adjusted = (settings.maxVolumePercent - 5).coerceAtLeast(0)
                updatingSliders = true
                binding.sliderMinVolume.value = adjusted.toFloat()
                updatingSliders = false
                settings.minVolumePercent = adjusted
                binding.tvMinVolumeValue.text = "$adjusted%"
            } else {
                settings.minVolumePercent = intVal
                binding.tvMinVolumeValue.text = "$intVal%"
            }
        }

        // ── Max volume slider (must stay above min volume) ────────────────────
        binding.sliderMaxVolume.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || updatingSliders) return@addOnChangeListener
            val intVal = value.toInt()
            if (intVal <= settings.minVolumePercent) {
                // Clamp: push back to 5% above current min
                val adjusted = (settings.minVolumePercent + 5).coerceAtMost(100)
                updatingSliders = true
                binding.sliderMaxVolume.value = adjusted.toFloat()
                updatingSliders = false
                settings.maxVolumePercent = adjusted
                binding.tvMaxVolumeValue.text = "$adjusted%"
            } else {
                settings.maxVolumePercent = intVal
                binding.tvMaxVolumeValue.text = "$intVal%"
            }
        }
    }

    private fun updateServiceUI(active: Boolean) {
        binding.tvServiceStatus.text =
            getString(if (active) R.string.status_active else R.string.status_inactive)
        binding.cardStats.visibility = if (active) View.VISIBLE else View.GONE
        if (!active) {
            binding.tvSpeed.text = "0"
            binding.tvVolume.text = "—"
        }
    }

    /** Bring every control in line with the service's actual state and the stored settings. */
    private fun refreshModeUi() {
        val status = SpeedVolumeService.status
        val active = status == AutoControlState.Status.ACTIVE
        val hasHeadset = settings.headsetAddress != null
        val armed = settings.autoArmed && hasHeadset

        updatingSliders = true
        // The main switch shows whether control is running, however it was started
        binding.switchService.isChecked = active
        binding.switchArm.isEnabled = hasHeadset
        binding.switchArm.isChecked = armed
        updatingSliders = false

        updateServiceUI(active)
        binding.tvHeadsetName.text = headsetDisplayText()
        binding.tvArmStatus.text = getString(
            when {
                !hasHeadset -> R.string.arm_status_no_headset
                !armed -> R.string.arm_status_not_armed
                status == null || status == AutoControlState.Status.IDLE -> R.string.arm_status_not_running
                status == AutoControlState.Status.WAITING -> R.string.arm_status_waiting
                status == AutoControlState.Status.PAUSED -> R.string.arm_status_paused
                SpeedVolumeService.headsetConnected -> R.string.arm_status_connected
                else -> R.string.arm_status_manual
            }
        )
    }

    // ── Headset picker ────────────────────────────────────────────────────────

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** BLUETOOTH_CONNECT is a runtime permission from Android 12 (API 31). */
    private fun hasBluetoothPermission() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)

    private fun headsetDisplayText(): String {
        val address = settings.headsetAddress ?: return getString(R.string.headset_none)
        val name = settings.headsetName ?: address
        if (!hasBluetoothPermission()) return name
        return try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            // Only judge "still paired" while Bluetooth is on (the list can read empty when off)
            if (adapter == null || !adapter.isEnabled) return name
            val stillPaired = adapter.bondedDevices?.any { it.address.equals(address, ignoreCase = true) }
            if (stillPaired == false) getString(R.string.headset_not_paired, name) else name
        } catch (e: SecurityException) {
            name
        }
    }

    private fun chooseHeadset() {
        if (hasBluetoothPermission()) showHeadsetDialog()
        else bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun showHeadsetDialog() {
        val devices: List<BluetoothDevice> = try {
            getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.sortedBy { (it.name ?: it.address).lowercase() }
                .orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }

        if (devices.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.headset_dialog_title)
                .setMessage(R.string.headset_dialog_empty)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        val labels = arrayOf(getString(R.string.headset_dialog_none)) +
            devices.map { "${it.name ?: it.address} (${it.address})" }
        val current = devices.indexOfFirst { it.address.equals(settings.headsetAddress, ignoreCase = true) }
        val checkedItem = if (current >= 0) current + 1 else 0

        AlertDialog.Builder(this)
            .setTitle(R.string.headset_dialog_title)
            .setSingleChoiceItems(labels, checkedItem) { dialog, which ->
                onHeadsetChosen(if (which == 0) null else devices[which - 1])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun onHeadsetChosen(device: BluetoothDevice?) {
        if (device == null) {
            settings.clearHeadset()
            settings.autoArmed = false // cannot be armed without a headset
        } else {
            settings.headsetAddress = device.address
            settings.headsetName = try { device.name } catch (e: SecurityException) { null } ?: device.address
        }
        // A running service must pick up the new headset (or disarm)
        if (SpeedVolumeService.status != null) sendServiceCommand(SpeedVolumeService.ACTION_REARM)
        refreshModeUi()
    }

    // ── Service control ───────────────────────────────────────────────────────

    private fun requestPermissionOrStart() {
        val fine   = Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        val locationGranted =
            ContextCompat.checkSelfPermission(this, fine)   == PackageManager.PERMISSION_GRANTED
         || ContextCompat.checkSelfPermission(this, coarse) == PackageManager.PERMISSION_GRANTED

        val permissionsToRequest = buildList {
            if (!locationGranted) { add(fine); add(coarse) }
            // POST_NOTIFICATIONS is a runtime permission from Android 13 (API 33)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val notifPerm = Manifest.permission.POST_NOTIFICATIONS
                if (ContextCompat.checkSelfPermission(this@MainActivity, notifPerm)
                        != PackageManager.PERMISSION_GRANTED) {
                    add(notifPerm)
                }
            }
        }.toTypedArray()

        if (permissionsToRequest.isEmpty()) startSpeedService()
        else permissionLauncher.launch(permissionsToRequest)
    }

    /** Everything "Start with headset" needs: location, Bluetooth, and notifications on 13+. */
    private fun requestPermissionsThenArm() {
        val fine   = Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        val needed = buildList {
            if (!hasPermission(fine) && !hasPermission(coarse)) { add(fine); add(coarse) }
            if (!hasBluetoothPermission()) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        if (needed.isEmpty()) {
            sendServiceCommand(SpeedVolumeService.ACTION_REARM)
        } else {
            armRequestPending = true
            armPermissionLauncher.launch(needed)
        }
    }

    private fun startSpeedService() = sendServiceCommand(SpeedVolumeService.ACTION_MANUAL_ON)

    /** Manual switch turned off: pause/stop a running service; nothing to do if it is not running. */
    private fun manualOff() {
        if (SpeedVolumeService.status != null) sendServiceCommand(SpeedVolumeService.ACTION_MANUAL_OFF)
    }

    private fun sendServiceCommand(action: String) {
        val intent = Intent(this, SpeedVolumeService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
