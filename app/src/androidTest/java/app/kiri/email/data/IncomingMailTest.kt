package app.kiri.email.data

import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What other apps can hand to Kiri. */
@RunWith(AndroidJUnit4::class)
class IncomingMailTest {
    @Test
    fun anEmailLinkFillsInTheMessage() {
        val mail = IncomingMail.from(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:bob@example.com?subject=Hi%20there&body=Text")))!!
        assertEquals("bob@example.com", mail.seed.to)
        assertEquals("Hi there", mail.seed.subject)
        assertEquals("Text", mail.seed.body)
        // Many apps give an empty link and put the rest beside it.
        val beside = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(Intent.EXTRA_EMAIL, arrayOf("ann@example.com", "no address"))
            .putExtra(Intent.EXTRA_SUBJECT, "One\nBcc: x@example.com")
        assertEquals("ann@example.com", IncomingMail.from(beside)!!.seed.to)
        assertEquals("OneBcc: x@example.com", IncomingMail.from(beside)!!.seed.subject)
    }

    @Test
    fun onlyFilesThatTheOtherAppMayShareAreTaken() {
        val good = Uri.parse("content://other.app/1")
        val own = Uri.parse("file:///data/data/app.kiri.email/databases/kiri-raw.db")
        val mail = IncomingMail.from(Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(good, own)))!!
        assertEquals(listOf(good), mail.uris)
        assertEquals(emptyList<Uri>(), IncomingMail.from(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, own))!!.uris)
        assertEquals(null, IncomingMail.from(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))))
        assertEquals(null, IncomingMail.from(Intent(Intent.ACTION_MAIN)))
    }

    @Test
    fun androidOffersKiriForEmail() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (intent in listOf(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:a@example.com")), Intent(Intent.ACTION_SEND).setType("image/png"))) {
            val found = context.packageManager.queryIntentActivities(intent.setPackage(context.packageName), 0)
            assertTrue(found.any { it.activityInfo.name.endsWith("ShareActivity") })
        }
    }
}
