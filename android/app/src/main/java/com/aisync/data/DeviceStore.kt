package com.aisync.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aisync.crypto.AiSyncCrypto
import com.aisync.crypto.IdentityKey
import org.json.JSONArray
import org.json.JSONObject

data class PairedPc(
    val pcId: String,
    val pcName: String,
    val pcPubB64: String,
    val lastIp: String,
    val tcpPort: Int,
    val udpPort: Int
)

/**
 * Thread-safe singleton store for Android's permanent Ed25519 identity and paired PCs.
 * Uses private app-sandbox SharedPreferences (MODE_PRIVATE) to guarantee 100% stability
 * across app restarts and OEM Keystore quirks, migrating legacy EncryptedSharedPreferences once.
 */
class DeviceStore private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyIfNeeded()
    }

    private fun migrateLegacyIfNeeded() {
        if (prefs.contains(KEY_IDENTITY_SEED)) return
        // Try migrating from legacy fallback prefs first, then legacy encrypted prefs
        val legacyFallback = appContext.getSharedPreferences("ai_sync_store_fallback", Context.MODE_PRIVATE)
        if (copyFrom(legacyFallback)) return

        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val legacyEnc = EncryptedSharedPreferences.create(
                appContext,
                "ai_sync_secure_store",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            copyFrom(legacyEnc)
        } catch (_: Exception) {
            // Legacy Keystore unreadable; start fresh cleanly in MODE_PRIVATE
        }
    }

    private fun copyFrom(src: SharedPreferences): Boolean {
        val seed = src.getString(KEY_IDENTITY_SEED, null) ?: return false
        val pcs = src.getString(KEY_PAIRED_PCS, null)
        val editor = prefs.edit().putString(KEY_IDENTITY_SEED, seed)
        if (pcs != null) editor.putString(KEY_PAIRED_PCS, pcs)
        editor.commit()
        return true
    }

    @Synchronized
    fun getOrCreateIdentity(): IdentityKey {
        val existing = prefs.getString(KEY_IDENTITY_SEED, null)
        if (!existing.isNullOrBlank()) {
            try {
                return IdentityKey(AiSyncCrypto.b64Decode(existing))
            } catch (_: Exception) {
            }
        }
        val created = IdentityKey.generate()
        prefs.edit().putString(KEY_IDENTITY_SEED, AiSyncCrypto.b64Encode(created.seed)).commit()
        return created
    }

    @Synchronized
    fun getPairedPcs(): List<PairedPc> {
        val raw = prefs.getString(KEY_PAIRED_PCS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<PairedPc>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PairedPc(
                        pcId = o.getString("pc_id"),
                        pcName = o.getString("pc_name"),
                        pcPubB64 = o.getString("pc_pub"),
                        lastIp = o.getString("last_ip"),
                        tcpPort = o.optInt("tcp_port", 47890),
                        udpPort = o.optInt("udp_port", 47891)
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun savePairedPc(pc: PairedPc) {
        val list = getPairedPcs().filterNot { it.pcPubB64 == pc.pcPubB64 }.toMutableList()
        list.add(0, pc)
        saveList(list)
    }

    @Synchronized
    fun removePairedPc(pcId: String) {
        val list = getPairedPcs().filterNot { it.pcId == pcId }
        saveList(list)
    }

    private fun saveList(list: List<PairedPc>) {
        val arr = JSONArray()
        for (pc in list) {
            arr.put(
                JSONObject().apply {
                    put("pc_id", pc.pcId)
                    put("pc_name", pc.pcName)
                    put("pc_pub", pc.pcPubB64)
                    put("last_ip", pc.lastIp)
                    put("tcp_port", pc.tcpPort)
                    put("udp_port", pc.udpPort)
                }
            )
        }
        prefs.edit().putString(KEY_PAIRED_PCS, arr.toString()).commit()
    }

    companion object {
        private const val PREFS_NAME = "ai_sync_store_v2"
        private const val KEY_IDENTITY_SEED = "identity_seed_b64"
        private const val KEY_PAIRED_PCS = "paired_pcs_json"

        @Volatile
        private var instance: DeviceStore? = null

        fun getInstance(context: Context): DeviceStore {
            return instance ?: synchronized(this) {
                instance ?: DeviceStore(context).also { instance = it }
            }
        }
    }
}
