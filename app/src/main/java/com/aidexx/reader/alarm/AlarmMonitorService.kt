package com.aidexx.reader.alarm

import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.content.SharedPreferences
import com.aidexx.reader.GlucoseUnit
import com.aidexx.reader.ble.GlucoRingBleAdvertiser
import com.aidexx.reader.ble.AidexBackgroundScanManager
import com.aidexx.reader.ble.AidexBleScanner
import com.aidexx.reader.ble.AidexHistoryBackfillClient
import com.aidexx.reader.ble.AidexLiveGattClient
import com.aidexx.reader.ble.LiveGattStage
import com.aidexx.reader.ble.ReplacementHandover
import com.aidexx.reader.ble.ReplacementMonitorPolicy
import com.aidexx.reader.ble.HistoryBackfillStage
import com.aidexx.reader.data.AidexHistoryDatabase
import com.aidexx.reader.data.CalibrationTimeline
import com.aidexx.reader.data.SensorHandover
import com.aidexx.reader.data.HistoryAutoRecoveryStatus
import com.aidexx.reader.protocol.AidexReading
import com.aidexx.reader.protocol.AidexSensor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AlarmMonitorService : Service() {
    private val serviceScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var scanner:
        AidexBleScanner

    private lateinit var historyDb:
        AidexHistoryDatabase

    private lateinit var historyBackfill:
        AidexHistoryBackfillClient

    private lateinit var liveGatt:
        AidexLiveGattClient

    // Secondary secure stream is independent of primary alarms and GlucoRing.
    private lateinit var replacementGatt: AidexLiveGattClient
    @Volatile private var replacementTarget: Pair<String, String>? = null
    private var replacementStateJob: Job? = null

    private lateinit var glucoRing:
        GlucoRingBleAdvertiser

    @Volatile
    private var lastRingReading:
        AidexReading? =
        null

    private val ringPublishLock =
        Any()

    private val ringPrefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "glucoring_enabled") {
                val enabled =
                    getSharedPreferences(
                        APP_PREFS,
                        Context.MODE_PRIVATE
                    )
                        .getBoolean(
                            "glucoring_enabled",
                            true
                        )
                glucoRing.setEnabled(enabled)
                if (enabled && selectedSerial.isNotBlank()) {
                    val latest =
                        lastRingReading
                            ?: historyDb.loadLatestReading(
                                selectedSerial
                            )
                    if (latest != null) {
                        serviceScope.launch(
                            Dispatchers.IO
                        ) {
                            publishToRing(
                                latest,
                                force =
                                    true
                            )
                        }
                    }
                }
            }
        }

    private var monitorWakeLock:
        PowerManager.WakeLock? =
        null

    private var selectedBleAddress:
        String? =
        null

    private var sensorJob: Job? =
        null

    private var disconnectedJob: Job? =
        null

    private var watchdogJob: Job? =
        null

    private var backfillStateJob: Job? =
        null

    private var liveGattStateJob: Job? =
        null

    private var historyRetryJob: Job? =
        null

    private var ringKeepAliveJob: Job? =
        null

    @Volatile
    private var lastReadingAtMs: Long =
        0L

    @Volatile
    private var lastGapCheckAtMs: Long =
        0L

    @Volatile
    private var lastPacketSeenAtMs: Long =
        0L

    @Volatile
    private var lastForcedRecoveryAtMs: Long =
        0L

    @Volatile
    private var postWarmupRecoveryActive =
        false

    @Volatile
    private var lastPostWarmupRecoveryAtMs: Long =
        0L

    @Volatile
    private var scannerPausedForHistory =
        false

    @Volatile
    private var recentRecoveryInFlight =
        false

    private var selectedSerial: String =
        ""

    override fun onCreate() {
        super.onCreate()
        AlarmNotifications.createChannels(this)
        scanner =
            AidexBleScanner(
                applicationContext
            )

        historyDb =
            AidexHistoryDatabase(
                applicationContext
            )

        glucoRing =
            GlucoRingBleAdvertiser(
                applicationContext
            )

        getSharedPreferences(
            APP_PREFS,
            Context.MODE_PRIVATE
        )
            .apply {
                glucoRing.setEnabled(
                    getBoolean(
                        "glucoring_enabled",
                        true
                    )
                )
                registerOnSharedPreferenceChangeListener(
                    ringPrefsListener
                )
            }

        /*
         * Re-publish the last known reading every 30s. If the BLE advertiser
         * is silently killed by the OS (or a stop/start race), this restarts it
         * well before the ring's 90-second stale threshold.
         */
        ringKeepAliveJob =
            serviceScope.launch {
                while (isActive) {
                    delay(RING_KEEP_ALIVE_MS)
                    val last =
                        lastRingReading
                    if (
                        last != null &&
                        selectedSerial.isNotBlank()
                    ) {
                        publishToRing(
                            last,
                            force =
                                true
                        )
                    }
                }
            }

        historyBackfill =
            AidexHistoryBackfillClient(
                applicationContext
            )

        liveGatt =
            AidexLiveGattClient(
                applicationContext
            ) {
                    reading ->
                serviceScope.launch(
                    Dispatchers.IO
                ) {
                    handleLiveGattReading(
                        reading
                    )
                }
            }

        replacementGatt = AidexLiveGattClient(applicationContext) { reading ->
            val target = replacementTarget
            if (target != null && reading.serial.equals(target.first, ignoreCase = true)) {
                serviceScope.launch(Dispatchers.IO) {
                    val prefs = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                    if (replacementTarget != target ||
                        !prefs.getString("replacement_sensor_serial", null).equals(target.first, true) ||
                        !prefs.getString("replacement_sensor_address", null).equals(target.second, true) ||
                        prefs.getString("selected_sensor_serial", null).equals(target.first, true) ||
                        !reading.crcValid) return@launch
                    historyDb.saveSensor(AidexSensor(
                        name = "AiDEX X-${target.first}", serial = target.first,
                        address = target.second, rssi = reading.rssi, reading = reading
                    ))
                    prefs.getString("selected_sensor_serial", null)?.let { primary ->
                        ReplacementHandover.consider(applicationContext, historyDb, primary, target.first)
                    }
                }
            }
        }
        replacementStateJob = serviceScope.launch {
            replacementGatt.state.collect { state ->
                val target = replacementTarget ?: return@collect
                val prefs = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                if (prefs.getString("replacement_sensor_serial", null).equals(target.first, true)) {
                    prefs.edit().putString("replacement_gatt_status_serial", target.first)
                        .putString("replacement_gatt_status", state.error ?: state.message).apply()
                }
            }
        }

        liveGattStateJob =
            serviceScope.launch {
                liveGatt
                    .state
                    .collect {
                            state ->
                        ContinuousMonitoringStatus
                            .markLiveGatt(
                                context =
                                    applicationContext,
                                connected =
                                    state.connected,
                                streaming =
                                    state.streaming,
                                lastPacketAtMs =
                                    state.lastPacketAtMs,
                                sensorMinute =
                                    state.lastSensorMinute,
                                crcValid =
                                    state.lastCrcValid,
                                reconnectCount =
                                    state.reconnectCount,
                                stage =
                                    state.stage.name,
                                protocolStep =
                                    state.protocolStep,
                                lastF002Response =
                                    state.lastF002Response,
                                lastF002PayloadHex =
                                    state.lastF002PayloadHex,
                                sensorActivationState =
                                    state.sensorActivationState,
                                sensorStartYear =
                                    state.sensorStartYear,
                                f003Properties =
                                    state.f003Properties,
                                f003LocalNotifyEnabled =
                                    state.f003LocalNotifyEnabled,
                                f003CccdWriteStatus =
                                    state.f003CccdWriteStatus,
                                f003CccdWriteCount =
                                    state.f003CccdWriteCount,
                                f003NotificationCount =
                                    state.f003NotificationCount,
                                f003LastRawAtMs =
                                    state.f003LastRawAtMs,
                                f003LastRawLength =
                                    state.f003LastRawLength,
                                f003LastSource =
                                    state.f003LastSource,
                                f003ReadSupported =
                                    state.f003ReadSupported,
                                f003ReadAttempts =
                                    state.f003ReadAttempts,
                                f003LastReadStatus =
                                    state.f003LastReadStatus,
                                message =
                                    state.message,
                                error =
                                    state.error
                            )

                        if (
                            state.streaming &&
                            state.lastPacketAtMs >
                            0L
                        ) {
                            lastPacketSeenAtMs =
                                state.lastPacketAtMs
                        }
                    }
            }

        backfillStateJob =
            serviceScope.launch {
                historyBackfill
                    .state
                    .collect {
                            state ->
                        when (
                            state.stage
                        ) {
                            HistoryBackfillStage.CONNECTING ->
                                HistoryAutoRecoveryStatus
                                    .progress(
                                        applicationContext,
                                        "Connecting to F002 history…"
                                    )

                            HistoryBackfillStage.DISCOVERING ->
                                HistoryAutoRecoveryStatus
                                    .progress(
                                        applicationContext,
                                        "Connected • discovering F002 history…"
                                    )

                            HistoryBackfillStage.CONFIGURING ->
                                HistoryAutoRecoveryStatus
                                    .progress(
                                        applicationContext,
                                        "Configuring encrypted history channel…"
                                    )

                            HistoryBackfillStage.REQUESTING ->
                                HistoryAutoRecoveryStatus
                                    .progress(
                                        applicationContext,
                                        state.message
                                    )

                            HistoryBackfillStage.RECEIVING ->
                                HistoryAutoRecoveryStatus
                                    .progress(
                                        applicationContext,
                                        state.message
                                    )

                            HistoryBackfillStage.COMPLETE -> {
                                resumeScannerAfterHistory()
                            }

                            HistoryBackfillStage.FAILED -> {
                                val retryRecent =
                                    recentRecoveryInFlight

                                recentRecoveryInFlight =
                                    false

                                resumeScannerAfterHistory()

                                HistoryAutoRecoveryStatus
                                    .failed(
                                        applicationContext,
                                        state.error
                                            ?: state.message
                                    )

                                if (
                                    retryRecent
                                ) {
                                    scheduleRecentHistoryRetry(
                                        state.error
                                            ?: state.message
                                    )
                                }
                            }

                            HistoryBackfillStage.IDLE ->
                                Unit
                        }
                    }
            }

        HistoryAutoRecoveryStatus
            .initialize(
                applicationContext
            )

        ContinuousMonitoringStatus
            .heartbeat(
                this,
                selectedSerial
            )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        val alarms =
            AlarmPreferences.load(
                this
            )

        val previousSerial =
            selectedSerial

        val requestedSerial =
            getSharedPreferences(
                APP_PREFS,
                Context.MODE_PRIVATE
            )
                .getString(
                    "selected_sensor_serial",
                    null
                )
                ?.trim()
                ?.uppercase()
                .orEmpty()

        selectedSerial =
            requestedSerial

        val serialChanged =
            previousSerial !=
                selectedSerial

        if (
            selectedSerial.isBlank()
        ) {
            ContinuousMonitoringStatus
                .markStopped(
                    this,
                    "no_selected_sensor"
                )

            liveGatt.stop()
            stopReplacementMonitor()

            AidexBackgroundScanManager
                .stop(
                    applicationContext
                )

            releaseMonitoringWakeLock()

            stopSelf()

            return START_NOT_STICKY
        }

        val startReason =
            intent
                ?.getStringExtra(
                    EXTRA_START_REASON
                )
                ?: if (
                    intent == null
                ) {
                    "android_sticky_restart"
                } else {
                    "service_start"
                }

        startForeground(
            AlarmNotifications
                .MONITOR_NOTIFICATION_ID,
            AlarmNotifications
                .monitoringNotification(
                    this,
                    selectedSerial
                )
        )

        acquireMonitoringWakeLock()

        ContinuousMonitoringStatus
            .markStarted(
                context =
                    this,
                serial =
                    selectedSerial,
                reason =
                    startReason
            )

        val needsMonitoringRestart =
            serialChanged ||
                sensorJob
                    ?.isActive !=
                true ||
                watchdogJob
                    ?.isActive !=
                true

        // On handover, close the secondary session before starting the new primary.
        if (serialChanged) stopReplacementMonitor()
        if (needsMonitoringRestart) {
            restartMonitoring()
        }
        syncReplacementMonitor()
        if (!scannerPausedForHistory) ensureBackgroundWakeScan()

        if (
            intent?.action ==
            ACTION_FORCE_HISTORY_RECOVERY
        ) {
            serviceScope.launch(
                Dispatchers.IO
            ) {
                if (
                    needsMonitoringRestart
                ) {
                    delay(
                        500L
                    )
                }

                forceRecentHistoryRecovery()
            }
        }

        /*
         * START_STICKY asks Android to recreate this long-running foreground
         * service after process reclamation when resources become available.
         */
        return START_STICKY
    }

    private fun restartMonitoring() {
        sensorJob?.cancel()
        disconnectedJob?.cancel()
        watchdogJob?.cancel()
        historyRetryJob?.cancel()
        historyBackfill.cancel()
        liveGatt.stop()
        scannerPausedForHistory = false
        recentRecoveryInFlight = false
        lastGapCheckAtMs = 0L
        AidexBackgroundScanManager.stop(applicationContext)
        scanner.stop()

        lastRingReading =
            null
        glucoRing.stop()

        postWarmupRecoveryActive =
            false

        lastPostWarmupRecoveryAtMs =
            0L

        val now = System.currentTimeMillis()
        val latest = historyDb.loadLatestReading(selectedSerial)

        /*
         * After a software update the process restarts and the scanner can take
         * up to a minute to rediscover the sensor. Relay the last known reading
         * immediately so the ring gets a fresh packet without waiting for the
         * next live advertisement.
         */
        if (
            latest != null &&
            (latest.isWarmup || latest.valid)
        ) {
            serviceScope.launch(Dispatchers.IO) {
                publishToRing(
                    latest,
                    force =
                        true
                )
            }
        }

        /*
         * Start a fresh disconnected-alarm window whenever the monitor itself
         * starts so an app update/reboot does not immediately alarm on old data.
         */
        lastReadingAtMs = maxOf(
            now,
            latest?.receivedAtMs ?: 0L
        )

        lastPacketSeenAtMs =
            latest
                ?.receivedAtMs
                ?: now

        selectedBleAddress =
            historyDb
                .loadSavedSensors()
                .firstOrNull {
                    it.serial.equals(
                        selectedSerial,
                        ignoreCase =
                            true
                    )
                }
                ?.address

        startLiveGattMonitor()

        /*
         * Advertisement scanning remains a fallback. The direct connected
         * F003 stream is now the primary current-glucose transport because it
         * remains a connected-device workload while the phone is asleep.
         */
        sensorJob = serviceScope.launch {
            scanner.sensors.collect { sensors ->
                /*
                 * The scanner detects every AiDEX sensor, but only the selected
                 * primary feeds alarms/GATT. Persist the replacement sensor's
                 * reading first and independently of the primary, so Dual Sensor
                 * Monitoring keeps showing its data after the old (primary)
                 * sensor stops advertising at end of life.
                 */
                val replacementSerial =
                    getSharedPreferences(
                        "aidexx_reader",
                        Context.MODE_PRIVATE
                    )
                        .getString(
                            "replacement_sensor_serial",
                            null
                        )
                        ?.trim()
                        ?.uppercase()

                if (
                    replacementSerial != null &&
                    !replacementSerial.equals(
                        selectedSerial,
                        ignoreCase =
                            true
                    )
                ) {
                    sensors
                        .firstOrNull {
                            it.serial.equals(
                                replacementSerial,
                                ignoreCase =
                                    true
                            )
                        }
                        ?.takeIf {
                            it.reading != null && it.address.equals(
                                getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                                    .getString("replacement_sensor_address", null), true)
                        }
                        ?.let {
                                replacement ->
                            historyDb.saveSensor(
                                replacement
                            )
                        }
                }

                val sensor = sensors.firstOrNull {
                    it.serial.equals(
                        selectedSerial,
                        ignoreCase = true
                    )
                } ?: return@collect

                if (!getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                        .getString("selected_sensor_serial", null).equals(sensor.serial, true)) return@collect
                val previousAddress =
                    selectedBleAddress

                selectedBleAddress =
                    sensor.address

                historyDb.saveSensor(
                    sensor
                )

                if (
                    postWarmupRecoveryActive &&
                    !previousAddress.equals(
                        sensor.address,
                        ignoreCase =
                            true
                    )
                ) {
                    liveGatt.start(
                        serial =
                            selectedSerial,
                        address =
                            sensor.address
                    )

                    ensureBackgroundWakeScan()

                    ContinuousMonitoringStatus
                        .markScannerMode(
                            applicationContext,
                            "Post-warm-up recovery • rediscovered $selectedSerial at ${sensor.address} • reconnecting F003"
                        )
                }

                val rawReading = sensor.reading ?: return@collect
                val reading = historyDb.loadLatestVerifiedReading(sensor.serial)
                    ?.takeIf { it.sensorMinute == rawReading.sensorMinute } ?: rawReading

                /*
                 * Relay the reading to GlucoRing from the foreground service so
                 * the broadcast survives activity destruction in the background.
                 * Warm-up readings are included so the ring can show its
                 * warm-up countdown.
                 */
                if (
                    reading.isWarmup ||
                    reading.valid
                ) {
                    publishToRing(
                        reading
                    )
                }

                lastPacketSeenAtMs =
                    System.currentTimeMillis()

                /*
                 * F002 backfill has its own encrypted integrity/CRC checks, so
                 * it may safely use the newest sensor minute as an anchor even
                 * while the advertisement CRC issue is being diagnosed.
                 */
                maybeAutomaticallyRecoverHistory(
                    sensor =
                        sensor,
                    reading =
                        reading
                )

                if (
                    !reading.valid ||
                    reading.isWarmup
                ) {
                    return@collect
                }

                lastReadingAtMs = maxOf(lastReadingAtMs,
                    historyDb.loadLatestVerifiedReading(sensor.serial)?.receivedAtMs ?: 0L)

                postWarmupRecoveryActive =
                    false

                clearDisconnectedState()

                val calibratedMgDl =
                    CalibrationTimeline
                        .applyMgDl(
                            rawMgDl =
                                reading
                                    .glucoseMgDl
                                    .toDouble(),
                            receivedAtMs =
                                reading
                                    .receivedAtMs,
                            events =
                                historyDb
                                    .loadCalibrations(
                                        selectedSerial
                                    )
                        )

                GlucoseAlarmEvaluator
                    .evaluateReading(
                        context =
                            this@AlarmMonitorService,
                        reading =
                            reading,
                        calibratedMgDl =
                            calibratedMgDl
                    )
            }
        }

        disconnectedJob =
            serviceScope.launch {
                while (isActive) {
                    delay(
                        DISCONNECT_CHECK_MS
                    )

                    evaluateDisconnected()
                }
            }

        watchdogJob =
            serviceScope.launch {
                while (isActive) {
                    ContinuousMonitoringStatus
                        .heartbeat(
                            applicationContext,
                            selectedSerial
                        )

                    /*
                     * BLE can stop if Bluetooth is toggled, the Android scanner
                     * reports an error, or the stack is temporarily unavailable.
                     * start() is idempotent while scanning and retries safely
                     * after those conditions recover.
                     */
                    val now =
                        System.currentTimeMillis()

                    SensorHandover.evaluate(applicationContext, historyDb)
                    val configuredPrimary = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                        .getString("selected_sensor_serial", null)
                    if (!configuredPrimary.equals(selectedSerial, true)) {
                        // Reconcile the running service even if a receiver's
                        // background foreground-service start was denied.
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            onStartCommand(null, 0, 0)
                        }
                        return@launch
                    }

                    val liveState =
                        liveGatt
                            .state
                            .value

                    val latestSelectedReading =
                        historyDb
                            .loadLatestReading(
                                selectedSerial
                            )

                    val warmupComplete =
                        selectedSensorWarmupComplete(
                            nowMs =
                                now,
                            latestReading =
                                latestSelectedReading
                        )

                    val freshUsableGlucose =
                        latestSelectedReading
                            ?.let {
                                    reading ->
                                reading.valid &&
                                    !reading.isWarmup &&
                                    now -
                                        reading.receivedAtMs <=
                                    FRESH_GLUCOSE_WINDOW_MS
                            }
                            ?: false

                    val postWarmupNeedsReading =
                        warmupComplete &&
                            !freshUsableGlucose

                    val liveHandshakeActive =
                        isLiveGattAttemptActive(
                            liveState.stage
                        )

                    val streamingPacketStale =
                        liveState.streaming &&
                            (
                                liveState.lastPacketAtMs <=
                                    0L ||
                                    now -
                                        liveState.lastPacketAtMs >
                                    LIVE_GATT_PACKET_STALE_MS
                            )

                    if (
                        !scannerPausedForHistory &&
                        postWarmupNeedsReading
                    ) {
                        if (
                            !postWarmupRecoveryActive
                        ) {
                            postWarmupRecoveryActive =
                                true

                            /*
                             * The saved address is normally correct, but a full
                             * rediscovery gives Android a clean path back to a
                             * replacement sensor and lets us notice a changed
                             * random BLE address.
                             */
                            scanner.stop()
                            scanner.start()
                        } else if (
                            !scanner
                                .status
                                .value
                                .running
                        ) {
                            scanner.start()
                        }

                        ensureBackgroundWakeScan()

                        val mayNudgeGatt =
                            now -
                                lastPostWarmupRecoveryAtMs >=
                            POST_WARMUP_GATT_NUDGE_INTERVAL_MS

                        if (
                            mayNudgeGatt &&
                            !liveHandshakeActive
                        ) {
                            val address =
                                selectedBleAddress

                            if (
                                address.isNullOrBlank()
                            ) {
                                scanner.stop()
                                scanner.start()
                            } else if (
                                streamingPacketStale
                            ) {
                                liveGatt.restart()
                            } else {
                                liveGatt.start(
                                    serial =
                                        selectedSerial,
                                    address =
                                        address
                                )
                            }

                            lastPostWarmupRecoveryAtMs =
                                now
                        }

                        ContinuousMonitoringStatus
                            .markScannerMode(
                                applicationContext,
                                "Post-warm-up recovery • rediscovering $selectedSerial + secure F003 reconnect"
                            )

                        ContinuousMonitoringStatus
                            .markStarted(
                                context =
                                    applicationContext,
                                serial =
                                    selectedSerial,
                                reason =
                                    "post_warmup_recovery"
                            )
                    } else if (
                        !scannerPausedForHistory &&
                        streamingPacketStale
                    ) {
                        /*
                         * Only restart a stale connection that had already
                         * reached STREAMING. Do not tear down CONNECTING,
                         * INITIALIZING or WAITING_FOR_CURRENT every watchdog
                         * cycle; AidexLiveGattClient owns those timeouts.
                         */
                        liveGatt.restart()

                        if (
                            !scanner
                                .status
                                .value
                                .running
                        ) {
                            startSelectedSensorScanner()
                        }

                        ContinuousMonitoringStatus
                            .markStarted(
                                context =
                                    applicationContext,
                                serial =
                                    selectedSerial,
                                reason =
                                    "live_gatt_stale_reconnect"
                            )
                    } else if (
                        !scannerPausedForHistory &&
                        !liveState.streaming &&
                        !liveHandshakeActive
                    ) {
                        startLiveGattMonitor()

                        if (
                            !scanner
                                .status
                                .value
                                .running
                        ) {
                            startSelectedSensorScanner()
                        }
                    } else if (
                        !scannerPausedForHistory &&
                        liveState.streaming
                    ) {
                        postWarmupRecoveryActive =
                            false

                        /*
                         * Once the direct F003 stream is healthy, stop the
                         * active callback scanner. The PendingIntent safety scan
                         * stays registered as a secondary OS-delivered path.
                         */
                        if (
                            scanner
                                .status
                                .value
                                .running
                        ) {
                            scanner.stop()
                        }

                        ensureBackgroundWakeScan()
                    }

                    // Manage the secondary client on the service main thread, never
                    // restart the healthy primary connection to recover a replacement.
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        syncReplacementMonitor()
                    }

                    if (
                        monitorWakeLock
                            ?.isHeld !=
                        true
                    ) {
                        acquireMonitoringWakeLock()
                    }

                    delay(
                        WATCHDOG_INTERVAL_MS
                    )
                }
            }
    }

    private suspend fun maybeAutomaticallyRecoverHistory(
        sensor: AidexSensor,
        reading: AidexReading,
        force: Boolean =
            false,
        recoveryWindowMinutes: Int =
            AUTO_RECOVERY_WINDOW_MINUTES,
        requestedHours: Int =
            72,
        recentRecovery: Boolean =
            false
    ) {
        val recoverySerial = reading.serial.uppercase()
        if (!recoverySerial.equals(selectedSerial, true) ||
            !getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .getString("selected_sensor_serial", null).equals(recoverySerial, true)) return
        if (
            !reading.valid ||
            reading.isWarmup ||
            reading.sensorMinute <
            FIRST_RECOVERABLE_SENSOR_MINUTE
        ) {
            return
        }

        val now =
            System.currentTimeMillis()

        if (
            !force &&
            now -
                lastGapCheckAtMs <
            AUTO_GAP_CHECK_INTERVAL_MS
        ) {
            return
        }

        lastGapCheckAtMs =
            now

        val summary =
            historyDb
                .findRecoverableGaps(
                    serial =
                        recoverySerial,
                    currentSensorMinute =
                        reading.sensorMinute,
                    windowMinutes =
                        recoveryWindowMinutes,
                    graceMinutes =
                        AUTO_RECOVERY_GRACE_MINUTES,
                    minimumGapMinutes =
                        AUTO_RECOVERY_MIN_GAP_MINUTES
                )

        if (
            summary.gaps.isEmpty()
        ) {
            HistoryAutoRecoveryStatus
                .checked(
                    context =
                        applicationContext,
                    summary =
                        summary,
                    message =
                        "History is caught up. No recoverable gaps in the last 72h."
                )
            return
        }

        val stage =
            historyBackfill
                .state
                .value
                .stage

        if (
            stage in
            ACTIVE_BACKFILL_STAGES
        ) {
            HistoryAutoRecoveryStatus
                .progress(
                    applicationContext,
                    "F002 history recovery is already running…"
                )
            return
        }

        val prefs =
            getSharedPreferences(
                APP_PREFS,
                Context.MODE_PRIVATE
            )

        val lastAttempt =
            prefs.getLong(
                autoAttemptKey(
                    recoverySerial
                ),
                0L
            )

        if (
            !force &&
            now -
                lastAttempt <
            AUTO_RECOVERY_RETRY_COOLDOWN_MS
        ) {
            HistoryAutoRecoveryStatus
                .checked(
                    context =
                        applicationContext,
                    summary =
                        summary,
                    message =
                        "Missing history detected. Waiting for the automatic recovery cooldown."
                )
            return
        }

        val unresolvedSignature =
            prefs.getString(
                autoUnresolvedSignatureKey(
                    recoverySerial
                ),
                null
            )

        val unresolvedAt =
            prefs.getLong(
                autoUnresolvedAtKey(
                    recoverySerial
                ),
                0L
            )

        if (
            !force &&
            unresolvedSignature ==
                summary.signature &&
            now -
                unresolvedAt <
            AUTO_UNRESOLVED_SUPPRESSION_MS
        ) {
            HistoryAutoRecoveryStatus
                .checked(
                    context =
                        applicationContext,
                    summary =
                        summary,
                    message =
                        "The same gap was already requested from the sensor and remained unavailable. Automatic retry is temporarily suppressed."
                )
            return
        }

        val adapter =
            getSystemService(
                BluetoothManager::class.java
            )
                ?.adapter

        if (
            adapter == null
        ) {
            HistoryAutoRecoveryStatus
                .failed(
                    applicationContext,
                    "Automatic history recovery could not start: Bluetooth adapter unavailable."
                )
            return
        }

        val device =
            runCatching {
                adapter.getRemoteDevice(
                    sensor.address
                )
            }.getOrNull()

        if (
            device == null
        ) {
            HistoryAutoRecoveryStatus
                .failed(
                    applicationContext,
                    "Automatic history recovery could not open BLE address ${sensor.address}."
                )
            return
        }

        prefs.edit()
            .putLong(
                autoAttemptKey(
                    recoverySerial
                ),
                now
            )
            .apply()

        HistoryAutoRecoveryStatus
            .started(
                context =
                    applicationContext,
                summary =
                    summary
            )

        recentRecoveryInFlight =
            recentRecovery

        pauseScannerForHistory()

        HistoryAutoRecoveryStatus
            .progress(
                applicationContext,
                "Preparing F002 sync • pausing BLE scan…"
            )

        delay(
            HISTORY_SCANNER_SETTLE_MS
        )

        if (!getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .getString("selected_sensor_serial", null).equals(recoverySerial, true)) return
        val started =
            historyBackfill.start(
                device =
                    device,
                serial =
                    recoverySerial,
                anchor =
                    reading,
                hours =
                    requestedHours
            ) {
                    recovered ->
                serviceScope.launch(
                    Dispatchers.IO
                ) {
                    val saved =
                        historyDb
                            .saveBackfillReadings(
                                recovered
                            )

                    if (!getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                            .getString("selected_sensor_serial", null).equals(recoverySerial, true)) return@launch
                    val after =
                        historyDb
                            .findRecoverableGaps(
                                serial =
                                    recoverySerial,
                                currentSensorMinute =
                                    reading.sensorMinute,
                                windowMinutes =
                                    recoveryWindowMinutes,
                                graceMinutes =
                                    AUTO_RECOVERY_GRACE_MINUTES,
                                minimumGapMinutes =
                                    AUTO_RECOVERY_MIN_GAP_MINUTES
                            )

                    if (
                        after.gaps.isNotEmpty()
                    ) {
                        prefs.edit()
                            .putString(
                                autoUnresolvedSignatureKey(
                                    recoverySerial
                                ),
                                after.signature
                            )
                            .putLong(
                                autoUnresolvedAtKey(
                                    recoverySerial
                                ),
                                System.currentTimeMillis()
                            )
                            .apply()
                    } else {
                        prefs.edit()
                            .remove(
                                autoUnresolvedSignatureKey(
                                    recoverySerial
                                )
                            )
                            .remove(
                                autoUnresolvedAtKey(
                                    recoverySerial
                                )
                            )
                            .apply()
                    }

                    recentRecoveryInFlight =
                        false

                    HistoryAutoRecoveryStatus
                        .completed(
                            context =
                                applicationContext,
                            summary =
                                after,
                            recoveredReadings =
                                saved
                        )

                    if (
                        recentRecovery &&
                        after.gaps.isNotEmpty()
                    ) {
                        scheduleRecentHistoryRetry(
                            "Recent history still has ${after.missingMinutes} missing minutes after F002."
                        )
                    }
                }
            }

        if (
            !started
        ) {
            val message =
                historyBackfill
                    .state
                    .value
                    .message

            recentRecoveryInFlight =
                false

            resumeScannerAfterHistory()

            HistoryAutoRecoveryStatus
                .failed(
                    applicationContext,
                    "F002 could not start: $message"
                )

            if (
                recentRecovery
            ) {
                scheduleRecentHistoryRetry(
                    message
                )
            }
        }
    }

    private suspend fun forceRecentHistoryRecovery(
        ignoreThrottle: Boolean =
            false
    ) {
        val now =
            System.currentTimeMillis()

        if (
            !ignoreThrottle &&
            now -
                lastForcedRecoveryAtMs <
            FORCE_RECOVERY_MIN_INTERVAL_MS
        ) {
            return
        }

        lastForcedRecoveryAtMs =
            now

        val liveSensor =
            scanner.sensors
                .value
                .firstOrNull {
                    it.serial.equals(
                        selectedSerial,
                        ignoreCase =
                            true
                    )
                }

        val savedSensor =
            historyDb
                .loadSavedSensors()
                .firstOrNull {
                    it.serial.equals(
                        selectedSerial,
                        ignoreCase =
                            true
                    )
                }

        val sensor =
            when {
                liveSensor ==
                    null ->
                    savedSensor

                savedSensor ==
                    null ->
                    liveSensor

                (
                    savedSensor.reading
                        ?.sensorMinute
                        ?: -1
                ) >
                    (
                        liveSensor.reading
                            ?.sensorMinute
                            ?: -1
                    ) ->
                    savedSensor

                else ->
                    liveSensor
            }

        val reading =
            sensor
                ?.reading

        if (
            sensor ==
            null ||
            reading ==
            null
        ) {
            HistoryAutoRecoveryStatus
                .failed(
                    applicationContext,
                    "Recent-data recovery is waiting for a live AiDEX packet."
                )

            return
        }

        maybeAutomaticallyRecoverHistory(
            sensor =
                sensor,
            reading =
                reading,
            force =
                true,
            recoveryWindowMinutes =
                RECENT_RECOVERY_WINDOW_MINUTES,
            requestedHours =
                RECENT_RECOVERY_HOURS,
            recentRecovery =
                true
        )
    }

    private fun pauseScannerForHistory() {
        if (
            scannerPausedForHistory
        ) {
            return
        }

        scannerPausedForHistory =
            true

        scanner.stop()

        liveGatt.stop()

        if (getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .getString("replacement_sensor_serial", null) == null) {
            AidexBackgroundScanManager.stop(applicationContext)
        }
    }

    private suspend fun resumeScannerAfterHistory() {
        if (
            !scannerPausedForHistory
        ) {
            return
        }

        scannerPausedForHistory =
            false

        delay(
            HISTORY_SCANNER_RESUME_MS
        )

        startLiveGattMonitor()

        ensureBackgroundWakeScan()

        lastPacketSeenAtMs =
            System.currentTimeMillis()
    }

    private fun startSelectedSensorScanner() {
        val address =
            selectedBleAddress

        scanner.start(
            address
        )

        ensureBackgroundWakeScan()

        ContinuousMonitoringStatus
            .markScannerMode(
                applicationContext,
                if (
                    address.isNullOrBlank()
                ) {
                    "Advertisement fallback (address unavailable)"
                } else {
                    "Advertisement fallback ($address) + Android wake scan"
                }
            )
    }

    private fun startLiveGattMonitor() {
        val address =
            selectedBleAddress

        if (
            address.isNullOrBlank()
        ) {
            startSelectedSensorScanner()
            return
        }

        liveGatt.start(
            serial =
                selectedSerial,
            address =
                address
        )

        ensureBackgroundWakeScan()

        ContinuousMonitoringStatus
            .markScannerMode(
                applicationContext,
                "Direct F003 GATT ($address) + Android wake scan"
            )
    }

    private fun stopReplacementMonitor() {
        replacementTarget = null
        replacementGatt.stop()
    }

    private fun syncReplacementMonitor() {
        val prefs = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
        val primary = prefs.getString("selected_sensor_serial", null)
        val serial = prefs.getString("replacement_sensor_serial", null)?.trim()?.uppercase()
        val address = prefs.getString("replacement_sensor_address", null)?.trim()?.uppercase()
        val target = ReplacementMonitorPolicy.target(primary, selectedBleAddress, serial, address)
        if (target == null) {
            if (replacementTarget != null) stopReplacementMonitor()
            return
        }
        if (replacementTarget != target) {
            stopReplacementMonitor()
            replacementTarget = target
            replacementGatt.start(target.first, target.second)
            return
        }
        val state = replacementGatt.state.value
        when (ReplacementMonitorPolicy.action(state.stage, state.streaming,
            state.lastPacketAtMs, System.currentTimeMillis())) {
            ReplacementMonitorPolicy.Action.START -> replacementGatt.start(target.first, target.second)
            ReplacementMonitorPolicy.Action.RESTART -> replacementGatt.restart()
            ReplacementMonitorPolicy.Action.WAIT -> Unit
        }
    }

    private fun ensureBackgroundWakeScan() {
        AidexBackgroundScanManager
            .start(
                context =
                    applicationContext,
                serial =
                    selectedSerial,
                deviceAddress =
                    selectedBleAddress
            )
    }

    private suspend fun handleLiveGattReading(
        incomingReading: AidexReading
    ) {
        var reading = incomingReading
        val serial = reading.serial.uppercase()
        // A delayed callback from the old primary must never be attributed to
        // the new primary after a handover.
        if (!reading.serial.equals(selectedSerial, ignoreCase = true) ||
            !getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .getString("selected_sensor_serial", null).equals(reading.serial, true)) return
        val address =
            selectedBleAddress
                ?: return

        val sensor =
            AidexSensor(
                name =
                    historyDb
                        .loadSavedSensors()
                        .firstOrNull {
                            it.serial.equals(
                                selectedSerial,
                                ignoreCase =
                                    true
                            )
                        }
                        ?.name
                        ?: "AiDEX X-$selectedSerial",
                serial =
                    serial,
                address =
                    address,
                rssi =
                    reading.rssi,
                reading =
                    reading
            )

        historyDb.saveSensor(sensor)
        reading = historyDb.loadLatestVerifiedReading(serial)
            ?.takeIf { it.sensorMinute == incomingReading.sensorMinute } ?: incomingReading
        if (!getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .getString("selected_sensor_serial", null).equals(serial, true)) return

        lastPacketSeenAtMs =
            System.currentTimeMillis()

        /*
         * The ring relay normally follows the passive scanner, but that can
         * stall while the connected F003 stream keeps delivering fresh
         * readings. Publish live GATT readings too so the ring always tracks
         * the newest value (older scanner packets are dropped by publishToRing).
         */
        if (
            reading.isWarmup ||
            reading.valid
        ) {
            publishToRing(
                reading
            )
        }

        maybeAutomaticallyRecoverHistory(
            sensor =
                sensor,
            reading =
                reading
        )

        if (
            !reading.valid ||
            reading.isWarmup
        ) {
            return
        }

        lastReadingAtMs = maxOf(lastReadingAtMs,
            historyDb.loadLatestVerifiedReading(serial)?.receivedAtMs ?: 0L)

        postWarmupRecoveryActive =
            false

        clearDisconnectedState()

        val calibratedMgDl =
            CalibrationTimeline
                .applyMgDl(
                    rawMgDl =
                        reading
                            .glucoseMgDl
                            .toDouble(),
                    receivedAtMs =
                        reading
                            .receivedAtMs,
                    events =
                        historyDb
                            .loadCalibrations(
                                serial
                            )
                )

        GlucoseAlarmEvaluator
            .evaluateReading(
                context =
                    this@AlarmMonitorService,
                reading =
                    reading,
                calibratedMgDl =
                    calibratedMgDl
            )
    }

    private fun selectedSensorWarmupComplete(
        nowMs: Long,
        latestReading: AidexReading?
    ): Boolean {
        if (
            latestReading !=
                null &&
            !latestReading.isWarmup &&
            latestReading.sensorMinute >=
                60
        ) {
            return true
        }

        val prefs =
            getSharedPreferences(
                APP_PREFS,
                Context.MODE_PRIVATE
            )

        val storedActivation =
            prefs
                .getLong(
                    sensorActivationKey(
                        selectedSerial
                    ),
                    0L
                )

        val inferredActivation =
            if (
                storedActivation >
                    0L
            ) {
                storedActivation
            } else {
                historyDb
                    .loadSensorFirstSeenMs(
                        selectedSerial
                    )
                    ?: 0L
            }

        return inferredActivation >
            0L &&
            nowMs -
                inferredActivation >=
            SENSOR_WARMUP_DURATION_MS
    }

    private fun isLiveGattAttemptActive(
        stage: LiveGattStage
    ): Boolean =
        when (
            stage
        ) {
            LiveGattStage.CONNECTING,
            LiveGattStage.DISCOVERING,
            LiveGattStage.ENABLING_F003,
            LiveGattStage.ENABLING_F002,
            LiveGattStage.ENABLING_F001,
            LiveGattStage.BONDING,
            LiveGattStage.REQUESTING_MASTER_KEY,
            LiveGattStage.READING_SESSION_KEY,
            LiveGattStage.INITIALIZING_PROTOCOL,
            LiveGattStage.ACTIVATION_REQUIRED,
            LiveGattStage.WAITING_FOR_CURRENT,
            LiveGattStage.RETRY_WAIT ->
                true

            else ->
                false
        }

    private fun sensorActivationKey(
        serial: String
    ): String =
        "sensor_activation_started_${serial.uppercase()}"

    private fun acquireMonitoringWakeLock() {
        val existing =
            monitorWakeLock

        if (
            existing !=
            null &&
            existing.isHeld
        ) {
            ContinuousMonitoringStatus
                .markWakeLock(
                    applicationContext,
                    true
                )
            return
        }

        val powerManager =
            getSystemService(
                PowerManager::class.java
            )
                ?: return

        val wakeLock =
            existing
                ?: powerManager
                    .newWakeLock(
                        PowerManager
                            .PARTIAL_WAKE_LOCK,
                        "$packageName:AidexContinuousMonitor"
                    )
                    .apply {
                        setReferenceCounted(
                            false
                        )
                    }
                    .also {
                        monitorWakeLock =
                            it
                    }

        runCatching {
            if (
                !wakeLock.isHeld
            ) {
                wakeLock.acquire()
            }
        }

        ContinuousMonitoringStatus
            .markWakeLock(
                applicationContext,
                wakeLock.isHeld
            )
    }

    private fun releaseMonitoringWakeLock() {
        val wakeLock =
            monitorWakeLock

        if (
            wakeLock !=
            null &&
            wakeLock.isHeld
        ) {
            runCatching {
                wakeLock.release()
            }
        }

        ContinuousMonitoringStatus
            .markWakeLock(
                applicationContext,
                false
            )
    }

    private fun scheduleRecentHistoryRetry(
        failure: String
    ) {
        historyRetryJob
            ?.cancel()

        HistoryAutoRecoveryStatus
            .retryScheduled(
                applicationContext,
                "F002 sync failed • retrying automatically in 30 sec • $failure"
            )

        historyRetryJob =
            serviceScope.launch(
                Dispatchers.IO
            ) {
                delay(
                    RECENT_RECOVERY_RETRY_MS
                )

                HistoryAutoRecoveryStatus
                    .requested(
                        applicationContext,
                        "Retrying recent F002 history sync…"
                    )

                forceRecentHistoryRecovery(
                    ignoreThrottle =
                        true
                )
            }
    }

    private fun autoAttemptKey(
        serial: String
    ): String =
        "history_auto_attempt_${
            serial.uppercase()
        }"

    private fun autoUnresolvedSignatureKey(
        serial: String
    ): String =
        "history_auto_unresolved_signature_${
            serial.uppercase()
        }"

    private fun autoUnresolvedAtKey(
        serial: String
    ): String =
        "history_auto_unresolved_at_${
            serial.uppercase()
        }"

    private fun evaluateDisconnected() {
        val alarms = AlarmPreferences.load(this)
        val prefs = getSharedPreferences(
            APP_PREFS,
            Context.MODE_PRIVATE
        )

        if (!alarms.disconnectedEnabled) {
            if (prefs.getBoolean(KEY_DISCONNECTED_ACTIVE, false)) {
                clearDisconnectedState()
            }
            return
        }

        val elapsed =
            System.currentTimeMillis() - lastReadingAtMs

        val delayMs =
            alarms.disconnectedMinutes
                .coerceIn(2, 60)
                .toLong() * 60_000L

        val active =
            prefs.getBoolean(KEY_DISCONNECTED_ACTIVE, false)

        if (elapsed >= delayMs && !active) {
            AlarmNotifications.notifyDisconnected(
                this,
                selectedSerial,
                alarms.disconnectedMinutes
            )

            prefs.edit()
                .putBoolean(KEY_DISCONNECTED_ACTIVE, true)
                .apply()
        }
    }

    private fun clearDisconnectedState() {
        val prefs = getSharedPreferences(
            APP_PREFS,
            Context.MODE_PRIVATE
        )

        if (prefs.getBoolean(KEY_DISCONNECTED_ACTIVE, false)) {
            AlarmNotifications.clearDisconnected(this)
        }

        prefs.edit()
            .putBoolean(KEY_DISCONNECTED_ACTIVE, false)
            .apply()
    }

    override fun onTaskRemoved(
        rootIntent: Intent?
    ) {
        /*
         * Clearing AiDEX X from Recent Apps must not stop CGM monitoring.
         * The service is intentionally independent of the Activity task.
         */
        ContinuousMonitoringStatus
            .markTaskRemoved(
                this
            )

        super.onTaskRemoved(
            rootIntent
        )
    }

    private fun publishToRing(
        reading: AidexReading,
        force: Boolean = false
    ) {
        synchronized(ringPublishLock) {
            if (!getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                    .getString("selected_sensor_serial", null).equals(reading.serial, true)) return
            val last =
                lastRingReading

            /*
             * Serialize publishes and only ever send a strictly newer sensor
             * minute. The F003 live stream can deliver a burst of out-of-order
             * readings; without this the ring bounces between old minutes.
             */
            if (
                !force &&
                last != null &&
                reading.serial.equals(last.serial, true) && reading.sensorMinute <=
                    last.sensorMinute
            ) {
                return
            }

            val prefs =
                getSharedPreferences(
                    APP_PREFS,
                    Context.MODE_PRIVATE
                )

        if (
            !prefs.getBoolean(
                "glucoring_enabled",
                true
            )
        ) {
            glucoRing.setEnabled(false)
            return
        }

        glucoRing.setEnabled(true)

        /*
         * Use the most recent calibration directly (the same policy as the
         * dashboard hero) so the ring never falls back to a raw value after a
         * phone clock correction.
         */
        val events =
            historyDb.loadCalibrations(
                selectedSerial
            )

        val ringMgDl =
            Math.round(
                CalibrationTimeline.applyLatestMgDl(
                    reading.glucoseMgDl
                        .toDouble(),
                    events
                )
            )
                .toInt()

        val mmol =
            (
                prefs.getString(
                    "glucose_unit",
                    GlucoseUnit.MMOL_L.name
                ) ?: GlucoseUnit.MMOL_L.name
            ) == GlucoseUnit.MMOL_L.name

        val lowMgDl =
            Math.round(
                (
                    prefs.getString(
                        "low_glucose_mmol",
                        null
                    )?.toDoubleOrNull() ?: 3.9
                ) * GlucoseUnit.MG_DL_PER_MMOL_L
            )
                .toInt()

        val highMgDl =
            Math.round(
                (
                    prefs.getString(
                        "high_glucose_mmol",
                        null
                    )?.toDoubleOrNull() ?: 10.0
                ) * GlucoseUnit.MG_DL_PER_MMOL_L
            )
                .toInt()

        glucoRing.publishReading(
            glucoseMgDl =
                ringMgDl,
            trendRaw =
                reading.trendRaw,
            quality =
                reading.quality,
            sensorMinute =
                reading.sensorMinute,
            valid =
                reading.valid,
            mmol =
                mmol,
            lowMgDl =
                lowMgDl,
            highMgDl =
                highMgDl,
            receivedAtMs = reading.receivedAtMs,
            insulinPacket = com.aidexx.reader.ringInsulinPacket(
                if (com.aidexx.reader.RingProfiles.insulin(applicationContext))
                    runCatching { historyDb.loadAllNotes() }.getOrNull() else null,
                System.currentTimeMillis(), com.aidexx.reader.RingProfiles.insulin(applicationContext)
            )
        )

            lastRingReading =
                reading
        }
    }

    override fun onDestroy() {
        ContinuousMonitoringStatus
            .markStopped(
                this,
                "service_destroyed"
            )

        scanner.stop()

        replacementTarget = null
        replacementStateJob?.cancel()
        replacementGatt.close()
        liveGatt.close()

        glucoRing.stop()

        getSharedPreferences(
            APP_PREFS,
            Context.MODE_PRIVATE
        )
            .unregisterOnSharedPreferenceChangeListener(
                ringPrefsListener
            )

        releaseMonitoringWakeLock()

        historyBackfill.cancel()

        sensorJob?.cancel()
        disconnectedJob?.cancel()
        watchdogJob?.cancel()
        backfillStateJob?.cancel()
        liveGattStateJob?.cancel()
        historyRetryJob?.cancel()
        ringKeepAliveJob?.cancel()

        serviceScope.cancel()
        historyDb.close()

        super.onDestroy()
    }

    override fun onBind(
        intent: Intent?
    ): IBinder? =
        null

    companion object {
        private const val APP_PREFS = "aidexx_reader"
        private const val KEY_LOW_ACTIVE = "alarm_state_low_active"
        private const val KEY_HIGH_ACTIVE = "alarm_state_high_active"
        private const val KEY_DISCONNECTED_ACTIVE =
            "alarm_state_disconnected_active"

        const val EXTRA_START_REASON =
            "monitor_start_reason"

        const val ACTION_FORCE_HISTORY_RECOVERY =
            "com.aidexx.reader.action.FORCE_HISTORY_RECOVERY"

        private const val DISCONNECT_CHECK_MS =
            30_000L

        private const val RING_KEEP_ALIVE_MS =
            30_000L

        private const val WATCHDOG_INTERVAL_MS =
            30_000L

        private const val BLE_PACKET_STALE_RESTART_MS =
            2L * 60L * 1000L

        private const val LIVE_GATT_PACKET_STALE_MS =
            2L * 60L * 1000L

        private const val FRESH_GLUCOSE_WINDOW_MS =
            3L * 60L * 1000L

        private const val SENSOR_WARMUP_DURATION_MS =
            60L * 60L * 1000L

        /*
         * Longer than AidexLiveGattClient's 90-second first-current timeout.
         * This prevents the service watchdog from continuously resetting a
         * secure session while it is legitimately waiting for F003.
         */
        private const val POST_WARMUP_GATT_NUDGE_INTERVAL_MS =
            2L * 60L * 1000L

        private const val FORCE_RECOVERY_MIN_INTERVAL_MS =
            45_000L

        private const val RECENT_RECOVERY_RETRY_MS =
            30_000L

        private const val RECENT_RECOVERY_WINDOW_MINUTES =
            120

        private const val RECENT_RECOVERY_HOURS =
            2

        private const val HISTORY_SCANNER_SETTLE_MS =
            350L

        private const val HISTORY_SCANNER_RESUME_MS =
            400L

        private const val FIRST_RECOVERABLE_SENSOR_MINUTE =
            60

        private const val AUTO_RECOVERY_WINDOW_MINUTES =
            72 * 60

        private const val AUTO_RECOVERY_GRACE_MINUTES =
            2

        private const val AUTO_RECOVERY_MIN_GAP_MINUTES =
            3

        private const val AUTO_GAP_CHECK_INTERVAL_MS =
            30_000L

        private const val AUTO_RECOVERY_RETRY_COOLDOWN_MS =
            2L * 60L * 1000L

        private const val AUTO_UNRESOLVED_SUPPRESSION_MS =
            6L * 60L * 60L * 1000L

        private val ACTIVE_BACKFILL_STAGES =
            setOf(
                HistoryBackfillStage
                    .CONNECTING,
                HistoryBackfillStage
                    .DISCOVERING,
                HistoryBackfillStage
                    .CONFIGURING,
                HistoryBackfillStage
                    .REQUESTING,
                HistoryBackfillStage
                    .RECEIVING
            )
    }
}
