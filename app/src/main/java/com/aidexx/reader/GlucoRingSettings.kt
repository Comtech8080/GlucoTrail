package com.aidexx.reader

import android.content.Context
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
        p.edit().putStringSet("ids", ids(context).toSet() + id)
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

@Composable
fun RingDisplaySettings() {
    val context = LocalContext.current
    var ids by remember { mutableStateOf(RingProfiles.ids(context)) }
    var id by remember { mutableStateOf(ids.firstOrNull().orEmpty()) }
    var newId by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf(RingProfiles.load(context, id)) }
    var insulin by remember { mutableStateOf(RingProfiles.insulin(context)) }
    fun update(p: RingProfile) { profile = p; RingProfiles.save(context, id, p) }
    Text("Insulin broadcast", style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Share estimated insulin", Modifier.weight(1f))
        Switch(insulin, { insulin = it; RingProfiles.setInsulin(context, it) })
    }
    Text("Optional: nearby BLE receivers can read this unencrypted data. Units are a rough linear estimate of logged fast insulin, not measured insulin or a dosing tool. Countdown is until the last logged active dose ends.", style = MaterialTheme.typography.bodySmall)
    HorizontalDivider()
    Text("Display profiles", style = MaterialTheme.typography.titleMedium)
    Text("Enter the 8-digit hexadecimal Ring ID shown in the ESP32 serial monitor at boot. Changes sync automatically while broadcasting.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(newId, { newId = it.uppercase().take(8) }, label = { Text("Ring ID") }, singleLine = true)
    Button(onClick = {
        id = newId; profile = RingProfiles.load(context, id)
        RingProfiles.save(context, id, profile); ids = RingProfiles.ids(context); newId = ""
    }, enabled = newId.matches(Regex("[0-9A-F]{8}")) && (ids.size < 8 || newId in ids)) { Text("Add / select display") }
    if (ids.isNotEmpty()) {
        RingOption("Display", ids, ids.indexOf(id).coerceAtLeast(0)) { id = ids[it]; profile = RingProfiles.load(context, id) }
        RingOption("Day layout", ringLayouts, profile.day) { update(profile.copy(day = it)) }
        Text("Day brightness: ${profile.brightness}%")
        Slider(profile.brightness.toFloat(), { update(profile.copy(brightness = it.roundToInt())) }, valueRange = 5f..100f)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Scheduled night mode")
            Switch(profile.autoNight, { update(profile.copy(autoNight = it)) })
        }
        if (profile.autoNight) {
            RingOption("Night layout", ringLayouts, profile.night) { update(profile.copy(night = it)) }
            Text("Night brightness: ${profile.dim}%")
            Slider(profile.dim.toFloat(), { update(profile.copy(dim = it.roundToInt())) }, valueRange = 5f..100f)
            val times = (0..95).map { "%02d:%02d".format(it / 4, it % 4 * 15) }
            RingOption("Night starts", times, profile.start) { update(profile.copy(start = it)) }
            RingOption("Night ends", times, profile.end) { update(profile.copy(end = it)) }
        }
        val rotations = listOf(0, 10, 30, 60)
        RingOption("Day layout rotation", listOf("Off", "10 seconds", "30 seconds", "60 seconds"), rotations.indexOf(profile.rotation).coerceAtLeast(0)) {
            update(profile.copy(rotation = rotations[it]))
        }
        Text("Actual brightness requires a PWM-capable backlight connection. Otherwise the firmware dims display colours; critical and stale warnings remain visible.", style = MaterialTheme.typography.bodySmall)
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
