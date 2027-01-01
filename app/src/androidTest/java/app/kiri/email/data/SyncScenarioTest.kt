package app.kiri.email.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kiri.email.mail.FakeImapServer
import app.kiri.email.mail.FakeSmtpServer
import app.kiri.email.mail.TestTls
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Runs [SyncScenarios] with the real database, against a small mail server inside the test. */
@RunWith(AndroidJUnit4::class)
class SyncScenarioTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val secrets = SecureStore(context)
    private val db get() = KiriDatabase.get(context, secrets)

    /** Nothing is sent here, so there is nothing to remember. */
    private class NoJournal : SentJournal {
        override fun add(record: SentRecord) = Unit
        override fun entries(accountId: String): List<SentRecord> = emptyList()
        override fun remove(record: SentRecord) = Unit
        override fun addUnanswered(record: SentRecord) = Unit
        override fun unanswered(accountId: String): List<SentRecord> = emptyList()
        override fun removeUnanswered(record: SentRecord) = Unit
        override fun clear(accountId: String) = Unit
    }

    @Before
    @After
    fun clean() {
        db.close()
        for (name in listOf("kiri.db", "kiri-raw.db")) context.deleteDatabase(name)
    }

    private fun run(scenario: suspend SyncScenarios.() -> String?) = runBlocking {
        clean()
        val imap = FakeImapServer()
        val smtp = FakeSmtpServer()
        try {
            val repository = MailRepository(db, secrets, NoJournal(), TestTls.sockets())
            val form = AccountForm(
                "Me", FakeImapServer.USER, FakeImapServer.PASSWORD, "localhost", imap.port, TlsMode.Implicit, "localhost", smtp.port, TlsMode.Implicit,
            )
            val account = repository.addAccount(form)
            assertEquals(null, SyncScenarios(repository, db, imap, account.id).scenario())
            repository.removeAccount(account.id)
        } finally {
            runCatching { imap.close() }
            runCatching { smtp.close() }
        }
    }

    @Test
    fun draftsAreNeverLost() {
        for (seed in 1L..12) run { drafts(seed, steps = 40) }
    }

    @Test
    fun theInboxIsAsOnTheServer() {
        run { inbox(1, steps = 50, counts = false) }
        run { inbox(2, steps = 50, counts = true) }
    }
}
