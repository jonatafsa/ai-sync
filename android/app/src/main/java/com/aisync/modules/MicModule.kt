package com.aisync.modules

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.aisync.crypto.AiSyncCrypto
import com.aisync.crypto.MediaCipher
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Ultra-low-latency 48kHz PCM16 Mono microphone capture & encrypted UDP transmitter.
 * Captures 10ms frames (480 samples = 960 bytes) on an URGENT_AUDIO thread.
 */
class MicModule(
    private val onVuLevel: (Float) -> Unit,
    private val onMuteChangedFromRemote: (Boolean) -> Unit
) : SyncModule {

    override val id: String = "mic"
    override val name: String = "Microfone Wi-Fi"
    override val channelId: Byte = AiSyncCrypto.CHANNEL_MIC
    override val isImplemented: Boolean = true

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val noiseSuppression = AtomicBoolean(true)
    private val echoCancellation = AtomicBoolean(true)
    private val gainRef = AtomicReference(1.0f)

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var noiseSuppressorEffect: NoiseSuppressor? = null

    @Volatile
    private var echoCancelerEffect: AcousticEchoCanceler? = null

    fun setMuted(value: Boolean) {
        muted.set(value)
        if (value) onVuLevel(0f)
    }

    fun isMuted(): Boolean = muted.get()

    fun setGain(gain: Float) {
        gainRef.set(gain.coerceIn(0.2f, 2.5f))
    }

    fun setNoiseSuppression(enabled: Boolean) {
        noiseSuppression.set(enabled)
        try {
            noiseSuppressorEffect?.enabled = enabled
        } catch (_: Exception) {
        }
    }

    fun setEchoCancellation(enabled: Boolean) {
        echoCancellation.set(enabled)
        try {
            echoCancelerEffect?.enabled = enabled
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun startStreaming(
        targetIp: String,
        targetUdpPort: Int,
        mediaCipher: MediaCipher
    ) {
        stop()
        running.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var record: AudioRecord? = null
            var udpSocket: DatagramSocket? = null

            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(FRAME_BYTES * 2)

                // Keep internal AudioRecord buffer tight (2x-3x frame) for minimal capture latency
                val bufferSize = minBuf.coerceAtMost(FRAME_BYTES * 6).coerceAtLeast(minBuf)

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val builder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)

                record = builder.build()

                // Attach hardware/DSP voice effects if supported by the phone
                val audioSessionId = record.audioSessionId
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressorEffect = NoiseSuppressor.create(audioSessionId)?.apply {
                        enabled = noiseSuppression.get()
                    }
                }
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCancelerEffect = AcousticEchoCanceler.create(audioSessionId)?.apply {
                        enabled = echoCancellation.get()
                    }
                }

                val targetAddr = InetAddress.getByName(targetIp)
                udpSocket = DatagramSocket().apply {
                    // DSCP EF (0xB8) prioritizes real-time voice packets on Wi-Fi WMM routers
                    try {
                        trafficClass = 0xB8
                    } catch (_: Exception) {
                    }
                    sendBufferSize = 32 * 1024
                }

                record.startRecording()

                val pcmShorts = ShortArray(FRAME_SAMPLES)
                val pcmBytes = ByteArray(FRAME_BYTES)
                var seq = 1L
                var vuCounter = 0

                while (running.get()) {
                    val read = record.read(pcmShorts, 0, FRAME_SAMPLES, AudioRecord.READ_BLOCKING)
                    if (read <= 0) continue

                    val isMuted = muted.get()
                    val gain = gainRef.get()
                    var sumSq = 0.0

                    if (isMuted) {
                        pcmBytes.fill(0)
                    } else {
                        for (i in 0 until read) {
                            val scaled = (pcmShorts[i] * gain).toInt().coerceIn(-32768, 32767)
                            val sample = scaled.toShort()
                            pcmBytes[i * 2] = (sample.toInt() and 0xFF).toByte()
                            pcmBytes[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
                            val norm = sample / 32768.0
                            sumSq += norm * norm
                        }
                    }

                    // Update UI VU meter ~25 times/sec (every 4 frames = 40ms)
                    vuCounter++
                    if (vuCounter >= 4) {
                        vuCounter = 0
                        val vu = if (isMuted) 0f else {
                            val rms = sqrt(sumSq / read).toFloat()
                            min(1f, rms * 2.8f)
                        }
                        onVuLevel(vu)
                    }

                    val flags: Byte = if (isMuted) FLAG_MUTED else 0
                    val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                    val encrypted = mediaCipher.encryptPacket(
                        channelId = AiSyncCrypto.CHANNEL_MIC,
                        flags = flags,
                        seq = seq++,
                        timestampUs = tsUs,
                        plaintext = pcmBytes,
                        plaintextLen = read * 2
                    )

                    val dgram = DatagramPacket(encrypted, encrypted.size, targetAddr, targetUdpPort)
                    udpSocket.send(dgram)
                }

                // Send end-of-stream notification packet cleanly
                try {
                    val eos = mediaCipher.encryptPacket(
                        channelId = AiSyncCrypto.CHANNEL_MIC,
                        flags = FLAG_END_OF_STREAM,
                        seq = seq,
                        timestampUs = SystemClock.elapsedRealtimeNanos() / 1000L,
                        plaintext = ByteArray(0),
                        plaintextLen = 0
                    )
                    udpSocket.send(DatagramPacket(eos, eos.size, targetAddr, targetUdpPort))
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
                // Handled gracefully when stopping or socket closes
            } finally {
                onVuLevel(0f)
                try {
                    noiseSuppressorEffect?.release()
                } catch (_: Exception) {
                }
                noiseSuppressorEffect = null
                try {
                    echoCancelerEffect?.release()
                } catch (_: Exception) {
                }
                echoCancelerEffect = null
                try {
                    record?.stop()
                    record?.release()
                } catch (_: Exception) {
                }
                try {
                    udpSocket?.close()
                } catch (_: Exception) {
                }
            }
        }, "AiSync-MicAudio")

        workerThread = thread
        thread.start()
    }

    override fun onControlMessage(cmd: String, payload: JSONObject) {
        when (cmd) {
            "set_mute" -> {
                val m = payload.optBoolean("muted", false)
                setMuted(m)
                onMuteChangedFromRemote(m)
            }
            "set_gain" -> {
                setGain(payload.optDouble("gain", 1.0).toFloat())
            }
        }
    }

    override fun stop() {
        running.set(false)
        val t = workerThread
        workerThread = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
            }
        }
        onVuLevel(0f)
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_MS = 10
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 480 samples
        const val FRAME_BYTES = FRAME_SAMPLES * 2               // 960 bytes
        const val FLAG_MUTED: Byte = 0x01
        const val FLAG_END_OF_STREAM: Byte = 0x02
    }
}
