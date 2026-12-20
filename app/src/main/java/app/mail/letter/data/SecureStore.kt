package app.mail.letter.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps secrets out of plain files. A non-exportable AES-256 key lives in Android Keystore.
 * That key encrypts the SQLCipher database passphrase and each account's mail password.
 * Only the wrapped values are kept, in private SharedPreferences that are never backed up.
 */
class SecureStore(context: Context) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    /** Raw database passphrase for SQLCipher, made once and then wrapped by the Keystore key. */
    @Synchronized
    fun databasePassphrase(): ByteArray {
        val stored = prefs.getString(KEY_DATABASE, null)
        if (stored != null) return decrypt(stored)
        val fresh = ByteArray(32).also(random::nextBytes)
        val ok = prefs.edit().putString(KEY_DATABASE, encrypt(fresh)).commit()
        if (!ok) throw SecretException()
        return fresh
    }

    /** Encrypts [password] with the Keystore key and saves it for [accountId]. */
    @Synchronized
    fun putPassword(accountId: String, password: String) {
        val wrapped = encrypt(password.toByteArray(Charsets.UTF_8))
        if (!prefs.edit().putString(passwordKey(accountId), wrapped).commit()) throw SecretException()
    }

    /** Returns the saved password, or null if there is none or the key can no longer open it. */
    @Synchronized
    fun getPassword(accountId: String): String? {
        val stored = prefs.getString(passwordKey(accountId), null) ?: return null
        return try {
            String(decrypt(stored), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun removePassword(accountId: String) {
        prefs.edit().remove(passwordKey(accountId)).commit()
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        val packed = ByteArray(1 + iv.size + body.size)
        packed[0] = VERSION
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(body, 0, packed, 1 + iv.size, body.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): ByteArray {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        if (packed.isEmpty() || packed[0] != VERSION) throw SecretException()
        val ivSize = 12
        if (packed.size <= 1 + ivSize) throw SecretException()
        val iv = packed.copyOfRange(1, 1 + ivSize)
        val body = packed.copyOfRange(1 + ivSize, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun passwordKey(accountId: String) = "password_$accountId"

    private companion object {
        const val PREFS = "letter_secrets"
        const val KEY_DATABASE = "database_key"
        const val KEY_ALIAS = "letter_master_key_v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
    }
}

/** The Keystore could not wrap or unwrap a secret. */
class SecretException : Exception("Secret storage is not available")
