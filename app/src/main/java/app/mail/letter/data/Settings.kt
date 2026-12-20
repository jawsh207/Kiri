package app.mail.letter.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore by preferencesDataStore(name = "settings")

/** User choices and the last sync result. It holds no mail and no secrets. */
data class AppSettings(
    val backgroundSync: Boolean = true,
    val wifiOnly: Boolean = false,
    val notifyNewMail: Boolean = false,
    val lastSyncAt: Long = 0L,
    val lastSuccessAt: Long = 0L,
    val lastSyncError: String? = null,
)

class SettingsStore(context: Context) {
    private val context = context.applicationContext

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map { values ->
            AppSettings(
                backgroundSync = values[BACKGROUND] ?: true,
                wifiOnly = values[WIFI_ONLY] ?: false,
                notifyNewMail = values[NOTIFY] ?: false,
                lastSyncAt = values[LAST_SYNC_AT] ?: 0L,
                lastSuccessAt = values[LAST_SUCCESS_AT] ?: 0L,
                lastSyncError = values[LAST_ERROR],
            )
        }

    suspend fun setBackgroundSync(enabled: Boolean) {
        context.settingsDataStore.edit { it[BACKGROUND] = enabled }
    }

    suspend fun setWifiOnly(enabled: Boolean) {
        context.settingsDataStore.edit { it[WIFI_ONLY] = enabled }
    }

    suspend fun setNotifyNewMail(enabled: Boolean) {
        context.settingsDataStore.edit { it[NOTIFY] = enabled }
    }

    /** Records a sync result. [error] is a short, plain message with no mail content. */
    suspend fun setSyncResult(ok: Boolean, error: String?) {
        val now = System.currentTimeMillis()
        context.settingsDataStore.edit { values ->
            values[LAST_SYNC_AT] = now
            if (ok) {
                values[LAST_SUCCESS_AT] = now
                values.remove(LAST_ERROR)
            } else {
                values[LAST_ERROR] = error ?: ""
            }
        }
    }

    /** Removes the last sync result, for example when the account signs out. */
    suspend fun clearSyncResult() {
        context.settingsDataStore.edit { values ->
            values.remove(LAST_SYNC_AT)
            values.remove(LAST_SUCCESS_AT)
            values.remove(LAST_ERROR)
        }
    }

    private companion object {
        val BACKGROUND = booleanPreferencesKey("background_sync")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val NOTIFY = booleanPreferencesKey("notify_new_mail")
        val LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        val LAST_SUCCESS_AT = longPreferencesKey("last_success_at")
        val LAST_ERROR = stringPreferencesKey("last_sync_error")
    }
}
