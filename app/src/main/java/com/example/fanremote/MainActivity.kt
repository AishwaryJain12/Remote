package com.example.fanremote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.ConsumerIrManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class NecBitOrder(val label: String) {
    BYTE_LSB("Byte-LSB"),       // Standard NEC wire order: B3 -> B2 -> B1 -> B0, each byte LSB-first
    SWAP_ADDR_LSB("AddrSwap"),  // B2 -> B3 -> B1 -> B0, each byte LSB-first
    FULL_MSB("Full MSB"),       // Bits 31 down to 0
    FULL_LSB("Full LSB")        // Bits 0 up to 31
}

enum class NecHeader(val label: String, val markUs: Int, val spaceUs: Int) {
    NEC("NEC 9000/4500", 9000, 4500),
    NECX("NECx 4500/4500", 4500, 4500)
}

enum class FrameMode(val label: String) {
    NEC_REPEAT("NEC Rep"),
    SINGLE("Single"),
    DOUBLE("2x Frame")
}

enum class ScanStage(val label: String) {
    BRAND_MATRIX("1. 5-Brand"),
    ADDRESS_SWEEP("2. 256-Cmd"),
    MULTI_ADDR_PROBE("3. Multi-Addr"),
    RC5_SIRC("4. RC5/SIRC")
}

data class FanProfile(
    val id: String,
    val name: String,
    val powerToggle: Long? = null,
    val powerOn: Long? = null,
    val powerOff: Long? = null,
    val speeds: List<Long>,
    val modes: List<Pair<String, Long>> = emptyList(),
    val timers: List<Pair<String, Long>> = emptyList(),
    val light: Long? = null,
    val reverse: Long? = null
)

sealed class ScanTarget {
    data class Nec(
        val code: Long,
        val header: NecHeader,
        val bitOrder: NecBitOrder,
        val frameMode: FrameMode,
        val frequency: Int
    ) : ScanTarget()

    data class Rc5(val addr: Int, val cmd: Int) : ScanTarget()
    data class Sirc(val addr: Int, val cmd: Int) : ScanTarget()
}

data class ScanCandidate(
    val index: Int,
    val title: String,
    val subtitle: String,
    val target: ScanTarget
)

fun buildNecCode(addr16: Int, cmd8: Int): Long {
    val a = addr16.toLong() and 0xFFFFL
    val c = cmd8.toLong() and 0xFFL
    val cInv = c.inv() and 0xFFL
    return (a shl 16) or (c shl 8) or cInv
}

fun hex8(v: Long): String = (v and 0xFFFFFFFFL).toString(16).uppercase().padStart(8, '0')
fun hex4(v: Int): String = (v and 0xFFFF).toString(16).uppercase().padStart(4, '0')
fun hex2(v: Int): String = (v and 0xFF).toString(16).uppercase().padStart(2, '0')

object NecIrEncoder {
    fun toPulsePattern(
        code: Long,
        bitOrder: NecBitOrder = NecBitOrder.BYTE_LSB,
        header: NecHeader = NecHeader.NEC,
        frameMode: FrameMode = FrameMode.NEC_REPEAT
    ): IntArray {
        val frame = IntArray(67)
        frame[0] = header.markUs
        frame[1] = header.spaceUs

        var idx = 2
        when (bitOrder) {
            NecBitOrder.BYTE_LSB, NecBitOrder.SWAP_ADDR_LSB -> {
                val b3 = ((code ushr 24) and 0xFFL).toInt()
                val b2 = ((code ushr 16) and 0xFFL).toInt()
                val b1 = ((code ushr 8) and 0xFFL).toInt()
                val b0 = (code and 0xFFL).toInt()
                val ordered = if (bitOrder == NecBitOrder.BYTE_LSB) {
                    intArrayOf(b3, b2, b1, b0)
                } else {
                    intArrayOf(b2, b3, b1, b0)
                }
                for (b in ordered) {
                    for (bitIdx in 0 until 8) {
                        val bit = (b ushr bitIdx) and 1
                        frame[idx++] = 560
                        frame[idx++] = if (bit == 1) 1690 else 560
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

        return when (frameMode) {
            FrameMode.SINGLE -> frame
            FrameMode.NEC_REPEAT -> {
                val out = IntArray(frame.size + 4)
                frame.copyInto(out, 0)
                out[67] = 40000
                out[68] = header.markUs
                out[69] = 2250
                out[70] = 560
                out
            }
            FrameMode.DOUBLE -> {
                val out = IntArray(frame.size + 1 + frame.size)
                frame.copyInto(out, 0)
                out[67] = 40000
                frame.copyInto(out, 68)
                out
            }
        }
    }
}

object Rc5Encoder {
    /** Standard Philips RC5 (36 kHz Manchester, 889 us half-bit), sent twice (~89 ms gap). */
    fun toPulsePattern(addr5: Int, cmd7: Int, toggle: Int = 0): IntArray {
        val s1 = 1
        val s2 = if ((cmd7 and 0x40) != 0) 0 else 1
        val frame14 = (s1 shl 13) or
            (s2 shl 12) or
            ((toggle and 1) shl 11) or
            ((addr5 and 0x1F) shl 6) or
            (cmd7 and 0x3F)

        val marks = mutableListOf<Boolean>()
        for (i in 13 downTo 0) {
            val bit = (frame14 ushr i) and 1
            if (bit == 1) {
                marks.add(false) // Space
                marks.add(true)  // Mark
            } else {
                marks.add(true)  // Mark
                marks.add(false) // Space
            }
        }

        val firstMark = marks.indexOfFirst { it }
        if (firstMark == -1) return intArrayOf(889)

        val single = mutableListOf<Int>()
        var curMark = true
        var curDur = 0
        for (i in firstMark until marks.size) {
            if (marks[i] == curMark) {
                curDur += 889
            } else {
                single.add(curDur)
                curMark = marks[i]
                curDur = 889
            }
        }
        if (curMark && curDur > 0) {
            single.add(curDur)
        }

        val out = IntArray(single.size + 1 + single.size)
        val arr = single.toIntArray()
        arr.copyInto(out, 0)
        out[arr.size] = 89000
        arr.copyInto(out, arr.size + 1)
        return out
    }
}

object SircEncoder {
    /** Sony SIRC-12 (40 kHz, LSB-first 7-bit cmd + 5-bit addr), repeated 3x. */
    fun toPulsePattern(addr5: Int, cmd7: Int, repeats: Int = 3): IntArray {
        val out = mutableListOf<Int>()
        val value12 = (cmd7 and 0x7F) or ((addr5 and 0x1F) shl 7)
        for (r in 0 until repeats) {
            var frameUs = 0
            out.add(2400); frameUs += 2400
            out.add(600); frameUs += 600
            for (i in 0 until 12) {
                val mark = if (((value12 ushr i) and 1) == 1) 1200 else 600
                out.add(mark); frameUs += mark
                if (i < 11) {
                    out.add(600); frameUs += 600
                }
            }
            if (r < repeats - 1) {
                val gap = (45000 - frameUs).coerceAtLeast(20000)
                out.add(gap)
            }
        }
        return out.toIntArray()
    }
}

val presetAddresses = listOf(
    0x6B94, // Orient I-Tome / Aeroslim
    0x946B, // Orient byte-swapped
    0xD629, // Orient per-byte bit-reversed
    0x00FF,
    0xFF00,
    0x01FE,
    0x807F,
    0x40BF,
    0x20DF,
    0x10EF,
    0x08F7,
    0x04FB,
    0x02FD,
    0x00BF,
    0x00DF, // Superfan
    0x00F3, // Atomberg
    0x5AA5, // Activa
    0x5A95, // Goldmedal
    0xA05F,
    0xC03F
)

val probeCommands = listOf(
    0x00, 0x01, 0x02, 0x03, 0x08,
    0x0C, 0x0D, 0x10, 0x12, 0x15,
    0x1F, 0x40, 0x45, 0x46, 0x48,
    0x6E, 0x80, 0x98, 0xA2, 0xF8
)

val candidateProfiles = listOf(
    FanProfile(
        id = "orient_0x6b94",
        name = "Orient Electric — I-Tome / Aeroslim / Wendy (0x6B94)",
        powerOn = 0x6B9401FEL,
        powerOff = 0x6B9402FDL,
        speeds = listOf(0x6B9403FCL, 0x6B9404FBL, 0x6B9405FAL, 0x6B9406F9L, 0x6B9407F8L),
        timers = listOf("Timer: 2h" to 0x6B9408F7L, "Timer: 4h" to 0x6B9409F6L, "Timer: 6h" to 0x6B940AF5L),
        light = 0x6B940BF4L
    ),
    FanProfile(
        id = "superfan_0x00df",
        name = "Superfan — T10 / T12/6 (0x00DF)",
        powerToggle = 0x00DF9867L,
        speeds = listOf(0x00DF946BL, 0x00DF9966L, 0x00DF956AL, 0x00DF9A65L, 0x00DF9669L),
        modes = listOf("Breeze Mode" to 0x00DF9C63L, "Wellness Mode" to 0x00DF926DL, "AC Mix" to 0x00DF9768L),
        timers = listOf("Timer: 2h" to 0x00DF9F60L, "Timer: 6h" to 0x00DF9E61L),
        reverse = 0x00DF916EL
    ),
    FanProfile(
        id = "atomberg_0x00f3",
        name = "Atomberg — Renesa / Efficio / Studio / Aris (0x00F3)",
        powerToggle = 0x00F3916EL,
        speeds = listOf(0x00F38B74L, 0x00F3906FL, 0x00F38A75L, 0x00F3936CL, 0x00F38877L, 0x00F38F70L),
        modes = listOf("Sleep Mode" to 0x00F38E71L),
        timers = listOf("Timer" to 0x00F39669L),
        light = 0x00F39768L
    ),
    FanProfile(
        id = "activa_0x5aa5",
        name = "Activa — Gracia / Energia / Apsara (0x5AA5)",
        powerToggle = 0x5AA501FEL,
        speeds = listOf(0x5AA502FDL, 0x5AA503FCL, 0x5AA504FBL, 0x5AA505FAL, 0x5AA506F9L, 0x5AA507F8L),
        modes = listOf("Nature Mode" to 0x5AA508F7L, "Smart Mode" to 0x5AA509F6L),
        timers = listOf("Timer: 2h" to 0x5AA50CF3L, "Timer: 4h" to 0x5AA50DF2L, "Timer: 8h" to 0x5AA50EF1L),
        light = 0x5AA50AF5L,
        reverse = 0x5AA50FF0L
    ),
    FanProfile(
        id = "goldmedal_0x5a95",
        name = "Goldmedal — Opus / Winzo / Spacio (0x5A95)",
        powerToggle = 0x5A9501FEL,
        speeds = listOf(0x5A9502FDL, 0x5A9503FCL, 0x5A9504FBL, 0x5A9505FAL, 0x5A9506F9L),
        modes = listOf("Sleep Mode" to 0x5A9507F8L),
        timers = listOf("Timer: 1h" to 0x5A9508F7L, "Timer: 2h" to 0x5A9509F6L, "Timer: 3h" to 0x5A950AF5L, "Timer: 6h" to 0x5A950BF4L),
        light = 0x5A950CF3L
    )
)

fun buildScanList(
    stage: ScanStage,
    addr16: Int,
    header: NecHeader,
    bitOrder: NecBitOrder,
    frameMode: FrameMode,
    frequency: Int
): List<ScanCandidate> {
    val list = mutableListOf<ScanCandidate>()
    var n = 1

    when (stage) {
        ScanStage.BRAND_MATRIX -> {
            val baseCodes = listOf(
                "Orient ON" to 0x6B9401FEL,
                "Orient OFF" to 0x6B9402FDL,
                "Orient Spd3" to 0x6B9405FAL,
                "Orient Light" to 0x6B940BF4L,
                "Superfan PWR" to 0x00DF9867L,
                "Superfan Spd3" to 0x00DF956AL,
                "Atomberg PWR" to 0x00F3916EL,
                "Atomberg Spd3" to 0x00F38A75L,
                "Activa PWR" to 0x5AA501FEL,
                "Activa Spd3" to 0x5AA504FBL,
                "Goldmedal PWR" to 0x5A9501FEL,
                "Goldmedal Spd3" to 0x5A9504FBL
            )
            val freqs = listOf(38000, 36000, 40000)
            val frames = listOf(FrameMode.NEC_REPEAT, FrameMode.SINGLE)
            val orders = NecBitOrder.entries

            for (freq in freqs) {
                for (fm in frames) {
                    for (ord in orders) {
                        for ((label, code) in baseCodes) {
                            list.add(
                                ScanCandidate(
                                    index = n++,
                                    title = "$label  0x${hex8(code)}",
                                    subtitle = "${ord.label} | ${freq / 1000}kHz | ${fm.label} | NEC",
                                    target = ScanTarget.Nec(code, NecHeader.NEC, ord, fm, freq)
                                )
                            )
                        }
                    }
                }
            }
        }

        ScanStage.ADDRESS_SWEEP -> {
            for (cmd in 0x00..0xFF) {
                val code = buildNecCode(addr16, cmd)
                list.add(
                    ScanCandidate(
                        index = n++,
                        title = "0x${hex4(addr16)} cmd 0x${hex2(cmd)} -> 0x${hex8(code)}",
                        subtitle = "${bitOrder.label} | ${frequency / 1000}kHz | ${frameMode.label} | ${header.label}",
                        target = ScanTarget.Nec(code, header, bitOrder, frameMode, frequency)
                    )
                )
            }
        }

        ScanStage.MULTI_ADDR_PROBE -> {
            for (cmd in probeCommands) {
                for (addr in presetAddresses) {
                    val code = buildNecCode(addr, cmd)
                    list.add(
                        ScanCandidate(
                            index = n++,
                            title = "0x${hex4(addr)} cmd 0x${hex2(cmd)} -> 0x${hex8(code)}",
                            subtitle = "${bitOrder.label} | ${frequency / 1000}kHz | ${frameMode.label} | ${header.label}",
                            target = ScanTarget.Nec(code, header, bitOrder, frameMode, frequency)
                        )
                    )
                }
            }
        }

        ScanStage.RC5_SIRC -> {
            val rc5Common = listOf(0x0C, 0x01, 0x02, 0x10, 0x11, 0x00)
            for (cmd in rc5Common) {
                for (addr in 0..31) {
                    list.add(
                        ScanCandidate(
                            index = n++,
                            title = "RC5 addr 0x${hex2(addr)} cmd 0x${hex2(cmd)}",
                            subtitle = "36kHz Manchester x2",
                            target = ScanTarget.Rc5(addr, cmd)
                        )
                    )
                }
            }
            for (cmd in 0x00..0x3F) {
                if (cmd !in rc5Common) {
                    list.add(
                        ScanCandidate(
                            index = n++,
                            title = "RC5 addr 0x00 cmd 0x${hex2(cmd)}",
                            subtitle = "36kHz Manchester x2",
                            target = ScanTarget.Rc5(0, cmd)
                        )
                    )
                }
            }
            val sircCommon = listOf(0x15, 0x12, 0x13, 0x00, 0x01)
            for (cmd in sircCommon) {
                for (addr in 0..31) {
                    list.add(
                        ScanCandidate(
                            index = n++,
                            title = "SIRC-12 addr 0x${hex2(addr)} cmd 0x${hex2(cmd)}",
                            subtitle = "40kHz Sony 12-bit x3",
                            target = ScanTarget.Sirc(addr, cmd)
                        )
                    )
                }
            }
        }
    }

    return list
}

class MainActivity : ComponentActivity() {
    private var irManager: ConsumerIrManager? = null
    private val prefs by lazy { getSharedPreferences("fan_remote_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        irManager = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

        val initialSavedId = prefs.getString("saved_profile_id", null)
        val initialFreq = prefs.getInt("saved_freq", 38000)
        val initialOrder = NecBitOrder.entries.find {
            it.name == prefs.getString("saved_bit_order", NecBitOrder.BYTE_LSB.name)
        } ?: NecBitOrder.BYTE_LSB
        val initialHeader = NecHeader.entries.find {
            it.name == prefs.getString("saved_header", NecHeader.NEC.name)
        } ?: NecHeader.NEC
        val initialFrame = FrameMode.entries.find {
            it.name == prefs.getString("saved_frame_mode", FrameMode.NEC_REPEAT.name)
        } ?: FrameMode.NEC_REPEAT

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var savedProfileId by remember { mutableStateOf(initialSavedId) }
                    var savedFreq by remember { mutableIntStateOf(initialFreq) }
                    var savedOrder by remember { mutableStateOf(initialOrder) }
                    var savedHeader by remember { mutableStateOf(initialHeader) }
                    var savedFrame by remember { mutableStateOf(initialFrame) }

                    val hasIr = irManager?.hasIrEmitter() == true
                    val statusText = remember(hasIr) {
                        if (!hasIr) {
                            "IR Blaster Not Found"
                        } else {
                            val ranges = try { irManager?.carrierFrequencies } catch (_: Exception) { null }
                            val text = ranges?.takeIf { it.isNotEmpty() }
                                ?.joinToString(", ") { "${it.minFrequency / 1000}–${it.maxFrequency / 1000} kHz" }
                            if (text != null) "IR Ready ($text)" else "IR Blaster Ready"
                        }
                    }

                    val activeProfile = candidateProfiles.find { it.id == savedProfileId }

                    if (activeProfile == null) {
                        TesterHostScreen(
                            hasIr = hasIr,
                            statusText = statusText,
                            onTransmitTarget = { target -> sendTarget(target) },
                            onSendRaw = { freq, pattern ->
                                val err = transmitRaw(freq, pattern)
                                if (err != null) {
                                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onSave = { profile, freq, order, header, frame ->
                                prefs.edit()
                                    .putString("saved_profile_id", profile.id)
                                    .putInt("saved_freq", freq)
                                    .putString("saved_bit_order", order.name)
                                    .putString("saved_header", header.name)
                                    .putString("saved_frame_mode", frame.name)
                                    .apply()
                                savedProfileId = profile.id
                                savedFreq = freq
                                savedOrder = order
                                savedHeader = header
                                savedFrame = frame
                                Toast.makeText(this, "Saved: ${profile.name}", Toast.LENGTH_SHORT).show()
                            }
                        )
                    } else {
                        AerosenseRemoteScreen(
                            profile = activeProfile,
                            onSendCode = { code ->
                                val pattern = NecIrEncoder.toPulsePattern(code, savedOrder, savedHeader, savedFrame)
                                val err = transmitRaw(savedFreq, pattern)
                                if (err != null) {
                                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onNotice = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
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

    /** Safe to call from Dispatchers.IO (never invokes Toast). Returns null on success. */
    private fun sendTarget(target: ScanTarget): String? {
        val (freq, pattern) = when (target) {
            is ScanTarget.Nec -> target.frequency to NecIrEncoder.toPulsePattern(
                code = target.code,
                bitOrder = target.bitOrder,
                header = target.header,
                frameMode = target.frameMode
            )
            is ScanTarget.Rc5 -> 36000 to Rc5Encoder.toPulsePattern(target.addr, target.cmd, toggle = 0)
            is ScanTarget.Sirc -> 40000 to SircEncoder.toPulsePattern(target.addr, target.cmd, repeats = 3)
        }
        return transmitRaw(freq, pattern)
    }

    private fun transmitRaw(frequency: Int, pattern: IntArray): String? {
        val manager = irManager
        if (manager == null || !manager.hasIrEmitter()) {
            return "No IR blaster detected"
        }
        return try {
            manager.transmit(frequency, pattern)
            null
        } catch (e: Exception) {
            "Transmit failed (${frequency / 1000} kHz): ${e.message ?: "unknown error"}"
        }
    }
}

@Composable
fun TesterHostScreen(
    hasIr: Boolean,
    statusText: String,
    onTransmitTarget: (ScanTarget) -> String?,
    onSendRaw: (Int, IntArray) -> Unit,
    onSave: (FanProfile, Int, NecBitOrder, NecHeader, FrameMode) -> Unit
) {
    var showAutoSweep by remember { mutableStateOf(true) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelLarge,
                color = if (hasIr) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showAutoSweep) {
                    Button(onClick = { showAutoSweep = true }, modifier = Modifier.weight(1f)) {
                        Text("Auto Sweep")
                    }
                    OutlinedButton(onClick = { showAutoSweep = false }, modifier = Modifier.weight(1f)) {
                        Text("Manual Test")
                    }
                } else {
                    OutlinedButton(onClick = { showAutoSweep = true }, modifier = Modifier.weight(1f)) {
                        Text("Auto Sweep")
                    }
                    Button(onClick = { showAutoSweep = false }, modifier = Modifier.weight(1f)) {
                        Text("Manual Test")
                    }
                }
            }
        }
        HorizontalDivider()

        if (showAutoSweep) {
            AutoSweepScreen(
                hasIr = hasIr,
                onTransmitTarget = onTransmitTarget
            )
        } else {
            ProfileTesterScreen(
                profiles = candidateProfiles,
                onSendNec = { code, freq, order, header, frame ->
                    val err = onTransmitTarget(ScanTarget.Nec(code, header, order, frame, freq))
                    err
                },
                onSendRaw = onSendRaw,
                onSave = onSave
            )
        }
    }
}

@Composable
fun AutoSweepScreen(
    hasIr: Boolean,
    onTransmitTarget: (ScanTarget) -> String?
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val bitOrders = NecBitOrder.entries
    val headers = NecHeader.entries
    val frameModes = FrameMode.entries
    val frequencies = listOf(38000, 36000, 40000)
    val gapOptions = listOf(250, 350, 500, 800)

    var stage by remember { mutableStateOf(ScanStage.BRAND_MATRIX) }
    var presetIdx by remember { mutableIntStateOf(0) }
    var addrInput by remember { mutableStateOf("6B94") }
    var orderIdx by remember { mutableIntStateOf(0) }
    var headerIdx by remember { mutableIntStateOf(0) }
    var frameIdx by remember { mutableIntStateOf(0) }
    var freqIdx by remember { mutableIntStateOf(0) }
    var gapIdx by remember { mutableIntStateOf(1) } // 350 ms default

    var currentIdx by remember { mutableIntStateOf(0) }
    var isRunning by remember { mutableStateOf(false) }
    var activeRunId by remember { mutableIntStateOf(0) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var recentLog by remember { mutableStateOf(listOf<ScanCandidate>()) }

    DisposableEffect(isRunning) {
        view.keepScreenOn = isRunning
        onDispose { view.keepScreenOn = false }
    }

    val cleanedAddr = addrInput.trim().removePrefix("0x").removePrefix("0X")
    val parsedAddr = cleanedAddr.toIntOrNull(16)?.takeIf { cleanedAddr.isNotEmpty() && it in 0..0xFFFF }
    val effectiveAddr = parsedAddr ?: 0x6B94
    val selectedOrder = bitOrders[orderIdx]
    val selectedHeader = headers[headerIdx]
    val selectedFrame = frameModes[frameIdx]
    val selectedFreq = frequencies[freqIdx]
    val selectedGapMs = gapOptions[gapIdx]

    val candidates = remember(stage, effectiveAddr, selectedHeader, selectedOrder, selectedFrame, selectedFreq) {
        buildScanList(stage, effectiveAddr, selectedHeader, selectedOrder, selectedFrame, selectedFreq)
    }

    fun stopScan() {
        activeRunId++
        scanJob?.cancel()
        scanJob = null
        isRunning = false
    }

    fun resetProgress() {
        stopScan()
        currentIdx = 0
        recentLog = emptyList()
        lastError = null
    }

    fun fireSingle(candidate: ScanCandidate) {
        stopScan()
        currentIdx = (candidate.index - 1).coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
        recentLog = (listOf(candidate) + recentLog.filterNot { it.index == candidate.index }).take(20)
        scope.launch {
            val err = withContext(Dispatchers.IO) { onTransmitTarget(candidate.target) }
            lastError = err
        }
    }

    fun startScan() {
        if (!hasIr) {
            lastError = "No IR blaster detected"
            return
        }
        stopScan()
        lastError = null
        val startAt = if (currentIdx >= candidates.size) 0 else currentIdx
        val runId = activeRunId + 1
        activeRunId = runId
        isRunning = true

        scanJob = scope.launch {
            try {
                for (i in startAt until candidates.size) {
                    if (!isActive) break
                    val item = candidates[i]
                    currentIdx = i
                    recentLog = (listOf(item) + recentLog).take(20)
                    val err = withContext(Dispatchers.IO) { onTransmitTarget(item.target) }
                    if (err != null) {
                        lastError = err
                    }
                    delay(selectedGapMs.toLong())
                }
            } finally {
                if (activeRunId == runId) {
                    isRunning = false
                    scanJob = null
                }
            }
        }
    }

    val safeIdx = currentIdx.coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
    val activeCandidate = candidates.getOrNull(safeIdx)
    val approxSec = (candidates.size * (selectedGapMs + 90L) / 1000L).toInt()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Stage Selector (aim top of phone at fan hub, ~1–1.5 m)",
            style = MaterialTheme.typography.labelMedium,
            color = Color.DarkGray
        )

        // 2x2 Stage Grid
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ScanStage.BRAND_MATRIX, ScanStage.ADDRESS_SWEEP).forEach { s ->
                val selected = stage == s
                if (selected) {
                    Button(
                        onClick = { if (!selected) { stage = s; resetProgress() } },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(6.dp)
                    ) { Text(s.label, fontSize = 13.sp) }
                } else {
                    OutlinedButton(
                        onClick = { stage = s; resetProgress() },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(6.dp)
                    ) { Text(s.label, fontSize = 13.sp) }
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ScanStage.MULTI_ADDR_PROBE, ScanStage.RC5_SIRC).forEach { s ->
                val selected = stage == s
                if (selected) {
                    Button(
                        onClick = { if (!selected) { stage = s; resetProgress() } },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(6.dp)
                    ) { Text(s.label, fontSize = 13.sp) }
                } else {
                    OutlinedButton(
                        onClick = { stage = s; resetProgress() },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(6.dp)
                    ) { Text(s.label, fontSize = 13.sp) }
                }
            }
        }

        // Address picker for Stage 2
        if (stage == ScanStage.ADDRESS_SWEEP) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        presetIdx = (presetIdx - 1 + presetAddresses.size) % presetAddresses.size
                        addrInput = hex4(presetAddresses[presetIdx])
                        resetProgress()
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) { Text("Prev") }
                OutlinedTextField(
                    value = addrInput,
                    onValueChange = {
                        addrInput = it.uppercase()
                        resetProgress()
                    },
                    label = { Text("16-bit Addr") },
                    singleLine = true,
                    isError = parsedAddr == null,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = {
                        presetIdx = (presetIdx + 1) % presetAddresses.size
                        addrInput = hex4(presetAddresses[presetIdx])
                        resetProgress()
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) { Text("Next") }
            }
            if (parsedAddr == null) {
                Text(
                    "Invalid hex — using 0x6B94 until valid (0000–FFFF).",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // Encoding toggles for Stage 2 & Stage 3
        if (stage == ScanStage.ADDRESS_SWEEP || stage == ScanStage.MULTI_ADDR_PROBE) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { headerIdx = (headerIdx + 1) % headers.size; resetProgress() },
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier.weight(1.1f)
                ) { Text(if (selectedHeader == NecHeader.NEC) "NEC 9k" else "NECx 4.5k", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { orderIdx = (orderIdx + 1) % bitOrders.size; resetProgress() },
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier.weight(1.1f)
                ) { Text(selectedOrder.label, fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { freqIdx = (freqIdx + 1) % frequencies.size; resetProgress() },
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier.weight(0.9f)
                ) { Text("${selectedFreq / 1000} kHz", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { frameIdx = (frameIdx + 1) % frameModes.size; resetProgress() },
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier.weight(1f)
                ) { Text(selectedFrame.label, fontSize = 11.sp) }
            }
        }

        // Gap selector + Reset
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = { gapIdx = (gapIdx + 1) % gapOptions.size },
                modifier = Modifier.weight(1f)
            ) { Text("Gap: ${selectedGapMs} ms", fontSize = 12.sp) }
            OutlinedButton(
                onClick = { resetProgress() },
                modifier = Modifier.weight(1f)
            ) { Text("Reset to #1", fontSize = 12.sp) }
        }

        // Progress card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F4F6))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Step ${safeIdx + 1} / ${candidates.size}  (~${approxSec / 60}m ${approxSec % 60}s total)",
                    style = MaterialTheme.typography.titleSmall
                )
                LinearProgressIndicator(
                    progress = {
                        if (candidates.isEmpty()) 0f else (safeIdx + 1).toFloat() / candidates.size.toFloat()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (activeCandidate != null) {
                    Text(
                        text = activeCandidate.title,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = activeCandidate.subtitle,
                        fontSize = 12.sp,
                        color = Color.DarkGray
                    )
                }
            }
        }

        val errMsg = lastError
        if (errMsg != null) {
            Text(
                text = errMsg,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }

        // Main START / STOP button
        Button(
            onClick = { if (isRunning) stopScan() else startScan() },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRunning) Color(0xFFD32F2F) else Color(0xFF2E7D32)
            ),
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) {
            Text(
                text = if (isRunning) "STOP SWEEP" else "START / RESUME SWEEP",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Step & Copy Controls
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = {
                    val prev = (safeIdx - 1 + candidates.size) % candidates.size
                    fireSingle(candidates[prev])
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(4.dp)
            ) { Text("◀ Back", fontSize = 12.sp) }
            OutlinedButton(
                onClick = { activeCandidate?.let { fireSingle(it) } },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(4.dp)
            ) { Text("Resend", fontSize = 12.sp) }
            OutlinedButton(
                onClick = {
                    val next = (safeIdx + 1) % candidates.size
                    fireSingle(candidates[next])
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(4.dp)
            ) { Text("Next ▶", fontSize = 12.sp) }
            FilledTonalButton(
                onClick = {
                    val item = activeCandidate ?: return@FilledTonalButton
                    val summary = "${stage.label} #${item.index}: ${item.title} | ${item.subtitle}"
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("IR Match", summary))
                    Toast.makeText(context, "Copied #${item.index}", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(4.dp)
            ) { Text("Copy", fontSize = 12.sp) }
        }

        HorizontalDivider()

        Text(
            text = "Recent Sent Log (tap any row to stop & re-send)",
            style = MaterialTheme.typography.titleSmall
        )
        if (recentLog.isEmpty()) {
            Text(
                text = "No signals sent yet.",
                style = MaterialTheme.typography.bodySmall,
                color = Color.Gray
            )
        } else {
            recentLog.forEach { item ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (item.index == activeCandidate?.index) Color(0xFFE3F2FD) else Color(0xFFF9FAFB),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { fireSingle(item) }
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Text(
                            text = "#${item.index}  ${item.title}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = item.subtitle,
                            fontSize = 11.sp,
                            color = Color.DarkGray
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ProfileTesterScreen(
    profiles: List<FanProfile>,
    onSendNec: (Long, Int, NecBitOrder, NecHeader, FrameMode) -> String?,
    onSendRaw: (Int, IntArray) -> Unit,
    onSave: (FanProfile, Int, NecBitOrder, NecHeader, FrameMode) -> Unit
) {
    val context = LocalContext.current
    val bitOrders = NecBitOrder.entries
    val headers = NecHeader.entries
    val frameModes = FrameMode.entries
    val frequencies = listOf(38000, 36000, 40000)

    var index by remember { mutableIntStateOf(0) }
    var orderIdx by remember { mutableIntStateOf(0) }
    var headerIdx by remember { mutableIntStateOf(0) }
    var frameIdx by remember { mutableIntStateOf(0) }
    var freqIdx by remember { mutableIntStateOf(0) }

    var customHex by remember { mutableStateOf("") }
    var hexError by remember { mutableStateOf<String?>(null) }

    var rawInput by remember { mutableStateOf("") }
    var rawError by remember { mutableStateOf<String?>(null) }

    val current = profiles[index]
    val selectedOrder = bitOrders[orderIdx]
    val selectedHeader = headers[headerIdx]
    val selectedFrame = frameModes[frameIdx]
    val selectedFreq = frequencies[freqIdx]

    fun send(code: Long) {
        val err = onSendNec(code, selectedFreq, selectedOrder, selectedHeader, selectedFrame)
        if (err != null) {
            Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Profile ${index + 1} of ${profiles.size}",
            style = MaterialTheme.typography.headlineSmall
        )
        Text(text = current.name, style = MaterialTheme.typography.bodyMedium)

        Spacer(Modifier.height(14.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = { headerIdx = (headerIdx + 1) % headers.size },
                contentPadding = PaddingValues(4.dp),
                modifier = Modifier.weight(1.1f)
            ) { Text(if (selectedHeader == NecHeader.NEC) "NEC 9k" else "NECx 4.5k", fontSize = 11.sp) }
            OutlinedButton(
                onClick = { orderIdx = (orderIdx + 1) % bitOrders.size },
                contentPadding = PaddingValues(4.dp),
                modifier = Modifier.weight(1.1f)
            ) { Text(selectedOrder.label, fontSize = 11.sp) }
            OutlinedButton(
                onClick = { freqIdx = (freqIdx + 1) % frequencies.size },
                contentPadding = PaddingValues(4.dp),
                modifier = Modifier.weight(0.9f)
            ) { Text("${selectedFreq / 1000} kHz", fontSize = 11.sp) }
            OutlinedButton(
                onClick = { frameIdx = (frameIdx + 1) % frameModes.size },
                contentPadding = PaddingValues(4.dp),
                modifier = Modifier.weight(1f)
            ) { Text(selectedFrame.label, fontSize = 11.sp) }
        }

        Spacer(Modifier.height(14.dp))

        if (current.powerOn != null && current.powerOff != null) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { send(current.powerOn) },
                    modifier = Modifier.weight(1f).height(52.dp)
                ) { Text("Test PWR ON") }
                Button(
                    onClick = { send(current.powerOff) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.weight(1f).height(52.dp)
                ) { Text("Test PWR OFF") }
            }
        } else if (current.powerToggle != null) {
            Button(
                onClick = { send(current.powerToggle) },
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("Test Power") }
        }

        Spacer(Modifier.height(10.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val midSpeedIdx = current.speeds.size / 2
            OutlinedButton(
                onClick = { current.speeds.firstOrNull()?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Spd 1") }
            OutlinedButton(
                onClick = { current.speeds.getOrNull(midSpeedIdx)?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Spd ${midSpeedIdx + 1}") }
            OutlinedButton(
                onClick = { current.speeds.lastOrNull()?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Spd ${current.speeds.size}") }
        }

        Spacer(Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = current.light != null,
                onClick = { current.light?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Light") }
            OutlinedButton(
                enabled = current.reverse != null,
                onClick = { current.reverse?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Reverse") }
            OutlinedButton(
                enabled = current.timers.isNotEmpty(),
                onClick = { current.timers.firstOrNull()?.second?.let { send(it) } },
                modifier = Modifier.weight(1f)
            ) { Text("Timer") }
        }

        Spacer(Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            OutlinedButton(onClick = { index = (index - 1 + profiles.size) % profiles.size }) { Text("Previous") }
            OutlinedButton(onClick = { index = (index + 1) % profiles.size }) { Text("Next Brand") }
        }

        Spacer(Modifier.height(12.dp))

        FilledTonalButton(
            onClick = { onSave(current, selectedFreq, selectedOrder, selectedHeader, selectedFrame) },
            modifier = Modifier.fillMaxWidth()
        ) { Text("It Works — Save This Remote") }

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(14.dp))

        Text("Test Any 32-bit NEC Hex Code", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = customHex,
            onValueChange = { customHex = it; hexError = null },
            label = { Text("e.g. 0x6B9401FE") },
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
                    send(parsed)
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
            onValueChange = { rawInput = it; rawError = null },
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
    profile: FanProfile,
    onSendCode: (Long) -> Unit,
    onNotice: (String) -> Unit,
    onChangeProfile: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var showResetDialog by remember { mutableStateOf(false) }
    var currentSpeed by remember { mutableIntStateOf(3.coerceIn(1, profile.speeds.size)) }
    var powerAssumedOn by remember { mutableStateOf(false) }
    var modeIdx by remember { mutableIntStateOf(0) }
    var timerIdx by remember { mutableIntStateOf(0) }

    fun buzzAndSend(code: Long) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onSendCode(code)
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Switch Remote Profile?") },
            text = { Text("This returns to the setup screen to test other brands.") },
            confirmButton = {
                TextButton(onClick = { showResetDialog = false; onChangeProfile() }) { Text("Yes, Re-test") }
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
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            shape = RoundedCornerShape(48.dp),
            color = Color.White,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Surface(shape = CircleShape, color = Color(0xFFFF6A00), modifier = Modifier.size(68.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (powerAssumedOn) "$currentSpeed" else "OFF",
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = if (powerAssumedOn) 28.sp else 16.sp
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))

                Button(
                    onClick = {
                        if (profile.speeds.isNotEmpty()) {
                            val next = (currentSpeed + 1).coerceAtMost(profile.speeds.size)
                            currentSpeed = next
                            powerAssumedOn = true
                            buzzAndSend(profile.speeds[next - 1])
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(0.75f).height(60.dp)
                ) { Text("▲  Speed +", fontSize = 20.sp, fontWeight = FontWeight.Bold) }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = profile.light != null,
                        onClick = { profile.light?.let { buzzAndSend(it) } },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("Light", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }

                    Button(
                        enabled = profile.modes.isNotEmpty(),
                        onClick = {
                            val (label, code) = profile.modes[modeIdx]
                            buzzAndSend(code)
                            onNotice(label)
                            modeIdx = (modeIdx + 1) % profile.modes.size
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                        shape = CircleShape,
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("MODE", fontSize = 15.sp, fontWeight = FontWeight.Bold) }

                    Button(
                        enabled = profile.timers.isNotEmpty(),
                        onClick = {
                            val (label, code) = profile.timers[timerIdx]
                            buzzAndSend(code)
                            onNotice(label)
                            timerIdx = (timerIdx + 1) % profile.timers.size
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f).height(60.dp)
                    ) { Text("Timer", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                }

                Button(
                    onClick = {
                        if (profile.speeds.isNotEmpty()) {
                            val next = (currentSpeed - 1).coerceAtLeast(1)
                            currentSpeed = next
                            powerAssumedOn = true
                            buzzAndSend(profile.speeds[next - 1])
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(0.75f).height(60.dp)
                ) { Text("▼  Speed -", fontSize = 20.sp, fontWeight = FontWeight.Bold) }

                Spacer(Modifier.height(4.dp))

                Button(
                    enabled = profile.reverse != null,
                    onClick = { profile.reverse?.let { buzzAndSend(it) } },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF444444)),
                    shape = CircleShape,
                    modifier = Modifier.size(76.dp)
                ) { Text("R", fontSize = 24.sp, fontWeight = FontWeight.Bold) }

                Button(
                    onClick = {
                        val onCode = profile.powerOn
                        val offCode = profile.powerOff
                        val toggleCode = profile.powerToggle
                        if (onCode != null && offCode != null) {
                            val targetOn = !powerAssumedOn
                            powerAssumedOn = targetOn
                            buzzAndSend(if (targetOn) onCode else offCode)
                        } else if (toggleCode != null) {
                            powerAssumedOn = !powerAssumedOn
                            buzzAndSend(toggleCode)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                    shape = CircleShape,
                    modifier = Modifier.size(92.dp)
                ) { Text("PWR", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold) }

                if (profile.powerOn != null && profile.powerOff != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { powerAssumedOn = true; buzzAndSend(profile.powerOn) }) {
                            Text("Force ON", fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { powerAssumedOn = false; buzzAndSend(profile.powerOff) }) {
                            Text("Force OFF", fontSize = 12.sp)
                        }
                    }
                }

                TextButton(onClick = { showResetDialog = true }) {
                    Text("Change Remote", fontSize = 12.sp, color = Color.Gray)
                }
            }
        }
    }
}