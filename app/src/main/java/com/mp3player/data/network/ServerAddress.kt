package com.mp3player.data.network

/** Accepts what people actually type ("100.1.2.3", "host:9000", "http://100.1.2.3:8000/") and returns a base URL. */
object ServerAddress {
    private const val DEFAULT_PORT = 8000

    fun toBaseUrl(input: String): String? {
        val trimmed = input.trim()
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = try { java.net.URI(withScheme) } catch (e: java.net.URISyntaxException) { return null }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host ?: return null
        if (scheme != "http" && scheme != "https") return null
        return when {
            uri.port != -1 -> "$scheme://$host:${uri.port}"
            scheme == "https" -> "https://$host"
            else -> "http://$host:$DEFAULT_PORT"
        }
    }
}
