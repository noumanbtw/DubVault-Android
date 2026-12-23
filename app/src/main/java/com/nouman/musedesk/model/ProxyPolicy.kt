package com.nouman.musedesk.model

/**
 * Per-account proxy rules (pure logic, unit-tested).
 *
 * Android's WebView proxy override (androidx.webkit.ProxyController) is
 * APP-WIDE, not per-profile — there is no platform API for a different proxy
 * per WebView profile. MuseDesk therefore applies the ACTIVE account's proxy
 * whenever an account becomes foreground (single view, split view, or a
 * broadcast target), and clears the override for accounts without a proxy.
 * The UI states this honestly: "proxy applies while this account is active".
 *
 * ProxyConfig rules are Chromium proxy rules: "[scheme://]host[:port]".
 * HTTP proxies are universally supported; SOCKS5 rules are accepted by
 * Chromium's parser on current WebView providers, but support is ultimately
 * the provider's — the in-app "Test proxy" button verifies on the device.
 */
object ProxyPolicy {

    /** What the app-wide proxy override should be right now. */
    sealed class Decision {
        /** No override — direct connection. */
        object Direct : Decision()

        /** Route through this proxy rule, e.g. "http://1.2.3.4:8080". */
        data class Via(val rule: String, val accountId: String) : Decision()
    }

    fun isValidHost(host: String): Boolean {
        val h = host.trim()
        if (h.isEmpty() || h.length > 253) return false
        // Bracketed IPv6 literal, e.g. [2001:db8::1].
        if (h.startsWith("[") && h.endsWith("]")) {
            val inner = h.substring(1, h.length - 1)
            return inner.isNotEmpty() && inner.contains(':') &&
                inner.all { it.isLetterOrDigit() || it == ':' || it == '.' }
        }
        if (h.any { it.isWhitespace() || it == '/' || it == '@' || it == ':' }) return false
        return h.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' } &&
            !h.startsWith(".") && !h.endsWith(".") && !h.contains("..")
    }

    fun isValidPort(port: Int): Boolean = port in 1..65535

    /** Parses a typed port; null when not a usable port number. */
    fun parsePort(raw: String): Int? {
        val p = raw.trim().toIntOrNull() ?: return null
        return if (isValidPort(p)) p else null
    }

    /**
     * Splits a pasted "host:port" (optionally "scheme://host:port") into
     * host/port, or returns null when it doesn't parse. Lets the owner paste
     * a proxy line straight into the host field.
     */
    fun parseHostPort(raw: String): Pair<String, Int>? {
        var t = raw.trim()
        if (t.isEmpty()) return null
        val schemeEnd = t.indexOf("://")
        if (schemeEnd >= 0) t = t.substring(schemeEnd + 3)
        t = t.substringBefore('/')
        // Strip any user:pass@ prefix.
        val at = t.lastIndexOf('@')
        if (at >= 0) t = t.substring(at + 1)
        if (t.startsWith("[")) {
            val close = t.indexOf(']')
            if (close < 0) return null
            val host = t.substring(0, close + 1)
            val rest = t.substring(close + 1)
            if (!rest.startsWith(":")) return null
            val port = parsePort(rest.substring(1)) ?: return null
            return if (isValidHost(host)) host to port else null
        }
        val colon = t.lastIndexOf(':')
        if (colon <= 0) return null
        val host = t.substring(0, colon)
        val port = parsePort(t.substring(colon + 1)) ?: return null
        return if (isValidHost(host)) host to port else null
    }

    /** Chromium proxy rule for this account, or null when no usable proxy. */
    fun ruleFor(account: Account): String? {
        if (!account.hasUsableProxy) return null
        val scheme = when (account.proxyType) {
            ProxyType.HTTP -> "http"
            ProxyType.SOCKS5 -> "socks5"
        }
        return "$scheme://${account.proxyHost.trim()}:${account.proxyPort}"
    }

    /**
     * The override decision for the account that just became active.
     * A null account (home screen) means direct — no account is browsing.
     */
    fun decisionFor(active: Account?): Decision {
        val rule = active?.let { ruleFor(it) } ?: return Decision.Direct
        return Decision.Via(rule, active.id)
    }

    /** Human summary for UI/diagnostics; never includes the password. */
    fun describe(account: Account): String = when {
        !account.proxyEnabled -> "Off (direct)"
        !account.hasUsableProxy -> "On but incomplete — check host/port"
        else -> {
            val auth = if (account.proxyUsername.isNotBlank()) " · auth as ${account.proxyUsername}" else ""
            "${account.proxyType.name} ${account.proxyHost.trim()}:${account.proxyPort}$auth"
        }
    }
}
