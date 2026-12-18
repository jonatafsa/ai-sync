package com.aisync.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object AiSyncCrypto {
    val DOMAIN_TRANSCRIPT_T1 = "AISYNC-V1-TRANSCRIPT".toByteArray(Charsets.UTF_8)
    val DOMAIN_TRANSCRIPT_T2 = "AISYNC-V1-CLIENT-AUTH".toByteArray(Charsets.UTF_8)
    val DOMAIN_HKDF_INFO = "AISYNC-V1-KEYS".toByteArray(Charsets.UTF_8)
    val DOMAIN_PIN_PREFIX = "AISYNC-PIN-V1:".toByteArray(Charsets.UTF_8)

    const val MEDIA_HEADER_LEN = 26
    const val AEAD_TAG_LEN = 16
    const val CHANNEL_MIC: Byte = 0x01
    const val CHANNEL_CAMERA: Byte = 0x02
    const val CHANNEL_AUDIO_RETURN: Byte = 0x03

    private val secureRandom = SecureRandom()

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { secureRandom.nextBytes(it) }

    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun b64Decode(s: String): ByteArray = Base64.getDecoder().decode(s)

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun fingerprintOf(pubBytes: ByteArray): String {
        val hash = sha256(pubBytes)
        return hash.take(8).joinToString("") { "%02x".format(it) }
    }

    fun computeTranscriptT1(
        clientPub: ByteArray,
        clientEph: ByteArray,
        clientNonce: ByteArray,
        serverPub: ByteArray,
        serverEph: ByteArray,
        serverNonce: ByteArray
    ): ByteArray = sha256(
        DOMAIN_TRANSCRIPT_T1,
        clientPub,
        clientEph,
        clientNonce,
        serverPub,
        serverEph,
        serverNonce
    )

    fun computeTranscriptT2(t1: ByteArray): ByteArray = sha256(DOMAIN_TRANSCRIPT_T2, t1)

    fun derivePinKey(pin: String, serverPub: ByteArray): ByteArray =
        sha256(DOMAIN_PIN_PREFIX, pin.toByteArray(Charsets.UTF_8), serverPub)

    fun computePairMac(key: ByteArray, role: String, t1: ByteArray): ByteArray {
        val hmac = HMac(SHA256Digest())
        hmac.init(KeyParameter(key))
        val roleBytes = role.toByteArray(Charsets.UTF_8)
        hmac.update(roleBytes, 0, roleBytes.size)
        hmac.update(t1, 0, t1.size)
        val out = ByteArray(32)
        hmac.doFinal(out, 0)
        return out
    }

    fun verifyPairMac(key: ByteArray, role: String, t1: ByteArray, provided: ByteArray): Boolean {
        val expected = computePairMac(key, role, t1)
        return MessageDigest.isEqual(expected, provided)
    }

    fun verifyEd25519(pubBytes: ByteArray, message: ByteArray, sigBytes: ByteArray): Boolean {
        if (pubBytes.size != 32 || sigBytes.size != 64) return false
        return try {
            val pub = Ed25519PublicKeyParameters(pubBytes, 0)
            val verifier = Ed25519Signer()
            verifier.init(false, pub)
            verifier.update(message, 0, message.size)
            verifier.verifySignature(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun generateEphemeralX25519(): Pair<X25519PrivateKeyParameters, ByteArray> {
        val priv = X25519PrivateKeyParameters(randomBytes(32), 0)
        val pub = priv.generatePublicKey().encoded
        return priv to pub
    }
}

class IdentityKey(val seed: ByteArray) {
    init {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
    }

    private val privParams = Ed25519PrivateKeyParameters(seed, 0)
    val publicBytes: ByteArray = privParams.generatePublicKey().encoded
    val publicB64: String = AiSyncCrypto.b64Encode(publicBytes)
    val deviceId: String = AiSyncCrypto.fingerprintOf(publicBytes)

    fun sign(message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, privParams)
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    companion object {
        fun generate(): IdentityKey = IdentityKey(AiSyncCrypto.randomBytes(32))
    }
}

data class SessionKeys(
    val kCtrlC2S: ByteArray,
    val kCtrlS2C: ByteArray,
    val kMediaC2S: ByteArray,
    val kMediaS2C: ByteArray,
    val sessionId: Long
) {
    val sessionIdHex: String
        get() = "%016x".format(sessionId)

    companion object {
        fun derive(
            localEphPriv: X25519PrivateKeyParameters,
            remoteEphPubBytes: ByteArray,
            t1: ByteArray
        ): SessionKeys {
            require(remoteEphPubBytes.size == 32) { "Remote X25519 public key must be 32 bytes" }
            val remotePub = X25519PublicKeyParameters(remoteEphPubBytes, 0)
            val shared = ByteArray(32)
            localEphPriv.generateSecret(remotePub, shared, 0)
            // Reject low-order all-zero shared secret
            var acc = 0
            for (b in shared) acc = acc or (b.toInt() and 0xFF)
            require(acc != 0) { "Invalid X25519 shared secret (all zeros)" }
            return fromSharedSecret(shared, t1)
        }

        fun fromSharedSecret(sharedSecret: ByteArray, t1: ByteArray): SessionKeys {
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(sharedSecret, t1, AiSyncCrypto.DOMAIN_HKDF_INFO))
            val okm = ByteArray(136)
            hkdf.generateBytes(okm, 0, okm.size)

            val sid = ByteBuffer.wrap(okm, 128, 8).order(ByteOrder.BIG_ENDIAN).long
            return SessionKeys(
                kCtrlC2S = okm.copyOfRange(0, 32),
                kCtrlS2C = okm.copyOfRange(32, 64),
                kMediaC2S = okm.copyOfRange(64, 96),
                kMediaS2C = okm.copyOfRange(96, 128),
                sessionId = sid
            )
        }
    }
}

/**
 * Encrypted TCP Control Channel (domain byte 0x01, exact match with Rust ControlCipher)
 */
class ControlCipher(
    private val txKey: ByteArray,
    private val rxKey: ByteArray
) {
    private var txSeq: Long = 0L
    private var rxSeq: Long = 0L

    private fun makeNonce(seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(0)
        buf.put(0)
        buf.put(0)
        buf.put(0x01)
        buf.putLong(seq)
        return buf.array()
    }

    private fun longToBeBytes(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

    @Synchronized
    fun encrypt(plaintext: ByteArray): ByteArray {
        val seq = txSeq++
        val seqBytes = longToBeBytes(seq)
        val nonce = makeNonce(seq)

        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(txKey), 128, nonce, seqBytes))
        val out = ByteArray(8 + cipher.getOutputSize(plaintext.size))
        System.arraycopy(seqBytes, 0, out, 0, 8)
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 8)
        cipher.doFinal(out, 8 + len)
        return out
    }

    @Synchronized
    fun decrypt(frame: ByteArray): ByteArray {
        require(frame.size >= 8 + AiSyncCrypto.AEAD_TAG_LEN) { "Encrypted control frame too short" }
        val seqBytes = frame.copyOfRange(0, 8)
        val seq = ByteBuffer.wrap(seqBytes).order(ByteOrder.BIG_ENDIAN).long
        require(seq == rxSeq) { "Control RX sequence mismatch (expected $rxSeq, got $seq)" }

        val nonce = makeNonce(seq)
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(rxKey), 128, nonce, seqBytes))
        val ctLen = frame.size - 8
        val out = ByteArray(cipher.getOutputSize(ctLen))
        val len = cipher.processBytes(frame, 8, ctLen, out, 0)
        val finalLen = cipher.doFinal(out, len)
        rxSeq++
        return if (len + finalLen == out.size) out else out.copyOf(len + finalLen)
    }
}

/**
 * Encrypted UDP Real-Time Media Channel (domain byte 0x02, exact match with Rust MediaCipher)
 */
class MediaCipher(
    private val sessionId: Long,
    private val key: ByteArray
) {
    private val keyParam = KeyParameter(key)

    private fun makeNonce(seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(0)
        buf.put(0)
        buf.put(0)
        buf.put(0x02)
        buf.putLong(seq)
        return buf.array()
    }

    fun encryptPacket(
        channelId: Byte,
        flags: Byte,
        seq: Long,
        timestampUs: Long,
        plaintext: ByteArray,
        plaintextLen: Int = plaintext.size
    ): ByteArray {
        require(seq >= 1L) { "Media seq must be >= 1" }
        val header = ByteArray(AiSyncCrypto.MEDIA_HEADER_LEN)
        val hdrBuf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        hdrBuf.putLong(sessionId)
        hdrBuf.put(channelId)
        hdrBuf.put(flags)
        hdrBuf.putLong(seq)
        hdrBuf.putLong(timestampUs)

        val nonce = makeNonce(seq)
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(keyParam, 128, nonce, header))

        val out = ByteArray(AiSyncCrypto.MEDIA_HEADER_LEN + plaintextLen + AiSyncCrypto.AEAD_TAG_LEN)
        System.arraycopy(header, 0, out, 0, AiSyncCrypto.MEDIA_HEADER_LEN)
        val len = cipher.processBytes(plaintext, 0, plaintextLen, out, AiSyncCrypto.MEDIA_HEADER_LEN)
        cipher.doFinal(out, AiSyncCrypto.MEDIA_HEADER_LEN + len)
        return out
    }

    fun decryptPacket(datagram: ByteArray): Pair<ByteArray, ByteArray> {
        require(datagram.size >= AiSyncCrypto.MEDIA_HEADER_LEN + AiSyncCrypto.AEAD_TAG_LEN)
        val header = datagram.copyOfRange(0, AiSyncCrypto.MEDIA_HEADER_LEN)
        val hdrBuf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val sid = hdrBuf.long
        require(sid == sessionId) { "Session ID mismatch" }
        hdrBuf.get() // channelId
        hdrBuf.get() // flags
        val seq = hdrBuf.long

        val nonce = makeNonce(seq)
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(keyParam, 128, nonce, header))
        val ctLen = datagram.size - AiSyncCrypto.MEDIA_HEADER_LEN
        val pt = ByteArray(cipher.getOutputSize(ctLen))
        val len = cipher.processBytes(datagram, AiSyncCrypto.MEDIA_HEADER_LEN, ctLen, pt, 0)
        val finalLen = cipher.doFinal(pt, len)
        val out = if (len + finalLen == pt.size) pt else pt.copyOf(len + finalLen)
        return header to out
    }
}
