package app.kiri.email.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private fun matches(query: String, vararg fields: String): Boolean =
        matchesSearchWords(searchWords(query), fields.toList())

    @Test
    fun matchesAsciiIgnoringCase() {
        assertTrue(matches("INVOICE", "Subject: invoice 42", ""))
        assertTrue(matches("bob", "Alice", "bob@example.test"))
        assertFalse(matches("bob", "Alice", "carol@example.test"))
    }

    @Test
    fun matchesNonAsciiIgnoringCase() {
        assertTrue(matches("école", "ÉCOLE PRIVÉE"))
        assertTrue(matches("ÉCOLE", "École privée"))
        assertTrue(matches("über", "ÜBER uns"))
        assertTrue(matches("привет", "ПРИВЕТ, мир"))
        assertFalse(matches("école", "Ecole"))
    }

    @Test
    fun everyWordMustMatchOneOfTheFields() {
        assertTrue(matches("école privée", "ÉCOLE", "adresse@example.test", "privée"))
        assertFalse(matches("école absente", "ÉCOLE", "privée"))
        assertEquals(emptyList<String>(), searchWords("   "))
        assertEquals(8, searchWords("1 2 3 4 5 6 7 8 9").size)
    }
}
