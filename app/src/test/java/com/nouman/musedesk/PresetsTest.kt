package com.nouman.musedesk

import com.nouman.musedesk.model.PresetCategory
import com.nouman.musedesk.model.URL_PRESETS
import com.nouman.musedesk.model.presetByLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetsTest {

    @Test
    fun presetListMatchesDesktop() {
        // muse-desk src/constants.ts ships 23 presets: 8 agent, 6 global, 9 china.
        assertEquals(23, URL_PRESETS.size)
        assertEquals(8, URL_PRESETS.count { it.category == PresetCategory.AGENT })
        assertEquals(6, URL_PRESETS.count { it.category == PresetCategory.GLOBAL })
        assertEquals(9, URL_PRESETS.count { it.category == PresetCategory.CHINA })
    }

    @Test
    fun everyPresetIsWellFormed() {
        val labels = HashSet<String>()
        for (preset in URL_PRESETS) {
            assertTrue(preset.label.isNotBlank())
            assertTrue("duplicate label ${preset.label}", labels.add(preset.label))
            assertTrue(preset.url.startsWith("https://"))
            assertTrue(preset.hint.isNotBlank())
            assertTrue(preset.colorHex.matches(Regex("#[0-9A-Fa-f]{6}")))
        }
    }

    @Test
    fun keyPresetsPresent() {
        assertEquals("https://muse.ai", presetByLabel("Muse AI")?.url)
        assertEquals("https://chatgpt.com", presetByLabel("ChatGPT")?.url)
        assertEquals("https://gemini.google.com", presetByLabel("Gemini")?.url)
        assertEquals("https://claude.ai", presetByLabel("Claude")?.url)
        assertEquals("https://chat.deepseek.com", presetByLabel("DeepSeek")?.url)
        assertNotNull(presetByLabel("NotebookLM"))
        assertNull(presetByLabel("No Such Service"))
        assertNull(presetByLabel(null))
    }
}
