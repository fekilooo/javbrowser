package com.example.javbrowser

import java.net.URI
import java.util.Locale

/** Closed identifiers only. Hostnames, paths and user-provided text never leave this classifier. */
enum class TelemetrySite {
    HOME, LOCAL, MISSAV, JABLE, JAVDB, JAVHD, JAVRATE, JAVDAY, SUPJAV,
    PIGAV, AVTODAY, AVJOY, AVPLE, STRIPCHAT, ROU, OTHER;

    val key: String get() = name.lowercase(Locale.ROOT)

    companion object {
        private val roots = mapOf(
            "javbrowser.app" to HOME, "missav.ai" to MISSAV, "missav.ws" to MISSAV,
            "missav.com" to MISSAV, "jable.tv" to JABLE, "javdb.com" to JAVDB,
            "javhdporn.net" to JAVHD, "javrate.com" to JAVRATE, "javday.app" to JAVDAY,
            "supjav.com" to SUPJAV, "pigav.com" to PIGAV, "avtoday.io" to AVTODAY,
            "avjoy.me" to AVJOY, "avple.tv" to AVPLE, "stripchat.com" to STRIPCHAT,
            "rou.video" to ROU
        )
        fun fromUrl(url: String?): TelemetrySite = runCatching {
            if (url == null || url.length > 16384) return OTHER
            val uri = URI(url)
            if (uri.scheme in listOf("content", "file")) return LOCAL
            if (uri.scheme != "https" && uri.scheme != "http") return OTHER
            val host = uri.host?.lowercase(Locale.ROOT) ?: return OTHER
            roots.entries.firstOrNull { host == it.key || host.endsWith("." + it.key) }?.value
                ?: if (Regex("rouvb[0-9]+\\.xyz").matches(host)) ROU else OTHER
        }.getOrDefault(OTHER)
    }
}
