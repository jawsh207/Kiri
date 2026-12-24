package app.kiri.email.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.mailErrorRes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore by preferencesDataStore(name = "settings")

/** The choices and the last sync result of one account. */
data class AccountSettings(
    val notifyNewMail: Boolean = false,
    val lastSuccessAt: Long = 0L,
    val lastSyncError: String? = null,
    /** The server refused the password, so no sync works until the user does something. */
    val signInRefused: Boolean = false,
)

/** User choices and the last sync results. It holds no mail, no addresses and no secrets. */
data class AppSettings(
    val backgroundSync: Boolean = true,
    val wifiOnly: Boolean = false,
    /** The account that was open last, so Kiri opens there again. */
    val currentAccount: String? = null,
    /** By account id. An account without any choice or sync yet is not in here. */
    val accounts: Map<String, AccountSettings> = emptyMap(),
) {
    /** The settings of one account, or the defaults. */
    fun of(accountId: String?): AccountSettings = accounts[accountId] ?: AccountSettings()
}

class SettingsStore(context: Context) {
    private val context = context.applicationContext

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map { values ->
            AppSettings(
                backgroundSync = values[BACKGROUND] ?: true,
                wifiOnly = values[WIFI_ONLY] ?: false,
                currentAccount = values[CURRENT],
                accounts = values.asMap().keys.mapNotNull { accountOf(it.name) }.distinct().associateWith { id ->
                    AccountSettings(
                        notifyNewMail = values[notifyKey(id)] ?: false,
                        lastSuccessAt = values[successKey(id)] ?: 0L,
                        lastSyncError = values[errorKey(id)],
                        signInRefused = values[refusedKey(id)] ?: false,
                    )
                },
            )
        }

    suspend fun setBackgroundSync(enabled: Boolean) {
        context.settingsDataStore.edit { it[BACKGROUND] = enabled }
    }

    suspend fun setWifiOnly(enabled: Boolean) {
        context.settingsDataStore.edit { it[WIFI_ONLY] = enabled }
    }

    suspend fun setCurrentAccount(accountId: String) {
        context.settingsDataStore.edit { it[CURRENT] = accountId }
    }

    suspend fun setNotifyNewMail(accountId: String, enabled: Boolean) {
        context.settingsDataStore.edit { it[notifyKey(accountId)] = enabled }
    }

    /** Records how a sync of one account went. Only a short, plain message is kept of [error]; null means it worked. */
    suspend fun setSyncResult(accountId: String, error: Throwable?) {
        val now = System.currentTimeMillis()
        context.settingsDataStore.edit { values ->
            if (error == null) {
                values[successKey(accountId)] = now
                values.remove(errorKey(accountId))
                values.remove(refusedKey(accountId))
            } else {
                values[errorKey(accountId)] = context.getString(mailErrorRes(error))
                values[refusedKey(accountId)] = (error as? MailException)?.kind == MailErrorKind.Auth
            }
        }
    }

    /** Forgets everything about an account that was removed. */
    suspend fun clearAccount(accountId: String) {
        context.settingsDataStore.edit { values ->
            values.remove(notifyKey(accountId))
            values.remove(successKey(accountId))
            values.remove(errorKey(accountId))
            values.remove(refusedKey(accountId))
            if (values[CURRENT] == accountId) values.remove(CURRENT)
        }
    }

    private companion object {
        val BACKGROUND = booleanPreferencesKey("background_sync")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val CURRENT = stringPreferencesKey("current_account")
        const val NOTIFY = "notify:"
        const val LAST_SUCCESS_AT = "last_success_at:"
        const val LAST_ERROR = "last_sync_error:"
        const val REFUSED = "sign_in_refused:"

        fun notifyKey(accountId: String) = booleanPreferencesKey(NOTIFY + accountId)
        fun successKey(accountId: String) = longPreferencesKey(LAST_SUCCESS_AT + accountId)
        fun errorKey(accountId: String) = stringPreferencesKey(LAST_ERROR + accountId)
        fun refusedKey(accountId: String) = booleanPreferencesKey(REFUSED + accountId)

        /** The account a key belongs to, or null for a setting that all accounts share. */
        fun accountOf(key: String): String? =
            listOf(NOTIFY, LAST_SUCCESS_AT, LAST_ERROR, REFUSED).firstOrNull { key.startsWith(it) }?.let { key.removePrefix(it) }
    }
}
