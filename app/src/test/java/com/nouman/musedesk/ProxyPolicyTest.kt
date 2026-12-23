package com.nouman.musedesk

import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.AccountStore
import com.nouman.musedesk.model.ProxyPolicy
import com.nouman.musedesk.model.ProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyPolicyTest {

    private fun account(
        enabled: Boolean = true,
        type: ProxyType = ProxyType.HTTP,
        host: String = "203.0.113.10",
        port: Int = 8080,
        user: String = "",
        pass: String = "",
    ) = Account(
        name = "Muse 1", url = "https://muse.ai",
        proxyEnabled = enabled, proxyType = type,
        proxyHost = host, proxyPort = port,
        proxyUsername = user, proxyPassword = pass,
    )

    @Test
    fun hostValidation() {
        assertTrue(ProxyPolicy.isValidHost("203.0.113.10"))
        assertTrue(ProxyPolicy.isValidHost("proxy.example.com"))
        assertTrue(ProxyPolicy.isValidHost("[2001:db8::1]"))
        assertFalse(ProxyPolicy.isValidHost(""))
        assertFalse(ProxyPolicy.isValidHost("has space.com"))
        assertFalse(ProxyPolicy.isValidHost("host:8080"))
        assertFalse(ProxyPolicy.isValidHost("user@host.com"))
        assertFalse(ProxyPolicy.isValidHost(".example.com"))
        assertFalse(ProxyPolicy.isValidHost("example..com"))
    }

    @Test
    fun portParsing() {
        assertEquals(8080, ProxyPolicy.parsePort("8080"))
        assertEquals(1, ProxyPolicy.parsePort(" 1 "))
        assertNull(ProxyPolicy.parsePort("0"))
        assertNull(ProxyPolicy.parsePort("65536"))
        assertNull(ProxyPolicy.parsePort("abc"))
        assertNull(ProxyPolicy.parsePort(""))
    }

    @Test
    fun hostPortPasteParsing() {
        assertEquals("203.0.113.10" to 8080, ProxyPolicy.parseHostPort("203.0.113.10:8080"))
        assertEquals(
            "proxy.example.com" to 3128,
            ProxyPolicy.parseHostPort("http://user:pass@proxy.example.com:3128/"),
        )
        assertEquals("[2001:db8::1]" to 1080, ProxyPolicy.parseHostPort("[2001:db8::1]:1080"))
        assertNull(ProxyPolicy.parseHostPort("justahost"))
        assertNull(ProxyPolicy.parseHostPort("host:notaport"))
        assertNull(ProxyPolicy.parseHostPort(""))
    }

    @Test
    fun ruleBuilding() {
        assertEquals("http://203.0.113.10:8080", ProxyPolicy.ruleFor(account()))
        assertEquals(
            "socks5://proxy.example.com:1080",
            ProxyPolicy.ruleFor(account(type = ProxyType.SOCKS5, host = "proxy.example.com", port = 1080)),
        )
        assertNull(ProxyPolicy.ruleFor(account(enabled = false)))
        assertNull(ProxyPolicy.ruleFor(account(host = "")))
        assertNull(ProxyPolicy.ruleFor(account(port = 0)))
    }

    @Test
    fun applyDecision() {
        // Home screen / no active account → direct.
        assertEquals(ProxyPolicy.Decision.Direct, ProxyPolicy.decisionFor(null))
        // Direct account → clear override.
        assertEquals(
            ProxyPolicy.Decision.Direct,
            ProxyPolicy.decisionFor(account(enabled = false)),
        )
        // Incomplete proxy → direct, never a broken override.
        assertEquals(
            ProxyPolicy.Decision.Direct,
            ProxyPolicy.decisionFor(account(host = "bad host")),
        )
        val via = ProxyPolicy.decisionFor(account())
        assertTrue(via is ProxyPolicy.Decision.Via)
        assertEquals("http://203.0.113.10:8080", (via as ProxyPolicy.Decision.Via).rule)
    }

    @Test
    fun describeNeverLeaksPassword() {
        val text = ProxyPolicy.describe(account(user = "alice", pass = "s3cret"))
        assertTrue(text.contains("alice"))
        assertFalse(text.contains("s3cret"))
        assertEquals("Off (direct)", ProxyPolicy.describe(account(enabled = false)))
    }

    @Test
    fun proxyFieldsRoundTripAndOldRecordsDefaultOff() {
        val withProxy = account(
            type = ProxyType.SOCKS5, host = "proxy.example.com",
            port = 1080, user = "alice", pass = "s3cret",
        )
        val decoded = AccountStore.decode(AccountStore.encode(listOf(withProxy)))
        assertEquals(listOf(withProxy), decoded)

        // v0.1.0 record without proxy fields decodes with proxy off.
        val old = """{"version":1,"accounts":[
            {"id":"x","name":"Muse 1","url":"https://muse.ai"}
        ]}"""
        val oldDecoded = AccountStore.decode(old)
        assertEquals(1, oldDecoded.size)
        assertFalse(oldDecoded[0].proxyEnabled)
        assertEquals("", oldDecoded[0].proxyHost)
        assertEquals(0, oldDecoded[0].proxyPort)
    }

    @Test
    fun editRenameKeepsProfileAndProxy() {
        val original = account(user = "alice", pass = "s3cret")
        val renamed = original.copy(name = "Renamed Muse")
        assertEquals(original.profileName, renamed.profileName)
        assertEquals("alice", renamed.proxyUsername)
        val decoded = AccountStore.decode(AccountStore.encode(listOf(renamed)))
        assertEquals("Renamed Muse", decoded[0].name)
    }
}
