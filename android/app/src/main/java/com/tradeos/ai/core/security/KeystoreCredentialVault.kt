package com.tradeos.ai.core.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Universal Android Credential Vault supporting Android 5.0 (API 21) through Android 16 (API 36).
 * - API 23+ (Android 6.0+): Hardware-backed `AndroidKeyStore` AES-256-GCM master key.
 * - API 21–22 (Android 5.0–5.1): Randomly generated 256-bit AES-GCM key persisted in private mode-0 app sandbox.
 */
interface CredentialVault {
    fun putSecret(key: String, value: String)
    fun getSecret(key: String): String?
    fun removeSecret(key: String)
    fun revokeAllCredentials()
    fun hasSecret(key: String): Boolean
}

object CredentialKeys {
    const val ANTHROPIC_API_KEY = "anthropic_api_key"
    const val ANTHROPIC_MODEL_ID = "anthropic_model_id"
    const val BACKEND_BASE_URL = "backend_base_url"
    const val BACKEND_BEARER_TOKEN = "backend_bearer_token"
    const val ZERODHA_API_KEY = "zerodha_api_key"
    const val ZERODHA_ACCESS_TOKEN = "zerodha_access_token"

    fun redact(raw: String?): String {
        if (raw.isNullOrBlank()) return "<EMPTY>"
        val trimmed = raw.trim()
        if (trimmed.length <= 8) return "****"
        return "${trimmed.take(4)}...****...${trimmed.takeLast(3)}"
    }

    fun sanitizeLogMessage(message: String, knownSecrets: Collection<String?> = emptyList()): String {
        var sanitized = message
            .replace(Regex("""sk-ant-[A-Za-z0-9\-_]+"""), "sk-ant-[REDACTED]")
            .replace(Regex("""Bearer\s+[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE), "Bearer [REDACTED]")
            .replace(Regex("""token\s+[A-Za-z0-9]+:[A-Za-z0-9]+""", RegexOption.IGNORE_CASE), "token [REDACTED]")
        for (s in knownSecrets) {
            if (!s.isNullOrBlank() && s.length >= 6) {
                sanitized = sanitized.replace(s, "[REDACTED]")
            }
        }
        return sanitized
    }
}

class KeystoreCredentialVault(
    context: Context,
    private val onAuditEvent: ((action: String, status: String, detail: String) -> Unit)? = null
) : CredentialVault {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "tradeos_master_aes256_key_v1"
        private const val LEGACY_FALLBACK_KEY_PREF = "_legacy_api21_k"
        private const val PREFS_NAME = "tradeos_encrypted_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateMasterKey(): SecretKey {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        } else {
            // Android 5.0 / 5.1 (API 21–22) compatibility fallback
            val existingB64 = prefs.getString(LEGACY_FALLBACK_KEY_PREF, null)
            if (existingB64 != null) {
                return SecretKeySpec(Base64.decode(existingB64, Base64.NO_WRAP), "AES")
            }
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            prefs.edit().putString(LEGACY_FALLBACK_KEY_PREF, Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
            return SecretKeySpec(bytes, "AES")
        }
    }

    @Synchronized
    override fun putSecret(key: String, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            removeSecret(key)
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))

        val encodedIv = Base64.encodeToString(iv, Base64.NO_WRAP)
        val encodedCt = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        prefs.edit().putString(key, "$encodedIv:$encodedCt").apply()
        onAuditEvent?.invoke("PUT_SECRET", "SUCCESS", "Stored encrypted key=$key (${CredentialKeys.redact(trimmed)})")
    }

    @Synchronized
    override fun getSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        val parts = raw.split(":", limit = 2)
        if (parts.size != 2) return null
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            onAuditEvent?.invoke("GET_SECRET", "DECRYPT_FAILURE", "Failed decrypting key=$key; clearing corrupted entry")
            prefs.edit().remove(key).apply()
            null
        }
    }

    @Synchronized
    override fun removeSecret(key: String) {
        prefs.edit().remove(key).apply()
        onAuditEvent?.invoke("REMOVE_SECRET", "SUCCESS", "Removed credential key=$key")
    }

    @Synchronized
    override fun revokeAllCredentials() {
        prefs.edit().clear().commit()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS)
                }
            } catch (_: Exception) {
            }
        }
        onAuditEvent?.invoke("REVOKE_ALL_CREDENTIALS", "SUCCESS", "Wiped all encrypted credentials and rotated master key")
    }

    override fun hasSecret(key: String): Boolean = !getSecret(key).isNullOrBlank()
}

class InMemoryEncryptedCredentialVault : CredentialVault {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
    private val store = LinkedHashMap<String, Pair<ByteArray, ByteArray>>()

    @Synchronized
    override fun putSecret(key: String, value: String) {
        if (value.isBlank()) {
            store.remove(key)
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, this.key)
        store[key] = cipher.iv to cipher.doFinal(value.trim().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    override fun getSecret(key: String): String? {
        val (iv, ct) = store[key] ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, this.key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    @Synchronized
    override fun removeSecret(key: String) {
        store.remove(key)
    }

    @Synchronized
    override fun revokeAllCredentials() {
        store.clear()
    }

    override fun hasSecret(key: String): Boolean = !getSecret(key).isNullOrBlank()
}
