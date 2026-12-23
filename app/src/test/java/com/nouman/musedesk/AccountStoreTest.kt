package com.nouman.musedesk

import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.AccountStore
import com.nouman.musedesk.model.JsonLite
import com.nouman.musedesk.model.UaMode
import com.nouman.musedesk.model.isPlausibleUrl
import com.nouman.musedesk.model.normalizeUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AccountStoreTest {

    private fun sample() = listOf(
        Account(
            id = "11111111-2222-3333-4444-555555555555",
            name = "Muse 1",
            url = "https://muse.ai",
            presetLabel = "Muse AI",
            colorHex = "#2F5D46",
            uaMode = UaMode.AUTO,
            createdAt = 1_700_000_000_000,
            lastOpenedAt = 1_700_000_100_000,
        ),
        Account(
            id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            name = "Work \"ChatGPT\" \\ test\nline",
            url = "https://chatgpt.com",
            presetLabel = null,
            colorHex = "#A8424A",
            uaMode = UaMode.DESKTOP,
            createdAt = 1_700_000_200_000,
            lastOpenedAt = 0,
        ),
    )

    @Test
    fun encodeDecodeRoundTrip() {
        val accounts = sample()
        val decoded = AccountStore.decode(AccountStore.encode(accounts))
        assertEquals(accounts, decoded)
    }

    @Test
    fun fileRoundTrip() {
        val dir = Files.createTempDirectory("musedesk-test").toFile()
        try {
            val store = AccountStore(File(dir, "accounts.json"))
            assertEquals(emptyList<Account>(), store.load())
            store.save(sample())
            assertEquals(sample(), store.load())
            // Overwrite with fewer accounts.
            store.save(sample().take(1))
            assertEquals(sample().take(1), store.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun decodeIsTolerant() {
        assertEquals(emptyList<Account>(), AccountStore.decode(""))
        assertEquals(emptyList<Account>(), AccountStore.decode("not json"))
        assertEquals(emptyList<Account>(), AccountStore.decode("{}"))
        // One good entry, one broken entry: good survives.
        val text = """{"version":1,"accounts":[
            {"id":"x","name":"Ok","url":"https://muse.ai"},
            {"name":"Missing id and url"},
            42
        ]}"""
        val decoded = AccountStore.decode(text)
        assertEquals(1, decoded.size)
        assertEquals("Ok", decoded[0].name)
        // Missing uaMode defaults to Mobile (v0.2.1), never Desktop.
        assertEquals(UaMode.MOBILE, decoded[0].uaMode)
    }

    @Test
    fun identityMigrationPromptAndReset() {
        val accounts = sample() // one AUTO, one DESKTOP
        // Pre-v2 store holding a Desktop account -> prompt once.
        assertTrue(AccountStore.needsIdentityPrompt(1, accounts))
        // Already-migrated store -> never re-ask.
        assertFalse(AccountStore.needsIdentityPrompt(2, accounts))
        assertFalse(AccountStore.needsIdentityPrompt(AccountStore.SCHEMA_VERSION, accounts))
        // No Desktop accounts -> nothing to prompt about.
        assertFalse(AccountStore.needsIdentityPrompt(1, accounts.take(1)))
        assertFalse(AccountStore.needsIdentityPrompt(1, emptyList()))

        // Reset touches DESKTOP only; AUTO/MOBILE and identity fields stay.
        val reset = AccountStore.resetDesktopToMobile(accounts)
        assertEquals(UaMode.AUTO, reset[0].uaMode)
        assertEquals(UaMode.MOBILE, reset[1].uaMode)
        assertEquals(accounts[1].id, reset[1].id)
        assertEquals(accounts[1].profileName, reset[1].profileName)

        // Schema version reading: explicit, missing, garbage.
        assertEquals(1, AccountStore.schemaVersionOf("""{"version":1,"accounts":[]}"""))
        assertEquals(2, AccountStore.schemaVersionOf(AccountStore.encode(accounts)))
        assertEquals(1, AccountStore.schemaVersionOf("{}"))
        assertEquals(1, AccountStore.schemaVersionOf("not json"))
    }

    @Test
    fun profileNameIsStableAndSanitised() {
        val a = sample()[0]
        assertEquals("musedesk_11111111222233334444555555555555", a.profileName)
        // Renaming must not change the profile (session survives edits).
        assertEquals(a.profileName, a.copy(name = "Renamed").profileName)
    }

    @Test
    fun hostAndInitialLabels() {
        assertEquals("muse.ai", sample()[0].hostLabel)
        assertEquals(
            "chatgpt.com",
            Account(name = "x", url = "https://www.chatgpt.com/c/123").hostLabel,
        )
        assertEquals("M", sample()[0].initial)
        assertEquals("2", Account(name = " 2nd Muse", url = "https://muse.ai").initial)
        assertEquals("?", Account(name = "!!!", url = "https://muse.ai").initial)
    }

    @Test
    fun urlNormalisation() {
        assertEquals("https://muse.ai", normalizeUrl("muse.ai"))
        assertEquals("https://muse.ai", normalizeUrl("  https://muse.ai "))
        assertEquals("http://localhost:3000", normalizeUrl("http://localhost:3000"))
        assertTrue(isPlausibleUrl("muse.ai"))
        assertTrue(isPlausibleUrl("https://chat.deepseek.com"))
        assertTrue(isPlausibleUrl("http://192.168.1.5:8080"))
        assertFalse(isPlausibleUrl(""))
        assertFalse(isPlausibleUrl("justaword"))
    }

    @Test
    fun jsonLiteRoundTrip() {
        val value = linkedMapOf<String, Any?>(
            "s" to "héllo \"world\" \\ / \n \t €",
            "n" to 42L,
            "d" to 3.5,
            "b" to true,
            "z" to null,
            "list" to listOf(1L, "two", false, null),
            "obj" to linkedMapOf("k" to "v"),
        )
        assertEquals(value, JsonLite.parse(JsonLite.stringify(value)))
        assertEquals(42L, JsonLite.parse("42"))
        assertEquals(-7L, JsonLite.parse(" -7 "))
        assertEquals("A", JsonLite.parse("\"\\u0041\""))
    }
}
