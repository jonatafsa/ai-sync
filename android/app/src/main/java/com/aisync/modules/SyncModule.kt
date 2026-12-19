package com.aisync.modules

import com.aisync.crypto.AiSyncCrypto
import org.json.JSONObject

/**
 * Extensible Android Module contract mirroring the PC Rust SyncModule trait.
 * Mic (v1) and Gallery (v1) are active; Camera (UDP 0x02) is a pre-registered stub.
 */
interface SyncModule {
    val id: String
    val name: String
    val channelId: Byte?
    val isImplemented: Boolean

    fun onControlMessage(cmd: String, payload: JSONObject)
    fun stop()
}

class CameraModuleStub : SyncModule {
    override val id: String = "camera"
    override val name: String = "Câmera / Webcam"
    override val channelId: Byte = AiSyncCrypto.CHANNEL_CAMERA
    override val isImplemented: Boolean = false
    override fun onControlMessage(cmd: String, payload: JSONObject) {}
    override fun stop() {}
}
