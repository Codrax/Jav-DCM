package jav.dcm

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchTextTest {
    @Test fun andAmpersandSpacesCaseSymbolsAccents() {
        assertTrue(SearchText.matches("R&D Team", "r and d team"))
        assertTrue(SearchText.matches("RnD-Team", "R&D team"))
        assertTrue(SearchText.matches("WhatsApp group", "whats app"))
        assertTrue(SearchText.matches("Ștefan Popescu", "stefan"))
        assertTrue(SearchText.matches("Tom & Jerry.mkv", "tom and jerry"))
        assertTrue(SearchText.matches("Invoice_2026-09-29.pdf", "invoice 2026 09"))
        assertTrue(SearchText.matches("anything", "  "))
        assertFalse(SearchText.matches("Family chat", "work"))
        assertTrue(SearchText.same("Ana-Maria", "ana maria"))
        assertFalse(SearchText.same("Ana", "Anastasia"))
        assertTrue(SearchText.contains("The Family Chat 2026", "family chat"))
        // A plain "n" in a word stays: "Ann" isn't "A&N".
        assertFalse(SearchText.same("Ann", "A&N"))
    }
}

class RelationsTest {
    @Test fun relationWords() {
        kotlin.test.assertEquals(listOf("mother"), Relations.kinds("my mom"))
        kotlin.test.assertEquals(listOf("mother"), Relations.kinds("Mum"))
        kotlin.test.assertEquals(null, Relations.kinds("Ana"))
        assertTrue(Relations.fits("my mom", "_$!<Mother>!\$_"))
        assertTrue(Relations.fits("my wife", "spouse"))
        assertTrue(Relations.fits("my wife", "Wife"))
        assertFalse(Relations.fits("my wife", "Husband"))
        assertTrue(Relations.fits("my boss", "manager"))
        assertTrue(Relations.fits("my brother", "sibling"))
        assertFalse(Relations.fits("my sister", "brother"))
        kotlin.test.assertEquals("mother", Relations.label("_$!<Mother>!\$_"))
        kotlin.test.assertEquals("colleague", Relations.label("co-worker"))
        kotlin.test.assertEquals("wife", Relations.label("Wife"))
    }
}
