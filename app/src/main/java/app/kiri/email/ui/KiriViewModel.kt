package app.kiri.email.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kiri.email.KiriApplication
import app.kiri.email.R
import app.kiri.email.background.OutboxScheduler
import app.kiri.email.background.SyncScheduler
import app.kiri.email.data.Account
import app.kiri.email.data.AccountForm
import app.kiri.email.data.AppSettings
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.FullMessage
import app.kiri.email.data.MessageSummary
import app.kiri.email.data.OutboxStatus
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
import kotlinx.coroutines.flow.drop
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
    val inboxUnread: Int = 0,
    val outbox: OutboxStatus = OutboxStatus(),
    val syncing: Boolean = false,
    val searchActive: Boolean = false,
    val query: String = "",
    val addingAccount: Boolean = false,
    val addAccountError: String? = null,
    val appLock: Boolean = false,
    val signOutError: String? = null,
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
    val sent = mutableStateOf(false)
    val closed = mutableStateOf(false)
    val hasDraft = mutableStateOf(seed.draftId != null)
    val draftKey: String = seed.draftId ?: java.util.UUID.randomUUID().toString()
}

/**
 * State of one archive, delete or move action. It lives in the view model, so rotation keeps
 * the action running and the screen can show its result after it is recreated.
 */
class MailActionState {
    val busy = mutableStateOf(false)
    val done = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)

    internal fun reset() {
        busy.value = false
        done.value = false
        error.value = null
    }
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
    private val _notice = MutableStateFlow<String?>(null)

    /** How sending is going, for a short message at the bottom of any screen. */
    val notice: StateFlow<String?> = _notice.asStateFlow()
    private var searchJob: Job? = null
    private var syncingNow = false
    private var activeSyncFolder: Folder? = null
    private var pendingSync: Pair<String, Folder>? = null
    private var signingOutAccountId: String? = null
    private var syncJob: Job? = null
    private var syncGeneration = 0
    private var outboxFollowJob: Job? = null
    private var draftUploadJob: Job? = null
    private var pendingDraftUpload: Pair<String, String>? = null
    private var dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lockedOut = false
    private var lastSyncSchedule: Pair<Boolean, Boolean>? = null

    /** Screens above the tabs. Kept here so rotation does not throw the back stack away. */
    val screens = mutableStateListOf<Screen>(Screen.Home)
    private var composeState: ComposeUiState? = null
    private var composeSeed: ComposeSeed? = null
    private val homeAction = MailActionState()
    private var messageAction: Pair<String, MailActionState>? = null

    fun composeUiState(seed: ComposeSeed): ComposeUiState {
        val current = composeState
        if (current != null && composeSeed === seed) return current
        return ComposeUiState(seed).also {
            // A message that failed opens with the reason, so the user knows what to change.
            it.error.value = seed.sendError?.let { kind -> app.getString(mailErrorRes(MailException(kind))) }
            composeState = it
            composeSeed = seed
        }
    }

    fun clearComposeUiState() {
        composeState = null
        composeSeed = null
    }

    fun homeActionState(): MailActionState = homeAction

    fun messageActionState(messageId: String): MailActionState {
        val current = messageAction
        if (current != null && current.first == messageId) return current.second
        return MailActionState().also { messageAction = messageId to it }
    }

    /** Drops the one-message action state after the message screen has handled its result. */
    fun clearMessageAction(messageId: String) {
        if (messageAction?.first == messageId) messageAction = null
    }

    /** Drops any one-message action state when the message screen leaves the back stack. */
    fun clearMessageAction() {
        messageAction = null
    }

    private fun resetActionStates() {
        homeAction.reset()
        messageAction = null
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
        resetActionStates()
        _notice.value = null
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
            // A message accepted while Kiri was locking is still listed as a draft. Move it to Sent.
            if (account != null) attempt { io { container.repository.completeSends(account.id) } }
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
                followOutbox()
                refresh()
                flushOutbox(tell = false)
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
        loadBadges(account.id)
    }

    /** Updates the unread count and the state of the Outbox. */
    private suspend fun loadBadges(accountId: String) {
        val unread = attempt { io { container.repository.inboxUnread(accountId) } }.getOrNull() ?: return
        val outbox = attempt { io { container.repository.outboxStatus(accountId) } }.getOrNull() ?: return
        _ui.update { if (it.account?.id == accountId) it.copy(inboxUnread = unread, outbox = outbox) else it }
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
            if (target == Folder.Outbox) flushOutbox(tell = true)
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
                screens.clear()
                screens.add(Screen.Home)
                clearComposeUiState()
                resetActionStates()
                SyncScheduler.schedule(app, _ui.value.settings)
                loadMessages()
                followOutbox()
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

    fun clearSignOutError() {
        _ui.update { it.copy(signOutError = null) }
    }

    /** Removes the account, its saved mail and its password. Mail on the server is untouched. */
    fun signOut() {
        val account = _ui.value.account ?: return
        if (signingOutAccountId == account.id) return
        signingOutAccountId = account.id
        _ui.update { it.copy(signOutError = null) }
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
        OutboxScheduler.cancel(app)
        dataScope.launch {
            // Delete storage and the password before leaving the account, so a process death
            // cannot leave a half-signed-out account behind.
            val removed = attempt { io { container.repository.removeAccount(account.id) } }
            signingOutAccountId = null
            if (removed.isFailure) {
                Log.e("Kiri", "Could not remove account", removed.exceptionOrNull())
                val reason = removed.exceptionOrNull()?.let { app.getString(mailErrorRes(it)) }
                    ?: app.getString(R.string.error_generic)
                _ui.update { it.copy(syncing = false, signOutError = reason) }
                SyncScheduler.schedule(app, _ui.value.settings)
                OutboxScheduler.schedule(app)
                return@launch
            }
            attempt { container.settings.clearSyncResult() }
            screens.clear()
            screens.add(Screen.Home)
            clearComposeUiState()
            resetActionStates()
            _ui.update { state ->
                if (state.account?.id != account.id) {
                    state
                } else {
                    state.copy(
                        account = null,
                        folders = listOf(Folder.Outbox, Folder.Drafts),
                        messages = emptyList(),
                        inboxUnread = 0,
                        outbox = OutboxStatus(),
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
            dataScope.launch { loadBadges(message.summary.accountId) }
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

    /** Loads a local draft for editing. Returns null if the draft can no longer be read. */
    suspend fun openDraft(id: String): ComposeSeed? = try {
        val seed = io { container.repository.draftSeed(id) }
        // It was sent or deleted meanwhile, so the list on screen is out of date.
        if (seed == null) loadMessages()
        seed
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.e("Kiri", "Could not open draft", error)
        null
    }

    /** Puts the message in the Outbox, which closes the compose screen, and starts sending it. */
    fun sendCompose(compose: ComposeUiState, seed: ComposeSeed) {
        if (compose.sending.value || compose.sent.value) return
        val account = _ui.value.account ?: return
        compose.sending.value = true
        compose.error.value = null
        dataScope.launch {
            attempt { io { container.repository.queueMessage(account.id, compose.draftKey, seed) } }
                .onSuccess {
                    compose.hasDraft.value = false
                    compose.sending.value = false
                    compose.sent.value = true
                    flushOutbox(tell = true)
                    flushDraftDeletes(account.id)
                }.onFailure { error ->
                    compose.sending.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                }
        }
    }

    /** Keeps the lists current while messages leave the Outbox, also from the background job. */
    private fun followOutbox() {
        outboxFollowJob?.cancel()
        outboxFollowJob = dataScope.launch { container.repository.outboxChanges.drop(1).collect { loadMessages() } }
    }

    /**
     * Sends what waits in the Outbox. A background job is set up first, so the mail still goes out
     * if the app is closed or offline. [tell] shows how it went, for sends the user asked for.
     */
    private fun flushOutbox(tell: Boolean) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            val status = attempt { io { container.repository.outboxStatus(account.id) } }.getOrNull() ?: return@launch
            if (status.waiting == 0) return@launch
            OutboxScheduler.schedule(app)
            if (tell) _notice.value = app.getString(R.string.sending)
            val result = attempt { container.repository.sendOutbox(account.id) }.getOrNull()
            // Set up again, because an earlier send that ended just now may have dropped the job.
            if (result == null || result.waiting) OutboxScheduler.schedule(app) else OutboxScheduler.cancel(app)
            if (!tell) return@launch
            _notice.value = when {
                result == null || result.waiting -> app.getString(R.string.message_waiting)
                result.failed != null -> app.getString(R.string.message_not_sent)
                result.sent > 0 -> app.getString(R.string.message_sent)
                else -> null
            }
        }
    }

    /** Tries a message again that had stopped with an error. */
    fun retryQueued(id: String) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            attempt { io { container.repository.retryQueued(account.id, id) } }.onSuccess { flushOutbox(tell = true) }
        }
    }

    /** Moves a message from the Outbox back to Drafts and returns it for the compose screen. */
    suspend fun editQueued(id: String): ComposeSeed? {
        val account = _ui.value.account ?: return null
        val seed = attempt { io { container.repository.editQueued(account.id, id) } }.getOrNull()
        if (seed == null) _notice.value = app.getString(R.string.error_sending)
        else scheduleDraftUpload(account.id, id)
        return seed
    }

    /** Clears [text] once it has been shown, unless a newer notice has taken its place. */
    fun clearNotice(text: String) {
        _notice.compareAndSet(text, null)
    }

    /** Saves or removes the draft and closes the composer, without being stopped by rotation. */
    fun leaveCompose(compose: ComposeUiState, seedForSave: ComposeSeed, hasContent: Boolean) {
        if (compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        if (_ui.value.account == null) return
        compose.leaving.value = true
        dataScope.launch {
            if (hasContent) {
                val result = saveDraft(compose.draftKey, seedForSave)
                result.onSuccess {
                    compose.hasDraft.value = true
                    compose.leaving.value = false
                    compose.closed.value = true
                }.onFailure { error ->
                    compose.leaving.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                }
            } else {
                if (compose.hasDraft.value) deleteDraft(compose.draftKey)
                compose.hasDraft.value = false
                compose.leaving.value = false
                compose.closed.value = true
            }
        }
    }

    /** Removes a local draft from the Drafts folder. */
    suspend fun deleteDraft(id: String) {
        val account = _ui.value.account ?: return
        try {
            io { container.repository.deleteDraft(account.id, id) }
            loadMessages()
            flushDraftDeletes(account.id)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A draft that is already gone needs no error.
        }
    }

    /** Removes server copies of sent or deleted drafts in the background. A sync retries it. */
    private fun flushDraftDeletes(accountId: String) {
        dataScope.launch { attempt { io { container.repository.flushDraftDeletes(accountId) } } }
    }

    /** Archives messages and removes them from the current list. */
    fun archiveMessages(state: MailActionState, ids: List<String>) = runAction(state) { accountId ->
        container.repository.archiveMessages(accountId, ids)
    }

    /**
     * Deletes messages. Server mail goes to Trash. Mail in Trash, or on a server without a Trash
     * folder, is removed for good, and only when the user confirmed that with [confirmedForever].
     */
    fun deleteMessages(state: MailActionState, ids: List<String>, confirmedForever: Boolean) = runAction(state) { accountId ->
        container.repository.deleteMessages(accountId, ids, confirmedForever)
    }

    /** Moves messages to another server folder. */
    fun moveMessages(state: MailActionState, ids: List<String>, target: Folder) = runAction(state) { accountId ->
        container.repository.moveMessages(accountId, ids, target)
    }

    /**
     * Runs archive, delete or move in the retained scope, so rotation cannot stop it. The
     * screen shows [MailActionState.done] or [MailActionState.error] when the action ends.
     */
    private fun runAction(state: MailActionState, block: suspend (String) -> Unit) {
        if (state.busy.value || state.done.value) return
        val account = _ui.value.account
        if (account == null) {
            state.error.value = app.getString(mailErrorRes(MailException(MailErrorKind.NotConfigured)))
            return
        }
        state.busy.value = true
        state.error.value = null
        dataScope.launch {
            try {
                io { block(account.id) }
                loadMessages()
                state.busy.value = false
                state.done.value = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A failed action can still have changed some local rows; show the real list.
                loadMessages()
                state.busy.value = false
                state.error.value = app.getString(mailErrorRes(error))
            }
        }
    }

    /** The starting fields for Reply or Reply all. */
    fun replySeed(message: FullMessage, all: Boolean): ComposeSeed {
        val account = _ui.value.account ?: return ComposeSeed()
        return Reply.seed(message, account, all)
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
