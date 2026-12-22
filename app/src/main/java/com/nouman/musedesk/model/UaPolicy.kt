package com.nouman.musedesk.model

/**
 * User-agent policy, ported from muse-desk's electron/userAgent.ts.
 *
 * Google refuses sign-in from embedded-browser user agents
 * ("This browser or app may not be secure"). MuseDesk's answer is to present
 * a Firefox UA specifically on Google sign-in endpoints and a Chrome UA
 * everywhere else. On Android the same trick applies, plus one extra step:
 * the stock WebView UA contains a "; wv" token that marks it as an embedded
 * WebView, so the mobile UA is the device's default UA with that token (and
 * the legacy "Version/4.0" token) stripped, making it indistinguishable from
 * mobile Chrome.
 */
object UaPolicy {

    /** Desktop Chrome UA (same string muse-desk ships). */
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    /** Desktop Firefox UA used on Google sign-in endpoints. */
    const val FIREFOX_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) " +
            "Gecko/20100101 Firefox/136.0"

    /** Fallback if the platform default UA is unavailable. */
    const val FALLBACK_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    /** Turns a stock WebView UA into a mobile-Chrome-looking UA. */
    fun cleanMobileUa(defaultUa: String?): String {
        val ua = defaultUa?.trim().orEmpty()
        if (ua.isEmpty()) return FALLBACK_MOBILE_UA
        return ua
            .replace("; wv", "")
            .replace(Regex("""Version/\d+(\.\d+)?\s+"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    /** True for Google sign-in endpoints (same host list as muse-desk). */
    fun isGoogleAuthUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val host = hostOf(rawUrl) ?: return Regex("""accounts\.google\.com""", RegexOption.IGNORE_CASE)
            .containsMatchIn(rawUrl)
        return host == "accounts.google.com" ||
            host.endsWith(".accounts.google.com") ||
            host == "accounts.youtube.com" ||
            host == "myaccount.google.com" ||
            host == "oauth2.googleapis.com"
    }

    /**
     * The UA an account in [mode] should present when loading [url].
     * [defaultUa] is WebSettings.getDefaultUserAgent(context).
     */
    fun resolve(mode: UaMode, url: String?, defaultUa: String?): String {
        if (mode != UaMode.MOBILE && isGoogleAuthUrl(url)) return FIREFOX_UA
        return when (mode) {
            UaMode.DESKTOP -> DESKTOP_UA
            UaMode.AUTO, UaMode.MOBILE -> cleanMobileUa(defaultUa)
        }
    }

    /** Whether pages should get a wide (desktop) viewport in this mode. */
    fun useWideViewport(mode: UaMode): Boolean = mode == UaMode.DESKTOP

    private fun hostOf(url: String): String? {
        val afterScheme = url.substringAfter("://", "")
        if (afterScheme.isEmpty()) return null
        val hostPort = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = hostPort.substringAfter('@').substringBefore(':').lowercase()
        return host.ifEmpty { null }
    }
}
