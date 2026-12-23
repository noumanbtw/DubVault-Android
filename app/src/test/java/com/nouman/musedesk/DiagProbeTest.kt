package com.nouman.musedesk

import com.nouman.musedesk.model.ConsoleLog
import com.nouman.musedesk.model.DiagProbe
import com.nouman.musedesk.model.JsonLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagProbeTest {

    @Test
    fun consoleLogCapsAtCapacityAndKeepsNewest() {
        val log = ConsoleLog(capacity = 3)
        repeat(5) { log.add("LOG", "msg$it", 0, null) }
        assertEquals(3, log.size)
        assertEquals(
            listOf("[LOG] msg2", "[LOG] msg3", "[LOG] msg4"),
            log.snapshot(),
        )
    }

    @Test
    fun consoleLogFormatsLevelAndSource() {
        val log = ConsoleLog()
        log.add("ERROR", " boom ", 42, "https://muse.ai/assets/app.js")
        log.add("WARNING", "careful", 0, null)
        assertEquals("[ERROR] boom (app.js:42)", log.snapshot()[0])
        assertEquals("[WARNING] careful", log.snapshot()[1])
        log.clear()
        assertEquals(0, log.size)
    }

    @Test
    fun probeParseDoubleEncodedJson() {
        // evaluateJavascript delivers a JS string as a JSON string literal.
        val inner = """{"title":"Muse","ready":"complete","textLen":0,""" +
            """"children":1,"htmlLen":5000,"w":360,"h":640,"dpr":2.5,"sw":true}"""
        val raw = JsonLite.stringify(inner)
        val probe = DiagProbe.parse(raw)
        assertEquals("Muse", probe?.get("title"))
        assertEquals("complete", probe?.get("ready"))
        assertEquals(true, probe?.get("sw"))
    }

    @Test
    fun probeParseRejectsNullAndGarbage() {
        assertNull(DiagProbe.parse(null))
        assertNull(DiagProbe.parse(""))
        assertNull(DiagProbe.parse("null"))
        assertNull(DiagProbe.parse("not json"))
        assertNull(DiagProbe.parse("\"also not json\""))
    }

    @Test
    fun probeFormatNamesTheBlankPage() {
        val probe = mapOf<String, Any?>(
            "title" to "", "ready" to "complete", "textLen" to 0,
            "children" to 0, "htmlLen" to 1234, "w" to 360, "h" to 640,
            "dpr" to 2, "sw" to false,
        )
        val text = DiagProbe.format(probe)
        assertTrue(text.contains("body text: 0 chars"))
        assertTrue(text.contains("viewport: 360×640 @2x"))
        assertTrue(text.contains("serviceWorker: no"))
    }

    @Test
    fun probeFormatHandlesNoReplyAndError() {
        assertTrue(DiagProbe.format(null).contains("no reply"))
        assertTrue(
            DiagProbe.format(mapOf("error" to "TypeError: x"))
                .contains("TypeError: x"),
        )
    }
}
