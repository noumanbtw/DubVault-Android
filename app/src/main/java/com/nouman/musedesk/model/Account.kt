package com.nouman.musedesk.model

import java.util.UUID

/** How the account's WebView presents itself to sites. */
enum class UaMode {
    /** Mobile Chrome UA normally; Firefox UA on Google sign-in pages
     *  (muse-desk's "smart" switching — Google blocks embedded-browser UAs). */
    AUTO,

    /** Always the mobile Chrome UA, even on Google sign-in pages. */
    MOBILE,

    /** Desktop Chrome UA (desktop layout); Firefox UA on Google sign-in. */
    DESKTOP;

    companion object {
        fun fromName(name: String?): UaMode =
            values().firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * One account card. The account's actual login session (cookies, storage)
 * lives in its own AndroidX WebKit profile named [profileName] — this record
 * only holds display/routing metadata. MuseDesk never sees or stores
 * credentials; the owner signs in himself inside the account's WebView.
 */
data class Account(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    /** Label of the preset this was created from, or null for custom URLs. */
    val presetLabel: String? = null,
    val colorHex: String = DEFAULT_COLOR,
    val uaMode: UaMode = UaMode.AUTO,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = 0L,
) {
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
