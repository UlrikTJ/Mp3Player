package com.mp3player.util

/** Turns an exported playlist (CSV, M3U or plain text) into "Artist - Title" search queries. */
object PlaylistFileParser {
    private const val SPOTIFY_URI = "spotify:track:"

    fun parse(lines: Sequence<String>): List<String> {
        val entries = lines.map { it.removePrefix("\uFEFF").trim() }.filter { it.isNotBlank() }.toList()
        val isM3u = entries.any { it.startsWith("#EXTM3U", ignoreCase = true) || it.startsWith("#EXTINF", ignoreCase = true) }
        return if (isM3u) parseM3u(entries) else parseTable(entries)
    }

    private fun parseM3u(entries: List<String>): List<String> {
        val queries = mutableListOf<String>()
        var pendingTitle: String? = null
        for (entry in entries) {
            when {
                entry.startsWith("#EXTINF", ignoreCase = true) -> pendingTitle = entry.substringAfter(",", "").trim().ifBlank { null }
                entry.startsWith("#") -> Unit
                else -> {
                    val fileName = entry.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
                    queries.add(pendingTitle ?: fileName.replace('_', ' ').trim())
                    pendingTitle = null
                }
            }
        }
        return queries.filter { it.isNotBlank() }
    }

    private fun parseTable(entries: List<String>): List<String> {
        val header = entries.firstOrNull()?.takeIf { isHeader(it) }?.let { parseCsvRow(it).map { col -> col.lowercase() } }
        val titleColumn = header?.let { findTitleColumn(it) } ?: -1
        val artistColumn = header?.indexOfFirst { it.contains("artist") } ?: -1
        return entries.drop(if (header != null) 1 else 0).mapNotNull { rowToQuery(it, titleColumn, artistColumn) }
    }

    private fun isHeader(line: String): Boolean {
        val columns = parseCsvRow(line).map { it.lowercase() }
        return columns.size > 1 && columns.any { it.contains("track") || it.contains("title") || it.contains("artist") }
    }

    private fun findTitleColumn(columns: List<String>): Int {
        val names = setOf("track name", "song name", "title", "track title", "name")
        val exact = columns.indexOfFirst { it in names }
        if (exact != -1) return exact
        return columns.indexOfFirst { col ->
            col.contains("title") || (col.contains("track") && listOf("uri", "id", "url", "number", "link").none { it in col })
        }
    }

    private fun rowToQuery(line: String, titleColumn: Int, artistColumn: Int): String? {
        val parts = parseCsvRow(line)
        if (titleColumn != -1) {
            val title = parts.getOrNull(titleColumn).orEmpty()
            val artist = parts.getOrNull(artistColumn).orEmpty().replace(";", ", ")
            if (title.isBlank() || title.startsWith(SPOTIFY_URI)) return null
            return if (artist.isNotBlank()) "$artist - $title" else title
        }
        return parts.take(2).filter { it.isNotBlank() && !it.startsWith(SPOTIFY_URI) }.joinToString(" - ").ifBlank { null }
    }

    fun parseCsvRow(row: String): List<String> {
        val tokens = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < row.length) {
            val c = row[i]
            if (c == '"') {
                if (inQuotes && i + 1 < row.length && row[i + 1] == '"') {
                    sb.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (c == ',' && !inQuotes) {
                tokens.add(sb.toString().trim())
                sb.clear()
            } else {
                sb.append(c)
            }
            i++
        }
        tokens.add(sb.toString().trim())
        return tokens
    }
}
