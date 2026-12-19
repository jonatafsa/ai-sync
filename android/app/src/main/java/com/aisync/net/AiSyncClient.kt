package com.aisync.net

import android.os.Build
import com.aisync.crypto.AiSyncCrypto
import com.aisync.crypto.ControlCipher
import com.aisync.crypto.IdentityKey
import com.aisync.crypto.MediaCipher
import com.aisync.crypto.SessionKeys
import com.aisync.data.PairedPc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

data class DiscoveredPc(
    val pcId: String,
    val pcName: String,
    val ip: String,
    val tcpPort: Int,
    val udpPort: Int,
    val pcPubB64: String
)

data class QrPairingData(
    val ip: String,
    val tcpPort: Int,
    val udpPort: Int,
    val pcPubB64: String,
    val tokenB64: String,
    val pcName: String
) {
    companion object {
        fun parse(rawJson: String): QrPairingData {
            val o = JSONObject(rawJson)
            require(o.optInt("v", 0) == 1) { "Versão de QR Code incompatível" }
            return QrPairingData(
                ip = o.getString("ip"),
                tcpPort = o.optInt("tcp", 47890),
                udpPort = o.optInt("udp", 47891),
                pcPubB64 = o.getString("pc_pub"),
                tokenB64 = o.getString("token"),
                pcName = o.optString("name", "PC")
            )
        }
    }
}

sealed class ConnectMode {
    data class PairQr(val qr: QrPairingData) : ConnectMode()
    data class PairPin(val ip: String, val tcpPort: Int, val pin: String) : ConnectMode()
    data class Reconnect(val pc: PairedPc) : ConnectMode()
}

data class ActiveSession(
    val socket: Socket,
    val input: DataInputStream,
    val output: DataOutputStream,
    val controlCipher: ControlCipher,
    val mediaCipher: MediaCipher,
    val pairedPc: PairedPc,
    val sessionIdHex: String,
    val initialMuted: Boolean
)

object AiSyncNetwork {
    const val DISCOVERY_PORT = 47892
    private const val MAX_FRAME_LEN = 16 * 1024 * 1024

    suspend fun discoverLanPcs(timeoutMs: Int = 1200): List<DiscoveredPc> =
        withContext(Dispatchers.IO) {
            val found = linkedMapOf<String, DiscoveredPc>()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 350
                }
                val probe = "AISYNC_DISCOVER_V1".toByteArray(Charsets.UTF_8)
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                sock.send(DatagramPacket(probe, probe.size, broadcastAddr, DISCOVERY_PORT))

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        val o = JSONObject(text)
                        if (o.optString("proto") == "AISYNC-1") {
                            val pcId = o.getString("pc_id")
                            found[pcId] = DiscoveredPc(
                                pcId = pcId,
                                pcName = o.optString("pc_name", "PC"),
                                ip = pkt.address.hostAddress ?: continue,
                                tcpPort = o.optInt("control_port", 47890),
                                udpPort = o.optInt("media_port", 47891),
                                pcPubB64 = o.getString("pc_pub")
                            )
                        }
                    } catch (_: SocketTimeoutException) {
                        // continue until deadline
                    }
                }
            } catch (_: Exception) {
            } finally {
                sock?.close()
            }
            found.values.toList()
        }

    fun readFrame(input: DataInputStream): ByteArray {
        val len = input.readInt()
        require(len in 1..MAX_FRAME_LEN) { "Invalid TCP frame length: $len" }
        val buf = ByteArray(len)
        input.readFully(buf)
        return buf
    }

    fun writeFrame(output: DataOutputStream, payload: ByteArray) {
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    fun connectAndHandshake(
        identity: IdentityKey,
        mode: ConnectMode
    ): ActiveSession {
        val (targetIp, targetTcpPort, modeStr) = when (mode) {
            is ConnectMode.PairQr -> Triple(mode.qr.ip, mode.qr.tcpPort, "pair")
            is ConnectMode.PairPin -> Triple(mode.ip, mode.tcpPort, "pair_pin")
            is ConnectMode.Reconnect -> Triple(mode.pc.lastIp, mode.pc.tcpPort, "reconnect")
        }

        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(targetIp, targetTcpPort), 6000)
        socket.soTimeout = 10_000

        try {
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            val (clientEphPriv, clientEphPub) = AiSyncCrypto.generateEphemeralX25519()
            val clientNonce = AiSyncCrypto.randomBytes(32)
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }

            // Step 1: Send ClientHello
            val clientHello = JSONObject().apply {
                put("type", "client_hello")
                put("proto", 1)
                put("mode", modeStr)
                put("device_name", deviceName)
                put("client_pub", identity.publicB64)
                put("client_eph", AiSyncCrypto.b64Encode(clientEphPub))
                put("client_nonce", AiSyncCrypto.b64Encode(clientNonce))
            }
            writeFrame(output, clientHello.toString().toByteArray(Charsets.UTF_8))

            // Step 2: Read ServerHello
            val srvRaw = readFrame(input)
            val srv = JSONObject(String(srvRaw, Charsets.UTF_8))
            if (srv.optString("type") == "error") {
                throw IllegalStateException(srv.optString("message", "Erro no servidor"))
            }
            require(srv.optString("type") == "server_hello") { "Esperado server_hello" }

            val pcName = srv.optString("pc_name", "PC")
            val serverPubB64 = srv.getString("server_pub")
            val serverPub = AiSyncCrypto.b64Decode(serverPubB64)
            val serverEph = AiSyncCrypto.b64Decode(srv.getString("server_eph"))
            val serverNonce = AiSyncCrypto.b64Decode(srv.getString("server_nonce"))
            val serverSig = AiSyncCrypto.b64Decode(srv.getString("server_sig"))
            val mediaPort = srv.optInt("media_port", 47891)

            // Verify pinned PC public key for QR pair & reconnect
            when (mode) {
                is ConnectMode.PairQr -> {
                    require(serverPubB64 == mode.qr.pcPubB64) {
                        "Chave pública do PC não confere com o QR Code (possível ataque MITM)!"
                    }
                }
                is ConnectMode.Reconnect -> {
                    require(serverPubB64 == mode.pc.pcPubB64) {
                        "Identidade do PC mudou! Por segurança, pareie novamente."
                    }
                }
                is ConnectMode.PairPin -> {
                    // Authenticated below via server_pair_mac derived from 6-digit PIN + serverPub
                }
            }

            val t1 = AiSyncCrypto.computeTranscriptT1(
                clientPub = identity.publicBytes,
                clientEph = clientEphPub,
                clientNonce = clientNonce,
                serverPub = serverPub,
                serverEph = serverEph,
                serverNonce = serverNonce
            )

            require(AiSyncCrypto.verifyEd25519(serverPub, t1, serverSig)) {
                "Assinatura Ed25519 do PC inválida!"
            }

            val pairingKey: ByteArray? = when (mode) {
                is ConnectMode.PairQr -> AiSyncCrypto.b64Decode(mode.qr.tokenB64)
                is ConnectMode.PairPin -> AiSyncCrypto.derivePinKey(mode.pin.trim(), serverPub)
                is ConnectMode.Reconnect -> null
            }

            if (pairingKey != null) {
                val srvMacB64 = srv.optString("server_pair_mac", "")
                require(srvMacB64.isNotEmpty()) { "Servidor não enviou prova de pareamento" }
                val srvMac = AiSyncCrypto.b64Decode(srvMacB64)
                require(AiSyncCrypto.verifyPairMac(pairingKey, "SERVER", t1, srvMac)) {
                    "PIN ou QR Code inválido!"
                }
            }

            // Step 3: Send ClientAuth
            val t2 = AiSyncCrypto.computeTranscriptT2(t1)
            val clientSig = identity.sign(t2)
            val clientAuth = JSONObject().apply {
                put("type", "client_auth")
                put("client_sig", AiSyncCrypto.b64Encode(clientSig))
                if (pairingKey != null) {
                    val cMac = AiSyncCrypto.computePairMac(pairingKey, "CLIENT", t1)
                    put("client_pair_mac", AiSyncCrypto.b64Encode(cMac))
                }
                put("modules", JSONArray().put("mic").put("gallery"))
            }
            writeFrame(output, clientAuth.toString().toByteArray(Charsets.UTF_8))

            // Step 4: Derive forward-secret session keys
            val keys = SessionKeys.derive(clientEphPriv, serverEph, t1)
            val controlCipher = ControlCipher(txKey = keys.kCtrlC2S, rxKey = keys.kCtrlS2C)
            val mediaCipher = MediaCipher(sessionId = keys.sessionId, key = keys.kMediaC2S)

            // Wait for first encrypted frame ("ready")
            val encReady = readFrame(input)
            val readyPt = controlCipher.decrypt(encReady)
            val ready = JSONObject(String(readyPt, Charsets.UTF_8))
            require(ready.optString("type") == "ready") { "Esperado frame criptografado 'ready'" }

            // Tight read timeout (5s; PC pings every 1s) so disconnecting PC auto-disconnects phone fast
            socket.soTimeout = 5_000

            val pairedPc = PairedPc(
                pcId = AiSyncCrypto.fingerprintOf(serverPub),
                pcName = pcName,
                pcPubB64 = serverPubB64,
                lastIp = targetIp,
                tcpPort = targetTcpPort,
                udpPort = mediaPort
            )

            return ActiveSession(
                socket = socket,
                input = input,
                output = output,
                controlCipher = controlCipher,
                mediaCipher = mediaCipher,
                pairedPc = pairedPc,
                sessionIdHex = keys.sessionIdHex,
                initialMuted = ready.optBoolean("muted", false)
            )
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }
}
