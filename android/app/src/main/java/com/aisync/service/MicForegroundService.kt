package com.aisync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.aisync.data.DeviceStore
import com.aisync.data.PairedPc
import com.aisync.modules.CameraModuleStub
import com.aisync.modules.GalleryModuleStub
import com.aisync.modules.MicModule
import com.aisync.modules.SyncModule
import com.aisync.net.ActiveSession
import com.aisync.net.AiSyncNetwork
import com.aisync.net.ConnectMode
import com.aisync.net.QrPairingData
import com.aisync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

data class ServiceUiState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val connectedPcName: String? = null,
    val connectedIp: String? = null,
    val sessionIdHex: String? = null,
    val muted: Boolean = false,
    val gain: Float = 1.0f,
    val noiseSuppression: Boolean = true,
    val echoCancellation: Boolean = true,
    val vuLevel: Float = 0f,
    val rttMs: Float = 0f,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pairedPcs: List<PairedPc> = emptyList()
)

object ServiceStateHolder {
    private val _state = MutableStateFlow(ServiceUiState())
    val state: StateFlow<ServiceUiState> = _state.asStateFlow()

    internal fun update(block: (ServiceUiState) -> ServiceUiState) {
        _state.update(block)
    }
}

class MicForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: DeviceStore
    private lateinit var micModule: MicModule
    private lateinit var modules: Map<String, SyncModule>

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var activeSession: ActiveSession? = null

    @Volatile
    private var sessionJob: Job? = null

    @Volatile
    private var userRequestedDisconnect = false

    override fun onCreate() {
        super.onCreate()
        store = DeviceStore(applicationContext)
        micModule = MicModule(
            onVuLevel = { vu ->
                ServiceStateHolder.update { it.copy(vuLevel = vu) }
            },
            onMuteChangedFromRemote = { muted ->
                ServiceStateHolder.update { it.copy(muted = muted) }
                updateNotification()
            }
        )
        val cam = CameraModuleStub()
        val gal = GalleryModuleStub()
        modules = mapOf(
            micModule.id to micModule,
            cam.id to cam,
            gal.id to gal
        )
        ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAIR_QR -> {
                val raw = intent.getStringExtra(EXTRA_QR_JSON)
                if (!raw.isNullOrBlank()) {
                    try {
                        val qr = QrPairingData.parse(raw)
                        startSession(ConnectMode.PairQr(qr))
                    } catch (e: Exception) {
                        ServiceStateHolder.update {
                            it.copy(errorMessage = "QR Code inválido: ${e.message}")
                        }
                    }
                }
            }
            ACTION_PAIR_PIN -> {
                val ip = intent.getStringExtra(EXTRA_IP) ?: ""
                val port = intent.getIntExtra(EXTRA_TCP_PORT, 47890)
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                if (ip.isNotBlank() && pin.length == 6) {
                    startSession(ConnectMode.PairPin(ip, port, pin))
                }
            }
            ACTION_CONNECT_PC -> {
                val pcId = intent.getStringExtra(EXTRA_PC_ID)
                val pcs = store.getPairedPcs()
                val target = pcs.firstOrNull { it.pcId == pcId } ?: pcs.firstOrNull()
                if (target != null) {
                    startSession(ConnectMode.Reconnect(target))
                } else {
                    ServiceStateHolder.update {
                        it.copy(errorMessage = "Nenhum PC pareado. Escaneie o QR Code primeiro.")
                    }
                }
            }
            ACTION_TOGGLE_MUTE -> {
                val next = !micModule.isMuted()
                micModule.setMuted(next)
                ServiceStateHolder.update { it.copy(muted = next) }
                sendControlAsync(
                    JSONObject().apply {
                        put("type", "module_cmd")
                        put("module", "mic")
                        put("cmd", "set_mute")
                        put("muted", next)
                    }
                )
                updateNotification()
            }
            ACTION_SET_GAIN -> {
                val g = intent.getFloatExtra(EXTRA_GAIN, 1.0f)
                micModule.setGain(g)
                ServiceStateHolder.update { it.copy(gain = g) }
            }
            ACTION_SET_NS -> {
                val en = intent.getBooleanExtra(EXTRA_ENABLED, true)
                micModule.setNoiseSuppression(en)
                ServiceStateHolder.update { it.copy(noiseSuppression = en) }
            }
            ACTION_SET_AEC -> {
                val en = intent.getBooleanExtra(EXTRA_ENABLED, true)
                micModule.setEchoCancellation(en)
                ServiceStateHolder.update { it.copy(echoCancellation = en) }
            }
            ACTION_DISCONNECT -> {
                disconnectAndStop()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithMicType() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun acquireLowLatencyLocks() {
        releaseLocks()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AiSync::MicWakeLock").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // up to 12h safety cap
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(lockMode, "AiSync::LowLatencyWifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun startSession(initialMode: ConnectMode) {
        userRequestedDisconnect = false
        sessionJob?.cancel()
        cleanupActiveConnection()

        startForegroundWithMicType()
        acquireLowLatencyLocks()

        sessionJob = scope.launch {
            var currentMode: ConnectMode = initialMode
            var pairedPcForReconnect: PairedPc? =
                (initialMode as? ConnectMode.Reconnect)?.pc

            while (isActive && !userRequestedDisconnect) {
                var mySession: ActiveSession? = null
                ServiceStateHolder.update {
                    it.copy(
                        phase = if (pairedPcForReconnect != null && it.phase == ConnectionPhase.RECONNECTING) {
                            ConnectionPhase.RECONNECTING
                        } else {
                            ConnectionPhase.CONNECTING
                        },
                        errorMessage = null,
                        statusMessage = "Estabelecendo túnel E2EE..."
                    )
                }
                updateNotification()

                try {
                    // For reconnects, try LAN discovery first in case PC IP changed via DHCP
                    if (currentMode is ConnectMode.Reconnect) {
                        val wanted = currentMode.pc
                        val discovered = AiSyncNetwork.discoverLanPcs(700)
                        val match = discovered.firstOrNull { it.pcPubB64 == wanted.pcPubB64 }
                        if (match != null && match.ip != wanted.lastIp) {
                            val updated = wanted.copy(
                                lastIp = match.ip,
                                tcpPort = match.tcpPort,
                                udpPort = match.udpPort,
                                pcName = match.pcName
                            )
                            store.savePairedPc(updated)
                            currentMode = ConnectMode.Reconnect(updated)
                        }
                    }

                    val identity = store.getOrCreateIdentity()
                    val session = AiSyncNetwork.connectAndHandshake(identity, currentMode)
                    mySession = session
                    activeSession = session
                    store.savePairedPc(session.pairedPc)
                    pairedPcForReconnect = session.pairedPc

                    micModule.setMuted(session.initialMuted)
                    ServiceStateHolder.update {
                        it.copy(
                            phase = ConnectionPhase.CONNECTED,
                            connectedPcName = session.pairedPc.pcName,
                            connectedIp = session.pairedPc.lastIp,
                            sessionIdHex = session.sessionIdHex,
                            muted = session.initialMuted,
                            statusMessage = "Conectado com criptografia E2EE",
                            errorMessage = null,
                            pairedPcs = store.getPairedPcs()
                        )
                    }
                    updateNotification()

                    // Notify PC that Mic module is starting
                    sendEncryptedFrame(
                        session,
                        JSONObject().apply {
                            put("type", "module_cmd")
                            put("module", "mic")
                            put("cmd", "start")
                            put("sample_rate", MicModule.SAMPLE_RATE)
                            put("channels", 1)
                            put("frame_ms", MicModule.FRAME_MS)
                        }
                    )

                    // Start ultra-low-latency UDP audio thread
                    micModule.startStreaming(
                        targetIp = session.pairedPc.lastIp,
                        targetUdpPort = session.pairedPc.udpPort,
                        mediaCipher = session.mediaCipher
                    )

                    // Run encrypted control loop (blocks until socket closes or disconnect)
                    runControlLoop(session)
                } catch (e: Exception) {
                    val msg = e.message ?: "Falha na conexão Wi-Fi"
                    val isFatalAuthError = msg.contains("não autorizado", ignoreCase = true) ||
                        msg.contains("pareie novamente", ignoreCase = true) ||
                        msg.contains("expirada", ignoreCase = true) ||
                        msg.contains("inválid", ignoreCase = true) ||
                        msg.contains("identidade", ignoreCase = true)

                    // Stop immediately on pairing/auth errors or user disconnect so we never loop blindly
                    if (pairedPcForReconnect == null || userRequestedDisconnect || isFatalAuthError) {
                        ServiceStateHolder.update {
                            it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                errorMessage = msg,
                                statusMessage = null,
                                vuLevel = 0f,
                                rttMs = 0f
                            )
                        }
                        break
                    } else {
                        ServiceStateHolder.update {
                            it.copy(
                                phase = ConnectionPhase.RECONNECTING,
                                errorMessage = "Tentando reconectar: $msg",
                                statusMessage = "Reconectando a ${pairedPcForReconnect.pcName}...",
                                vuLevel = 0f
                            )
                        }
                        updateNotification()
                    }
                } finally {
                    cleanupSession(mySession)
                }

                if (userRequestedDisconnect || pairedPcForReconnect == null) {
                    break
                }
                currentMode = ConnectMode.Reconnect(pairedPcForReconnect)
                delay(2000)
            }

            if (!isActive || userRequestedDisconnect || ServiceStateHolder.state.value.phase == ConnectionPhase.DISCONNECTED) {
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun runControlLoop(session: ActiveSession) {
        var lastPingSentUs = 0L
        val pingJob = scope.launch {
            while (isActive && activeSession === session) {
                delay(1500)
                lastPingSentUs = System.nanoTime() / 1000L
                try {
                    sendEncryptedFrame(
                        session,
                        JSONObject().apply {
                            put("type", "ping")
                            put("t_us", lastPingSentUs)
                        }
                    )
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            while (!userRequestedDisconnect && !session.socket.isClosed) {
                val enc = AiSyncNetwork.readFrame(session.input)
                val pt = session.controlCipher.decrypt(enc)
                val msg = JSONObject(String(pt, Charsets.UTF_8))
                when (msg.optString("type")) {
                    "ping" -> {
                        val tUs = msg.optLong("t_us", 0L)
                        sendEncryptedFrame(
                            session,
                            JSONObject().apply {
                                put("type", "pong")
                                put("t_us", tUs)
                            }
                        )
                    }
                    "pong" -> {
                        val sentUs = msg.optLong("t_us", 0L)
                        if (sentUs > 0) {
                            val rtt = ((System.nanoTime() / 1000L) - sentUs).coerceAtLeast(0L) / 1000f
                            ServiceStateHolder.update { st ->
                                val smoothed = if (st.rttMs <= 0.05f) rtt else st.rttMs * 0.7f + rtt * 0.3f
                                st.copy(rttMs = smoothed)
                            }
                        }
                    }
                    "module_cmd" -> {
                        val modId = msg.optString("module")
                        val cmd = msg.optString("cmd")
                        modules[modId]?.onControlMessage(cmd, msg)
                    }
                    "disconnect" -> {
                        userRequestedDisconnect = true
                        ServiceStateHolder.update {
                            it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                statusMessage = "Desconectado pelo PC",
                                vuLevel = 0f,
                                rttMs = 0f
                            )
                        }
                        break
                    }
                }
            }
        } finally {
            pingJob.cancel()
        }
    }

    @Synchronized
    private fun sendEncryptedFrame(session: ActiveSession, json: JSONObject) {
        val enc = session.controlCipher.encrypt(json.toString().toByteArray(Charsets.UTF_8))
        AiSyncNetwork.writeFrame(session.output, enc)
    }

    private fun sendControlAsync(json: JSONObject) {
        val session = activeSession ?: return
        scope.launch {
            try {
                sendEncryptedFrame(session, json)
            } catch (_: Exception) {
            }
        }
    }

    private fun cleanupSession(expected: ActiveSession?) {
        if (expected == null) return
        if (activeSession === expected) {
            micModule.stop()
            activeSession = null
        }
        try {
            expected.socket.close()
        } catch (_: Exception) {
        }
    }

    private fun cleanupActiveConnection() {
        micModule.stop()
        val s = activeSession
        activeSession = null
        if (s != null) {
            try {
                s.socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun disconnectAndStop() {
        userRequestedDisconnect = true
        val s = activeSession
        scope.launch {
            if (s != null) {
                try {
                    sendEncryptedFrame(
                        s,
                        JSONObject().apply {
                            put("type", "disconnect")
                            put("reason", "user")
                        }
                    )
                } catch (_: Exception) {
                }
            }
            cleanupActiveConnection()
            sessionJob?.cancel()
            releaseLocks()
            ServiceStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    connectedPcName = null,
                    connectedIp = null,
                    sessionIdHex = null,
                    vuLevel = 0f,
                    rttMs = 0f,
                    statusMessage = null
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Microfone Wi-Fi AI Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantém o microfone criptografado ativo mesmo com a tela bloqueada"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val st = ServiceStateHolder.state.value
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val muteIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MicForegroundService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, MicForegroundService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = when (st.phase) {
            ConnectionPhase.CONNECTED -> {
                if (st.muted) "AI Sync • Microfone MUTADO (${st.connectedPcName})"
                else "AI Sync • Microfone ATIVO (${st.connectedPcName})"
            }
            ConnectionPhase.RECONNECTING -> "AI Sync • Reconectando..."
            else -> "AI Sync • Conectando..."
        }
        val text = if (st.phase == ConnectionPhase.CONNECTED) {
            "Criptografia E2EE ativa • 48 kHz baixa latência"
        } else {
            st.statusMessage ?: "Aguardando conexão Wi-Fi segura"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                if (st.muted) "Desmutar" else "Mutar",
                muteIntent
            )
            .addAction(0, "Desconectar", stopIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        cleanupActiveConnection()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "ai_sync_mic_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PAIR_QR = "com.aisync.ACTION_PAIR_QR"
        const val ACTION_PAIR_PIN = "com.aisync.ACTION_PAIR_PIN"
        const val ACTION_CONNECT_PC = "com.aisync.ACTION_CONNECT_PC"
        const val ACTION_TOGGLE_MUTE = "com.aisync.ACTION_TOGGLE_MUTE"
        const val ACTION_SET_GAIN = "com.aisync.ACTION_SET_GAIN"
        const val ACTION_SET_NS = "com.aisync.ACTION_SET_NS"
        const val ACTION_SET_AEC = "com.aisync.ACTION_SET_AEC"
        const val ACTION_DISCONNECT = "com.aisync.ACTION_DISCONNECT"

        const val EXTRA_QR_JSON = "qr_json"
        const val EXTRA_IP = "ip"
        const val EXTRA_TCP_PORT = "tcp_port"
        const val EXTRA_PIN = "pin"
        const val EXTRA_PC_ID = "pc_id"
        const val EXTRA_GAIN = "gain"
        const val EXTRA_ENABLED = "enabled"
    }
}
