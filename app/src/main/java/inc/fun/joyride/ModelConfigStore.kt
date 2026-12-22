package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONObject
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Encrypted storage for multi-channel model configurations and active selection. */
class ModelConfigStore(context: Context) {
    private val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun load(): ModelHubState {
        val encoded = store.getString(KEY_HUB, null) ?: return ModelHubState()
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            if (data.size <= 12) return ModelHubState()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            val json = JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
            ModelHubState.fromJson(json)
        }.getOrElse { ModelHubState() }
    }

    fun save(state: ModelHubState) {
        val payload = state.toJson().toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(payload)
        store.edit()
            .putString(KEY_HUB, Base64.encodeToString(bytes, Base64.NO_WRAP))
            .apply()
    }

    fun upsertChannel(channel: ModelChannel, activate: Boolean = true): ModelHubState {
        val next = load().upsert(channel, activate)
        save(next)
        return next
    }

    fun removeCustomChannel(channelId: String): ModelHubState {
        val next = load().removeCustom(channelId)
        save(next)
        return next
    }

    fun activateChannel(channelId: String): ModelHubState {
        val next = load().activate(channelId)
        save(next)
        return next
    }

    fun clear() {
        store.edit().clear().apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
        }
    }

    companion object {
        private const val PREFS = "model_hub"
        private const val KEY_HUB = "encrypted_hub"
        private const val ALIAS = "joyride.model.hub"
    }
}
