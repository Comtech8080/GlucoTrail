package com.aidexx.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.aidexx.reader.data.SensorOverlapComparison
import com.aidexx.reader.data.SensorComparisonAssist
import com.aidexx.reader.data.CalibrationTimeline
import com.aidexx.reader.protocol.AidexReading
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

private data class PendingReplacementAdjustment(
    val pair: SensorOverlapComparison.PairedReading,
    val bloodMgDl: Int
)

/**
 * An independent comparison page. Automatic alignment estimates are read-only.
 * Only an explicitly confirmed, fresh fingerstick can create an app adjustment.
 */
@Composable
fun DualSensorScreen(vm: AidexViewModel, onStartReplacement: () -> Unit) {
    val selected by vm.selectedSerial.collectAsState()
    val replacement by vm.replacementSerial.collectAsState()
    val priorPrimary by vm.overlapOldSerial.collectAsState()
    val recordedReplacement by vm.overlapNewSerial.collectAsState()
    val oldSerial = priorPrimary ?: selected
    val newSerial = replacement ?: recordedReplacement
    val calibrationHistory by vm.overlapCalibrations.collectAsState()
    val history by vm.historyBySerial.collectAsState()
    val comparison by vm.overlapComparison.collectAsState()
    val autoHandover by vm.autoHandoverEnabled.collectAsState()
    val units by vm.glucoseUnit.collectAsState()
    val autoComparison by vm.automaticOverlapComparison.collectAsState()
    var graphMode by remember { mutableStateOf(2) }
    var hours by remember { mutableIntStateOf(6) }
    var fingerstick by remember(selected, replacement, units) { mutableStateOf("") }
    var pendingAdjustment by remember(selected, replacement, units) {
        mutableStateOf<PendingReplacementAdjustment?>(null)
    }
    var status by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val old = history[oldSerial?.uppercase()].orEmpty()
    val next = history[newSerial?.uppercase()].orEmpty()
    val activePrimary = selected
    val activeReplacement = replacement
    val primaryAdjustments = calibrationHistory[activePrimary?.uppercase()].orEmpty()
    val replacementAdjustments = calibrationHistory[activeReplacement?.uppercase()].orEmpty()
    val alignment = remember(activePrimary, activeReplacement, old, next, primaryAdjustments, nowMs, autoComparison) {
        if (autoComparison && activePrimary != null && activeReplacement != null &&
            activePrimary.equals(oldSerial, true) && activeReplacement.equals(newSerial, true)) {
            SensorComparisonAssist.compare(
                old, next, activePrimary, activeReplacement, System.currentTimeMillis(), primaryAdjustments
            )
        } else null
    }

    LaunchedEffect(selected, replacement, oldSerial, newSerial) {
        while (true) {
            nowMs = System.currentTimeMillis()
            vm.refreshOverlapComparison()
            delay(30_000L)
        }
    }

    /*
     * Show how much warm-up time remains for the replacement sensor until it
     * produces its first verified post-warmup reading.
     */
    val newSensorWarmupRemainingMinutes: Int? =
        if (
            newSerial == null ||
            next.any { it.valid && it.crcValid && !it.isWarmup }
        ) {
            null
        } else {
            vm.sensorActivationStartedAt(newSerial)?.let { startedAtMs ->
                val remainingMs =
                    startedAtMs +
                        60L * 60_000L -
                        nowMs
                (remainingMs / 60_000L)
                    .toInt()
                    .takeIf { it > 0 }
            }
        }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Dual sensor monitoring", style = MaterialTheme.typography.headlineSmall)
        Text("The old sensor stays primary until you switch or automatic handover confirms a ready replacement.")
        Text("Current primary: ${selected ?: "None"}")
        Text("Old sensor: ${oldSerial ?: "None"}")
        Text("New sensor: ${newSerial ?: "Not configured"}")
        if (newSerial == selected && newSerial != null) {
            Text("Handover completed: new sensor is primary.")
            vm.handoverCompletedAt()?.let {
                Text("Automatic handover: ${DateFormat.getDateTimeInstance().format(Date(it))}")
            }
        }
        Button(onClick = onStartReplacement, enabled = selected != null && replacement == null) {
            Text("Add / activate replacement sensor")
        }
        if (replacement != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val newSerial = replacement ?: return@OutlinedButton
                    if (SensorOverlapComparison.replacementReady(next, System.currentTimeMillis())) {
                        vm.selectSensor(newSerial)
                        vm.clearReplacementSensor()
                        status = "Replacement selected as primary."
                    } else {
                        status = "Replacement not ready. Wait for verified readings."
                    }
                }) { Text("Switch primary") }
                OutlinedButton(onClick = { vm.clearReplacementSensor() }) {
                    Text("Remove replacement")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Automatic handover", modifier = Modifier.weight(1f))
                Switch(checked = autoHandover, onCheckedChange = vm::setAutoHandoverEnabled)
            }
            Text("Handover status: ${vm.handoverStatus()}", style = MaterialTheme.typography.bodyMedium)
            Text("Automatic handover is enabled when you add a replacement. The dashboard expiry warning clears once the replacement has recent verified readings and returns if it is no longer ready. The old sensor stays primary until it has no valid reading for 15 minutes and the new sensor has multiple recent verified readings. Loss of Bluetooth is not proof of expiry.", style = MaterialTheme.typography.bodySmall)
        }
        status?.let { Text(it, color = MaterialTheme.colorScheme.primary) }

        if (activePrimary != null && activeReplacement != null) {
            AutomaticAlignmentCard(autoComparison, vm::setAutomaticOverlapComparison, alignment, units)
        }

        if (selected != null) {
            Text("Glucose graphs", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Old", "New", "Compare").forEachIndexed { index, label ->
                    FilterChip(selected = graphMode == index, onClick = { graphMode = index }, label = { Text(label) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2, 4, 6, 48, 72).forEach { span ->
                    FilterChip(selected = hours == span, onClick = { hours = span }, label = { Text("${span}h") })
                }
            }
            SensorOverlapGraph(
                primary = if (graphMode == 1) emptyList() else old,
                replacement = if (graphMode == 0) emptyList() else next,
                hours = hours,
                newSensorWarmupRemainingMinutes =
                    newSensorWarmupRemainingMinutes
            )
            val oldReading = old.lastOrNull { it.valid && it.crcValid && !it.isWarmup }
            val newReading = next.lastOrNull { it.valid && it.crcValid && !it.isWarmup }
            Text("Old: ${oldReading?.let { units.formatGlucoseFromMgDl(it.glucoseMgDl.toDouble()) } ?: "No valid reading"}")
            Text("New: ${newReading?.let { units.formatGlucoseFromMgDl(it.glucoseMgDl.toDouble()) } ?: "No valid reading"}")
            oldReading?.let { last ->
                Text("Old last valid reading: ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(last.receivedAtMs))}")
                vm.sensorActivationStartedAt(oldSerial)?.let { started ->
                    if (last.receivedAtMs >= started) {
                        val runtimeMinutes = (last.receivedAtMs - started) / 60_000L
                        val days = runtimeMinutes / 1440L
                        val hoursRemaining = (runtimeMinutes % 1440L) / 60L
                        Text("Observed old sensor runtime: ${days}d ${hoursRemaining}h (from recorded activation to last verified reading)")
                        val extra = runtimeMinutes - 14L * 1440L
                        if (extra > 0) Text("Observed past labelled 14 days: ${extra / 60L}h ${extra % 60L}m. Not validated for treatment use.")
                    }
                }
            }
            if (replacement != null && newReading == null && newSensorWarmupRemainingMinutes == null) {
                Text("Warm-up time elapsed or unknown. Waiting for the first verified replacement reading.",
                    color = MaterialTheme.colorScheme.error)
                vm.replacementConnectionStatus(replacement)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            newReading?.let { last ->
                Text("New last valid reading: ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(last.receivedAtMs))}")
            }
            comparison?.let { pair ->
                val msg = "Raw difference: ${units.formatGlucoseFromMgDl(pair.differenceMgDl.toDouble())} (${String.format("%.0f", pair.differencePercent)}%)"
                Text(msg, color = if (pair.significantDisagreement) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                if (pair.significantDisagreement) {
                    Text("Sensors disagree. Verify with a fingerstick meter rather than assuming either sensor is correct.", style = MaterialTheme.typography.bodySmall)
                }
                val reviewNow = System.currentTimeMillis()
                val currentPair = activePrimary != null && activeReplacement != null &&
                    pair.primary.serial.equals(activePrimary, true) &&
                    pair.replacement.serial.equals(activeReplacement, true) &&
                    SensorOverlapComparison.eligible(pair.primary, reviewNow) &&
                    SensorOverlapComparison.eligible(pair.replacement, reviewNow)
                if (currentPair) {
                    Text("Fingerstick reference", style = MaterialTheme.typography.titleMedium)
                    Text("Enter one fresh meter reading to compare both sensors. A saved app adjustment changes displayed glucose and alarm inputs, not sensor firmware.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = fingerstick,
                        onValueChange = { fingerstick = it },
                        label = { Text("Fingerstick reading (${units.label})") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                        )
                    )
                    val meterMgDl = fingerstick.trim().replace(',', '.').toDoubleOrNull()
                        ?.takeIf { it.isFinite() }
                        ?.let { units.mmolFromDisplay(it) * GlucoseUnit.MG_DL_PER_MMOL_L }
                        ?.takeIf { it in 18.0..800.0 }
                        ?.roundToInt()
                    if (meterMgDl != null) {
                        val oldDisplayedMgDl = CalibrationTimeline.applyMgDl(
                            pair.primary.glucoseMgDl.toDouble(), pair.primary.receivedAtMs, primaryAdjustments
                        )
                        Text("Primary vs meter: ${units.formatGlucoseFromMgDl(abs(oldDisplayedMgDl - meterMgDl))} difference")
                        Text("Replacement raw vs meter: ${units.formatGlucoseFromMgDl(abs(pair.replacement.glucoseMgDl - meterMgDl).toDouble())} difference")
                        val issue = SensorComparisonAssist.manualReferenceIssue(
                            pair.replacement, reviewNow, replacementAdjustments.maxOfOrNull { it.createdAtMs }, meterMgDl
                        )
                        issue?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        Button(
                            onClick = { pendingAdjustment = PendingReplacementAdjustment(pair, meterMgDl) },
                            enabled = issue == null
                        ) { Text("Review replacement adjustment") }
                    }
                } else if (activeReplacement != null) {
                    Text("Waiting for fresh verified readings from the current sensor pair.")
                }
            } ?: Text("Waiting for two trustworthy readings taken close together.")
            pendingAdjustment?.let { pending ->
                var confirmedFreshMeter by remember(pending) { mutableStateOf(false) }
                AlertDialog(
                    onDismissRequest = { pendingAdjustment = null },
                    title = { Text("Confirm fingerstick adjustment") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Replacement raw reading: ${units.formatGlucoseFromMgDl(pending.pair.replacement.glucoseMgDl.toDouble())}")
                            Text("Your meter: ${units.formatGlucoseFromMgDl(pending.bloodMgDl.toDouble())}")
                            Text("This app-level adjustment affects displayed glucose and alarms. It is not manufacturer sensor calibration. Follow manufacturer guidance.", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Checkbox(checked = confirmedFreshMeter, onCheckedChange = { confirmedFreshMeter = it })
                                Text("I measured this with a fingerstick in the last 5 minutes during stable glucose and followed the sensor instructions.")
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = confirmedFreshMeter,
                            onClick = {
                                val now = System.currentTimeMillis()
                                val pair = pending.pair
                                val currentSlots = pair.primary.serial.equals(vm.selectedSerial.value, true) &&
                                    pair.replacement.serial.equals(vm.replacementSerial.value, true) &&
                                    SensorOverlapComparison.eligible(pair.primary, now)
                                val issue = SensorComparisonAssist.manualReferenceIssue(
                                    pair.replacement, now, replacementAdjustments.maxOfOrNull { it.createdAtMs }, pending.bloodMgDl
                                )
                                if (currentSlots && issue == null) {
                                    vm.saveCalibration(pair.replacement, pending.bloodMgDl)
                                    status = "Fingerstick adjustment submitted."
                                    fingerstick = ""
                                } else {
                                    status = issue ?: "Sensor pair changed or reading is no longer current. Review again."
                                }
                                pendingAdjustment = null
                            }
                        ) { Text("Confirm") }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingAdjustment = null }) { Text("Cancel") }
                    }
                )
            }
            if (oldSerial != null || newSerial != null) {
                Text("Display calibration history", style = MaterialTheme.typography.titleMedium)
                listOfNotNull(oldSerial, newSerial).distinct().forEach { serial ->
                    Text("Sensor $serial")
                    val events = calibrationHistory[serial.uppercase()].orEmpty()
                    if (events.isEmpty()) Text("No saved adjustments", style = MaterialTheme.typography.bodySmall)
                    events.takeLast(5).asReversed().forEach { event ->
                        Text(
                            "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(event.createdAtMs))}: %+.1f mmol/L".format(event.offsetMmol),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
        Text("Readings from expired or unreliable sensors must not be used for treatment decisions. Confirm unexpected readings with a fingerstick meter.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AutomaticAlignmentCard(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    result: SensorComparisonAssist.Result?,
    units: GlucoseUnit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Calibration assist", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Automatic alignment comparison", modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = onEnabledChange)
            }
            if (!enabled) {
                Text("Automatic comparison paused.", style = MaterialTheme.typography.bodySmall)
            } else {
                when (result?.status) {
                    SensorComparisonAssist.Status.READY -> {
                        val ready = requireNotNull(result)
                        val difference = ready.medianDifferenceMgDl ?: 0.0
                        val direction = when {
                            difference > 0 -> "higher"
                            difference < 0 -> "lower"
                            else -> "the same"
                        }
                        Text(if (difference == 0.0) "Replacement and primary have the same typical reading" else "Replacement typically reads $direction than primary")
                        Text(
                            units.formatGlucoseFromMgDl(abs(difference)),
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Text("Primary reference: " + if (ready.usedSavedPrimaryAdjustment)
                            "includes its saved app adjustment" else "raw sensor values (no saved app adjustment in this window)",
                            style = MaterialTheme.typography.bodySmall)
                        val shift = if (units == GlucoseUnit.MMOL_L)
                            String.format("%+.1f", units.valueFromMgDl(-difference))
                        else String.format("%+.0f", -difference)
                        Text("Estimated alignment shift: $shift ${units.label} (not applied)")
                        Text("${ready.sampleCount} matched readings · ${ready.spanMinutes} min · variation ${units.formatGlucoseFromMgDl(ready.medianAbsoluteDeviationMgDl ?: 0.0)}",
                            style = MaterialTheme.typography.bodySmall)
                        if (abs(difference) >= SensorOverlapComparison.DEFAULT_DIFFERENCE_MGDL) {
                            Text("Persistent difference: check both sensors with a fingerstick.", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    SensorComparisonAssist.Status.COLLECTING ->
                        Text("Collecting stable overlap readings (${result?.sampleCount ?: 0}/${SensorComparisonAssist.MIN_PAIRS} minimum).")
                    SensorComparisonAssist.Status.WAITING_FOR_STABLE ->
                        Text("Waiting for stable trends from both sensors.")
                    SensorComparisonAssist.Status.WAITING_FOR_CURRENT, null ->
                        Text("Waiting for fresh, verified readings from both sensors.")
                }
                Text("Comparison only. The estimated alignment is never applied to readings, calibration history, alarms or GlucoRing.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SensorOverlapGraph(
    primary: List<AidexReading>,
    replacement: List<AidexReading>,
    hours: Int,
    newSensorWarmupRemainingMinutes: Int? = null
) {
    val oldColor = Color(0xFF4A90E2)
    val newColor = Color(0xFFFF9F43)
    val now = System.currentTimeMillis()
    val from = now - hours * 3_600_000L
    val old = primary.filter { it.receivedAtMs in from..now && it.valid && it.crcValid && !it.isWarmup }.sortedBy { it.receivedAtMs }
    val next = replacement.filter { it.receivedAtMs in from..now && it.valid && it.crcValid && !it.isWarmup }.sortedBy { it.receivedAtMs }
    val values = old + next
    val minimum = ((values.minOfOrNull { it.glucoseMgDl } ?: 72) - 18).coerceAtLeast(18)
    val maximum = ((values.maxOfOrNull { it.glucoseMgDl } ?: 180) + 18).coerceAtLeast(minimum + 36)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (primary.isNotEmpty()) Text("● Old sensor", color = oldColor)
                if (replacement.isNotEmpty()) Text("● New sensor", color = newColor)
            }
            if (newSensorWarmupRemainingMinutes != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "New sensor warming up • ~$newSensorWarmupRemainingMinutes min remaining",
                    color = newColor,
                    style = MaterialTheme.typography.labelMedium
                )
            }
            Canvas(Modifier.fillMaxWidth().height(205.dp)) {
                val left = 6f
                val bottom = size.height - 5f
                val x = { t: Long -> left + ((t - from).toFloat() / (now - from).toFloat()) * (size.width - 2 * left) }
                val y = { v: Int -> bottom - (v - minimum).toFloat() / (maximum - minimum).toFloat() * (size.height - 10f) }
                fun drawSeries(records: List<AidexReading>, color: Color) {
                    if (records.isEmpty()) return
                    var path = Path()
                    var previous: AidexReading? = null
                    records.forEach { reading ->
                        val px = x(reading.receivedAtMs)
                        val py = y(reading.glucoseMgDl)
                        if (previous == null || reading.receivedAtMs - previous!!.receivedAtMs > 10 * 60_000L) {
                            if (previous != null) drawPath(path, color, style = Stroke(width = 3f))
                            path = Path().apply { moveTo(px, py) }
                        } else {
                            path.lineTo(px, py)
                        }
                        drawCircle(color, radius = 3.5f, center = Offset(px, py))
                        previous = reading
                    }
                    drawPath(path, color, style = Stroke(width = 3f))
                }
                drawLine(Color.Gray.copy(alpha = .3f), Offset(left, bottom), Offset(size.width - left, bottom))
                drawSeries(old, oldColor)
                drawSeries(next, newColor)
            }
            Text("${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(from))} to now | Real readings only. Missing segments are not filled.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
