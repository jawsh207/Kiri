package app.kiri.email.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kiri.email.KiriApplication
import app.kiri.email.R
import app.kiri.email.background.SyncScheduler
import app.kiri.email.data.Account
import app.kiri.email.data.AccountForm
import app.kiri.email.data.AppSettings
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.FullMessage
import app.kiri.email.data.MessageSummary
import app.kiri.email.data.OutgoingDraft
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.Reply
import app.kiri.email.mail.mailErrorRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/** Everything the main screens show. Screens with local input keep it in their own state. */
data class KiriUiState(
    val booting: Boolean = true,
    val bootError: String? = null,
    val account: Account? = null,
    val settings: AppSettings = AppSettings(),
    val folder: Folder = Folder.Inbox,
    val folders: List<Folder> = listOf(Folder.Outbox, Folder.Drafts),
    val showFolderList: Boolean = false,
    val messages: List<MessageSummary> = emptyList(),
    val syncing: Boolean = false,
    val searchActive: Boolean = false,
    val query: String = "",
    val addingAccount: Boolean = false,
    val addAccountError: String? = null,
    val appLock: Boolean = false,
)

/**
 * Editable fields of one compose screen. They live in the view model so a rotation keeps the
 * message being written, but stay in memory only and are never written to saved state.
 */
class ComposeUiState(seed: ComposeSeed) {
    val to = mutableStateOf(seed.to)
    val cc = mutableStateOf(seed.cc)
    val bcc = mutableStateOf(seed.bcc)
    val subject = mutableStateOf(seed.subject)
    val body = mutableStateOf(seed.body)
    val showCcBcc = mutableStateOf(seed.cc.isNotBlank() || seed.bcc.isNotBlank())
    val sending = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val leaving = mutableStateOf(false)
    val hasDraft = mutableStateOf(seed.draftId != null)
    val draftKey: String = seed.draftId ?: java.util.UUID.randomUUID().toString()
}

/**
 * The single view model for Kiri, as in Notes and Contacts. It loads the account, lists,
 * sync and send results, and connects the UI to [app.kiri.email.data.MailRepository].
 */
class KiriViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val container = (application as KiriApplication).container
    private val _ui = MutableStateFlow(KiriUiState())
    val ui: StateFlow<KiriUiState> = _ui.asStateFlow()
    private var searchJob: Job? = null
    private var syncingNow = false
    private var activeSyncFolder: Folder? = null
    private var pendingSync: Pair<String, Folder>? = null
    private var signingOutAccountId: String? = null
    private var syncJob: Job? = null
    private var syncGeneration = 0
    private var draftUploadJob: Job? = null
    private var pendingDraftUpload: Pair<String, String>? = null
    private var dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lockedOut = false
    private var lastSyncSchedule: Pair<Boolean, Boolean>? = null

    /** Screens above the tabs. Kept here so rotation does not throw the back stack away. */
    val screens = mutableStateListOf<Screen>(Screen.Home)
    private var composeState: ComposeUiState? = null
    private var composeSeed: ComposeSeed? = null

    fun composeUiState(seed: ComposeSeed): ComposeUiState {
        val current = composeState
        if (current != null && composeSeed === seed) return current
        return ComposeUiState(seed).also {
            composeState = it
            composeSeed = seed
        }
    }

    fun clearComposeUiState() {
        composeState = null
        composeSeed = null
    }

    override fun onCleared() {
        dataScope.cancel()
        super.onCleared()
    }

    init {
        // Settings arrive as they change. WorkManager is updated only when a sync choice changes.
        viewModelScope.launch {
            container.settings.settings.collect { settings ->
                _ui.update { it.copy(settings = settings) }
                val scheduleKey = settings.backgroundSync to settings.wifiOnly
                if (_ui.value.account != null && scheduleKey != lastSyncSchedule) {
                    lastSyncSchedule = scheduleKey
                    SyncScheduler.schedule(app, settings)
                }
            }
        }
        viewModelScope.launch {
            combine(container.secrets.lockEnabled, container.secrets.unlocked) { enabled, unlocked -> enabled to unlocked }
                .collect { (enabled, unlocked) ->
                    _ui.update { it.copy(appLock = enabled) }
                    if (enabled && !unlocked) {
                        clearForLock()
                    } else if (enabled && unlocked && lockedOut) {
                        lockedOut = false
                        dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                        dataScope.launch { boot() }
                    }
                }
        }
        dataScope.launch { boot() }
    }

    /** Cancels UI work, clears loaded mail and closes the database while app lock is on. */
    private suspend fun clearForLock() {
        if (lockedOut) return
        lockedOut = true
        dataScope.cancel()
        searchJob = null
        syncJob = null
        draftUploadJob = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        pendingDraftUpload = null
        syncGeneration++
        screens.clear()
        screens.add(Screen.Home)
        clearComposeUiState()
        _ui.value = KiriUiState(booting = true, appLock = true, settings = _ui.value.settings)
        try {
            io { container.closeDatabase() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The next unlock opens the store again.
        }
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Like runCatching, but lets coroutine cancellation through. */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    private suspend fun boot() {
        try {
            val account = io { container.repository.accounts().firstOrNull() }
            val folders = if (account != null) {
                attempt { io { container.repository.folders(account.id) } }
                    .getOrDefault(listOf(Folder.Outbox, Folder.Drafts))
            } else {
                listOf(Folder.Outbox, Folder.Drafts)
            }
            _ui.update { it.copy(booting = false, bootError = null, account = account, folders = folders) }
            if (account != null) {
                SyncScheduler.schedule(app, _ui.value.settings)
                loadMessages()
                refresh()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The stack trace holds no mail or secrets, only where opening the store failed.
            Log.e("Kiri", "Could not open storage", error)
            _ui.update { it.copy(booting = false, bootError = app.getString(R.string.storage_error)) }
        }
    }

    /** Lists the current folder, filtered by the current search text. */
    private suspend fun loadMessages() {
        val state = _ui.value
        val account = state.account ?: return
        val folder = state.folder
        val query = state.query
        val list = try {
            io { container.repository.messages(account.id, folder, query) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("Kiri", "Could not list messages", error)
            emptyList()
        }
        _ui.update { current ->
            if (current.account?.id == account.id && current.folder == folder && current.query == query) {
                current.copy(messages = list)
            } else {
                current
            }
        }
    }

    /**
     * Syncs the current folder. If another sync is running, the folder waits in a one-slot
     * queue and syncs as soon as the current sync ends, so a fast tap on Archive, Drafts,
     * Spam, Trash or a user-made folder never drops its sync.
     */
    fun refresh() {
        val state = _ui.value
        val account = state.account ?: return
        val target = if (state.showFolderList) Folder.Inbox else state.folder
        if (target.isLocalOnly) {
            dataScope.launch { loadMessages() }
            return
        }
        requestSync(account.id, target)
    }

    private fun requestSync(accountId: String, folder: Folder) {
        if (syncingNow) {
            if (activeSyncFolder != folder) pendingSync = accountId to folder
            return
        }
        val generation = ++syncGeneration
        syncingNow = true
        activeSyncFolder = folder
        _ui.update { it.copy(syncing = true) }
        syncJob = dataScope.launch {
            try {
                val result = try {
                    io { container.repository.syncFolder(accountId, folder) }
                    Result.success(Unit)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Result.failure(error)
                }
                if (_ui.value.account?.id == accountId) {
                    result.onSuccess { container.settings.setSyncResult(ok = true, error = null) }
                        .onFailure { error ->
                            container.settings.setSyncResult(ok = false, error = app.getString(mailErrorRes(error)))
                        }
                    val folders = attempt { io { container.repository.folders(accountId) } }.getOrNull()
                    if (folders != null) _ui.update { it.copy(folders = folders) }
                    loadMessages()
                }
            } finally {
                if (generation == syncGeneration) {
                    syncingNow = false
                    activeSyncFolder = null
                    syncJob = null
                    val next = pendingSync
                    pendingSync = null
                    val state = _ui.value
                    if (next != null && state.account?.id == accountId && (
                            if (state.showFolderList) next.second == Folder.Inbox else state.folder == next.second
                        )
                    ) {
                        // Keep the sync indicator on while the queued folder syncs.
                        requestSync(next.first, next.second)
                    } else {
                        _ui.update { it.copy(syncing = false) }
                    }
                }
            }
        }
    }

    fun selectFolder(folder: Folder) {
        if (_ui.value.folder == folder && !_ui.value.showFolderList && !_ui.value.searchActive) return
        searchJob?.cancel()
        _ui.update { it.copy(folder = folder, showFolderList = false, searchActive = false, query = "", messages = emptyList()) }
        dataScope.launch {
            loadMessages()
            if (!folder.isLocalOnly) refresh()
        }
    }

    /** Shows the middle tab: Outbox, Drafts and the folders found on the server. */
    fun openFolderList() {
        searchJob?.cancel()
        _ui.update { it.copy(showFolderList = true, searchActive = false, query = "") }
    }

    /** Goes to the Inbox tab with no search and reloads it. */
    fun showInbox() {
        searchJob?.cancel()
        _ui.update { it.copy(folder = Folder.Inbox, showFolderList = false, searchActive = false, query = "") }
        dataScope.launch { loadMessages() }
    }

    fun setSearchActive(active: Boolean) {
        if (!active) {
            searchJob?.cancel()
            _ui.update { it.copy(searchActive = false, query = "") }
            if (!_ui.value.showFolderList) dataScope.launch { loadMessages() }
        } else {
            _ui.update { it.copy(searchActive = true) }
        }
    }

    fun setQuery(text: String) {
        val clean = text.replace('\n', ' ').take(120)
        _ui.update { it.copy(query = clean) }
        searchJob?.cancel()
        if (_ui.value.showFolderList) return
        searchJob = dataScope.launch {
            delay(140)
            loadMessages()
        }
    }

    /** Checks the servers, saves the account, then runs the first inbox sync. */
    fun addAccount(form: AccountForm) {
        if (_ui.value.addingAccount) return
        _ui.update { it.copy(addingAccount = true, addAccountError = null) }
        dataScope.launch {
            try {
                val account = io { container.repository.addAccount(form) }
                val folders = attempt { io { container.repository.folders(account.id) } }
                    .getOrDefault(listOf(Folder.Outbox, Folder.Drafts))
                searchJob?.cancel()
                _ui.update {
                    it.copy(
                        addingAccount = false,
                        addAccountError = null,
                        account = account,
                        folders = folders,
                        folder = Folder.Inbox,
                        showFolderList = false,
                        messages = emptyList(),
                        query = "",
                        searchActive = false,
                    )
                }
                SyncScheduler.schedule(app, _ui.value.settings)
                loadMessages()
                refresh()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(addingAccount = false, addAccountError = app.getString(mailErrorRes(error))) }
            }
        }
    }

    fun clearAddAccountError() {
        _ui.update { it.copy(addAccountError = null) }
    }

    /** Removes the account, its saved mail and its password. Mail on the server is untouched. */
    fun signOut() {
        val account = _ui.value.account ?: return
        if (signingOutAccountId == account.id) return
        signingOutAccountId = account.id
        searchJob?.cancel()
        syncGeneration++
        syncJob?.cancel()
        syncJob = null
        draftUploadJob?.cancel()
        draftUploadJob = null
        pendingDraftUpload = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        SyncScheduler.cancel(app)
        dataScope.launch {
            // Delete storage and the password before leaving the account, so a process death
            // cannot leave a half-signed-out account behind.
            val removed = attempt { io { container.repository.removeAccount(account.id) } }
            signingOutAccountId = null
            if (removed.isFailure) {
                Log.e("Kiri", "Could not remove account", removed.exceptionOrNull())
                _ui.update { it.copy(syncing = false) }
                SyncScheduler.schedule(app, _ui.value.settings)
                return@launch
            }
            attempt { container.settings.clearSyncResult() }
            _ui.update { state ->
                if (state.account?.id != account.id) {
                    state
                } else {
                    state.copy(
                        account = null,
                        folders = listOf(Folder.Outbox, Folder.Drafts),
                        messages = emptyList(),
                        folder = Folder.Inbox,
                        showFolderList = false,
                        query = "",
                        searchActive = false,
                        syncing = false,
                    )
                }
            }
        }
    }

    /** Loads a message (fetching its body if needed) and marks it read. */
    suspend fun openMessage(id: String): FullMessage? {
        val message = io { container.repository.openMessage(id) }
        if (message != null) {
            _ui.update { state ->
                state.copy(messages = state.messages.map { if (it.id == id) it.copy(read = true) else it })
            }
            val uid = message.summary.uid
            if (!message.summary.folder.isLocalOnly && uid != null) {
                dataScope.launch {
                    try {
                        io { container.repository.pushSeenFlag(message.summary.accountId, message.summary.folder, uid) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // Best-effort; a lock or sign-out can stop it.
                    }
                }
            }
        }
        return message
    }

    /** Saves or updates a local draft, then uploads it in the background. */
    suspend fun saveDraft(draftId: String, seed: ComposeSeed): Result<String> {
        val account = _ui.value.account ?: return Result.failure(MailException(MailErrorKind.NotConfigured))
        return try {
            val id = io { container.repository.saveDraft(account.id, draftId, seed) }
            loadMessages()
            scheduleDraftUpload(account.id, draftId)
            Result.success(id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /** Uploads the latest draft state in the background; failures keep the draft for retry. */
    private fun scheduleDraftUpload(accountId: String, draftId: String) {
        pendingDraftUpload = accountId to draftId
        if (draftUploadJob?.isActive == true) return
        draftUploadJob = dataScope.launch {
            while (true) {
                val next = pendingDraftUpload ?: break
                pendingDraftUpload = null
                try {
                    io { container.repository.uploadDraft(next.first, next.second) }
                    loadMessages()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The local draft is safe; the Drafts sync retries the upload.
                }
            }
        }
    }

    /** Loads a local draft for editing. */
    suspend fun openDraft(id: String): ComposeSeed? = io { container.repository.draftSeed(id) }

    /** Removes a local draft from the Drafts folder. */
    suspend fun deleteDraft(id: String) {
        val account = _ui.value.account ?: return
        try {
            io { container.repository.deleteDraft(account.id, id) }
            loadMessages()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A draft that is already gone needs no error.
        }
    }

    /** Archives messages and removes them from the current list. */
    suspend fun archiveMessages(ids: List<String>): Result<Unit> = applyAction { accountId ->
        container.repository.archiveMessages(accountId, ids)
    }

    /** Deletes messages (server mail goes to Trash; mail in Trash is removed for good). */
    suspend fun deleteMessages(ids: List<String>): Result<Unit> = applyAction { accountId ->
        container.repository.deleteMessages(accountId, ids)
    }

    /** Moves messages to another server folder. */
    suspend fun moveMessages(ids: List<String>, target: Folder): Result<Unit> = applyAction { accountId ->
        container.repository.moveMessages(accountId, ids, target)
    }

    private suspend fun applyAction(block: suspend (String) -> Unit): Result<Unit> {
        val account = _ui.value.account ?: return Result.failure(MailException(MailErrorKind.NotConfigured))
        return try {
            io { block(account.id) }
            loadMessages()
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A failed action can still have changed some local rows; show the real list.
            loadMessages()
            Result.failure(error)
        }
    }

    /** The starting fields for Reply or Reply all. */
    fun replySeed(message: FullMessage, all: Boolean): ComposeSeed {
        val account = _ui.value.account ?: return ComposeSeed()
        return Reply.seed(message, account, all)
    }

    /** Sends the draft. On success the list switches to Sent so the saved copy is visible. */
    suspend fun send(draft: OutgoingDraft): Result<Unit> {
        val account = _ui.value.account ?: return Result.failure(MailException(MailErrorKind.NotConfigured))
        return try {
            io { container.repository.send(account.id, draft) }
            _ui.update { it.copy(folder = Folder.Sent, showFolderList = false, query = "", searchActive = false) }
            loadMessages()
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    fun setBackgroundSync(enabled: Boolean) {
        viewModelScope.launch { container.settings.setBackgroundSync(enabled) }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch { container.settings.setWifiOnly(enabled) }
    }

    fun setNotifyNewMail(enabled: Boolean) {
        viewModelScope.launch { container.settings.setNotifyNewMail(enabled) }
    }

    /** A cipher that wraps the new app-lock data key. The screen lock prompt must authorize it. */
    suspend fun newAppLockCipher(): Cipher = io { container.secrets.newLockEncryptCipher() }

    /** Moves all secrets under the device-locked Keystore key. */
    suspend fun enableAppLock(cipher: Cipher): Boolean = io {
        try {
            container.secrets.enableLock(cipher)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    /** Moves all secrets back to the normal key and removes app lock. */
    suspend fun disableAppLock(): Boolean = io {
        try {
            container.secrets.disableLock()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }
}
