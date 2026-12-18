package com.aisync.modules

import com.aisync.crypto.AiSyncCrypto
import org.json.JSONObject

/**
 * Extensible Android Module contract mirroring the PC Rust SyncModule trait.
 * Mic is v1; Camera (UDP 0x02) and Gallery (TCP bulk) are pre-registered stubs.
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

class GalleryModuleStub : SyncModule {
    override val id: String = "gallery"
    override val name: String = "Galeria & Arquivos"
    override val channelId: Byte? = null
    override val isImplemented: Boolean = false
    override fun onControlMessage(cmd: String, payload: JSONObject) {}
    override fun stop() {}
}
