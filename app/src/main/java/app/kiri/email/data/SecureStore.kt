package app.kiri.email.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps secrets out of plain files. A non-exportable AES-256 key lives in Android Keystore.
 * That key encrypts the SQLCipher database passphrase and each account's mail password.
 * Only the wrapped values are kept, in private SharedPreferences that are never backed up.
 *
 * When app lock is on, all secrets sit in one vault encrypted with a random data key. That
 * data key is wrapped by a second Keystore key that needs the phone's screen lock or a
 * fingerprint for every use. Without that check the vault cannot be opened, and the data
 * key is kept in memory only while the app is unlocked.
 */
class SecureStore(context: Context) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val _lockEnabled = MutableStateFlow(prefs.getBoolean(KEY_LOCK_ENABLED, false) || hasLockVault())
    private val _unlocked = MutableStateFlow(false)

    /** True while app lock is on: Kiri must ask for the screen lock before showing mail. */
    val lockEnabled: StateFlow<Boolean> = _lockEnabled.asStateFlow()

    /** True while the vault is open in memory after a device credential check. */
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    @Volatile
    private var sessionDek: ByteArray? = null
    @Volatile
    private var sessionSecrets: Map<String, ByteArray>? = null

    fun isLockEnabled(): Boolean = _lockEnabled.value

    fun isUnlocked(): Boolean = _unlocked.value

    /** Raw database passphrase for SQLCipher, made once and then wrapped by the Keystore key. */
    @Synchronized
    fun databasePassphrase(): ByteArray {
        if (hasLockVault()) {
            val secrets = sessionSecrets ?: throw SecretException()
            val dek = sessionDek ?: throw SecretException()
            secrets[KEY_DATABASE]?.let { return it.copyOf() }
            val fresh = ByteArray(32).also(random::nextBytes)
            val updated = LinkedHashMap(secrets)
            updated[KEY_DATABASE] = fresh
            saveLockedVault(updated, dek)
            sessionSecrets = updated
            return fresh.copyOf()
        }
        val stored = prefs.getString(KEY_DATABASE, null)
        if (stored != null) return legacyDecrypt(stored)
        val fresh = ByteArray(32).also(random::nextBytes)
        val ok = prefs.edit().putString(KEY_DATABASE, legacyEncrypt(fresh)).commit()
        if (!ok) throw SecretException()
        return fresh
    }

    /** Encrypts [password] with the Keystore key and saves it for [accountId]. */
    @Synchronized
    fun putPassword(accountId: String, password: String) {
        val key = passwordKey(accountId)
        val bytes = password.toByteArray(Charsets.UTF_8)
        if (hasLockVault()) {
            val secrets = sessionSecrets ?: throw SecretException()
            val dek = sessionDek ?: throw SecretException()
            val updated = LinkedHashMap(secrets)
            updated[key] = bytes
            saveLockedVault(updated, dek)
            sessionSecrets = updated
        } else {
            val wrapped = legacyEncrypt(bytes)
            if (!prefs.edit().putString(key, wrapped).commit()) throw SecretException()
        }
    }

    /** Returns the saved password, or null if there is none or the key can no longer open it. */
    @Synchronized
    fun getPassword(accountId: String): String? {
        val key = passwordKey(accountId)
        if (hasLockVault()) {
            val secrets = sessionSecrets ?: return null
            val bytes = secrets[key] ?: return null
            return String(bytes, Charsets.UTF_8)
        }
        val stored = prefs.getString(key, null) ?: return null
        return try {
            String(legacyDecrypt(stored), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun removePassword(accountId: String) {
        val key = passwordKey(accountId)
        if (hasLockVault()) {
            val secrets = sessionSecrets ?: throw SecretException()
            val dek = sessionDek ?: throw SecretException()
            if (!secrets.containsKey(key)) return
            val updated = LinkedHashMap(secrets)
            updated.remove(key)?.fill(0)
            saveLockedVault(updated, dek)
            sessionSecrets = updated
        } else {
            prefs.edit().remove(key).commit()
        }
    }

    /** A cipher that wraps a new data key with the lock key. The prompt must authorize it. */
    @Synchronized
    fun newLockEncryptCipher(): Cipher {
        if (hasLockVault()) throw SecretException()
        return try {
            initEncryptCipher(loadOrCreateLockKey())
        } catch (_: Exception) {
            if (hasLockVault()) throw SecretException()
            runCatching { deleteKey(LOCK_KEY_ALIAS) }
            try {
                initEncryptCipher(loadOrCreateLockKey())
            } catch (_: Exception) {
                throw SecretException()
            }
        }
    }

    /** A cipher that opens the wrapped data key. The prompt must authorize it. */
    @Synchronized
    fun newLockUnlockCipher(): Cipher {
        val packed = unpack(prefs.getString(KEY_WRAPPED_DEK, null) ?: throw SecretException())
        val key = try {
            existingLockKey()
        } catch (_: Exception) {
            null
        } ?: throw SecretException()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, packed.iv))
            cipher
        } catch (_: Exception) {
            throw SecretException()
        }
    }

    /**
     * Turns app lock on after the prompt has authorized [cipher]: moves every secret into one
     * vault, wraps its new data key with the lock key, and removes the old key that could be
     * used without the screen lock.
     */
    @Synchronized
    fun enableLock(cipher: Cipher) {
        if (hasLockVault()) throw SecretException()
        val secrets = LinkedHashMap<String, ByteArray>()
        try {
            prefs.getString(KEY_DATABASE, null)?.let { secrets[KEY_DATABASE] = legacyDecrypt(it) }
            for ((key, value) in prefs.all) {
                if (key.startsWith(PREFIX_PASSWORD) && value is String) secrets[key] = legacyDecrypt(value)
            }
            if (secrets[KEY_DATABASE] == null) {
                secrets[KEY_DATABASE] = ByteArray(32).also(random::nextBytes)
            }
            val dek = ByteArray(32).also(random::nextBytes)
            val wrapped = try {
                cipher.doFinal(dek)
            } catch (_: Exception) {
                dek.fill(0)
                throw SecretException()
            }
            val iv = cipher.iv
            if (iv == null) {
                dek.fill(0)
                wrapped.fill(0)
                throw SecretException()
            }
            val vault = sealVault(secrets, dek)
            val editor = prefs.edit()
                .putString(KEY_WRAPPED_DEK, pack(iv, wrapped))
                .putString(KEY_VAULT, vault)
                .putBoolean(KEY_LOCK_ENABLED, true)
                .remove(KEY_DATABASE)
            for (key in prefs.all.keys) {
                if (key.startsWith(PREFIX_PASSWORD)) editor.remove(key)
            }
            if (!editor.commit()) {
                dek.fill(0)
                throw SecretException()
            }
            // The old key could decrypt secrets without the screen lock. Remove it.
            runCatching { deleteKey(LEGACY_KEY_ALIAS) }
            clearSession()
            sessionDek = dek
            sessionSecrets = secrets
            _unlocked.value = true
            _lockEnabled.value = true
        } catch (error: SecretException) {
            secrets.values.forEach { it.fill(0) }
            throw error
        } catch (_: Exception) {
            secrets.values.forEach { it.fill(0) }
            throw SecretException()
        }
    }

    /** Opens the vault after the prompt has authorized [cipher]. */
    @Synchronized
    fun unlockWith(cipher: Cipher) {
        val packed = unpack(prefs.getString(KEY_WRAPPED_DEK, null) ?: throw SecretException())
        val vault = prefs.getString(KEY_VAULT, null) ?: throw SecretException()
        val dek = try {
            cipher.doFinal(packed.body)
        } catch (_: Exception) {
            throw SecretException()
        }
        try {
            if (dek.size != 32) throw SecretException()
            val secrets = openVault(vault, dek)
            if (secrets[KEY_DATABASE] == null) throw SecretException()
            clearSession()
            sessionDek = dek
            sessionSecrets = secrets
            _unlocked.value = true
        } catch (error: Exception) {
            dek.fill(0)
            throw if (error is SecretException) error else SecretException()
        }
    }

    /** Turns app lock off: moves every secret back to the normal key and deletes the lock key. */
    @Synchronized
    fun disableLock() {
        if (!hasLockVault()) return
        val secrets = sessionSecrets ?: throw SecretException()
        val editor = prefs.edit()
        for ((key, value) in secrets) {
            if (key == KEY_DATABASE || key.startsWith(PREFIX_PASSWORD)) {
                editor.putString(key, legacyEncrypt(value))
            }
        }
        editor.remove(KEY_WRAPPED_DEK).remove(KEY_VAULT).remove(KEY_LOCK_ENABLED)
        if (!editor.commit()) throw SecretException()
        runCatching { deleteKey(LOCK_KEY_ALIAS) }
        clearSession()
        // Turn the gate off first, so no frame sees app lock on with a closed session.
        _lockEnabled.value = false
        _unlocked.value = false
    }

    /** Drops the data key and decrypted secrets from memory when the app leaves the screen. */
    @Synchronized
    fun lock() {
        clearSession()
        _unlocked.value = false
    }

    private fun clearSession() {
        sessionSecrets?.values?.forEach { it.fill(0) }
        sessionSecrets = null
        sessionDek?.fill(0)
        sessionDek = null
    }

    private fun hasLockVault(): Boolean =
        prefs.contains(KEY_VAULT) && prefs.contains(KEY_WRAPPED_DEK)

    private fun saveLockedVault(secrets: Map<String, ByteArray>, dek: ByteArray) {
        val vault = sealVault(secrets, dek)
        if (!prefs.edit().putString(KEY_VAULT, vault).commit()) throw SecretException()
    }

    private fun sealVault(secrets: Map<String, ByteArray>, dek: ByteArray): String {
        val text = buildString {
            for ((key, value) in secrets) {
                append(key).append(':').append(Base64.encodeToString(value, Base64.NO_WRAP)).append('\n')
            }
        }
        val plain = text.toByteArray(Charsets.UTF_8)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dek, "AES"))
            val body = cipher.doFinal(plain)
            pack(cipher.iv, body)
        } catch (_: Exception) {
            throw SecretException()
        } finally {
            plain.fill(0)
        }
    }

    private fun openVault(encoded: String, dek: ByteArray): LinkedHashMap<String, ByteArray> {
        val packed = unpack(encoded)
        val plain = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(128, packed.iv))
            cipher.doFinal(packed.body)
        } catch (_: Exception) {
            throw SecretException()
        }
        val out = LinkedHashMap<String, ByteArray>()
        try {
            val text = String(plain, Charsets.UTF_8)
            for (line in text.lineSequence()) {
                if (line.isEmpty()) continue
                val split = line.indexOf(':')
                if (split <= 0) continue
                val key = line.substring(0, split)
                val value = try {
                    Base64.decode(line.substring(split + 1), Base64.NO_WRAP)
                } catch (_: Exception) {
                    continue
                }
                out[key] = value
            }
        } finally {
            plain.fill(0)
        }
        return out
    }

    private class Packed(val iv: ByteArray, val body: ByteArray)

    private fun pack(iv: ByteArray, body: ByteArray): String {
        val packed = ByteArray(1 + iv.size + body.size)
        packed[0] = VERSION
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(body, 0, packed, 1 + iv.size, body.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun unpack(encoded: String): Packed {
        val packed = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: Exception) {
            throw SecretException()
        }
        if (packed.isEmpty() || packed[0] != VERSION || packed.size <= 1 + IV_SIZE) throw SecretException()
        val iv = packed.copyOfRange(1, 1 + IV_SIZE)
        val body = packed.copyOfRange(1 + IV_SIZE, packed.size)
        return Packed(iv, body)
    }

    // ---- Normal mode: one non-auth Keystore key wraps each secret ------------------------

    private fun legacyEncrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, legacyKey())
        val body = cipher.doFinal(plain)
        return pack(cipher.iv, body)
    }

    private fun legacyDecrypt(encoded: String): ByteArray {
        val packed = unpack(encoded)
        if (packed.body.isEmpty()) throw SecretException()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, legacyKey(), GCMParameterSpec(128, packed.iv))
            cipher.doFinal(packed.body)
        } catch (_: Exception) {
            throw SecretException()
        }
    }

    @Synchronized
    private fun legacyKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(LEGACY_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(LEGACY_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    // ---- Lock mode: the lock key needs the screen lock or a fingerprint for each use -------

    private fun existingLockKey(): SecretKey? {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (store.getEntry(LOCK_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun loadOrCreateLockKey(): SecretKey {
        existingLockKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(LOCK_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(
                    0,
                    KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                )
                .setInvalidatedByBiometricEnrollment(false)
                .build(),
        )
        return generator.generateKey()
    }

    private fun initEncryptCipher(key: SecretKey): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher
    }

    private fun deleteKey(alias: String) {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun passwordKey(accountId: String) = "$PREFIX_PASSWORD$accountId"

    private companion object {
        const val PREFS = "kiri_secrets"
        const val KEY_DATABASE = "database_key"
        const val PREFIX_PASSWORD = "password_"
        const val KEY_VAULT = "lock_vault"
        const val KEY_WRAPPED_DEK = "lock_wrapped_dek"
        const val KEY_LOCK_ENABLED = "lock_enabled"
        const val LEGACY_KEY_ALIAS = "kiri_master_key_v1"
        const val LOCK_KEY_ALIAS = "kiri_lock_key_v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val VERSION: Byte = 1
    }
}

/** The Keystore could not wrap or unwrap a secret, or the vault is still locked. */
class SecretException : Exception("Secret storage is not available")
