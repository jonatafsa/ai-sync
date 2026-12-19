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
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aisync.data.DeviceStore
import com.aisync.data.PairedPc
import com.aisync.modules.GalleryModule
import com.aisync.net.AiSyncNetwork
import com.aisync.net.DiscoveredPc
import com.aisync.service.ConnectionPhase
import com.aisync.service.MicForegroundService
import com.aisync.service.ServiceStateHolder
import com.aisync.service.ServiceUiState
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private val DeepNavyTop = Color(0xFF060E23)
private val DeepNavyBot = Color(0xFF030816)
private val GlassCard = Color(0xCC0B1630)
private val GlassBorder = Color(0x3364748B)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentMint = Color(0xFF10B981)
private val LiveGreen = Color(0xFF22C55E)
private val WarmAmber = Color(0xFFF59E0B)
private val MuteRed = Color(0xFFEF4444)
private val MutedText = Color(0xFF94A3B8)

private enum class MobileTab { AUDIO, GALLERY, SETTINGS }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val store = DeviceStore.getInstance(applicationContext)
        ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = AccentCyan,
                    secondary = AccentMint,
                    background = DeepNavyTop,
                    surface = GlassCard,
                    onBackground = Color(0xFFF8FAFC),
                    onSurface = Color(0xFFF8FAFC)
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

    var activeTab by remember { mutableStateOf(MobileTab.AUDIO) }
    var showManualDialog by remember { mutableStateOf(false) }
    var discoveredPcs by remember { mutableStateOf<List<DiscoveredPc>>(emptyList()) }
    var scanningLan by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var hasGalleryPerm by remember { mutableStateOf(GalleryModule.hasAnyGalleryPermission(context)) }
    var isPartialGalleryPerm by remember { mutableStateOf(GalleryModule.isPartialAccessOnly(context)) }
    var eqTick by remember { mutableIntStateOf(0) }

    val galleryPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasGalleryPerm = GalleryModule.hasAnyGalleryPermission(context)
        isPartialGalleryPerm = GalleryModule.isPartialAccessOnly(context)
    }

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

    LaunchedEffect(state.phase, state.muted) {
        while (state.phase == ConnectionPhase.CONNECTED && !state.muted) {
            eqTick = (eqTick + 1) % 10000
            delay(75)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(DeepNavyTop, DeepNavyBot)))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Brand Header (matches Image 2)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0D1E3F))
                            .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = AccentMint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Bold)) {
                                append("AI ")
                            }
                            withStyle(SpanStyle(color = AccentCyan, fontWeight = FontWeight.Bold)) {
                                append("Sync")
                            }
                        },
                        fontSize = 21.sp
                    )
                }

                IconButton(
                    onClick = { activeTab = MobileTab.SETTINGS },
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color(0x2238BDF8))
                ) {
                    Icon(
                        Icons.Rounded.Settings,
                        contentDescription = "Ajustes",
                        tint = Color(0xFFCBD5E1),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Tab Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Global error banner if present
                state.errorMessage?.let { err ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x2EEF4444))
                            .border(1.dp, Color(0x55EF4444), RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Warning, contentDescription = null, tint = Color(0xFFFCA5A5))
                        Text(err, fontSize = 12.sp, color = Color(0xFFFECACA))
                    }
                }

                when (activeTab) {
                    MobileTab.AUDIO -> AudioTabContent(
                        state = state,
                        eqTick = eqTick,
                        onMainButtonClick = {
                            if (state.phase == ConnectionPhase.CONNECTED) {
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
                                    setPrompt("Escaneie o QR Code no AI Sync do PC")
                                    setBeepEnabled(false)
                                    setOrientationLocked(true)
                                }
                                qrLauncher.launch(opts)
                            }
                        },
                        onDisconnect = { sendServiceIntent(MicForegroundService.ACTION_DISCONNECT) },
                        onScanQr = {
                            val opts = ScanOptions().apply {
                                setPrompt("Escaneie o QR Code no AI Sync do PC")
                                setBeepEnabled(false)
                                setOrientationLocked(true)
                            }
                            qrLauncher.launch(opts)
                        },
                        onGainChange = { v ->
                            ServiceStateHolder.update { it.copy(gain = v) }
                            sendServiceIntent(MicForegroundService.ACTION_SET_GAIN) {
                                putExtra(MicForegroundService.EXTRA_GAIN, v)
                            }
                        }
                    )

                    MobileTab.GALLERY -> GalleryTabContent(
                        state = state,
                        hasGalleryPerm = hasGalleryPerm,
                        isPartialGalleryPerm = isPartialGalleryPerm,
                        onRequestPermission = {
                            galleryPermissionLauncher.launch(GalleryModule.requiredPermissions())
                        }
                    )

                    MobileTab.SETTINGS -> SettingsTabContent(
                        state = state,
                        scanningLan = scanningLan,
                        onScanQr = {
                            val opts = ScanOptions().apply {
                                setPrompt("Escaneie o QR Code no AI Sync do PC")
                                setBeepEnabled(false)
                                setOrientationLocked(true)
                            }
                            qrLauncher.launch(opts)
                        },
                        onOpenManualPin = { showManualDialog = true },
                        onRefreshLan = {
                            scope.launch {
                                scanningLan = true
                                discoveredPcs = AiSyncNetwork.discoverLanPcs(1000)
                                scanningLan = false
                            }
                        },
                        onConnectPc = { pc ->
                            ensureAudioPermissionThen {
                                sendServiceIntent(MicForegroundService.ACTION_CONNECT_PC) {
                                    putExtra(MicForegroundService.EXTRA_PC_ID, pc.pcId)
                                }
                            }
                            activeTab = MobileTab.AUDIO
                        },
                        onDeletePc = { pc ->
                            val store = DeviceStore.getInstance(context)
                            store.removePairedPc(pc.pcId)
                            ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }
                        },
                        onToggleNs = { checked ->
                            ServiceStateHolder.update { it.copy(noiseSuppression = checked) }
                            sendServiceIntent(MicForegroundService.ACTION_SET_NS) {
                                putExtra(MicForegroundService.EXTRA_ENABLED, checked)
                            }
                        },
                        onToggleAec = { checked ->
                            ServiceStateHolder.update { it.copy(echoCancellation = checked) }
                            sendServiceIntent(MicForegroundService.ACTION_SET_AEC) {
                                putExtra(MicForegroundService.EXTRA_ENABLED, checked)
                            }
                        }
                    )
                }

                Spacer(Modifier.height(10.dp))
            }

            // Bottom Navigation Bar (matches Image 2)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xE6050B18))
                    .border(width = 1.dp, color = Color(0x1F94A3B8))
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BottomNavItem(
                    label = "Áudio",
                    icon = Icons.Rounded.GraphicEq,
                    selected = activeTab == MobileTab.AUDIO,
                    onClick = { activeTab = MobileTab.AUDIO }
                )
                BottomNavItem(
                    label = "Galeria",
                    icon = Icons.Rounded.PhotoLibrary,
                    selected = activeTab == MobileTab.GALLERY,
                    onClick = { activeTab = MobileTab.GALLERY }
                )
                BottomNavItem(
                    label = "Ajustes",
                    icon = Icons.Rounded.Tune,
                    selected = activeTab == MobileTab.SETTINGS,
                    onClick = { activeTab = MobileTab.SETTINGS }
                )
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
                activeTab = MobileTab.AUDIO
            }
        )
    }
}

@Composable
private fun AudioTabContent(
    state: ServiceUiState,
    eqTick: Int,
    onMainButtonClick: () -> Unit,
    onDisconnect: () -> Unit,
    onScanQr: () -> Unit,
    onGainChange: (Float) -> Unit
) {
    val isConnected = state.phase == ConnectionPhase.CONNECTED
    val isConnecting = state.phase == ConnectionPhase.CONNECTING || state.phase == ConnectionPhase.RECONNECTING

    // 1. Glass Connection Card (matches Image 2 top card)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isConnected -> LiveGreen
                                isConnecting -> WarmAmber
                                else -> MutedText
                            }
                        )
                )
                Text(
                    text = when {
                        isConnected -> "Conectado"
                        isConnecting -> "Conectando..."
                        else -> "Desconectado"
                    },
                    color = when {
                        isConnected -> LiveGreen
                        isConnecting -> WarmAmber
                        else -> MutedText
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    if (isConnected) Icons.Rounded.Wifi else Icons.Rounded.WifiOff,
                    contentDescription = null,
                    tint = if (isConnected) AccentCyan else MutedText,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = state.connectedIp ?: "Wi-Fi Local",
                    color = Color(0xFFCBD5E1),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    Icons.Rounded.DesktopWindows,
                    contentDescription = null,
                    tint = MutedText,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = when {
                        isConnected -> "PC • ${state.connectedPcName}"
                        state.pairedPcs.isNotEmpty() -> "PC • ${state.pairedPcs.first().pcName}"
                        else -> "Nenhum PC pareado"
                    },
                    color = Color(0xFFCBD5E1),
                    fontSize = 13.sp
                )
            }

            if (isConnected || isConnecting) {
                Text(
                    text = if (isConnected) "Desconectar" else "Cancelar",
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0x28EF4444))
                        .clickable { onDisconnect() }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            } else {
                Text(
                    text = "Escanear QR",
                    color = AccentCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0x2238BDF8))
                        .clickable { onScanQr() }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }

    // 2. Central Glowing Concentric Mic Button (matches Image 2!)
    val animatedVu by animateFloatAsState(
        targetValue = if (isConnected && !state.muted) state.vuLevel else 0f,
        label = "mobileVu"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(196.dp)
        ) {
            val ringColor = when {
                !isConnected -> AccentCyan
                state.muted -> MuteRed
                else -> LiveGreen
            }
            // Outer ambient ring
            Box(
                modifier = Modifier
                    .size(182.dp)
                    .scale(1f + animatedVu * 0.08f)
                    .clip(CircleShape)
                    .border(1.5.dp, ringColor.copy(alpha = 0.25f), CircleShape)
            )
            // Mid glowing ring
            Box(
                modifier = Modifier
                    .size(148.dp)
                    .scale(1f + animatedVu * 0.14f)
                    .clip(CircleShape)
                    .background(ringColor.copy(alpha = 0.12f))
                    .border(2.dp, ringColor.copy(alpha = 0.55f), CircleShape)
            )
            // Core luminous button
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(112.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            !isConnected -> Brush.linearGradient(listOf(Color(0xFF0EA5E9), Color(0xFF4F46E5)))
                            state.muted -> Brush.linearGradient(listOf(Color(0xFFEF4444), Color(0xFFB91C1C)))
                            else -> Brush.linearGradient(listOf(Color(0xFF22C55E), Color(0xFF059669)))
                        }
                    )
                    .clickable { onMainButtonClick() }
            ) {
                Icon(
                    imageVector = when {
                        !isConnected -> Icons.Rounded.Mic
                        state.muted -> Icons.Rounded.MicOff
                        else -> Icons.Rounded.Mic
                    },
                    contentDescription = "Microfone",
                    tint = Color.White,
                    modifier = Modifier.size(48.dp)
                )
            }
        }

        Text(
            text = when {
                isConnected && state.muted -> "Microfone Mutado"
                isConnected -> "Transmitindo"
                isConnecting -> "Conectando..."
                else -> "Pronto para conectar"
            },
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )
        Text(
            text = when {
                isConnected && state.muted -> "Toque para falar"
                isConnected -> "Toque para pausar"
                state.pairedPcs.isNotEmpty() -> "Toque para conectar a ${state.pairedPcs.first().pcName}"
                else -> "Toque para escanear o QR Code do PC"
            },
            fontSize = 13.sp,
            color = AccentCyan.copy(alpha = 0.85f)
        )
    }

    // 3. Multi-bar Cyan -> Green -> Amber Equalizer (matches Image 2!)
    EqualizerBars(
        vuLevel = if (isConnected && !state.muted) state.vuLevel else 0f,
        active = isConnected && !state.muted,
        tick = eqTick
    )

    // 4. Two Side-by-Side Glass Info Cards (48 kHz + E2EE)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(GlassCard)
                .border(
                    1.dp,
                    if (isConnected && !state.muted) Color(0x6610B981) else GlassBorder,
                    RoundedCornerShape(16.dp)
                )
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.Rounded.GraphicEq,
                contentDescription = null,
                tint = AccentMint,
                modifier = Modifier.size(22.dp)
            )
            Column {
                Text(
                    if (isConnected && !state.muted) "Transmitindo" else "Áudio HD",
                    fontSize = 11.sp,
                    color = MutedText
                )
                Text(
                    "48 kHz",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = AccentMint
                )
            }
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(GlassCard)
                .border(1.dp, GlassBorder, RoundedCornerShape(16.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.Rounded.Lock,
                contentDescription = null,
                tint = AccentCyan,
                modifier = Modifier.size(20.dp)
            )
            Column {
                Text("E2EE", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("Ponta a ponta", fontSize = 11.sp, color = MutedText)
            }
        }
    }

    // 5. Ping & Jitter Telemetry Strip (matches Image 2!)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = MutedText)) { append("Ping  ") }
                withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Bold)) {
                    append(if (isConnected) "${"%.1f".format(state.rttMs)} ms" else "—")
                }
                withStyle(SpanStyle(color = AccentCyan)) { append("   •   ") }
                withStyle(SpanStyle(color = MutedText)) { append("Jitter  ") }
                withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Bold)) {
                    append(if (isConnected) "${"%.1f".format(state.jitterMs)} ms" else "—")
                }
            },
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace
        )

        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(Color(0x2238BDF8)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Rounded.Timeline,
                contentDescription = null,
                tint = AccentCyan,
                modifier = Modifier.size(16.dp)
            )
        }
    }

    // 6. Mic Gain Slider Card (matches Image 2!)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Ganho do microfone", fontSize = 13.sp, color = Color(0xFFCBD5E1))
            Text(
                "${(state.gain * 100).toInt()}%",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = AccentMint
            )
        }
        Slider(
            value = state.gain,
            onValueChange = onGainChange,
            valueRange = 0.3f..2.2f,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = AccentMint,
                inactiveTrackColor = Color(0xFF1E293B)
            )
        )
    }
}

@Composable
private fun EqualizerBars(vuLevel: Float, active: Boolean, tick: Int) {
    val barCount = 28
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 6.dp)
    ) {
        val gap = 4.dp.toPx()
        val barWidth = (size.width - gap * (barCount - 1)) / barCount
        val maxH = size.height

        for (i in 0 until barCount) {
            val t = i.toFloat() / (barCount - 1)
            val color = if (t < 0.55f) {
                lerp(AccentCyan, LiveGreen, t / 0.55f)
            } else {
                lerp(LiveGreen, WarmAmber, (t - 0.55f) / 0.45f)
            }
            val centerFactor = 1f - abs(t - 0.5f) * 1.1f
            val h = if (!active) {
                6.dp.toPx()
            } else {
                val wave = (sin(tick * 0.5 + i * 0.65) * 0.5 + 0.5).toFloat()
                val wave2 = (cos(tick * 0.33 - i * 0.9) * 0.5 + 0.5).toFloat()
                val energy = (vuLevel * 1.35f + 0.14f).coerceIn(0.14f, 1f)
                (8.dp.toPx() + maxH * 0.82f * energy * centerFactor.coerceAtLeast(0.3f) * (0.4f + wave * 0.4f + wave2 * 0.2f))
                    .coerceAtMost(maxH)
            }

            val x = i * (barWidth + gap)
            val y = maxH - h
            drawRoundRect(
                color = if (active) color else Color(0x3364748B),
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
private fun GalleryTabContent(
    state: ServiceUiState,
    hasGalleryPerm: Boolean,
    isPartialGalleryPerm: Boolean,
    onRequestPermission: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Galeria & Arquivos", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                text = when {
                    isPartialGalleryPerm -> "Acesso parcial"
                    hasGalleryPerm -> "Permitido"
                    else -> "Sem permissão"
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    isPartialGalleryPerm -> WarmAmber
                    hasGalleryPerm -> LiveGreen
                    else -> MutedText
                }
            )
        }

        Text(
            "Permita acesso à galeria para navegar e baixar fotos/vídeos no PC pela sessão TCP criptografada. Arquivos enviados pelo PC são salvos em Pictures/AI Sync, Movies/AI Sync ou Download/AI Sync.",
            fontSize = 12.sp,
            color = MutedText
        )

        if (!hasGalleryPerm || isPartialGalleryPerm) {
            Button(
                onClick = onRequestPermission,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan)
            ) {
                Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (isPartialGalleryPerm) "Gerenciar acesso à galeria"
                    else "Permitir acesso à galeria",
                    color = Color(0xFF031226),
                    fontWeight = FontWeight.Bold
                )
            }
        }

        state.galleryTransfer?.let { tx ->
            val label = if (tx.direction == "upload") "Recebendo do PC" else "Enviando para o PC"
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("$label: ${tx.fileName}", fontSize = 12.sp, color = AccentCyan, modifier = Modifier.weight(1f))
                    Text("${tx.percent}%", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = AccentMint)
                }
                LinearProgressIndicator(
                    progress = { tx.percent / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = AccentMint,
                    trackColor = Color(0xFF1E293B)
                )
            }
        }

        state.lastReceivedFile?.let { savedName ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x2222C55E))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = LiveGreen, modifier = Modifier.size(18.dp))
                Text("Arquivo salvo: $savedName", fontSize = 13.sp, color = Color(0xFFBBF7D0))
            }
        }
    }
}

@Composable
private fun SettingsTabContent(
    state: ServiceUiState,
    scanningLan: Boolean,
    onScanQr: () -> Unit,
    onOpenManualPin: () -> Unit,
    onRefreshLan: () -> Unit,
    onConnectPc: (PairedPc) -> Unit,
    onDeletePc: (PairedPc) -> Unit,
    onToggleNs: (Boolean) -> Unit,
    onToggleAec: (Boolean) -> Unit
) {
    // Pairing Actions
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Button(
            onClick = onScanQr,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = AccentCyan)
        ) {
            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color(0xFF031226))
            Spacer(Modifier.width(6.dp))
            Text("Escanear QR", color = Color(0xFF031226), fontWeight = FontWeight.Bold)
        }
        OutlinedButton(
            onClick = onOpenManualPin,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Rounded.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("IP + PIN")
        }
    }

    // Paired PCs Card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("PCs Pareados", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            IconButton(onClick = onRefreshLan, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = "Buscar na rede",
                    tint = if (scanningLan) AccentCyan else MutedText
                )
            }
        }

        if (state.pairedPcs.isEmpty()) {
            Text("Nenhum PC pareado ainda.", fontSize = 13.sp, color = MutedText)
        } else {
            state.pairedPcs.forEach { pc ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF040B1A))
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
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilledTonalButton(
                            onClick = { onConnectPc(pc) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Conectar", fontSize = 12.sp)
                        }
                        IconButton(onClick = { onDeletePc(pc) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remover", tint = Color(0xFFFCA5A5))
                        }
                    }
                }
            }
        }
    }

    // Voice Processing Card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(GlassCard)
            .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Processamento de Voz", fontWeight = FontWeight.Bold, fontSize = 15.sp)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Supressão de Ruído (NS)", fontSize = 14.sp)
                Text("Reduz barulho de ventilador e fundo", fontSize = 12.sp, color = MutedText)
            }
            Switch(checked = state.noiseSuppression, onCheckedChange = onToggleNs)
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
            Switch(checked = state.echoCancellation, onCheckedChange = onToggleAec)
        }
    }
}

@Composable
private fun BottomNavItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    val tint = if (selected) AccentCyan else MutedText
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Text(label, color = tint, fontSize = 11.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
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
                    "Abra o QR Code no PC e digite o IP e o PIN de 6 dígitos:",
                    fontSize = 13.sp,
                    color = MutedText
                )
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it },
                    label = { Text("IP do PC (ex: 192.168.0.2)") },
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
