package jav.dcm

/**
 * Screenshots leave out the assistant's own window (owner: "it should exclude himself"). An app that shows one (Javy's
 * overlay on the PC, its assistant panel on the phone) sets [hide]: it hides the window and returns how to bring it back.
 */
object OwnWindows {
    @Volatile var hide: (suspend () -> (suspend () -> Unit))? = null

    /** Runs [capture] with the app's own windows hidden (shown again afterwards, even when it fails). */
    suspend fun <T> without(capture: suspend () -> T): T {
        val restore = runCatching { hide?.invoke() }.getOrNull()
        try { return capture() } finally { runCatching { restore?.invoke() } }
    }
}
