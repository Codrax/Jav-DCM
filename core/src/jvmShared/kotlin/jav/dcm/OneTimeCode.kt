package jav.dcm

/**
 * A one-time / verification code in a message (owner: "I received a 2FA code, give it to me"), if it has one.
 * The number after a code word first ("code: 482 913", "G-123456", "codul 4821"), else a lone 5–8 digit number in a message
 * that talks about codes, else any 6–8 digit one. Years, amounts and phone numbers are left alone.
 */
object OneTimeCode {
    private val WORD = Regex("""(?i)\b(codes?|cod|codul|otp|pin|passcode|password|parola|verification|verify|confirm\w*|2fa|mfa|token|login|sign[ -]?in|g)\b""")
    private val AFTER_WORD = Regex("""(?i)\b(?:codes?|cod(?:ul)?|otp|pin|passcode|token|g)\b(?:\s+(?:is|este|e|:))?\W{0,4}(\d(?:[ -]?\d){3,7}|[A-Z0-9]*\d[A-Z0-9]*)(?![\w-])""")
    private val NUMBER = Regex("""(?<![\d+.,/:-])(?<!\d[ -])\d(?:[ -]?\d){3,7}(?![ -]?\d)(?![.,/:]\d)""")

    fun find(text: String): String? {
        AFTER_WORD.find(text)?.groupValues?.get(1)?.replace(Regex("[ -]"), "")?.takeIf { it.length in 4..10 }?.let { return it }
        val near = WORD.containsMatchIn(text)
        val numbers = NUMBER.findAll(text).map { it.value.replace(Regex("[ -]"), "") }.filter { it.length in 4..8 }.toList()
        return numbers.firstOrNull { if (near) it.length >= 5 || !(it.toInt() in 1900..2100) else it.length >= 6 }
    }
}
