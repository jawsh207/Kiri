package app.kiri.email.data

import app.kiri.email.mail.ImapWire
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests the order and nesting of the Folders tab. */
class FolderListTest {
    private fun nodes(delimiter: String, vararg names: String) =
        FolderList.tree(names.map { Folder.custom(it) }, delimiter).map { it.label to it.depth }

    @Test
    fun standardFoldersHaveAFixedOrder() {
        val work = Folder.custom("Work")
        assertEquals(listOf(Folder.Sent, Folder.Drafts, Folder.Outbox), FolderList.ordered(emptyList()))
        assertEquals(
            listOf(Folder.Sent, Folder.Drafts, Folder.Outbox, Folder.Archive, Folder.Trash, work),
            FolderList.ordered(listOf(work, Folder.Trash, Folder.Archive, work)),
        )
    }

    @Test
    fun subfoldersFollowTheirParent() {
        assertEquals(
            listOf("Home" to 0, "Work" to 0, "Clients" to 1, "Acme" to 2, "Work-old" to 0),
            nodes("/", "Work-old", "Work/Clients/Acme", "work/Clients", "Work", "Home"),
        )
    }

    @Test
    fun missingParentsKeepTheFullName() {
        assertEquals(listOf("Lists/Kotlin" to 0), nodes("/", "Lists/Kotlin"))
        assertEquals(listOf("Lists" to 0, "Kotlin" to 1), nodes(".", "INBOX.Lists", "INBOX.Lists.Kotlin"))
        assertEquals(listOf("a/b" to 0), nodes("", "a/b"))
    }

    @Test
    fun countsSurviveSaving() {
        val counts = mapOf("Archive" to 3, "mailbox:Odd|name" to 12)
        assertEquals(counts, FolderList.decodeCounts(FolderList.encodeCounts(counts)))
        assertEquals(emptyMap<String, Int>(), FolderList.decodeCounts(""))
    }

    @Test
    fun delimiterIsReadFromTheServer() {
        val boxes = ImapWire.parseMailboxes(
            listOf("* LIST () \".\" \"INBOX\"", "* LIST () \"\\\\\" \"A\"", "* LIST () NIL \"B\""),
        )
        assertEquals(listOf(".", "\\", null), boxes.map { it.delimiter })
    }
}
