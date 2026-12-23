package com.nouman.musedesk

import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.UaMode
import com.nouman.musedesk.model.UaPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UaPolicyTest {

    private val stockWebViewUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 " +
            "Chrome/134.0.0.0 Mobile Safari/537.36"

    @Test
    fun cleanMobileUaStripsWebViewMarkers() {
        val cleaned = UaPolicy.cleanMobileUa(stockWebViewUa)
        assertFalse(cleaned.contains("; wv"))
        assertFalse(cleaned.contains("Version/4.0"))
        assertTrue(cleaned.contains("Chrome/134.0.0.0 Mobile Safari/537.36"))
        assertTrue(cleaned.contains("Android 14"))
    }

    @Test
    fun cleanMobileUaFallback() {
        assertEquals(UaPolicy.FALLBACK_MOBILE_UA, UaPolicy.cleanMobileUa(null))
        assertEquals(UaPolicy.FALLBACK_MOBILE_UA, UaPolicy.cleanMobileUa("  "))
    }

    @Test
    fun googleAuthHostsDetected() {
        assertTrue(UaPolicy.isGoogleAuthUrl("https://accounts.google.com/signin"))
        assertTrue(UaPolicy.isGoogleAuthUrl("https://accounts.google.com/o/oauth2/auth?x=1"))
        assertTrue(UaPolicy.isGoogleAuthUrl("https://myaccount.google.com/"))
        assertTrue(UaPolicy.isGoogleAuthUrl("https://oauth2.googleapis.com/token"))
        assertFalse(UaPolicy.isGoogleAuthUrl("https://gemini.google.com/app"))
        assertFalse(UaPolicy.isGoogleAuthUrl("https://muse.ai"))
        assertFalse(UaPolicy.isGoogleAuthUrl("https://accounts.google.com.evil.example/"))
        assertFalse(UaPolicy.isGoogleAuthUrl(null))
        assertFalse(UaPolicy.isGoogleAuthUrl(""))
    }

    @Test
    fun resolveAutoMode() {
        // Normal page: cleaned mobile Chrome UA.
        assertEquals(
            UaPolicy.cleanMobileUa(stockWebViewUa),
            UaPolicy.resolve(UaMode.AUTO, "https://muse.ai", stockWebViewUa),
        )
        // Google sign-in: Firefox UA (muse-desk smart switching).
        assertEquals(
            UaPolicy.FIREFOX_UA,
            UaPolicy.resolve(UaMode.AUTO, "https://accounts.google.com/signin", stockWebViewUa),
        )
    }

    @Test
    fun resolveMobileModeNeverSwitches() {
        assertEquals(
            UaPolicy.cleanMobileUa(stockWebViewUa),
            UaPolicy.resolve(UaMode.MOBILE, "https://accounts.google.com/signin", stockWebViewUa),
        )
    }

    @Test
    fun resolveDesktopMode() {
        assertEquals(
            UaPolicy.DESKTOP_UA,
            UaPolicy.resolve(UaMode.DESKTOP, "https://claude.ai", stockWebViewUa),
        )
        assertEquals(
            UaPolicy.FIREFOX_UA,
            UaPolicy.resolve(UaMode.DESKTOP, "https://accounts.google.com/signin", stockWebViewUa),
        )
    }

    @Test
    fun mobileIsTheDefaultIdentity() {
        // New accounts (incl. the seeded Muse account and every preset,
        // which create plain Accounts) default to Mobile — Desktop is
        // explicit opt-in only (v0.2.0 blank-page root cause).
        assertEquals(UaMode.MOBILE, Account(name = "Muse 1", url = "https://muse.ai").uaMode)
        assertEquals(
            UaMode.MOBILE,
            Account(name = "Muse AI", url = "https://muse.ai", presetLabel = "Muse AI").uaMode,
        )
        // Unknown/missing stored values fall back to Mobile, never Desktop.
        assertEquals(UaMode.MOBILE, UaMode.fromName(null))
        assertEquals(UaMode.MOBILE, UaMode.fromName("nonsense"))
        assertEquals(UaMode.DESKTOP, UaMode.fromName("DESKTOP"))
    }

    @Test
    fun autoResolvesToMobileUaOnNormalPages() {
        // Existing Auto accounts must present the mobile UA (not Desktop)
        // everywhere except Google sign-in endpoints.
        val mobile = UaPolicy.cleanMobileUa(stockWebViewUa)
        assertEquals(mobile, UaPolicy.resolve(UaMode.AUTO, "https://muse.ai", stockWebViewUa))
        assertEquals(mobile, UaPolicy.resolve(UaMode.AUTO, "https://chatgpt.com", stockWebViewUa))
        assertEquals(mobile, UaPolicy.resolve(UaMode.MOBILE, "https://muse.ai", stockWebViewUa))
    }
}
