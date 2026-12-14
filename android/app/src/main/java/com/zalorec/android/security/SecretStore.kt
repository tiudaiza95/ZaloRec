package com.zalorec.android.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive settings (Gemini API key) at rest using Android Keystore AES-256-GCM.
 */
class SecretStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveGeminiApiKey(apiKey: String): Boolean {
        val clean = apiKey.trim()
        if (clean.isEmpty()) {
            clearGeminiApiKey()
            return true
        }
        return try {
            encryptAndStore(clean)
            true
        } catch (_: KeyPermanentlyInvalidatedException) {
            deleteKeyAliasSafely()
            runCatching { encryptAndStore(clean) }.isSuccess
        } catch (_: InvalidKeyException) {
            deleteKeyAliasSafely()
            runCatching { encryptAndStore(clean) }.isSuccess
        } catch (_: GeneralSecurityException) {
            deleteKeyAliasSafely()
            runCatching { encryptAndStore(clean) }.isSuccess
        } catch (_: Exception) {
            false
        }
    }

    fun loadGeminiApiKey(): String {
        val packed = prefs.getString(KEY_GEMINI_ENC, null) ?: return ""
        val parts = packed.split(":", limit = 2)
        if (parts.size != 2) {
            clearGeminiApiKey()
            return ""
        }
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: KeyPermanentlyInvalidatedException) {
            clearGeminiApiKey()
            deleteKeyAliasSafely()
            ""
        } catch (_: AEADBadTagException) {
            clearGeminiApiKey()
            ""
        } catch (_: InvalidKeyException) {
            clearGeminiApiKey()
            deleteKeyAliasSafely()
            ""
        } catch (_: GeneralSecurityException) {
            clearGeminiApiKey()
            ""
        } catch (_: IllegalArgumentException) {
            clearGeminiApiKey()
            ""
        } catch (_: Exception) {
            clearGeminiApiKey()
            ""
        }
    }

    fun hasGeminiApiKey(): Boolean = loadGeminiApiKey().isNotBlank()

    fun clearGeminiApiKey() {
        prefs.edit().remove(KEY_GEMINI_ENC).apply()
    }

    private fun encryptAndStore(clean: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        prefs.edit().putString(KEY_GEMINI_ENC, packed).apply()
    }

    private fun deleteKeyAliasSafely() {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_ALIAS = "zalorec_gemini_aes_key"
        private const val PREFS_NAME = "zalorec_secrets"
        private const val KEY_GEMINI_ENC = "gemini_api_key_gcm"
    }
}
