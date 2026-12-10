package com.alph7.autotyper.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.alph7.autotyper.net.SecureChannel
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A PC this phone is paired with. [key] is null when it can't be unwrapped: pair again. */
class PairedPc(
    val pcId: String,
    val name: String,
    val host: String,
    val port: Int,
    val deviceId: String,
    val key: ByteArray?,
) {
    val usable: Boolean get() = key != null
    val address: String get() = "$host:$port"

    fun withAddress(newHost: String, newPort: Int) = PairedPc(pcId, name, newHost, newPort, deviceId, key)
}

/** An encrypted device key and the IV it was encrypted with. */
class WrappedKey(val iv: ByteArray, val blob: ByteArray)

/** Encrypts device keys at rest. The app uses [KeystoreKeyWrapper]; tests use a fake. */
interface KeyWrapper {
    fun wrap(plain: ByteArray): WrappedKey
    fun unwrap(wrapped: WrappedKey): ByteArray?
}

/** AES-256-GCM under a key that never leaves the Android Keystore. */
class KeystoreKeyWrapper : KeyWrapper {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun wrap(plain: ByteArray): WrappedKey {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key()) // the Keystore picks the IV
        return WrappedKey(cipher.iv, cipher.doFinal(plain))
    }

    override fun unwrap(wrapped: WrappedKey): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, wrapped.iv))
        cipher.doFinal(wrapped.blob)
    } catch (e: GeneralSecurityException) {
        null
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "autotyper_pc_device_keys"
    }
}

/** Reads and writes the paired-PC list (JSON in DataStore, keys wrapped by [KeyWrapper]). */
object PairedPcsCodec {
    fun encode(pcs: List<PairedPc>, wrapped: Map<String, WrappedKey>): String = JSONArray().apply {
        pcs.forEach { pc ->
            val key = wrapped[pc.pcId] ?: return@forEach
            put(
                JSONObject()
                    .put("pc_id", pc.pcId)
                    .put("name", pc.name)
                    .put("host", pc.host)
                    .put("port", pc.port)
                    .put("device_id", pc.deviceId)
                    .put("iv", SecureChannel.b64(key.iv))
                    .put("key", SecureChannel.b64(key.blob)),
            )
        }
    }.toString()

    /** Each saved PC with its wrapped key; malformed entries are dropped. */
    fun decode(json: String?): List<Pair<PairedPc, WrappedKey>> {
        val array = runCatching { JSONArray(json ?: return emptyList()) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val iv = SecureChannel.unb64(item.optString("iv")) ?: return@mapNotNull null
            val blob = SecureChannel.unb64(item.optString("key")) ?: return@mapNotNull null
            val pcId = item.optString("pc_id").ifEmpty { return@mapNotNull null }
            val pc = PairedPc(
                pcId = pcId,
                name = item.optString("name", "PC"),
                host = item.optString("host"),
                port = item.optInt("port", DEFAULT_PORT),
                deviceId = item.optString("device_id"),
                key = null,
            )
            pc to WrappedKey(iv, blob)
        }
    }

    const val DEFAULT_PORT = 8765
}

/** The paired PCs and which one is in use. */
class PairedPcs(private val store: DataStore<Preferences>, private val wrapper: KeyWrapper) {
    suspend fun load(): List<PairedPc> = PairedPcsCodec.decode(store.data.first()[Keys.PAIRED_PCS]).map { (pc, wrapped) ->
        PairedPc(pc.pcId, pc.name, pc.host, pc.port, pc.deviceId, wrapper.unwrap(wrapped)?.takeIf { it.size == 32 })
    }

    suspend fun currentId(): String? = store.data.first()[Keys.CURRENT_PC]

    /** Add or replace a PC (matched by pc id) and make it the current one. */
    suspend fun save(pc: PairedPc) {
        val key = requireNotNull(pc.key) { "save a PC with its key" }
        store.edit { prefs ->
            val saved = PairedPcsCodec.decode(prefs[Keys.PAIRED_PCS]).filter { it.first.pcId != pc.pcId }
            val wrapped = saved.associate { it.first.pcId to it.second } + (pc.pcId to wrapper.wrap(key))
            prefs[Keys.PAIRED_PCS] = PairedPcsCodec.encode(saved.map { it.first } + pc, wrapped)
            prefs[Keys.CURRENT_PC] = pc.pcId
        }
    }

    /** Remember a PC's new address (found when it moved on the network); the key is unchanged. */
    suspend fun updateAddress(pcId: String, host: String, port: Int) {
        store.edit { prefs ->
            val saved = PairedPcsCodec.decode(prefs[Keys.PAIRED_PCS])
            val pcs = saved.map { (pc, _) -> if (pc.pcId == pcId) pc.withAddress(host, port) else pc }
            prefs[Keys.PAIRED_PCS] = PairedPcsCodec.encode(pcs, saved.associate { it.first.pcId to it.second })
        }
    }

    suspend fun use(pcId: String) {
        store.edit { it[Keys.CURRENT_PC] = pcId }
    }

    suspend fun remove(pcId: String) {
        store.edit { prefs ->
            val saved = PairedPcsCodec.decode(prefs[Keys.PAIRED_PCS]).filter { it.first.pcId != pcId }
            prefs[Keys.PAIRED_PCS] = PairedPcsCodec.encode(saved.map { it.first }, saved.associate { it.first.pcId to it.second })
            if (prefs[Keys.CURRENT_PC] == pcId) {
                val next = saved.firstOrNull()?.first?.pcId
                if (next != null) prefs[Keys.CURRENT_PC] = next else prefs.remove(Keys.CURRENT_PC)
            }
        }
    }
}
