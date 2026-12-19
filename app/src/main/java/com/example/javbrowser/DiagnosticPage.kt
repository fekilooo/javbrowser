package com.example.javbrowser

import java.net.URI
import java.net.URLDecoder

internal object DiagnosticPage {
    private val secret = Regex("(?i).*?(token|secret|password|passwd|auth|signature|session|cookie|key|credential|jwt|code|ticket|payload|redirect).*?")
    fun url(value: String): String = runCatching {
        val uri = URI(value.take(4096))
        if (uri.scheme !in listOf("http", "https") || uri.host == null) return ""
        if (Regex("(?i)(login|signin|oauth|password|reset|authenticate)").containsMatchIn(uri.path.orEmpty()))
            return "${uri.scheme}://${uri.host}/"
        val query = uri.rawQuery?.split('&')?.joinToString("&") {
            val key = it.substringBefore('=')
            val name = URLDecoder.decode(key, "UTF-8")
            val searchKey = name.lowercase() in setOf("q", "query", "search", "wd", "keyword")
            if (!searchKey && secret.matches(name)) "$key=REDACTED" else it
        }
        // Keep ordinary page paths and search parameters, exclude credentials and fragments.
        ("${uri.scheme}://${uri.host}" + (if (uri.port >= 0) ":${uri.port}" else "") +
            uri.rawPath.orEmpty() + (query?.let { "?$it" } ?: "")).take(4096)
    }.getOrDefault("")

    fun search(value: String): String = runCatching {
        URI(value).rawQuery.orEmpty().split('&').firstNotNullOfOrNull {
            if (it.substringBefore('=').lowercase() in setOf("q", "query", "search", "wd", "keyword"))
                URLDecoder.decode(it.substringAfter('=', ""), "UTF-8").take(256) else null
        }.orEmpty()
    }.getOrDefault("")
}
