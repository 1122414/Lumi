package com.lumi.camera.shotplan

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.lumi.camera.BuildConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class ModelConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("model_settings", Context.MODE_PRIVATE)

    fun read(): ModelConfig {
        val hasCipher = prefs.contains("ciphertext")
        var decryptedAddress = ""
        var decryptedModel = ""
        var decryptedKey = ""
        var decryptFailed = false
        if (hasCipher) {
            decryptedAddress = prefs.getString("address", "").orEmpty()
            decryptedModel = prefs.getString("model", "").orEmpty()
            decryptedKey = try {
                val key = checkNotNull(storedKey())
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
        return initialModelConfig(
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

    // The IO worker checks commit's result before the camera switches configurations.
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun save(config: ModelConfig): Boolean {
        val encryptedPair = encryptWithSelfHeal(config.apiKey) ?: return false
        val (iv, ciphertext) = encryptedPair
        return try {
            prefs.edit().putString("address", config.address).putString("model", config.model)
                .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                .putString("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP)).commit()
        } catch (_: Exception) {
            false
        }
    }

    private fun encryptWithSelfHeal(apiKey: String): Pair<ByteArray, ByteArray>? {
        repeat(2) { attempt ->
            try {
                val key = storedKey() ?: generateSecretKey()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
                return cipher.iv to encrypted
            } catch (_: Exception) {
                if (attempt == 0) {
                    // Keystore key may have been invalidated after OS update / TEE reset; recreate once.
                    runCatching { deleteStoredKey() }
                } else {
                    return null
                }
            }
        }
        return null
    }

    private fun generateSecretKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }

    private fun deleteStoredKey() {
        KeyStore.getInstance(KEYSTORE).run {
            load(null)
            if (containsAlias(ALIAS)) deleteEntry(ALIAS)
        }
    }

    var lastFailed: Boolean
        get() = prefs.getBoolean("last_failed", false)
        set(value) { prefs.edit { putBoolean("last_failed", value) } }

    private fun storedKey(): SecretKey? = KeyStore.getInstance(KEYSTORE).run {
        load(null)
        getKey(ALIAS, null) as? SecretKey
    }

    private fun decode(name: String) = Base64.decode(prefs.getString(name, ""), Base64.NO_WRAP)

    private companion object {
        const val ALIAS = "lumi_model_api_key"
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
