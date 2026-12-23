package com.nouman.musedesk

import com.nouman.musedesk.model.Broadcast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastTest {

    @Test
    fun selectionRules() {
        assertNotNull(Broadcast.selectionProblem(emptyList(), "hi"))
        assertNotNull(Broadcast.selectionProblem(listOf("a"), "hi"))
        assertNull(Broadcast.selectionProblem(listOf("a", "b"), "hi"))
        assertNull(Broadcast.selectionProblem(listOf("a", "b", "c", "d", "e"), "hi"))
        assertNotNull(Broadcast.selectionProblem(listOf("a", "b", "c", "d", "e", "f"), "hi"))
        assertNotNull(Broadcast.selectionProblem(listOf("a", "b"), "   "))
        assertTrue(Broadcast.isValidSelection(listOf("a", "b", "c"), "do it"))
        assertFalse(Broadcast.isValidSelection(listOf("a"), "do it"))
    }

    @Test
    fun toggleCapsAtFive() {
        var selected = emptySet<String>()
        for (id in listOf("a", "b", "c", "d", "e")) selected = Broadcast.toggle(selected, id)
        assertEquals(5, selected.size)
        // Sixth add refused; toggling an existing one removes it.
        assertEquals(5, Broadcast.toggle(selected, "f").size)
        assertEquals(4, Broadcast.toggle(selected, "c").size)
    }

    @Test
    fun jsStringEscaping() {
        assertEquals("\"plain\"", Broadcast.jsString("plain"))
        assertEquals("\"say \\\"hi\\\"\"", Broadcast.jsString("say \"hi\""))
        assertEquals("\"a\\\\b\"", Broadcast.jsString("a\\b"))
        assertEquals("\"line1\\nline2\"", Broadcast.jsString("line1\nline2"))
        // No raw </script> or < can break out.
        assertFalse(Broadcast.jsString("</script>").contains("<"))
    }

    @Test
    fun scriptsContainMessageAndSelectors() {
        val insert = Broadcast.insertScript("Hello \"group\"")
        assertTrue(insert.contains("Hello \\\"group\\\""))
        assertTrue(insert.contains("contenteditable"))
        assertTrue(insert.contains("no-composer"))
        val send = Broadcast.sendScript()
        assertTrue(send.contains("Send"))
        assertTrue(send.contains("'sent'"))
    }

    @Test
    fun resultDescriptionsAreHonest() {
        assertEquals("Sent ✓", Broadcast.describeResult("\"sent\""))
        assertTrue(Broadcast.describeResult("\"filled\"").contains("tap Send"))
        assertTrue(Broadcast.describeResult("\"no-composer\"").contains("No message box"))
        assertTrue(Broadcast.describeResult("\"error:boom\"").contains("boom"))
        assertTrue(Broadcast.describeResult("null").contains("No response"))
        assertTrue(Broadcast.describeResult(null).contains("No response"))
        assertTrue(Broadcast.isSuccess("\"sent\""))
        assertFalse(Broadcast.isSuccess("\"filled\""))
    }
}
