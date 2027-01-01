package app.kiri.email.data

import app.kiri.email.mail.MailErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the Outbox rules: what waits, what needs the user, and how repeats are recognised. */
class OutboxTest {
    @Test
    fun offlineMailWaitsForAsLongAsItTakes() {
        assertTrue(OutboxRules.keepsWaiting(MailErrorKind.Network, 0L, OutboxRules.MAX_BUSY_MS * 10))
    }

    @Test
    fun busyServerIsTriedForTwoDays() {
        assertTrue(OutboxRules.keepsWaiting(MailErrorKind.TryLater, 1000L, 1000L + OutboxRules.MAX_BUSY_MS - 1))
        assertFalse(OutboxRules.keepsWaiting(MailErrorKind.TryLater, 1000L, 1000L + OutboxRules.MAX_BUSY_MS))
    }

    @Test
    fun refusalsNeedTheUser() {
        for (kind in listOf(MailErrorKind.TooLargeToSend, MailErrorKind.Unconfirmed, MailErrorKind.Auth, MailErrorKind.Certificate, MailErrorKind.Protocol, MailErrorKind.TooLarge)) {
            assertFalse(kind.name, OutboxRules.keepsWaiting(kind, 0L, 0L))
        }
    }

    @Test
    fun retriesShareAMessageIdAndEditsGetANewOne() {
        assertEquals(OutboxRules.messageToken("a", 1L), OutboxRules.messageToken("a", 1L))
        assertNotEquals(OutboxRules.messageToken("a", 1L), OutboxRules.messageToken("a", 2L))
        assertNotEquals(OutboxRules.messageToken("a", 1L), OutboxRules.messageToken("b", 1L))
    }

    @Test
    fun failuresSurviveSavingAndBadLinesAreSkipped() {
        val failed = mapOf("a" to MailErrorKind.Auth, "b" to MailErrorKind.Protocol)
        assertEquals(failed, OutboxRules.decodeFailures(OutboxRules.encodeFailures(failed)))
        assertEquals(emptyMap<String, MailErrorKind>(), OutboxRules.decodeFailures(""))
        assertEquals(mapOf("a" to MailErrorKind.Auth), OutboxRules.decodeFailures("a|Auth\nb|Gone\n|Auth\nc"))
    }

    @Test
    fun waitingLeavesOutFailedAndSending() {
        val status = OutboxStatus(listOf("a", "b", "c"), sending = setOf("a"), failed = mapOf("b" to MailErrorKind.Auth))
        assertEquals(1, status.waiting)
    }

    @Test
    fun messageOnItsWayStillNeedsTheJob() {
        val onItsWay = OutboxStatus(ids = listOf("a"), sending = setOf("a"))
        assertEquals(0, onItsWay.waiting)
        assertTrue(onItsWay.unfinished)
        assertFalse(OutboxStatus(ids = listOf("a"), failed = mapOf("a" to MailErrorKind.Auth)).unfinished)
        assertFalse(OutboxStatus().unfinished)
    }

    @Test
    fun aRefusedDraftWaitsUntilItChanges() {
        val wait = DraftRules.after(null, dateMillis = 5, refused = true, hasFiles = false, now = 1_000)
        assertTrue(DraftRules.mustWait(wait, 5, 2_000))
        assertFalse(DraftRules.mustWait(wait, 6, 2_000))
        assertFalse(DraftRules.mustWait(wait, 5, 1_000 + 25L * 60 * 60 * 1000))
        assertEquals(mapOf("a" to wait), DraftRules.decode(DraftRules.encode(mapOf("a" to wait!!))))
    }

    @Test
    fun onlyADraftWithFilesWaitsAfterABadConnection() {
        assertEquals(null, DraftRules.after(null, 5, refused = false, hasFiles = false, now = 0))
        val first = DraftRules.after(null, 5, refused = false, hasFiles = true, now = 0)!!
        val second = DraftRules.after(first, 5, refused = false, hasFiles = true, now = 0)!!
        assertTrue(second.until > first.until)
        assertEquals(1, DraftRules.after(second, 6, refused = false, hasFiles = true, now = 0)!!.tries)
    }

    @Test
    fun theMessageThatBreaksTheConnectionIsFoundAndLeftOut() {
        val first = LoadNotes().broke(listOf(1, 2, 3))
        assertEquals(listOf(listOf(4L), listOf(1L), listOf(2L), listOf(3L)), first.groups(listOf(1, 2, 3, 4), 5))
        val second = first.loaded(listOf(1), setOf(1)).broke(listOf(2))
        assertEquals(LoadNotes(doubtful = setOf(3), left = setOf(2)), second)
        assertEquals(second, LoadNotes.decode(LoadNotes.encode(second)))
        assertEquals(LoadNotes(), LoadNotes.decode(""))
        assertEquals(setOf(8L), LoadNotes().loaded(listOf(7, 8), setOf(7)).left)
    }
}
