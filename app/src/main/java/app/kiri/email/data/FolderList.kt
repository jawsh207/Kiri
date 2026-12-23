package app.kiri.email.data

/** What the Folders tab knows beyond the folder names. Keys are [Folder.key]. */
data class FolderInfo(
    val unread: Map<String, Int> = emptyMap(),
    val pinned: Set<String> = emptySet(),
    val delimiter: String = "/",
)

/** One of the user's folders as it is listed: its short name and how deep it sits. */
data class FolderNode(val folder: Folder, val label: String, val depth: Int)

/** Plain rules for ordering and nesting folders, kept free of Android so they can be tested. */
object FolderList {
    private val ORDER = listOf(Folder.Sent, Folder.Drafts, Folder.Outbox, Folder.Archive, Folder.Spam, Folder.Trash)
    private val ALWAYS = setOf(Folder.Sent, Folder.Drafts, Folder.Outbox)

    /** [found] in the order Kiri lists folders. Those that also live on the phone are always there. */
    fun ordered(found: List<Folder>): List<Folder> =
        ORDER.filter { it in ALWAYS || it in found } + found.filter { it.isCustom }.distinctBy { it.key }

    /**
     * Puts the user's folders in tree order: a folder comes right before its subfolders, which
     * show only their own part of the name. A parent that cannot hold mail is not in the list, so
     * its children keep the full name. "INBOX" as a first part is only how some servers store
     * folders and is left out.
     */
    fun tree(folders: List<Folder>, delimiter: String): List<FolderNode> {
        val parts = folders.associateWith { folder ->
            val name = folder.title ?: folder.key
            if (delimiter.isEmpty()) listOf(name) else name.split(delimiter)
        }
        val known = parts.values.map { path -> path.map { it.lowercase() } }.toSet()
        val sorted = parts.entries.sortedWith { a, b -> comparePaths(a.value, b.value) }
        return sorted.map { (folder, path) ->
            val lower = path.map { it.lowercase() }
            val parents = (1 until path.size).filter { lower.take(it) in known }
            val own = path.drop(parents.lastOrNull() ?: if (path.size > 1 && lower[0] == "inbox") 1 else 0)
            FolderNode(folder, own.joinToString(delimiter), parents.size)
        }
    }

    private fun comparePaths(a: List<String>, b: List<String>): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val order = a[i].compareTo(b[i], ignoreCase = true)
            if (order != 0) return order
        }
        return a.size - b.size
    }

    /** One line per folder for the small key/value table. The count comes first: a key can hold anything. */
    fun encodeCounts(counts: Map<String, Int>): String = counts.entries.joinToString("\n") { "${it.value}|${it.key}" }

    fun decodeCounts(text: String): Map<String, Int> = text.split('\n').mapNotNull { line ->
        val count = line.substringBefore('|', "").toIntOrNull()
        val key = line.substringAfter('|', "")
        if (count == null || key.isEmpty()) null else key to count
    }.toMap()
}
