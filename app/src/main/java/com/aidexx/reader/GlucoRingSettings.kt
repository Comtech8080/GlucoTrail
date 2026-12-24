package com.aidexx.reader

import android.content.Context
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.UUID
import java.util.Locale
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aidexx.reader.data.GlucoseNote
import java.util.Calendar
import kotlin.math.roundToInt

val ringLayouts = listOf("Classic", "Glucose + Insulin", "Dual Ring", "Large Numbers", "Dashboard", "Minimal Night")

data class RingProfile(
    val day: Int = 0, val night: Int = 5, val brightness: Int = 80,
    val dim: Int = 15, val autoNight: Boolean = false,
    val start: Int = 88, val end: Int = 28, val rotation: Int = 0
) {
    fun wire(id: Long): ByteArray = byteArrayOf(
        3, id.toByte(), (id shr 8).toByte(), (id shr 16).toByte(), (id shr 24).toByte(),
        (day or (night shl 3) or (if (autoNight) 64 else 0)).toByte(),
        brightness.toByte(), dim.toByte(), start.toByte(), end.toByte(), rotation.toByte(), 0
    )
}

object RingProfiles {
    private fun prefs(context: Context) = context.getSharedPreferences("glucoring_profiles", Context.MODE_PRIVATE)
    fun ids(context: Context) = prefs(context).getStringSet("ids", emptySet()).orEmpty().sorted()
    fun load(context: Context, id: String): RingProfile {
        val p = prefs(context)
        return RingProfile(p.getInt("$id.day", 0), p.getInt("$id.night", 5),
            p.getInt("$id.brightness", 80), p.getInt("$id.dim", 15), p.getBoolean("$id.auto", false),
            p.getInt("$id.start", 88), p.getInt("$id.end", 28), p.getInt("$id.rotation", 0))
    }
    fun save(context: Context, id: String, profile: RingProfile) {
        val p = prefs(context)
        p.edit().putStringSet("ids", ids(context).toSet() + listOf(id).filter { it.isNotBlank() })
            .putInt("$id.day", profile.day).putInt("$id.night", profile.night)
            .putInt("$id.brightness", profile.brightness).putInt("$id.dim", profile.dim)
            .putBoolean("$id.auto", profile.autoNight).putInt("$id.start", profile.start)
            .putInt("$id.end", profile.end).putInt("$id.rotation", profile.rotation).apply()
    }
    fun insulin(context: Context) = prefs(context).getBoolean("insulin", false)
    fun setInsulin(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean("insulin", enabled).apply()
    fun packets(context: Context) = ids(context).mapNotNull { id ->
        id.toLongOrNull(16)?.let { load(context, id).wire(it) }
    }
}

/** Display-only approximation based on logged fast-acting doses and their saved durations.
 * Linear decay is NOT a pharmacokinetic model; it must never be used for dosing.
 * Unknown recent durations, invalid data, or disabled sharing produce unavailable. */
fun ringInsulinPacket(notes: List<GlucoseNote>?, now: Long, enabled: Boolean): ByteArray {
    val calendar = Calendar.getInstance().apply { timeInMillis = now }
    val localMinute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    val known = enabled && notes != null && notes.none {
        it.hasFastInsulin && it.timestampMs <= now && now - it.timestampMs < 360 * 60_000L &&
            (it.fastInsulinActionMinutes !in insulinActionOptions || !it.fastInsulinUnits.isFinite())
    }
    val doses = if (known) activeInsulinDoses(notes!!, now) else emptyList()
    val units = doses.sumOf { it.note.fastInsulinUnits * it.remainingMs(now) / (it.note.fastInsulinActionMinutes!! * 60_000.0) }
    val valid = known && units.isFinite() && units >= 0 && units <= 6553.4
    val tenths = if (valid) (units * 10).roundToInt() else 0
    val minutes = if (valid) ((doses.maxOfOrNull { it.remainingMs(now) } ?: 0L) + 59_999L) / 60_000L else 0L
    return byteArrayOf(2, (if (valid) 1 else 0).toByte(), tenths.toByte(), (tenths shr 8).toByte(),
        minutes.toByte(), (minutes shr 8).toByte(), localMinute.toByte(), (localMinute shr 8).toByte(), 0, 0, 0, 0)
}

private val discoveryUuid = ParcelUuid(UUID.fromString("4fafc202-1fb5-459e-8fcc-c5c9c331914b"))

@SuppressLint("MissingPermission")
@Composable
fun RingDisplaySettings() {
    val context = LocalContext.current
    var ids by remember { mutableStateOf(RingProfiles.ids(context)) }
    var id by remember { mutableStateOf(ids.firstOrNull().orEmpty()) }
    var newId by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf(RingProfiles.load(context, id)) }
    var insulin by remember { mutableStateOf(RingProfiles.insulin(context)) }
    var scanning by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var scanMessage by remember { mutableStateOf("") }
    fun update(p: RingProfile) { profile = p; RingProfiles.save(context, id, p) }
    fun selectDisplay(value: String) {
        if (value !in ids && ids.size >= 8) { scanMessage = "Maximum of eight display profiles."; return }
        val seed = if (value in ids) RingProfiles.load(context, value) else RingProfiles.load(context, "")
        RingProfiles.save(context, value, seed)
        id = value; profile = seed; ids = RingProfiles.ids(context); newId = ""
    }
    LaunchedEffect(scanning) {
        if (scanning) { delay(10_000); scanning = false; scanMessage = "Scan complete. If no display appears, check firmware or enter its Ring ID." }
    }
    DisposableEffect(scanning) {
        val handler = Handler(Looper.getMainLooper())
        val scanner = if (scanning) runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner }.getOrNull() else null
        var active = scanning
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val data = result.scanRecord?.getServiceData(discoveryUuid) ?: return
                if (data.size != 5 || data[0].toInt() != 1) return
                val value = (1..4).fold(0L) { acc, i -> acc or ((data[i].toLong() and 255) shl ((i-1)*8)) }
                val key = String.format(Locale.US, "%08X", value)
                handler.post { if (active) found = found + (key to result.rssi) }
            }
            override fun onScanFailed(errorCode: Int) {
                handler.post { if (active) { scanMessage = "Bluetooth discovery failed ($errorCode). Retry or enter Ring ID."; scanning = false } }
            }
        }
        if (scanning) {
            try {
                if (scanner == null) { scanMessage = "Bluetooth unavailable. Enable Bluetooth or enter Ring ID."; scanning = false }
                else scanner.startScan(listOf(ScanFilter.Builder().setServiceData(discoveryUuid, byteArrayOf(1), byteArrayOf(-1)).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            } catch (_: Exception) { scanMessage = "Bluetooth scan permission or connection unavailable. Enter Ring ID instead."; scanning = false }
        }
        onDispose { active = false; if (scanner != null) runCatching { scanner.stopScan(callback) } }
    }
    Text("Display profiles", style = MaterialTheme.typography.titleMedium)
    Text(if (id.isEmpty()) "Preview and configure a display now. Add a Ring ID to send settings to it." else "Settings saved for Ring $id. Broadcast sync is one-way.", style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { if (scanning) scanning = false else { found = emptyMap(); scanMessage = ""; scanning = true } }, modifier = Modifier.weight(1f)) { Text(if (scanning) "Stop scan" else "Find displays") }
    }
    if (scanMessage.isNotBlank()) Text(scanMessage, style = MaterialTheme.typography.bodySmall)
    found.entries.sortedByDescending { it.value }.forEach { (ring, rssi) ->
        OutlinedButton(onClick = { selectDisplay(ring); scanning = false }, modifier = Modifier.fillMaxWidth()) { Text("GlucoRing $ring · $rssi dBm") }
    }
    OutlinedTextField(newId, { newId = it.uppercase(Locale.US).filter { c -> c in "0123456789ABCDEF" }.take(8) }, label = { Text("Ring ID (manual fallback)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Button(onClick = { selectDisplay(newId) }, enabled = newId.matches(Regex("[0-9A-F]{8}")) && (ids.size < 8 || newId in ids)) { Text("Add / select display") }
    if (ids.isNotEmpty()) {
        RingOption("Display", listOf("Unassigned preview") + ids, if(id.isEmpty()) 0 else ids.indexOf(id)+1) {
            id = if(it==0) "" else ids[it-1]; profile = RingProfiles.load(context, id)
        }
    }
    HorizontalDivider()
    Text("Day layout", style = MaterialTheme.typography.titleMedium)
    Text("Illustrative sample readings, not live data.", style = MaterialTheme.typography.bodySmall)
    (0..5).chunked(2).forEach { pair ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { layout ->
                Card(onClick = { update(profile.copy(day = layout)) }, modifier = Modifier.weight(1f),
                    colors = CardDefaults.cardColors(containerColor = if(profile.day==layout) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        RingPreview(layout)
                        Text(ringLayouts[layout], style = MaterialTheme.typography.labelMedium)
                        if(profile.day==layout) Text("Selected", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    Text("Day brightness: ${profile.brightness}%")
    Slider(profile.brightness.toFloat(), { update(profile.copy(brightness = it.roundToInt())) }, valueRange = 5f..100f)
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Scheduled night mode", Modifier.weight(1f))
        Switch(profile.autoNight, { update(profile.copy(autoNight = it)) })
    }
    RingOption("Night layout", ringLayouts, profile.night) { update(profile.copy(night = it)) }
    Box(Modifier.width(130.dp)) { RingPreview(profile.night) }
    Text("Night brightness: ${profile.dim}%")
    Slider(profile.dim.toFloat(), { update(profile.copy(dim = it.roundToInt())) }, valueRange = 5f..100f)
    val times = (0..95).map { "%02d:%02d".format(it / 4, it % 4 * 15) }
    RingOption("Night starts", times, profile.start) { update(profile.copy(start = it)) }
    RingOption("Night ends", times, profile.end) { update(profile.copy(end = it)) }
    val rotations = listOf(0, 10, 30, 60)
    RingOption("Day layout rotation", listOf("Off", "10 seconds", "30 seconds", "60 seconds"), rotations.indexOf(profile.rotation).coerceAtLeast(0)) {
        update(profile.copy(rotation = rotations[it]))
    }
    Text("Actual backlight brightness requires a compatible PWM driver. Critical and stale warnings override dimming.", style = MaterialTheme.typography.bodySmall)
    HorizontalDivider()
    Text("Insulin broadcast", style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Share estimated insulin", Modifier.weight(1f))
        Switch(insulin, { insulin = it; RingProfiles.setInsulin(context, it) })
    }
    Text("Optional: nearby BLE receivers can read this unencrypted data. Units are a rough linear estimate of logged fast insulin, not measured insulin or a dosing tool. Countdown is until the last logged active dose ends.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RingPreview(layout: Int) {
    val green = Color(0xFF73D338)
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(Color.Black, CircleShape).border(3.dp, green, CircleShape), contentAlignment = Alignment.Center) {
        if(layout==2) Box(Modifier.fillMaxSize(.88f).border(2.dp,Color(0xFF65BAFF),CircleShape))
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            if(layout!=5) Text("→",color=green,fontSize=15.sp)
            Text("7.2",color=green,fontSize=if(layout==0||layout==3) 30.sp else 23.sp,fontWeight=FontWeight.Bold)
            Text("mmol/L",color=Color.White,fontSize=9.sp)
            if(layout==5) Text("→",color=green,fontSize=12.sp)
            if(layout==4) Text("▁▃▆▅▃",color=green,fontSize=11.sp)
            if(layout!=0) {
                Text("EST. IOB 18.5 U",color=Color(0xFF65BAFF),fontSize=9.sp)
                Text("2h 14m",color=Color.White,fontSize=9.sp)
            } else Text("IN RANGE",color=green,fontSize=9.sp)
        }
    }
}

@Composable
private fun RingOption(label: String, options: List<String>, current: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(label)
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(options[current.coerceIn(options.indices)]) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { index, option -> DropdownMenuItem(text = { Text(option) }, onClick = { open = false; onSelect(index) }) }
        }
    }
}
