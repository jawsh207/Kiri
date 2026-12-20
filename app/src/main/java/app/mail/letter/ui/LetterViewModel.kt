package app.mail.letter.ui

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.mail.letter.LetterApplication
import app.mail.letter.R
import app.mail.letter.background.SyncScheduler
import app.mail.letter.data.Account
import app.mail.letter.data.AccountForm
import app.mail.letter.data.AppSettings
import app.mail.letter.data.ComposeSeed
import app.mail.letter.data.Folder
import app.mail.letter.data.FullMessage
import app.mail.letter.data.MessageSummary
import app.mail.letter.data.OutgoingDraft
import app.mail.letter.mail.MailErrorKind
import app.mail.letter.mail.MailException
import app.mail.letter.mail.Reply
import app.mail.letter.mail.mailErrorRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the main screens show. Screens with local input keep it in their own state. */
data class LetterUiState(
    val booting: Boolean = true,
    val bootError: String? = null,
    val account: Account? = null,
    val settings: AppSettings = AppSettings(),
    val folder: Folder = Folder.Inbox,
    val messages: List<MessageSummary> = emptyList(),
    val syncing: Boolean = false,
    val searchActive: Boolean = false,
    val query: String = "",
    val addingAccount: Boolean = false,
    val addAccountError: String? = null,
)

/**
 * The single view model for Letter, as in Notes and Contacts. It loads the account, lists,
 * sync and send results, and connects the UI to [app.mail.letter.data.MailRepository].
 */
class LetterViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val container = (application as LetterApplication).container
    private val _ui = MutableStateFlow(LetterUiState())
    val ui: StateFlow<LetterUiState> = _ui.asStateFlow()
    private var searchJob: Job? = null
    private var syncingNow = false

    init {
        // Settings arrive as they change. WorkManager is updated when an account is present.
        viewModelScope.launch {
            container.settings.settings.collect { settings ->
                _ui.update { it.copy(settings = settings) }
                if (_ui.value.account != null) SyncScheduler.schedule(app, settings)
            }
        }
        viewModelScope.launch { boot() }
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private suspend fun boot() {
        try {
            val account = io { container.repository.accounts().firstOrNull() }
            _ui.update { it.copy(booting = false, bootError = null, account = account) }
            if (account != null) {
                SyncScheduler.schedule(app, _ui.value.settings)
                loadMessages()
                refresh()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The stack trace holds no mail or secrets, only where opening the store failed.
            Log.e("Letter", "Could not open storage", error)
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
            Log.e("Letter", "Could not list messages", error)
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

    fun refresh() {
        val account = _ui.value.account ?: return
        if (syncingNow) return
        syncingNow = true
        _ui.update { it.copy(syncing = true) }
        viewModelScope.launch {
            try {
                io { container.repository.syncInbox(account.id) }
                if (_ui.value.account?.id != account.id) return@launch
                container.settings.setSyncResult(ok = true, error = null)
                loadMessages()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (_ui.value.account?.id == account.id) {
                    container.settings.setSyncResult(ok = false, error = app.getString(mailErrorRes(error)))
                }
            } finally {
                syncingNow = false
                _ui.update { it.copy(syncing = false) }
            }
        }
    }

    fun selectFolder(folder: Folder) {
        if (_ui.value.folder == folder && !_ui.value.searchActive) return
        searchJob?.cancel()
        _ui.update { it.copy(folder = folder, searchActive = false, query = "", messages = emptyList()) }
        viewModelScope.launch { loadMessages() }
    }

    /** Goes to the Inbox tab with no search and reloads it. */
    fun showInbox() {
        searchJob?.cancel()
        _ui.update { it.copy(folder = Folder.Inbox, searchActive = false, query = "") }
        viewModelScope.launch { loadMessages() }
    }

    fun setSearchActive(active: Boolean) {
        if (!active) {
            searchJob?.cancel()
            _ui.update { it.copy(searchActive = false, query = "") }
            viewModelScope.launch { loadMessages() }
        } else {
            _ui.update { it.copy(searchActive = true) }
        }
    }

    fun setQuery(text: String) {
        val clean = text.replace('\n', ' ').take(120)
        _ui.update { it.copy(query = clean) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(140)
            loadMessages()
        }
    }

    /** Checks the servers, saves the account, then runs the first inbox sync. */
    fun addAccount(form: AccountForm) {
        if (_ui.value.addingAccount) return
        _ui.update { it.copy(addingAccount = true, addAccountError = null) }
        viewModelScope.launch {
            try {
                val account = io { container.repository.addAccount(form) }
                searchJob?.cancel()
                _ui.update {
                    it.copy(
                        addingAccount = false,
                        addAccountError = null,
                        account = account,
                        folder = Folder.Inbox,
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
        searchJob?.cancel()
        SyncScheduler.cancel(app)
        _ui.update {
            it.copy(account = null, messages = emptyList(), folder = Folder.Inbox, query = "", searchActive = false, syncing = false)
        }
        viewModelScope.launch {
            runCatching { io { container.repository.removeAccount(account.id) } }
            runCatching { container.settings.clearSyncResult() }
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
            if (message.summary.folder == Folder.Inbox && uid != null) {
                viewModelScope.launch { io { container.repository.pushSeenFlag(message.summary.accountId, uid) } }
            }
        }
        return message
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
            _ui.update { it.copy(folder = Folder.Sent, query = "", searchActive = false) }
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
}
