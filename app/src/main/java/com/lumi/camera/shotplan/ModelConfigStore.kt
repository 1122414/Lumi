package com.lumi.camera.shotplan

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.util.Base64
import androidx.core.content.edit
import com.lumi.camera.BuildConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface ModelKeys {
    fun get(alias: String): SecretKey?
    fun create(alias: String): SecretKey
    fun delete(alias: String)
}

private object AndroidModelKeys : ModelKeys {
    private const val KEYSTORE = "AndroidKeyStore"

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    override fun get(alias: String) = keyStore().getKey(alias, null) as SecretKey?
    override fun delete(alias: String) = keyStore().deleteEntry(alias)
    override fun create(alias: String): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
}

internal class ModelConfigStore(private val prefs: SharedPreferences, private val keys: ModelKeys) {
    constructor(context: Context) : this(context.getSharedPreferences("model_settings", Context.MODE_PRIVATE), AndroidModelKeys)

    private fun activeAlias() = if (prefs.getString("alias", null) == ALT_ALIAS) ALT_ALIAS else ALIAS

    fun read(): ModelConfig = synchronized(lock) {
        val hasCipher = prefs.contains("ciphertext")
        var decryptedAddress = ""
        var decryptedModel = ""
        var decryptedKey = ""
        var decryptFailed = false
        if (hasCipher) {
            decryptedAddress = prefs.getString("address", "").orEmpty()
            decryptedModel = prefs.getString("model", "").orEmpty()
            decryptedKey = try {
                val key = checkNotNull(keys.get(activeAlias()))
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, decode("iv")))
                cipher.doFinal(decode("ciphertext")).toString(Charsets.UTF_8)
            } catch (_: Exception) {
                decryptFailed = true
                ""
            }
        }
        // If a restored preference file lost its Keystore key and has no usable endpoint,
        // allow Release managedGateway fallback instead of permanently bricking cloud AI.
        val hasUsableSaved = hasCipher && !(decryptFailed && decryptedAddress.isBlank())
        initialModelConfig(
            hasSaved = hasUsableSaved,
            debug = BuildConfig.DEBUG,
            saved = { ModelConfig(decryptedAddress, decryptedModel, decryptedKey) },
            defaults = {
                ModelConfig(BuildConfig.LUMI_LLM_BASE_URL, BuildConfig.LUMI_LLM_MODEL, BuildConfig.LUMI_LLM_API_KEY)
            },
            managedGateway = {
                val gwUrl = BuildConfig.LUMI_GATEWAY_URL
                val gwModel = BuildConfig.LUMI_GATEWAY_MODEL.ifBlank { "lumi-director" }
                val gwToken = BuildConfig.LUMI_GATEWAY_TOKEN
                if (gwUrl.isNotBlank() && chatEndpoint(gwUrl, BuildConfig.DEBUG) != null) {
                    ModelConfig(address = gwUrl, model = gwModel, apiKey = gwToken, managedGateway = true)
                } else null
            },
        )
    }

    private class MissingSavedKey : Exception()

    fun save(config: ModelConfig): Boolean = synchronized(lock) {
        val old = activeAlias()
        var alias = old
        try {
            val sealed = try {
                val key = keys.get(old) ?: if (prefs.contains("ciphertext")) throw MissingSavedKey() else keys.create(old)
                encrypt(key, config.apiKey)
            } catch (e: Exception) {
                val invalidated = generateSequence<Throwable>(e) { it.cause }.take(8)
                    .any { it is KeyPermanentlyInvalidatedException }
                if (e !is MissingSavedKey && !invalidated) throw e
                alias = if (old == ALIAS) ALT_ALIAS else ALIAS
                encrypt(keys.create(alias), config.apiKey)
            }
            val committed = commitConfig {
                putString("alias", alias).putString("address", config.address).putString("model", config.model)
                    .putString("iv", sealed.first).putString("ciphertext", sealed.second)
            }
            if (committed && old != alias) runCatching { keys.delete(old) }
            committed
        } catch (_: Exception) {
            false
        }
    }

    fun clear(): Boolean = synchronized(lock) {
        val committed = commitConfig { clear() }
        if (committed) for (alias in listOf(ALIAS, ALT_ALIAS)) runCatching { keys.delete(alias) }
        committed
    }

    // Android installs edits in memory even if the disk write fails. Restore that snapshot
    // under the same lock so a later save cannot retire the key for the last durable record.
    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun commitConfig(edit: SharedPreferences.Editor.() -> Unit): Boolean {
        val previous = prefs.all
        val success = runCatching { prefs.edit().apply(edit).commit() }.getOrDefault(false)
        if (!success) {
            val rollback = prefs.edit().clear()
            for ((name, value) in previous) when (value) {
                is String -> rollback.putString(name, value)
                is Boolean -> rollback.putBoolean(name, value)
            }
            runCatching { rollback.commit() }
        }
        return success
    }

    private fun encrypt(key: SecretKey, apiKey: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(cipher.iv) to Base64.getEncoder().encodeToString(encrypted)
    }

    var lastFailed: Boolean
        get() = synchronized(lock) { prefs.getBoolean("last_failed", false) }
        set(value) = synchronized(lock) { prefs.edit { putBoolean("last_failed", value) } }

    private fun decode(name: String) = Base64.getDecoder().decode(prefs.getString(name, ""))

    private companion object {
        val lock = Any()
        const val ALIAS = "lumi_model_api_key"
        const val ALT_ALIAS = "lumi_model_api_key_alt"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
