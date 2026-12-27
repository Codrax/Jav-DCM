package jav.dcm

import java.text.Normalizer

/**
 * Forgiving matching for every search in Jav's modules (owner: "make the searching of the modules more AI friendly: and
 * and & are the same thing, spaces don't matter in search, uppercase does not matter, symbols can usually be ignored";
 * "same for contact names"; "all searches in general, even files"). A small model writes "R and D team" for "R&D Team",
 * "whats app" for "WhatsApp", "Stefan" for "Ștefan": all of them match.
 */
object SearchText {
    private val MARKS = Regex("\\p{M}+")
    private val SPLIT = Regex("[^\\p{L}\\p{N}]+")
    /** "RnD", "RnB", "PnL": an "n" standing for "and" (only written like that, capitals around it). */
    private val X_N_Y = Regex("\\b(\\p{Lu})n(\\p{Lu})\\b")

    /** Lowercase words without accents or symbols; "&" and "and" are dropped (they join, they don't tell apart). */
    fun words(s: String): List<String> {
        val plain = Normalizer.normalize(s.replace(X_N_Y, "$1&$2"), Normalizer.Form.NFD).replace(MARKS, "")
            .replace("ß", "ss").replace("ł", "l").replace("Ł", "L").replace("ø", "o").replace("Ø", "O")
        return plain.lowercase().split(SPLIT).filter { it.isNotEmpty() && it != "and" }
    }

    /** All of it run together, for comparing names: "R&D Team", "r and d team" and "RnD-Team" → "rdteam". */
    fun key(s: String): String = words(s).joinToString("")

    /** Every word of [query] is somewhere in [text], wherever the spaces are ("whats app" finds "WhatsApp"). An empty query matches. */
    fun matches(text: String, query: String): Boolean {
        val q = words(query)
        if (q.isEmpty()) return true
        val t = key(text)
        return q.all { it in t }
    }

    /** The same name, written any way ("Ana-Maria" = "ana maria"). Two empty names aren't the same. */
    fun same(a: String, b: String): Boolean = key(a).let { it.isNotEmpty() && it == key(b) }

    /** [text] holds [part] as a whole, spaces aside ("family chat" in "The Family Chat 2026"). */
    fun contains(text: String, part: String): Boolean = key(part).let { it.isNotEmpty() && it in key(text) }
}
