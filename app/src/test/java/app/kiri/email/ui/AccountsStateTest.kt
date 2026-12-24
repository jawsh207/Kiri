package app.kiri.email.ui

import app.kiri.email.data.Account
import app.kiri.email.data.AccountSettings
import app.kiri.email.data.AppSettings
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.OutboxStatus
import app.kiri.email.data.TlsMode
import app.kiri.email.mail.MailErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Checks that what the screens show belongs to the open account, and when the others get a dot. */
class AccountsStateTest {
    private fun account(id: String, label: String = "") = Account(
        id = id, email = "$id@example.com", displayName = "Name $id",
        imapHost = "imap.example.com", imapPort = 993, imapTls = TlsMode.Implicit,
        smtpHost = "smtp.example.com", smtpPort = 465, smtpTls = TlsMode.Implicit,
        sentFolder = "Sent", createdAt = 0, label = label,
    )

    private val home = account("home")
    private val work = account("work", label = "Work")
    private val failed = OutboxStatus(ids = listOf("x"), failed = mapOf("x" to MailErrorKind.Auth))

    private fun state(open: Account, news: Map<String, AccountNews>) =
        KiriUiState(accounts = listOf(home, work), account = open, news = news)

    @Test
    fun badgesBelongToTheOpenAccount() {
        val news = mapOf("home" to AccountNews(unread = 2), "work" to AccountNews(unread = 5, outbox = failed))
        assertEquals(2, state(home, news).inboxUnread)
        assertTrue(state(home, news).outbox.failed.isEmpty())
        assertEquals(5, state(work, news).inboxUnread)
        assertEquals(failed, state(work, news).outbox)
    }

    @Test
    fun dotIsOnlyForOtherAccounts() {
        assertFalse(state(home, mapOf("home" to AccountNews(unread = 2), "work" to AccountNews())).newsElsewhere)
        assertTrue(state(home, mapOf("work" to AccountNews(unread = 1))).newsElsewhere)
        assertTrue(state(home, mapOf("work" to AccountNews(outbox = failed))).newsElsewhere)
        // A message that is only waiting needs nothing from the user.
        assertFalse(state(home, mapOf("work" to AccountNews(outbox = OutboxStatus(ids = listOf("x"))))).newsElsewhere)
    }

    @Test
    fun refusedSignInElsewhereGetsADot() {
        val settings = AppSettings(accounts = mapOf("work" to AccountSettings(signInRefused = true)))
        assertTrue(state(home, emptyMap()).copy(settings = settings).newsElsewhere)
        // The open account shows its error above the list instead.
        assertFalse(state(work, emptyMap()).copy(settings = settings).newsElsewhere)
    }

    @Test
    fun settingsBelongToTheOpenAccount() {
        val settings = AppSettings(accounts = mapOf("work" to AccountSettings(notifyNewMail = true, lastSyncError = "No")))
        assertTrue(state(work, emptyMap()).copy(settings = settings).accountSettings.notifyNewMail)
        assertEquals(AccountSettings(), state(home, emptyMap()).copy(settings = settings).accountSettings)
    }

    @Test
    fun titleIsTheNameTheUserChose() {
        assertEquals("Work", work.title)
        assertEquals("Name home", home.title)
    }

    @Test
    fun repliesKeepTheirSender() {
        assertTrue(ComposeUiState(ComposeSeed(to = "a@example.com"), "home").canChangeFrom)
        assertFalse(ComposeUiState(ComposeSeed(inReplyTo = "<a@example.com>"), "home").canChangeFrom)
    }

    @Test
    fun anotherSenderMeansAnotherDraft() {
        val compose = ComposeUiState(ComposeSeed(subject = "Hi", draftId = "d"), "home")
        compose.moveTo("work")
        assertEquals("work", compose.accountId.value)
        assertNotEquals("d", compose.draftKey)
        assertEquals("Hi", compose.current().subject)
    }
}
