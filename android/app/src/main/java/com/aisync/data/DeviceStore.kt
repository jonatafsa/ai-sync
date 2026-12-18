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

class DeviceStore(context: Context) {
    private val prefs: SharedPreferences = createSecurePrefs(context)

    private fun createSecurePrefs(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "ai_sync_secure_store",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Safe fallback if hardware keystore is unavailable on a custom ROM
            context.getSharedPreferences("ai_sync_store_fallback", Context.MODE_PRIVATE)
        }
    }

    fun getOrCreateIdentity(): IdentityKey {
        val existing = prefs.getString(KEY_IDENTITY_SEED, null)
        if (existing != null) {
            return IdentityKey(AiSyncCrypto.b64Decode(existing))
        }
        val created = IdentityKey.generate()
        prefs.edit().putString(KEY_IDENTITY_SEED, AiSyncCrypto.b64Encode(created.seed)).commit()
        return created
    }

    fun getPairedPcs(): List<PairedPc> {
        val raw = prefs.getString(KEY_PAIRED_PCS, null) ?: return emptyList()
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
        return out
    }

    fun savePairedPc(pc: PairedPc) {
        val list = getPairedPcs().filterNot { it.pcPubB64 == pc.pcPubB64 }.toMutableList()
        list.add(0, pc)
        saveList(list)
    }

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
        private const val KEY_IDENTITY_SEED = "identity_seed_b64"
        private const val KEY_PAIRED_PCS = "paired_pcs_json"
    }
}
