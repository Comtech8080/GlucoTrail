package com.aidexx.reader.ble

import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import android.annotation.SuppressLint

/**
 * Broadcasts the latest glucose reading so a nearby GlucoRing can pick it up
 * by passively scanning BLE advertisements.
 *
 * Wire protocol (12 bytes of service data under [SERVICE_UUID]):
 *
 *   byte 0        version = 0x01
 *   byte 1        flags   (bit 0 = valid, bit 1 = mmol/L if set, else mg/dL)
 *   byte 2..3     glucose mg/dL, uint16 little-endian
 *   byte 4        trend raw, int8 (units of 0.1 mg/dL per minute)
 *   byte 5        quality (0..100)
 *   byte 6..7     sensor minute, uint16 little-endian
 *   byte 8..9     low limit mg/dL, uint16 little-endian
 *   byte 10..11   high limit mg/dL, uint16 little-endian
 */
@SuppressLint("MissingPermission")
class GlucoRingBleAdvertiser(private val context: Context) {

    companion object {
        val SERVICE_UUID: UUID =
            UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")

        private const val PAYLOAD_VERSION: Int = 0x01
    }

    private val advertiser: BluetoothLeAdvertiser?
        get() =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
            ?.adapter
            ?.bluetoothLeAdvertiser

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var glucose: ByteArray? = null
    private var glucoseAt = 0L
    private var extra: ByteArray? = null
    private var extraAt = 0L
    private var frame = 0
    private var profileIndex = 0
    private val tick = object : Runnable {
        override fun run() {
            if (!enabled || glucose == null) return
            val now = System.currentTimeMillis()
            val reading = glucose!!.copyOf()
            if (now - glucoseAt !in 0L..90_000L) {
                reading[1] = (reading[1].toInt() and 2).toByte()
                reading[6] = -1; reading[7] = -1
            }
            val profiles = com.aidexx.reader.RingProfiles.packets(appContext)
            val supplemental = extra?.copyOf()?.also {
                if (now - extraAt !in 0L..60_000L || !com.aidexx.reader.RingProfiles.insulin(appContext)) it[1] = 0
                val c = java.util.Calendar.getInstance()
                val minute = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
                it[6] = minute.toByte(); it[7] = (minute shr 8).toByte()
            }
            val payload = when (frame++ and 3) {
                1 -> supplemental ?: reading
                3 -> if (profiles.isNotEmpty()) profiles[(profileIndex++ and Int.MAX_VALUE) % profiles.size] else supplemental ?: reading
                else -> reading
            }
            stopAdvertising()
            handler.postDelayed({
                if (enabled && glucose != null) send(payload)
            }, 250L)
            handler.postDelayed(this, 5_000L)
        }
    }

    @Volatile
    private var enabled = true

    @Volatile
    private var activeCallback: AdvertiseCallback? = null

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) stop()
    }

    fun publishReading(
        glucoseMgDl: Int,
        trendRaw: Int,
        quality: Int,
        sensorMinute: Int,
        valid: Boolean = true,
        mmol: Boolean = false,
        lowMgDl: Int = 70,
        highMgDl: Int = 180,
        receivedAtMs: Long = System.currentTimeMillis(),
        insulinPacket: ByteArray? = null
    ) {
        if (!enabled) return

        val flags = (if (valid) 0x01 else 0x00) or (if (mmol) 0x02 else 0x00)
        val payload = byteArrayOf(
            PAYLOAD_VERSION.toByte(),
            flags.toByte(),
            (glucoseMgDl and 0xFF).toByte(),
            ((glucoseMgDl shr 8) and 0xFF).toByte(),
            trendRaw.toByte(),
            (quality and 0xFF).toByte(),
            (sensorMinute and 0xFF).toByte(),
            ((sensorMinute shr 8) and 0xFF).toByte(),
            (lowMgDl and 0xFF).toByte(),
            ((lowMgDl shr 8) and 0xFF).toByte(),
            (highMgDl and 0xFF).toByte(),
            ((highMgDl shr 8) and 0xFF).toByte()
        )

        handler.post {
            if (!enabled) return@post
            val wasIdle = glucose == null
            glucose = payload
            glucoseAt = receivedAtMs
            extra = insulinPacket?.copyOf()
            extraAt = System.currentTimeMillis()
            if (wasIdle) handler.post(tick)
        }
    }

    private fun send(payload: ByteArray) {
        val adv = try { advertiser } catch (_: SecurityException) { null } ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        val data = AdvertiseData.Builder()
            .addServiceData(ParcelUuid(SERVICE_UUID), payload)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                Log.w("GlucoRing", "Advertise failed: $errorCode; next frame will retry")
            }
        }
        activeCallback = callback
        try { adv.startAdvertising(settings, data, callback) }
        catch (e: SecurityException) { Log.w("GlucoRing", "BLE advertise permission missing") }
        catch (e: IllegalStateException) { Log.w("GlucoRing", "Bluetooth unavailable") }
    }

    fun stop() {
        handler.post {
            handler.removeCallbacksAndMessages(null)
            glucose = null
            extra = null
            stopAdvertising()
        }
    }

    private fun stopAdvertising() {
        val callback = activeCallback ?: return
        activeCallback = null
        try {
            advertiser?.stopAdvertising(callback)
        } catch (e: SecurityException) {
            Log.w("GlucoRing", "BLE advertise permission missing: ${e.message}")
        }
    }
}
