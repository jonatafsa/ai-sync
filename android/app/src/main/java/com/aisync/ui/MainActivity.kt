package com.aisync.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aisync.data.DeviceStore
import com.aisync.data.PairedPc
import com.aisync.net.AiSyncNetwork
import com.aisync.net.DiscoveredPc
import com.aisync.service.ConnectionPhase
import com.aisync.service.MicForegroundService
import com.aisync.service.ServiceStateHolder
import com.aisync.service.ServiceUiState
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

private val DarkBg = Color(0xFF070B14)
private val CardBg = Color(0xFF0F172A)
private val CardBorder = Color(0xFF1E293B)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentIndigo = Color(0xFF6366F1)
private val LiveGreen = Color(0xFF22C55E)
private val MuteRed = Color(0xFFEF4444)
private val MutedText = Color(0xFF94A3B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure initial paired PCs are loaded in UI state even before service starts
        val store = DeviceStore(applicationContext)
        ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = AccentCyan,
                    secondary = AccentIndigo,
                    background = DarkBg,
                    surface = CardBg,
                    onBackground = Color(0xFFF1F5F9),
                    onSurface = Color(0xFFF1F5F9)
                )
            ) {
                AiSyncScreen()
            }
        }
    }
}

@Composable
fun AiSyncScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ServiceStateHolder.state.collectAsState()

    var showManualDialog by remember { mutableStateOf(false) }
    var discoveredPcs by remember { mutableStateOf<List<DiscoveredPc>>(emptyList()) }
    var scanningLan by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            pendingAction?.invoke()
        }
        pendingAction = null
    }

    fun ensureAudioPermissionThen(action: () -> Unit) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            action()
        } else {
            pendingAction = action
            val req = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                req.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(req.toTypedArray())
        }
    }

    fun sendServiceIntent(action: String, extras: Intent.() -> Unit = {}) {
        val intent = Intent(context, MicForegroundService::class.java).apply {
            this.action = action
            extras()
        }
        if (action == MicForegroundService.ACTION_PAIR_QR ||
            action == MicForegroundService.ACTION_PAIR_PIN ||
            action == MicForegroundService.ACTION_CONNECT_PC
        ) {
            ContextCompat.startForegroundService(context, intent)
        } else {
            context.startService(intent)
        }
    }

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult
        ensureAudioPermissionThen {
            sendServiceIntent(MicForegroundService.ACTION_PAIR_QR) {
                putExtra(MicForegroundService.EXTRA_QR_JSON, contents)
            }
        }
    }

    LaunchedEffect(Unit) {
        scanningLan = true
        discoveredPcs = AiSyncNetwork.discoverLanPcs(1000)
        scanningLan = false
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = DarkBg
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brush.linearGradient(listOf(AccentCyan, AccentIndigo))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, tint = Color.White)
                    }
                    Column {
                        Text("AI Sync", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "Microfone Wi-Fi E2EE",
                            fontSize = 12.sp,
                            color = MutedText
                        )
                    }
                }

                StatusPill(state)
            }

            // Error banner if any
            state.errorMessage?.let { err ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0x33EF4444)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Warning, contentDescription = null, tint = Color(0xFFFCA5A5))
                        Text(err, fontSize = 13.sp, color = Color(0xFFFECACA))
                    }
                }
            }

            // Central Interactive Mic Button & VU Aura
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, CardBorder, RoundedCornerShape(22.dp))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 26.dp, horizontal = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    val isConnected = state.phase == ConnectionPhase.CONNECTED
                    val animatedVu by animateFloatAsState(
                        targetValue = if (isConnected && !state.muted) state.vuLevel else 0f,
                        label = "vuScale"
                    )

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(164.dp)
                    ) {
                        // Voice reactive glow ring
                        Box(
                            modifier = Modifier
                                .size(134.dp)
                                .scale(1f + animatedVu * 0.28f)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        !isConnected -> Color(0x1A38BDF8)
                                        state.muted -> Color(0x28EF4444)
                                        else -> Color(0x3822C55E)
                                    }
                                )
                        )

                        // Main tactile circular button
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(116.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        !isConnected -> Brush.linearGradient(
                                            listOf(Color(0xFF0EA5E9), Color(0xFF4F46E5))
                                        )
                                        state.muted -> Brush.linearGradient(
                                            listOf(Color(0xFFEF4444), Color(0xFFB91C1C))
                                        )
                                        else -> Brush.linearGradient(
                                            listOf(Color(0xFF22C55E), Color(0xFF059669))
                                        )
                                    }
                                )
                                .clickable {
                                    if (isConnected) {
                                        sendServiceIntent(MicForegroundService.ACTION_TOGGLE_MUTE)
                                    } else if (state.pairedPcs.isNotEmpty()) {
                                        ensureAudioPermissionThen {
                                            sendServiceIntent(MicForegroundService.ACTION_CONNECT_PC) {
                                                putExtra(
                                                    MicForegroundService.EXTRA_PC_ID,
                                                    state.pairedPcs.first().pcId
                                                )
                                            }
                                        }
                                    } else {
                                        val opts = ScanOptions().apply {
                                            setPrompt("Aponte para o QR Code no AI Sync do PC")
                                            setBeepEnabled(false)
                                            setOrientationLocked(true)
                                        }
                                        qrLauncher.launch(opts)
                                    }
                                }
                        ) {
                            Icon(
                                imageVector = when {
                                    !isConnected -> Icons.Rounded.Wifi
                                    state.muted -> Icons.Rounded.MicOff
                                    else -> Icons.Rounded.Mic
                                },
                                contentDescription = "Microfone",
                                tint = Color.White,
                                modifier = Modifier.size(46.dp)
                            )
                        }
                    }

                    Text(
                        text = when {
                            isConnected && state.muted -> "Microfone Mutado (Toque para falar)"
                            isConnected -> "Transmitindo para ${state.connectedPcName}"
                            state.phase == ConnectionPhase.CONNECTING -> "Conectando com segurança..."
                            state.phase == ConnectionPhase.RECONNECTING -> "Reconectando no Wi-Fi..."
                            state.pairedPcs.isNotEmpty() -> "Toque para conectar a ${state.pairedPcs.first().pcName}"
                            else -> "Toque para escanear o QR Code do PC"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )

                    if (isConnected) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AssistChip(
                                onClick = {},
                                label = {
                                    Text(
                                        "Ping: ${"%.1f".format(state.rttMs)} ms",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Rounded.Speed,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = AccentCyan
                                    )
                                }
                            )
                            AssistChip(
                                onClick = {},
                                label = { Text("48 kHz • Tela Bloqueada OK", fontSize = 12.sp) }
                            )
                        }

                        OutlinedButton(
                            onClick = { sendServiceIntent(MicForegroundService.ACTION_DISCONNECT) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFCA5A5)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Desconectar")
                        }
                    } else if (state.phase == ConnectionPhase.CONNECTING || state.phase == ConnectionPhase.RECONNECTING) {
                        OutlinedButton(
                            onClick = { sendServiceIntent(MicForegroundService.ACTION_DISCONNECT) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFDE68A)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Cancelar Reconexão")
                        }
                    }
                }
            }

            // Pairing Action Row (QR + Manual PIN)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        val opts = ScanOptions().apply {
                            setPrompt("Escaneie o QR Code no PC")
                            setBeepEnabled(false)
                            setOrientationLocked(true)
                        }
                        qrLauncher.launch(opts)
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo)
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Escanear QR")
                }

                OutlinedButton(
                    onClick = { showManualDialog = true },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("IP + PIN")
                }
            }

            // Voice Processing Controls Card
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Processamento de Voz", fontWeight = FontWeight.Bold, fontSize = 15.sp)

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Ganho do Microfone", fontSize = 13.sp, color = MutedText)
                            Text(
                                "${(state.gain * 100).toInt()}%",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = AccentCyan
                            )
                        }
                        Slider(
                            value = state.gain,
                            onValueChange = { v ->
                                ServiceStateHolder.update { it.copy(gain = v) }
                                sendServiceIntent(MicForegroundService.ACTION_SET_GAIN) {
                                    putExtra(MicForegroundService.EXTRA_GAIN, v)
                                }
                            },
                            valueRange = 0.3f..2.2f
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Supressão de Ruído (NS)", fontSize = 14.sp)
                            Text("Reduz barulho de ventilador e fundo", fontSize = 12.sp, color = MutedText)
                        }
                        Switch(
                            checked = state.noiseSuppression,
                            onCheckedChange = { checked ->
                                ServiceStateHolder.update { it.copy(noiseSuppression = checked) }
                                sendServiceIntent(MicForegroundService.ACTION_SET_NS) {
                                    putExtra(MicForegroundService.EXTRA_ENABLED, checked)
                                }
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Cancelamento de Eco (AEC)", fontSize = 14.sp)
                            Text("Evita retorno de caixas de som", fontSize = 12.sp, color = MutedText)
                        }
                        Switch(
                            checked = state.echoCancellation,
                            onCheckedChange = { checked ->
                                ServiceStateHolder.update { it.copy(echoCancellation = checked) }
                                sendServiceIntent(MicForegroundService.ACTION_SET_AEC) {
                                    putExtra(MicForegroundService.EXTRA_ENABLED, checked)
                                }
                            }
                        )
                    }
                }
            }

            // Paired PCs List
            if (state.pairedPcs.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardBg),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("PCs Pareados", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        scanningLan = true
                                        discoveredPcs = AiSyncNetwork.discoverLanPcs(1000)
                                        scanningLan = false
                                    }
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Refresh,
                                    contentDescription = "Buscar na rede",
                                    tint = if (scanningLan) AccentCyan else MutedText
                                )
                            }
                        }

                        state.pairedPcs.forEach { pc ->
                            PairedPcRow(
                                pc = pc,
                                onConnect = {
                                    ensureAudioPermissionThen {
                                        sendServiceIntent(MicForegroundService.ACTION_CONNECT_PC) {
                                            putExtra(MicForegroundService.EXTRA_PC_ID, pc.pcId)
                                        }
                                    }
                                },
                                onDelete = {
                                    val store = DeviceStore(context)
                                    store.removePairedPc(pc.pcId)
                                    ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }
                                }
                            )
                        }
                    }
                }
            }

            // Future Extensible Modules Preview
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Módulos (Arquitetura Extensível)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = true, onClick = {}, label = { Text("Microfone v1") })
                        FilterChip(selected = false, onClick = {}, enabled = false, label = { Text("Câmera (Futuro)") })
                        FilterChip(selected = false, onClick = {}, enabled = false, label = { Text("Galeria (Futuro)") })
                    }
                }
            }
        }
    }

    if (showManualDialog) {
        ManualPinDialog(
            suggestedIp = discoveredPcs.firstOrNull()?.ip ?: "",
            onDismiss = { showManualDialog = false },
            onSubmit = { ip, pin ->
                showManualDialog = false
                ensureAudioPermissionThen {
                    sendServiceIntent(MicForegroundService.ACTION_PAIR_PIN) {
                        putExtra(MicForegroundService.EXTRA_IP, ip.trim())
                        putExtra(MicForegroundService.EXTRA_TCP_PORT, 47890)
                        putExtra(MicForegroundService.EXTRA_PIN, pin.trim())
                    }
                }
            }
        )
    }
}

@Composable
private fun StatusPill(state: ServiceUiState) {
    val (bg, fg, label) = when (state.phase) {
        ConnectionPhase.CONNECTED -> Triple(Color(0x2222C55E), Color(0xFF86EFAC), "E2EE Ativo")
        ConnectionPhase.CONNECTING, ConnectionPhase.RECONNECTING ->
            Triple(Color(0x22F59E0B), Color(0xFFFDE68A), "Conectando")
        ConnectionPhase.DISCONNECTED -> Triple(Color(0x2294A3B8), MutedText, "Offline")
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            if (state.phase == ConnectionPhase.CONNECTED) Icons.Rounded.VerifiedUser else Icons.Rounded.WifiOff,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(14.dp)
        )
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PairedPcRow(
    pc: PairedPc,
    onConnect: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF020617))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(pc.pcName, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(
                "${pc.lastIp} • ID ${pc.pcId}",
                fontSize = 11.sp,
                color = MutedText,
                fontFamily = FontFamily.Monospace
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilledTonalButton(
                onClick = onConnect,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text("Conectar", fontSize = 12.sp)
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remover", tint = Color(0xFFFCA5A5))
            }
        }
    }
}

@Composable
private fun ManualPinDialog(
    suggestedIp: String,
    onDismiss: () -> Unit,
    onSubmit: (String, String) -> Unit
) {
    var ip by remember { mutableStateOf(suggestedIp) }
    var pin by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Parear via IP + PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Clique em 'Parear Celular' no AI Sync do PC e digite o IP e o PIN de 6 dígitos:",
                    fontSize = 13.sp,
                    color = MutedText
                )
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it },
                    label = { Text("IP do PC (ex: 192.168.1.50)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { if (it.length <= 6) pin = it.filter(Char::isDigit) },
                    label = { Text("PIN de 6 dígitos") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(ip, pin) },
                enabled = ip.isNotBlank() && pin.length == 6
            ) {
                Text("Conectar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}
