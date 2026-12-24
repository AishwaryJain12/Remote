package com.example.fanremote

import android.content.Context
import android.hardware.ConsumerIrManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class FanButton(val label: String) {
    POWER("Power"),
    FS_UP("FS+"),
    FS_DOWN("FS-"),
    MODE("MODE"),
    LIGHT("Light"),
    TIMER("Timer"),
    REVERSE("Reverse (R)")
}

enum class NecBitOrder(val label: String) {
    BYTE_LSB("Byte-LSB"), // Standard NEC wire order: B3 -> B2 -> B1 -> B0, each byte LSB-first
    FULL_MSB("Full MSB"), // Bits 31 down to 0
    FULL_LSB("Full LSB")  // Bits 0 up to 31
}

data class FanProfile(
    val id: String,
    val name: String,
    val codes: Map<FanButton, Long>
)

object NecIrEncoder {
    /** Converts a 32-bit NEC hex code into microsecond mark/space pulses for ConsumerIrManager. */
    fun toPulsePattern(
        code: Long,
        bitOrder: NecBitOrder = NecBitOrder.BYTE_LSB,
        includeRepeat: Boolean = true
    ): IntArray {
        val frame = IntArray(67)
        frame[0] = 9000 // Header mark
        frame[1] = 4500 // Header space

        var idx = 2
        when (bitOrder) {
            NecBitOrder.BYTE_LSB -> {
                for (byteIdx in 3 downTo 0) {
                    val b = (code ushr (byteIdx * 8)) and 0xFFL
                    for (bitIdx in 0 until 8) {
                        val bit = (b ushr bitIdx) and 1L
                        frame[idx++] = 560
                        frame[idx++] = if (bit == 1L) 1690 else 560
                    }
                }
            }
            NecBitOrder.FULL_MSB -> {
                for (i in 0 until 32) {
                    val bit = (code ushr (31 - i)) and 1L
                    frame[idx++] = 560
                    frame[idx++] = if (bit == 1L) 1690 else 560
                }
            }
            NecBitOrder.FULL_LSB -> {
                for (i in 0 until 32) {
                    val bit = (code ushr i) and 1L
                    frame[idx++] = 560
                    frame[idx++] = if (bit == 1L) 1690 else 560
                }
            }
        }
        frame[66] = 560 // Trailing stop mark

        if (!includeRepeat) return frame

        // Append standard NEC repeat pulse after ~40 ms inter-frame silence
        val out = IntArray(frame.size + 4)
        frame.copyInto(out, 0)
        out[67] = 40000
        out[68] = 9000
        out[69] = 2250
        out[70] = 560
        return out
    }
}

val candidateProfiles = listOf(
    FanProfile(
        id = "orient_nec_00ff",
        name = "Orient Candidate 1 (0x00FF)",
        codes = mapOf(
            FanButton.POWER   to 0x00FF807FL,
            FanButton.FS_UP   to 0x00FF40BFL,
            FanButton.FS_DOWN to 0x00FFC03FL,
            FanButton.MODE    to 0x00FF20DFL,
            FanButton.LIGHT   to 0x00FFA05FL,
            FanButton.TIMER   to 0x00FF609FL,
            FanButton.REVERSE to 0x00FFE01FL
        )
    ),
    FanProfile(
        id = "orient_nec_01fe",
        name = "Orient Candidate 2 (0x01FE)",
        codes = mapOf(
            FanButton.POWER   to 0x01FE48B7L,
            FanButton.FS_UP   to 0x01FE58A7L,
            FanButton.FS_DOWN to 0x01FE7887L,
            FanButton.MODE    to 0x01FE807FL,
            FanButton.LIGHT   to 0x01FE40BFL,
            FanButton.TIMER   to 0x01FEC03FL,
            FanButton.REVERSE to 0x01FE20DFL
        )
    ),
    FanProfile(
        id = "orient_nec_807f",
        name = "Orient Candidate 3 (0x807F)",
        codes = mapOf(
            FanButton.POWER   to 0x807F807FL,
            FanButton.FS_UP   to 0x807F40BFL,
            FanButton.FS_DOWN to 0x807FC03FL,
            FanButton.MODE    to 0x807F20DFL,
            FanButton.LIGHT   to 0x807FA05FL,
            FanButton.TIMER   to 0x807F609FL,
            FanButton.REVERSE to 0x807FE01FL
        )
    )
)

class MainActivity : ComponentActivity() {
    private var irManager: ConsumerIrManager? = null
    private val prefs by lazy { getSharedPreferences("fan_remote_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        irManager = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

        val initialSavedId = prefs.getString("saved_profile_id", null)
        val initialFreq = prefs.getInt("saved_freq", 38000)
        val initialOrderName = prefs.getString("saved_bit_order", NecBitOrder.BYTE_LSB.name)
        val initialOrder = NecBitOrder.entries.find { it.name == initialOrderName } ?: NecBitOrder.BYTE_LSB
        val initialRepeat = prefs.getBoolean("saved_repeat", true)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var savedProfileId by remember { mutableStateOf(initialSavedId) }
                    var savedFreq by remember { mutableIntStateOf(initialFreq) }
                    var savedOrder by remember { mutableStateOf(initialOrder) }
                    var savedRepeat by remember { mutableStateOf(initialRepeat) }

                    val hasIr = irManager?.hasIrEmitter() == true
                    val statusText = remember(hasIr) {
                        if (!hasIr) {
                            "IR Blaster Not Found"
                        } else {
                            val ranges = try { irManager?.carrierFrequencies } catch (_: Exception) { null }
                            val text = ranges?.takeIf { it.isNotEmpty() }
                                ?.joinToString(", ") { "${it.minFrequency / 1000}–${it.maxFrequency / 1000} kHz" }
                            if (text != null) "IR Blaster Ready ($text)" else "IR Blaster Ready"
                        }
                    }

                    val activeProfile = candidateProfiles.find { it.id == savedProfileId }

                    if (activeProfile == null) {
                        ProfileTesterScreen(
                            hasIr = hasIr,
                            statusText = statusText,
                            profiles = candidateProfiles,
                            onSendNec = { code, freq, order, repeat ->
                                val pattern = NecIrEncoder.toPulsePattern(code, order, repeat)
                                sendPattern(freq, pattern)
                            },
                            onSendRaw = { freq, pattern ->
                                sendPattern(freq, pattern)
                            },
                            onSave = { profile, freq, order, repeat ->
                                prefs.edit()
                                    .putString("saved_profile_id", profile.id)
                                    .putInt("saved_freq", freq)
                                    .putString("saved_bit_order", order.name)
                                    .putBoolean("saved_repeat", repeat)
                                    .apply()
                                savedProfileId = profile.id
                                savedFreq = freq
                                savedOrder = order
                                savedRepeat = repeat
                                Toast.makeText(this, "Saved: ${profile.name}", Toast.LENGTH_SHORT).show()
                            }
                        )
                    } else {
                        AerosenseRemoteScreen(
                            onSend = { button ->
                                val code = activeProfile.codes[button] ?: return@AerosenseRemoteScreen
                                val pattern = NecIrEncoder.toPulsePattern(code, savedOrder, savedRepeat)
                                sendPattern(savedFreq, pattern)
                            },
                            onChangeProfile = {
                                prefs.edit().remove("saved_profile_id").apply()
                                savedProfileId = null
                            }
                        )
                    }
                }
            }
        }
    }

    private fun sendPattern(frequency: Int, pattern: IntArray) {
        val manager = irManager
        if (manager == null || !manager.hasIrEmitter()) {
            Toast.makeText(this, "No IR blaster detected", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            manager.transmit(frequency, pattern)
        } catch (e: Exception) {
            Toast.makeText(this, "Transmit failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
fun ProfileTesterScreen(
    hasIr: Boolean,
    statusText: String,
    profiles: List<FanProfile>,
    onSendNec: (Long, Int, NecBitOrder, Boolean) -> Unit,
    onSendRaw: (Int, IntArray) -> Unit,
    onSave: (FanProfile, Int, NecBitOrder, Boolean) -> Unit
) {
    val bitOrders = NecBitOrder.entries
    val frequencies = listOf(38000, 36000, 40000)

    var index by remember { mutableIntStateOf(0) }
    var orderIdx by remember { mutableIntStateOf(0) }
    var freqIdx by remember { mutableIntStateOf(0) }
    var includeRepeat by remember { mutableStateOf(true) }

    var customHex by remember { mutableStateOf("") }
    var hexError by remember { mutableStateOf<String?>(null) }

    var rawInput by remember { mutableStateOf("") }
    var rawError by remember { mutableStateOf<String?>(null) }

    val current = profiles[index]
    val selectedOrder = bitOrders[orderIdx]
    val selectedFreq = frequencies[freqIdx]

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelLarge,
            color = if (hasIr) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Option ${index + 1} of ${profiles.size}",
            style = MaterialTheme.typography.headlineSmall
        )
        Text(text = current.name, style = MaterialTheme.typography.bodyMedium)

        Spacer(Modifier.height(16.dp))

        // Signal encoding toggles (shared by candidate buttons, custom hex, and save)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { orderIdx = (orderIdx + 1) % bitOrders.size },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                modifier = Modifier.weight(1.2f)
            ) { Text(selectedOrder.label, fontSize = 12.sp) }

            OutlinedButton(
                onClick = { freqIdx = (freqIdx + 1) % frequencies.size },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f)
            ) { Text("${selectedFreq / 1000} kHz", fontSize = 12.sp) }

            OutlinedButton(
                onClick = { includeRepeat = !includeRepeat },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f)
            ) { Text(if (includeRepeat) "Rep: ON" else "Rep: OFF", fontSize = 12.sp) }
        }

        Spacer(Modifier.height(16.dp))

        Button(
            onClick = {
                current.codes[FanButton.POWER]?.let { onSendNec(it, selectedFreq, selectedOrder, includeRepeat) }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("Test Power") }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    current.codes[FanButton.FS_UP]?.let { onSendNec(it, selectedFreq, selectedOrder, includeRepeat) }
                },
                modifier = Modifier.weight(1f)
            ) { Text("FS+") }
            OutlinedButton(
                onClick = {
                    current.codes[FanButton.FS_DOWN]?.let { onSendNec(it, selectedFreq, selectedOrder, includeRepeat) }
                },
                modifier = Modifier.weight(1f)
            ) { Text("FS-") }
            OutlinedButton(
                onClick = {
                    current.codes[FanButton.LIGHT]?.let { onSendNec(it, selectedFreq, selectedOrder, includeRepeat) }
                },
                modifier = Modifier.weight(1f)
            ) { Text("Light") }
        }

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            OutlinedButton(
                onClick = { index = (index - 1 + profiles.size) % profiles.size }
            ) { Text("Previous") }
            OutlinedButton(
                onClick = { index = (index + 1) % profiles.size }
            ) { Text("Next Option") }
        }

        Spacer(Modifier.height(12.dp))

        FilledTonalButton(
            onClick = { onSave(current, selectedFreq, selectedOrder, includeRepeat) },
            modifier = Modifier.fillMaxWidth()
        ) { Text("It Works — Save This Remote") }

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(14.dp))

        Text("Test Any 32-bit NEC Hex Code", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = customHex,
            onValueChange = {
                customHex = it
                hexError = null
            },
            label = { Text("e.g. 0x00FF807F") },
            singleLine = true,
            isError = hexError != null,
            modifier = Modifier.fillMaxWidth()
        )
        val hexErr = hexError
        if (hexErr != null) {
            Text(hexErr, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                val cleaned = customHex.trim().removePrefix("0x").removePrefix("0X")
                val parsed = cleaned.toLongOrNull(16)
                if (parsed != null && parsed in 0L..0xFFFFFFFFL && cleaned.isNotEmpty()) {
                    onSendNec(parsed, selectedFreq, selectedOrder, includeRepeat)
                } else {
                    hexError = "Enter a valid 32-bit hex value"
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Send Hex (${selectedOrder.label}, ${selectedFreq / 1000} kHz)") }

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(14.dp))

        Text("Test Raw Microsecond Timings", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = rawInput,
            onValueChange = {
                rawInput = it
                rawError = null
            },
            label = { Text("e.g. 9000, 4500, 560, 560, ...") },
            maxLines = 3,
            isError = rawError != null,
            modifier = Modifier.fillMaxWidth()
        )
        val rawErr = rawError
        if (rawErr != null) {
            Text(rawErr, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                val tokens = rawInput.trim().split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
                val values = tokens.mapNotNull { it.toIntOrNull() }
                val totalUs = values.sumOf { it.toLong() }
                if (tokens.isEmpty() || values.size != tokens.size || values.any { it <= 0 }) {
                    rawError = "Enter positive integers separated by commas or spaces"
                } else if (totalUs >= 2_000_000L) {
                    rawError = "Total duration must be under 2 seconds"
                } else {
                    onSendRaw(selectedFreq, values.toIntArray())
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Send Raw (${selectedFreq / 1000} kHz)") }
    }
}

@Composable
fun AerosenseRemoteScreen(
    onSend: (FanButton) -> Unit,
    onChangeProfile: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var showResetDialog by remember { mutableStateOf(false) }

    fun press(button: FanButton) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onSend(button)
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Switch Remote Profile?") },
            text = { Text("This returns to the setup screen to test other codes.") },
            confirmButton = {
                TextButton(onClick = {
                    showResetDialog = false
                    onChangeProfile()
                }) { Text("Yes, Re-test") }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) { Text("Cancel") }
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFEAEAEA))
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(48.dp),
            color = Color.White,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color(0xFFFF6A00),
                    modifier = Modifier.size(64.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("FAN", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    }
                }

                Spacer(Modifier.height(4.dp))

                Button(
                    onClick = { press(FanButton.FS_UP) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(0.75f).height(60.dp)
                ) {
                    Text("▲  Speed +", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { press(FanButton.LIGHT) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("Light", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }

                    Button(
                        onClick = { press(FanButton.MODE) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                        shape = CircleShape,
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("MODE", fontSize = 15.sp, fontWeight = FontWeight.Bold) }

                    Button(
                        onClick = { press(FanButton.TIMER) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("Timer", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                }

                Button(
                    onClick = { press(FanButton.FS_DOWN) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(0.75f).height(60.dp)
                ) {
                    Text("▼  Speed -", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                }

                Spacer(Modifier.height(8.dp))

                Button(
                    onClick = { press(FanButton.REVERSE) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF444444)),
                    shape = CircleShape,
                    modifier = Modifier.size(76.dp)
                ) {
                    Text("R", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                }

                Button(
                    onClick = { press(FanButton.POWER) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                    shape = CircleShape,
                    modifier = Modifier.size(92.dp)
                ) {
                    Text("PWR", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                }

                TextButton(onClick = { showResetDialog = true }) {
                    Text("Change Remote", fontSize = 12.sp, color = Color.Gray)
                }
            }
        }
    }
}