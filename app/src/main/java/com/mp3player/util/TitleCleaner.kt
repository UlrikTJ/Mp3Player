package com.mp3player.util

/** Removes upload noise ("(Official Video)", "01 - ") without eating words that belong to the title. */
object TitleCleaner {
    private val EXTENSION = Regex("(?i)\\.(mp3|flac|wav|m4a)$")

    private const val NOISE = "official(\\s+\\w+)?\\s+(video|audio|visuali[sz]er)|official|music\\s+video|lyrics?(\\s+video)?|" +
        "audio|video|visuali[sz]er|unreleased|hd|hq|4k|m/v|mv|short\\s+film|live|(studio|live)\\s+session|performance"
    private val NOISE_BRACKETS = listOf("\\(" to "\\)", "\\[" to "\\]", "\\{" to "\\}").map { (open, close) ->
        Regex("(?i)$open[^$close]*(?<!\\w)($NOISE)(?!\\w)[^$close]*$close")
    }

    // Outside brackets only unmistakable phrases go: "Live Forever" and "Video Killed the Radio Star" are titles.
    private val NOISE_PHRASES = Regex(
        "(?i)\\s*[-|:]?\\s*(?<!\\w)(official\\s+(music\\s+|lyrics?\\s+)?(video|audio|visuali[sz]er)|(music|lyrics?)\\s+video|m/v)(?!\\w)"
    )

    // "01 Song", "01 - Song", "7. Song" are track numbers; "99 Problems" and "7 rings" are not.
    private val TRACK_NUMBER = Regex("^(0\\d{1,2}\\s*[-._]?\\s*|\\d{1,3}\\s*[-._]\\s+)(?=\\S)")
    private val SPACES = Regex("\\s+")
    private val UNKNOWN_ARTISTS = setOf("", "unknown artist", "downloaded track", "<unknown>")

    fun clean(title: String, artist: String): String {
        var cleaned = title.replace(EXTENSION, "")
        cleaned = NOISE_BRACKETS.fold(cleaned) { text, regex -> text.replace(regex, "") }
        cleaned = cleaned.replace(NOISE_PHRASES, "").trim().replace(TRACK_NUMBER, "")

        val knownArtist = artist.trim().takeIf { it.lowercase() !in UNKNOWN_ARTISTS }
        if (knownArtist != null) {
            cleaned = cleaned.replace(Regex("(?i)^" + Regex.escape(knownArtist) + "\\s*[-:_~|]\\s*"), "")
        }
        // "Artist - Title": only drop the left side when it is the artist, never for "Song - Remix".
        val parts = cleaned.split(" - ", limit = 2)
        if (parts.size == 2 && parts[1].isNotBlank()) {
            val left = parts[0].trim()
            val leftIsArtist = knownArtist == null ||
                (left.length > 1 && knownArtist.split(",", "&", ";").any { it.trim().equals(left, ignoreCase = true) })
            if (leftIsArtist) cleaned = parts[1]
        }
        return cleaned.replace(SPACES, " ").trim().ifBlank { title.trim() }
    }

    /** Query text for finding the studio version of a track. */
    fun searchQuery(text: String): String {
        val withoutExtension = text.replace(EXTENSION, "")
        return NOISE_BRACKETS.fold(withoutExtension) { t, regex -> t.replace(regex, "") }
            .replace(NOISE_PHRASES, "")
            .replace(SPACES, " ")
            .trim()
            .ifBlank { withoutExtension.trim() }
    }
}
