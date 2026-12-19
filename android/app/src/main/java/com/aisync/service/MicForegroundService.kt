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
import com.aisync.modules.GalleryModule
import com.aisync.modules.GalleryTransferState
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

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
    val jitterMs: Float = 0f,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pairedPcs: List<PairedPc> = emptyList(),
    val galleryTransfer: GalleryTransferState? = null,
    val lastReceivedFile: String? = null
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
    private lateinit var galleryModule: GalleryModule
    private lateinit var modules: Map<String, SyncModule>

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var activeSession: ActiveSession? = null

    @Volatile
    private var sessionJob: Job? = null

    @Volatile
    private var userRequestedDisconnect = false

    private val sessionGeneration = AtomicLong(0L)

    override fun onCreate() {
        super.onCreate()
        store = DeviceStore.getInstance(applicationContext)
        micModule = MicModule(
            onVuLevel = { vu ->
                ServiceStateHolder.update { it.copy(vuLevel = vu) }
            },
            onMuteChangedFromRemote = { muted ->
                ServiceStateHolder.update { it.copy(muted = muted) }
                updateNotification()
            }
        )
        galleryModule = GalleryModule(
            context = applicationContext,
            scope = scope,
            sendEvent = { json -> sendControlBlocking(json) },
            onTransferState = { transfer ->
                ServiceStateHolder.update { it.copy(galleryTransfer = transfer) }
            },
            onReceivedNotice = { savedName ->
                ServiceStateHolder.update { it.copy(lastReceivedFile = savedName) }
            }
        )
        val cam = CameraModuleStub()
        modules = mapOf(
            micModule.id to micModule,
            galleryModule.id to galleryModule,
            cam.id to cam
        )
        ServiceStateHolder.update { it.copy(pairedPcs = store.getPairedPcs()) }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAIR_QR -> {
                startForegroundWithMicType()
                val raw = intent.getStringExtra(EXTRA_QR_JSON)
                if (!raw.isNullOrBlank()) {
                    try {
                        val qr = QrPairingData.parse(raw)
                        startSession(ConnectMode.PairQr(qr))
                    } catch (e: Exception) {
                        ServiceStateHolder.update {
                            it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                errorMessage = "QR Code inválido: ${e.message}"
                            )
                        }
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_PAIR_PIN -> {
                startForegroundWithMicType()
                val ip = intent.getStringExtra(EXTRA_IP) ?: ""
                val port = intent.getIntExtra(EXTRA_TCP_PORT, 47890)
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                if (ip.isNotBlank() && pin.length == 6) {
                    startSession(ConnectMode.PairPin(ip, port, pin))
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_CONNECT_PC -> {
                startForegroundWithMicType()
                val pcId = intent.getStringExtra(EXTRA_PC_ID)
                val pcs = store.getPairedPcs()
                val target = pcs.firstOrNull { it.pcId == pcId } ?: pcs.firstOrNull()
                if (target != null) {
                    startSession(ConnectMode.Reconnect(target))
                } else {
                    ServiceStateHolder.update {
                        it.copy(
                            phase = ConnectionPhase.DISCONNECTED,
                            errorMessage = "Nenhum PC pareado. Escaneie o QR Code primeiro."
                        )
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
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
        val myGen = sessionGeneration.incrementAndGet()
        userRequestedDisconnect = false
        sessionJob?.cancel()
        cleanupActiveConnection()

        startForegroundWithMicType()
        acquireLowLatencyLocks()

        sessionJob = scope.launch {
            var currentMode: ConnectMode = initialMode
            var mySession: ActiveSession? = null

            ServiceStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.CONNECTING,
                    errorMessage = null,
                    statusMessage = "Estabelecendo túnel E2EE..."
                )
            }
            updateNotification()

            try {
                // For reconnects, discover PC on LAN first in case DHCP changed its IP
                if (currentMode is ConnectMode.Reconnect) {
                    val wanted = currentMode.pc
                    val discovered = AiSyncNetwork.discoverLanPcs(800)
                    val match = discovered.firstOrNull { it.pcPubB64 == wanted.pcPubB64 }
                    if (match != null && (match.ip != wanted.lastIp || match.tcpPort != wanted.tcpPort)) {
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
                if (sessionGeneration.get() != myGen || userRequestedDisconnect) {
                    try {
                        session.socket.close()
                    } catch (_: Exception) {
                    }
                    return@launch
                }

                mySession = session
                activeSession = session
                store.savePairedPc(session.pairedPc)

                micModule.setMuted(session.initialMuted)
                ServiceStateHolder.update {
                    it.copy(
                        phase = ConnectionPhase.CONNECTED,
                        connectedPcName = session.pairedPc.pcName,
                        connectedIp = session.pairedPc.lastIp,
                        sessionIdHex = session.sessionIdHex,
                        muted = session.initialMuted,
                        rttMs = 0f,
                        jitterMs = 0f,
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

                // Run encrypted control loop; if PC disconnects or closes, exit cleanly!
                runControlLoop(session)

                if (sessionGeneration.get() == myGen) {
                    ServiceStateHolder.update {
                        it.copy(
                            phase = ConnectionPhase.DISCONNECTED,
                            connectedPcName = null,
                            connectedIp = null,
                            sessionIdHex = null,
                            vuLevel = 0f,
                            rttMs = 0f,
                            jitterMs = 0f,
                            statusMessage = if (userRequestedDisconnect) null else "Desconectado pelo PC"
                        )
                    }
                }
            } catch (e: Exception) {
                if (sessionGeneration.get() == myGen && !userRequestedDisconnect) {
                    val wasConnected = mySession != null
                    val msg = e.message ?: "Falha na conexão Wi-Fi"
                    ServiceStateHolder.update {
                        it.copy(
                            phase = ConnectionPhase.DISCONNECTED,
                            connectedPcName = null,
                            connectedIp = null,
                            sessionIdHex = null,
                            errorMessage = if (wasConnected) null else msg,
                            statusMessage = if (wasConnected) "Conexão encerrada pelo PC" else null,
                            vuLevel = 0f,
                            rttMs = 0f,
                            jitterMs = 0f
                        )
                    }
                }
            } finally {
                cleanupSession(mySession)
                if (sessionGeneration.get() == myGen) {
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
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
                                val delta = abs(rtt - smoothed)
                                val jitter = if (st.jitterMs <= 0.01f) delta else st.jitterMs * 0.75f + delta * 0.25f
                                st.copy(rttMs = smoothed, jitterMs = jitter)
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

    private fun sendControlBlocking(json: JSONObject) {
        val session = activeSession ?: return
        try {
            sendEncryptedFrame(session, json)
        } catch (_: Exception) {
        }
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
            galleryModule.stop()
            activeSession = null
        }
        try {
            expected.socket.close()
        } catch (_: Exception) {
        }
    }

    private fun cleanupActiveConnection() {
        micModule.stop()
        galleryModule.stop()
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
        val myGen = sessionGeneration.incrementAndGet()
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
            if (sessionGeneration.get() == myGen) {
                releaseLocks()
                ServiceStateHolder.update {
                    it.copy(
                        phase = ConnectionPhase.DISCONNECTED,
                        connectedPcName = null,
                        connectedIp = null,
                        sessionIdHex = null,
                        vuLevel = 0f,
                        rttMs = 0f,
                        jitterMs = 0f,
                        statusMessage = null
                    )
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep running if connected (background mic with screen off), otherwise stop cleanly
        if (ServiceStateHolder.state.value.phase != ConnectionPhase.CONNECTED) {
            disconnectAndStop()
        }
        super.onTaskRemoved(rootIntent)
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
