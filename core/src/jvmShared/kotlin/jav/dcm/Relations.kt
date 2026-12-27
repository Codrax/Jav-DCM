package jav.dcm

/**
 * How people are related, for "call my mom" / "email my boss" (owner: contacts have "relations between each other and
 * such"). Android stores relations as a type (mother, spouse …) or a custom label; vCard as RELATED;TYPE=… or Apple's
 * X-ABRELATEDNAMES with labels like `_$!<Mother>!\$_`. Every one of them comes down to one word here: [kind].
 */
object Relations {
    /** kind → the words people use for it (the kind itself included). */
    private val WORDS: Map<String, List<String>> = mapOf(
        "mother" to listOf("mother", "mom", "mum", "mommy", "mummy", "mama", "mamma", "mami", "mamica"),
        "father" to listOf("father", "dad", "daddy", "papa", "tata", "tati", "taica"),
        "parent" to listOf("parent", "parents"),
        "spouse" to listOf("spouse", "wife", "husband", "sotie", "sot"),
        "partner" to listOf("partner", "domestic partner", "girlfriend", "boyfriend", "significant other", "sweetheart"),
        "sister" to listOf("sister", "sis", "sora", "sibling"),
        "brother" to listOf("brother", "bro", "frate", "sibling"),
        "child" to listOf("child", "kid", "son", "daughter", "fiu", "fiica", "copil"),
        "friend" to listOf("friend", "best friend", "buddy", "pal", "prieten", "prietena"),
        "manager" to listOf("manager", "boss", "supervisor", "sef", "sefa"),
        "assistant" to listOf("assistant", "secretary"),
        "colleague" to listOf("colleague", "co worker", "coworker"),
        "relative" to listOf("relative", "kin", "family"),
        "grandmother" to listOf("grandmother", "grandma", "granny", "nana", "bunica"),
        "grandfather" to listOf("grandfather", "grandpa", "bunicul", "bunic"),
        "aunt" to listOf("aunt", "auntie", "matusa", "tanti"),
        "uncle" to listOf("uncle", "unchi", "nenea"),
        "cousin" to listOf("cousin", "verisoara"),
        "neighbor" to listOf("neighbor", "neighbour", "vecin", "vecina"),
        "emergency" to listOf("emergency", "emergency contact", "ice"),
        "referred by" to listOf("referred by"),
    )
    /** Words that also name a narrower kind ("son" asks for a child, but only a son fits when the label says so). */
    private val NARROW = mapOf("son" to "child", "daughter" to "child", "wife" to "spouse", "husband" to "spouse")

    private val BY_KEY: Map<String, List<String>> = WORDS.flatMap { (k, ws) -> ws.map { SearchText.key(it) to k } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.distinct() }   // "co worker" and "coworker" are one key

    /**
     * The kinds a phrase asks for: "my mom" → [mother], "Mom" → [mother], "my brother" → [brother], "sibling" → [sister,
     * brother]; null when it isn't a relation word. "my" / "the" / "'s" are left out.
     */
    fun kinds(phrase: String): List<String>? {
        val w = SearchText.words(phrase).filter { it !in setOf("my", "the", "our", "s", "a") }
        if (w.isEmpty()) return null
        return BY_KEY[w.joinToString("")]
    }

    /** One relation label as stored ("_$!<Mother>!\$_", "Domestic partner", "wife", "Bunica") → the kinds it counts as. */
    fun kindsOfLabel(label: String): List<String> {
        val clean = label.removePrefix("_$!<").removeSuffix(">!\$_")
        return BY_KEY[SearchText.key(clean)] ?: listOf(SearchText.key(clean))
    }

    /** Does a stored label fit what was asked ("my wife" fits a spouse, a "wife" label, not a "husband" one)? */
    fun fits(asked: String, label: String): Boolean {
        val want = kinds(asked) ?: return false
        val have = kindsOfLabel(label)
        if (want.none { it in have }) return false
        val askedWord = SearchText.words(asked).lastOrNull()
        val narrowAsked = askedWord?.takeIf { it in NARROW }
        val narrowHave = SearchText.key(label.removePrefix("_$!<").removeSuffix(">!\$_")).takeIf { it in NARROW }
        return narrowAsked == null || narrowHave == null || narrowAsked == narrowHave
    }

    /** A plain English label for a stored one ("_$!<Mother>!\$_" → "mother", "co-worker" → "colleague"). */
    fun label(stored: String): String {
        val clean = stored.removePrefix("_$!<").removeSuffix(">!\$_").trim()
        val k = SearchText.key(clean)
        return if (k in NARROW) k else BY_KEY[k]?.singleOrNull() ?: clean.lowercase()
    }
}
