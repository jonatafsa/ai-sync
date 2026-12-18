package com.aisync.crypto

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.junit.Assert.*
import org.junit.Test

class AiSyncCryptoTest {

    @Test
    fun testCrossPlatformDeterministicVectors() {
        // Exact same deterministic seeds as Rust `test_cross_platform_deterministic_vectors`
        val clientId = IdentityKey(ByteArray(32) { 0x11 })
        val serverId = IdentityKey(ByteArray(32) { 0x22 })

        val clientEphPriv = X25519PrivateKeyParameters(ByteArray(32) { 0x33 }, 0)
        val clientEphPub = clientEphPriv.generatePublicKey().encoded

        val serverEphPriv = X25519PrivateKeyParameters(ByteArray(32) { 0x44 }, 0)
        val serverEphPub = serverEphPriv.generatePublicKey().encoded

        val clientNonce = ByteArray(32) { 0x55 }
        val serverNonce = ByteArray(32) { 0x66 }

        val t1 = AiSyncCrypto.computeTranscriptT1(
            clientId.publicBytes,
            clientEphPub,
            clientNonce,
            serverId.publicBytes,
            serverEphPub,
            serverNonce
        )
        val t2 = AiSyncCrypto.computeTranscriptT2(t1)

        val serverSig = serverId.sign(t1)
        assertTrue(AiSyncCrypto.verifyEd25519(serverId.publicBytes, t1, serverSig))

        val clientSig = clientId.sign(t2)
        assertTrue(AiSyncCrypto.verifyEd25519(clientId.publicBytes, t2, clientSig))

        val clientKeys = SessionKeys.derive(clientEphPriv, serverEphPub, t1)
        val serverKeys = SessionKeys.derive(serverEphPriv, clientEphPub, t1)

        assertArrayEquals(clientKeys.kCtrlC2S, serverKeys.kCtrlC2S)
        assertArrayEquals(clientKeys.kCtrlS2C, serverKeys.kCtrlS2C)
        assertArrayEquals(clientKeys.kMediaC2S, serverKeys.kMediaC2S)
        assertArrayEquals(clientKeys.kMediaS2C, serverKeys.kMediaS2C)
        assertEquals(clientKeys.sessionId, serverKeys.sessionId)

        // Control frame round-trip
        val cCtrl = ControlCipher(clientKeys.kCtrlC2S, clientKeys.kCtrlS2C)
        val sCtrl = ControlCipher(serverKeys.kCtrlS2C, serverKeys.kCtrlC2S)
        val msg = """{"type":"ping","t_us":42}""".toByteArray(Charsets.UTF_8)
        val enc = cCtrl.encrypt(msg)
        val dec = sCtrl.decrypt(enc)
        assertArrayEquals(msg, dec)

        // Media packet round-trip + tamper detection
        val cMedia = MediaCipher(clientKeys.sessionId, clientKeys.kMediaC2S)
        val sMedia = MediaCipher(serverKeys.sessionId, serverKeys.kMediaC2S)
        val pcm = ByteArray(960) { 0xAB.toByte() }
        val pkt = cMedia.encryptPacket(AiSyncCrypto.CHANNEL_MIC, 0, 1L, 123456L, pcm)
        assertEquals(AiSyncCrypto.MEDIA_HEADER_LEN + 960 + AiSyncCrypto.AEAD_TAG_LEN, pkt.size)

        val (_, decPcm) = sMedia.decryptPacket(pkt)
        assertArrayEquals(pcm, decPcm)

        // Tampered header AAD must throw AEAD failure
        val tampered = pkt.copyOf()
        tampered[9] = (tampered[9].toInt() xor 0x01).toByte()
        assertThrows(Exception::class.java) {
            sMedia.decryptPacket(tampered)
        }

        // Verify exact byte-for-byte parity with Rust PC engine (`cargo test` vectors)!
        assertEquals(
            "17a582509e19ffae8ff55facb380757fadc339ad2e05a58ab5dbf0f705fa9967",
            t1.joinToString("") { "%02x".format(it) }
        )
        assertEquals("b4c2a4933c121483", clientKeys.sessionIdHex)
        assertEquals(
            "00000000000000000e3b6e9f17ace8c3d55866a271210054bd932c83d5c78b06f7427d003a6c8906fdca196c33e118c978",
            enc.joinToString("") { "%02x".format(it) }
        )
        assertEquals(
            "496a886331779f351581d23f8e3d0843",
            pkt.takeLast(16).joinToString("") { "%02x".format(it) }
        )
    }
}
