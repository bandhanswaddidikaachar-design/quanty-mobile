package `in`.quantrinity.quanty

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-backed secret storage for QuantyControl.
 *
 * The device pairing token and the approval-ticket verification key are encrypted with an
 * AndroidKeyStore AES-256-GCM key (AES/GCM/NoPadding, random IV per write). The stored value is
 * Base64(ivLength || iv || ciphertext). Legacy plaintext SharedPreferences entries
 * (`deviceToken`, `hmacSecret`) are migrated on first read and then removed; plaintext is never
 * written back and is never used as a fallback once an encrypted value exists.
 */
object QuantySecureStore {
    const val PREFS = "quanty_control"
    const val KEY_BASE_URL = "baseUrl"
    const val KEY_TOKEN_LEGACY = "deviceToken"
    const val KEY_TOKEN_ENC = "deviceTokenEnc"
    const val KEY_HMAC_LEGACY = "hmacSecret"
    const val KEY_HMAC_ENC = "hmacSecretEnc"
    const val KEY_DEVICE_ID = "deviceId"
    const val KEY_ALLOWED_PACKAGES = "allowedPackages"
    const val KEY_AUDIT = "auditLog"
    const val KEY_TICKET_NONCES = "ticketNonces"
    const val KEY_REQUIRE_BIOMETRIC = "requireBiometric"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "quanty_control_master_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = keyStore()
        if (ks.containsAlias(KEY_ALIAS)) {
            val existing = ks.getKey(KEY_ALIAS, null)
            if (existing is SecretKey) return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    /** Encrypt UTF-8 [plain] with a fresh random GCM IV. Returns Base64(ivLen || iv || ciphertext). */
    @Synchronized
    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    /** Decrypt a value produced by [encrypt]. Returns null on any tampering / key failure. */
    @Synchronized
    fun decrypt(encoded: String): String? {
        return try {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            if (blob.size < 1 + 12 + 16) return null
            val ivLen = blob[0].toInt() and 0xff
            if (ivLen !in 12..16 || blob.size <= 1 + ivLen) return null
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val ciphertext = blob.copyOfRange(1 + ivLen, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (ignored: Exception) {
            null
        }
    }

    private fun readEncrypted(context: Context, legacyKey: String, encKey: String): String {
        val p = prefs(context)
        val enc = p.getString(encKey, null)
        if (!enc.isNullOrEmpty()) {
            // Encrypted value exists: never fall back to legacy plaintext if it fails to decrypt.
            return decrypt(enc) ?: ""
        }
        val legacy = p.getString(legacyKey, null)
        if (!legacy.isNullOrBlank()) {
            val migrated = try {
                encrypt(legacy)
            } catch (ignored: Exception) {
                ""
            }
            if (migrated.isNotEmpty()) {
                p.edit().putString(encKey, migrated).remove(legacyKey).apply()
                return legacy
            }
            return ""
        }
        return ""
    }

    private fun writeEncrypted(context: Context, legacyKey: String, encKey: String, value: String) {
        val p = prefs(context)
        val editor = p.edit()
        if (value.isBlank()) {
            editor.remove(encKey).remove(legacyKey)
        } else {
            val encrypted = encrypt(value)
            editor.putString(encKey, encrypted).remove(legacyKey)
        }
        editor.apply()
    }

    fun readDeviceToken(context: Context): String =
        readEncrypted(context, KEY_TOKEN_LEGACY, KEY_TOKEN_ENC)

    fun writeDeviceToken(context: Context, token: String) =
        writeEncrypted(context, KEY_TOKEN_LEGACY, KEY_TOKEN_ENC, token)

    fun readHmacSecret(context: Context): String =
        readEncrypted(context, KEY_HMAC_LEGACY, KEY_HMAC_ENC)

    fun writeHmacSecret(context: Context, secret: String) =
        writeEncrypted(context, KEY_HMAC_LEGACY, KEY_HMAC_ENC, secret)

    fun clearSecrets(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN_ENC)
            .remove(KEY_TOKEN_LEGACY)
            .remove(KEY_HMAC_ENC)
            .remove(KEY_HMAC_LEGACY)
            .apply()
    }
}
