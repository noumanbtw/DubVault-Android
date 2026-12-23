package com.nouman.musedesk.model

import java.util.UUID

/** How the account's WebView presents itself to sites. */
enum class UaMode {
    /** Always the mobile Chrome UA, even on Google sign-in pages.
     *  This is the DEFAULT for every account: MuseDesk Android is a phone
     *  app, and desktop layouts render blank/tiny at phone width
     *  (owner's v0.2.0 Diagnostics: desktop UA, page painted, screen blank). */
    MOBILE,

    /** Mobile Chrome UA normally; Firefox UA on Google sign-in pages
     *  (muse-desk's "smart" switching — Google blocks embedded-browser UAs). */
    AUTO,

    /** Desktop Chrome UA (desktop layout); Firefox UA on Google sign-in.
     *  Explicit opt-in only — never a default. */
    DESKTOP;

    companion object {
        fun fromName(name: String?): UaMode =
            values().firstOrNull { it.name == name } ?: MOBILE
    }
}

/** Proxy protocol for an account's optional proxy (see ProxyPolicy). */
enum class ProxyType {
    HTTP,
    SOCKS5;

    companion object {
        fun fromName(name: String?): ProxyType =
            values().firstOrNull { it.name == name } ?: HTTP
    }
}

/**
 * One account card. The account's actual login session (cookies, storage)
 * lives in its own AndroidX WebKit profile named [profileName] — this record
 * only holds display/routing metadata. MuseDesk never sees or stores site
 * credentials; the owner signs in himself inside the account's WebView.
 * (Proxy credentials, if the owner sets them, live only in this app-private
 * record and are used solely to answer that proxy's auth challenge.)
 */
data class Account(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    /** Label of the preset this was created from, or null for custom URLs. */
    val presetLabel: String? = null,
    val colorHex: String = DEFAULT_COLOR,
    val uaMode: UaMode = UaMode.MOBILE,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = 0L,
    // Optional per-account proxy. Android applies proxy settings app-wide,
    // so MuseDesk applies the ACTIVE account's proxy while it is in use
    // (see ProxyPolicy / WebEngine.applyProxyFor).
    val proxyEnabled: Boolean = false,
    val proxyType: ProxyType = ProxyType.HTTP,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
) {
    /** True when the proxy fields form a usable proxy (see ProxyPolicy). */
    val hasUsableProxy: Boolean
        get() = proxyEnabled && ProxyPolicy.isValidHost(proxyHost) &&
            ProxyPolicy.isValidPort(proxyPort)
    /** Stable WebView profile name for this account (survives renames). */
    val profileName: String get() = "musedesk_" + id.replace("-", "")

    /** Host shown under the account name, e.g. "muse.ai". */
    val hostLabel: String
        get() = url
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .substringBefore('/')
            .ifBlank { url }

    /** Avatar initial: first letter/digit of the name, upper-cased. */
    val initial: String
        get() = name.trim().firstOrNull { it.isLetterOrDigit() }
            ?.uppercaseChar()?.toString() ?: "?"

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "name" to name,
        "url" to url,
        "presetLabel" to presetLabel,
        "colorHex" to colorHex,
        "uaMode" to uaMode.name,
        "createdAt" to createdAt,
        "lastOpenedAt" to lastOpenedAt,
        "proxyEnabled" to proxyEnabled,
        "proxyType" to proxyType.name,
        "proxyHost" to proxyHost,
        "proxyPort" to proxyPort,
        "proxyUsername" to proxyUsername,
        "proxyPassword" to proxyPassword,
    )

    companion object {
        const val DEFAULT_COLOR = "#2F5D46"

        fun fromJson(map: Map<*, *>): Account? {
            val id = map["id"] as? String ?: return null
            val name = map["name"] as? String ?: return null
            val url = map["url"] as? String ?: return null
            return Account(
                id = id,
                name = name,
                url = url,
                presetLabel = map["presetLabel"] as? String,
                colorHex = (map["colorHex"] as? String) ?: DEFAULT_COLOR,
                uaMode = UaMode.fromName(map["uaMode"] as? String),
                createdAt = (map["createdAt"] as? Number)?.toLong() ?: 0L,
                lastOpenedAt = (map["lastOpenedAt"] as? Number)?.toLong() ?: 0L,
                // Proxy fields default off/empty for v0.1.0 records.
                proxyEnabled = map["proxyEnabled"] as? Boolean ?: false,
                proxyType = ProxyType.fromName(map["proxyType"] as? String),
                proxyHost = (map["proxyHost"] as? String) ?: "",
                proxyPort = (map["proxyPort"] as? Number)?.toInt() ?: 0,
                proxyUsername = (map["proxyUsername"] as? String) ?: "",
                proxyPassword = (map["proxyPassword"] as? String) ?: "",
            )
        }
    }
}

/** Accent colours offered in the add/edit screen (Warm Folio editorial swatches). */
val ACCOUNT_COLORS: List<String> = listOf(
    "#2F5D46", // sage / forest
    "#537165", // moss
    "#3A4FA0", // iris
    "#27407E", // navy
    "#C8641E", // ochre
    "#DC7C29", // amber
    "#A8424A", // clay red
    "#6B4E71", // plum
    "#4C7C90", // slate blue
    "#5B656E", // warm grey
)

/** Normalises user-typed URLs: trims, adds https:// when no scheme is given. */
fun normalizeUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return t
    return if (t.contains("://")) t else "https://$t"
}

fun isPlausibleUrl(raw: String): Boolean {
    val u = normalizeUrl(raw)
    val host = u.substringAfter("://", "").substringBefore('/').substringBefore('?')
    return host.isNotEmpty() && (host.contains('.') || host == "localhost" ||
        host.substringBefore(':').matches(Regex("""\d+\.\d+\.\d+\.\d+""")))
}
