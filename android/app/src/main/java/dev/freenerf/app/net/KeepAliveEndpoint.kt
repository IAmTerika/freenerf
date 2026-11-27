package dev.freenerf.app.net

import java.net.URI
import java.net.URL

internal object KeepAliveEndpoint {
    fun modelsUrl(baseUrl: String): URL {
        val trimmed = baseUrl.trim()
        require(trimmed.isNotEmpty()) { "Enter a FreeLLMAPI base URL." }
        val uri = URI(trimmed)
        require(uri.scheme.equals("https", ignoreCase = true) ||
            uri.scheme.equals("http", ignoreCase = true)
        ) { "Use an HTTP or HTTPS FreeLLMAPI base URL." }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null) {
            "Enter a valid base URL without embedded credentials."
        }
        require(uri.rawQuery == null && uri.rawFragment == null) {
            "The base URL must not contain a query or fragment."
        }

        val path = uri.path.trimEnd('/')
        val modelsPath = if (path.endsWith("/models", ignoreCase = true)) {
            path
        } else {
            "$path/models"
        }
        return URI(uri.scheme, null, uri.host, uri.port, modelsPath, null, null).toURL()
    }
}
