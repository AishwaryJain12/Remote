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

data class FanProfile(
    val id: String,
    val name: String,
    val frequency: Int = 38000,
    val lsbFirst: Boolean = false,
    val codes: Map<FanButton, Long>
)

object NecIrEncoder {
    /** Converts a 32-bit NEC hex code into microsecond on/off pulses for ConsumerIrManager. */
    fun toPulsePattern(code: Long, lsbFirst: Boolean = false): IntArray {
        val pattern = IntArray(67)
        pattern[0] = 9000 // Header mark
        pattern[1] = 4500 // Header space

        var idx = 2
        for (i in 0 until 32) {
            val bitPos = if (lsbFirst) i else (31 - i)
            val bit = (code ushr bitPos) and 1L
            pattern[idx++] = 560
            pattern[idx++] = if (bit == 1L) 1690 else 560
        }
        pattern[66] = 560 // Trailing mark
        return pattern
    }
}

/**
 * Starter NEC test profiles for Orient / Indian BLDC fans.
 * Add verified Orient hex codes from CODES.md in selvakk2k/ha-bldc-fan-ir here if needed.
 */
val candidateProfiles = listOf(
    FanProfile(
        id = "orient_nec_00ff",
        name = "Orient Candidate 1 (NEC 0x00FF MSB)",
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
        name = "Orient Candidate 2 (NEC 0x01FE MSB)",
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
        name = "Orient Candidate 3 (NEC 0x807F MSB)",
        codes = mapOf(
            FanButton.POWER   to 0x807F807FL,
            FanButton.FS_UP   to 0x807F40BFL,
            FanButton.FS_DOWN to 0x807FC03FL,
            FanButton.MODE    to 0x807F20DFL,
            FanButton.LIGHT   to 0x807FA05FL,
            FanButton.TIMER   to 0x807F609FL,
            FanButton.REVERSE to 0x807FE01FL
        )
    ),
    FanProfile(
        id = "orient_nec_00ff_lsb",
        name = "Orient Candidate 4 (NEC 0x00FF LSB)",
        lsbFirst = true,
        codes = mapOf(
            FanButton.POWER   to 0x00FF807FL,
            FanButton.FS_UP   to 0x00FF40BFL,
            FanButton.FS_DOWN to 0x00FFC03FL,
            FanButton.MODE    to 0x00FF20DFL,
            FanButton.LIGHT   to 0x00FFA05FL,
            FanButton.TIMER   to 0x00FF609FL,
            FanButton.REVERSE to 0x00FFE01FL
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

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var savedProfileId by remember { mutableStateOf<String?>(initialSavedId) }
                    val activeProfile = candidateProfiles.find { it.id == savedProfileId }
                    val hasIr = irManager?.hasIrEmitter() == true

                    if (activeProfile == null) {
                        ProfileTesterScreen(
                            hasIr = hasIr,
                            profiles = candidateProfiles,
                            onSend = { profile, button ->
                                val code = profile.codes[button] ?: return@ProfileTesterScreen
                                sendRawNec(profile.frequency, code, profile.lsbFirst)
                            },
                            onSendCustomHex = { code, lsbFirst ->
                                sendRawNec(38000, code, lsbFirst)
                            },
                            onSave = { profile ->
                                prefs.edit().putString("saved_profile_id", profile.id).apply()
                                savedProfileId = profile.id
                                Toast.makeText(this, "Saved: ${profile.name}", Toast.LENGTH_SHORT).show()
                            }
                        )
                    } else {
                        AerosenseRemoteScreen(
                            profile = activeProfile,
                            onSend = { button ->
                                val code = activeProfile.codes[button] ?: return@AerosenseRemoteScreen
                                sendRawNec(activeProfile.frequency, code, activeProfile.lsbFirst)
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

    private fun sendRawNec(frequency: Int, hexCode: Long, lsbFirst: Boolean) {
        val manager = irManager
        if (manager == null || !manager.hasIrEmitter()) {
            Toast.makeText(this, "No IR blaster detected", Toast.LENGTH_SHORT).show()
            return
        }
        val pattern = NecIrEncoder.toPulsePattern(hexCode, lsbFirst)
        manager.transmit(frequency, pattern)
    }
}

@Composable
fun ProfileTesterScreen(
    hasIr: Boolean,
    profiles: List<FanProfile>,
    onSend: (FanProfile, FanButton) -> Unit,
    onSendCustomHex: (Long, Boolean) -> Unit,
    onSave: (FanProfile) -> Unit
) {
    var index by remember { mutableIntStateOf(0) }
    var customHex by remember { mutableStateOf("") }
    var customLsb by remember { mutableStateOf(false) }
    var hexError by remember { mutableStateOf<String?>(null) }
    val current = profiles[index]

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (hasIr) "IR Blaster Ready" else "IR Blaster Not Found",
            style = MaterialTheme.typography.labelLarge,
            color = if (hasIr) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Option ${index + 1} of ${profiles.size}",
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            text = current.name,
            style = MaterialTheme.typography.bodyMedium
        )

        Spacer(Modifier.height(24.dp))

        Button(
            onClick = { onSend(current, FanButton.POWER) },
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) {
            Text("Test Power")
        }

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { onSend(current, FanButton.FS_UP) },
                modifier = Modifier.weight(1f)
            ) { Text("FS+") }
            OutlinedButton(
                onClick = { onSend(current, FanButton.FS_DOWN) },
                modifier = Modifier.weight(1f)
            ) { Text("FS-") }
            OutlinedButton(
                onClick = { onSend(current, FanButton.LIGHT) },
                modifier = Modifier.weight(1f)
            ) { Text("Light") }
        }

        Spacer(Modifier.height(20.dp))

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

        Spacer(Modifier.height(16.dp))

        FilledTonalButton(
            onClick = { onSave(current) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("It Works — Save This Remote")
        }

        Spacer(Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        Text("Test Any 32-bit NEC Hex Code", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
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
        if (hexError != null) {
            Text(
                text = hexError!!,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { customLsb = !customLsb },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (customLsb) "Order: LSB" else "Order: MSB")
            }
            Button(
                onClick = {
                    val cleaned = customHex.trim().removePrefix("0x").removePrefix("0X")
                    val parsed = cleaned.toLongOrNull(16)
                    if (parsed != null && parsed in 0L..0xFFFFFFFFL && cleaned.isNotEmpty()) {
                        onSendCustomHex(parsed, customLsb)
                    } else {
                        hexError = "Enter a valid 32-bit hex value"
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Send Hex")
            }
        }
    }
}

@Composable
fun AerosenseRemoteScreen(
    profile: FanProfile,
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