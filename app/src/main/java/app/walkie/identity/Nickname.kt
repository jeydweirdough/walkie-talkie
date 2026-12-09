package app.walkie.identity

/** Nicknames are display names only — never used for authentication. Duplicates are allowed. */
object Nickname {
    const val MAX_LENGTH = 24

    /** Returns the normalized nickname, or null if invalid. */
    fun normalize(input: String): String? {
        val collapsed = input.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty() || collapsed.length > MAX_LENGTH) return null
        if (collapsed.any { it.isISOControl() || it == '|' }) return null
        return collapsed
    }
}
