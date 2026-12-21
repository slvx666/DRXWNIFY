/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.nearby

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.metrolist.music.MainActivity
import com.metrolist.music.R
import com.metrolist.music.friends.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Keeps "people nearby" going while the screen is off: tells phones around a key (a new one every
 * [Nearby.ROTATE_MS]), listens for theirs, and stops by itself when the chosen time is up.
 * A foreground service, so Android doesn't stop it; its notification shows how long it has run.
 */
class NearbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var adapter: BluetoothAdapter? = null
    private var scanning = false
    private var advertising = false
    private var rotateJob: Job? = null
    private var mainJob: Job? = null
    private var receiverOn = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Nearby.init(this)
        val run = Nearby.run.value
        if (intent?.action == ACTION_STOP || run == null || (run.stopsAt in 1..System.currentTimeMillis())) {
            Nearby.setRun(null)
            startInForeground(run ?: Nearby.Run(System.currentTimeMillis(), 0))
            finish()
            return START_NOT_STICKY
        }
        if (!startInForeground(run)) {
            Nearby.setProblem(Nearby.Problem.NO_PERMISSION)
            Nearby.setRun(null)
            finish()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) {
            restartRadio()
        } else if (mainJob?.isActive != true) {
            begin()
        }
        return START_STICKY
    }

    private fun startInForeground(run: Nearby.Run): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Before Android 12 a Bluetooth search counts as using location.
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }
        return runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(run), type)
        }.onFailure { Timber.w(it, "Nearby: foreground refused") }.isSuccess
    }

    private fun begin() {
        adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (!receiverOn) {
            ContextCompat.registerReceiver(
                this, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverOn = true
        }
        restartRadio()
        mainJob = scope.launch {
            var lastPrune = 0L
            var shown: Nearby.Run? = Nearby.run.value
            while (isActive) {
                val run = Nearby.run.value
                val now = System.currentTimeMillis()
                if (run == null || (run.stopsAt in 1..now)) {
                    Nearby.setRun(null)
                    withContext(Dispatchers.Main) { finish() }
                    break
                }
                // The time limit may have changed in the settings.
                if (run != shown) {
                    updateNotification(run)
                    shown = run
                }
                runCatching { Nearby.lookUpDue() }
                if (now - lastPrune > 10 * 60_000L) {
                    Nearby.pruneNow()
                    lastPrune = now
                }
                delay(5_000)
            }
        }
    }

    private fun updateNotification(run: Nearby.Run) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(run)) }
    }

    /** (Re)starts listening and, when the user is visible, telling. */
    @SuppressLint("MissingPermission")
    private fun restartRadio() {
        stopRadio()
        val bt = adapter ?: run { Nearby.setProblem(Nearby.Problem.BLUETOOTH_OFF); return }
        if (!hasPermissions()) {
            Nearby.setProblem(Nearby.Problem.NO_PERMISSION)
            return
        }
        if (!bt.isEnabled) {
            Nearby.setProblem(Nearby.Problem.BLUETOOTH_OFF)
            return
        }
        Nearby.setProblem(null)
        val scanner = bt.bluetoothLeScanner
        if (scanner == null) {
            Nearby.setProblem(Nearby.Problem.BLUETOOTH_OFF)
            return
        }
        val mask = ByteArray(Nearby.MAGIC.size) { -1 }
        val filter = ScanFilter.Builder().setManufacturerData(Nearby.MANUFACTURER_ID, Nearby.MAGIC, mask).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        runCatching {
            scanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
        }.onFailure {
            Timber.w(it, "Nearby: scan not started")
            Nearby.setProblem(Nearby.Problem.SCAN_FAILED)
        }
        if (Nearby.settings.value.visible) {
            if (bt.bluetoothLeAdvertiser == null || !bt.isMultipleAdvertisementSupported) {
                Nearby.setProblem(Nearby.Problem.CANT_SHOW_MYSELF)
            } else {
                rotateJob = scope.launch {
                    while (isActive) {
                        val key = withContext(Dispatchers.IO) { Nearby.newBeacon() } ?: break
                        // A moment for the card to reach the relays before anyone hears the key.
                        delay(1_500)
                        withContext(Dispatchers.Main) { advertise(key) }
                        delay(Nearby.ROTATE_MS)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun advertise(key: ByteArray) {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        if (advertising) runCatching { advertiser.stopAdvertising(advertiseCallback) }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(Nearby.MANUFACTURER_ID, Nearby.MAGIC + key)
            .build()
        runCatching {
            advertiser.startAdvertising(settings, data, advertiseCallback)
            advertising = true
        }.onFailure {
            Timber.w(it, "Nearby: advertising not started")
            Nearby.setProblem(Nearby.Problem.CANT_SHOW_MYSELF)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopRadio() {
        rotateJob?.cancel()
        rotateJob = null
        val bt = adapter ?: return
        if (scanning) runCatching { bt.bluetoothLeScanner?.stopScan(scanCallback) }
        if (advertising) runCatching { bt.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        scanning = false
        advertising = false
    }

    private fun hasPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)

        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)

        override fun onScanFailed(errorCode: Int) {
            Timber.w("Nearby: scan failed $errorCode")
            scanning = false
            Nearby.setProblem(Nearby.Problem.SCAN_FAILED)
        }

        private fun handle(result: ScanResult) {
            val bytes = result.scanRecord?.getManufacturerSpecificData(Nearby.MANUFACTURER_ID) ?: return
            if (bytes.size < Nearby.MAGIC.size + Nearby.KEY_BYTES) return
            for (i in Nearby.MAGIC.indices) if (bytes[i] != Nearby.MAGIC[i]) return
            val key = bytes.copyOfRange(Nearby.MAGIC.size, Nearby.MAGIC.size + Nearby.KEY_BYTES).toHex()
            Nearby.onHeard(key, result.rssi)
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            Timber.w("Nearby: advertising failed $errorCode")
            advertising = false
            if (errorCode != AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) Nearby.setProblem(Nearby.Problem.CANT_SHOW_MYSELF)
        }
    }

    /** Bluetooth switched on again: the search carries on by itself. */
    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> restartRadio()
                BluetoothAdapter.STATE_OFF -> {
                    stopRadio()
                    Nearby.setProblem(Nearby.Problem.BLUETOOTH_OFF)
                }
            }
        }
    }

    private fun finish() {
        stopRadio()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRadio()
        if (receiverOn) runCatching { unregisterReceiver(bluetoothState) }
        receiverOn = false
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(run: Nearby.Run): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL_RUNNING) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_RUNNING, getString(R.string.nearby_channel_running), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 5100,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ROUTE, ROUTE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 5101,
            Intent(this, NearbyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (run.stopsAt > 0) {
            getString(R.string.nearby_running_until, android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(run.stopsAt)))
        } else {
            getString(R.string.nearby_running_no_limit)
        }
        return NotificationCompat.Builder(this, CHANNEL_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_dx)
            .also { com.metrolist.music.utils.NotificationBranding.brand(it, this) }
            .setContentTitle(getString(R.string.nearby_running_title))
            .setContentText(text)
            .setWhen(run.startedAt)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.nearby_turn_off), stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val ROUTE = "settings/nearby"
        private const val CHANNEL_RUNNING = "nearby_running"
        private const val NOTIFICATION_ID = 5100
        private const val ACTION_STOP = "com.metrolist.music.nearby.STOP"
        private const val ACTION_REFRESH = "com.metrolist.music.nearby.REFRESH"

        /** What the search needs from the user; before Android 12 Bluetooth search is a "location" permission. */
        fun requiredPermissions(): List<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        /** Settings changed while running ("show me" on/off): radio restarted with them. */
        fun refresh(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, NearbyService::class.java).setAction(ACTION_REFRESH))
            }
        }
    }
}
