package com.nouman.musedesk.model

/**
 * Diagnostics instrumentation for the blank-page hunt (v0.2.2).
 *
 * The owner's phone loads muse.ai to 100%, "painted: yes", no errors —
 * and shows blank beige. Settings audit found JS/DOM-storage/cookies all
 * ON, so the next screenshot must show what the PAGE itself is doing:
 * console messages (JS errors land there) and a live JS probe of the DOM.
 * Pure Kotlin so the ring buffer + probe parsing are JVM-testable.
 */

/** Bounded ring buffer of WebView console messages, oldest dropped first. */
class ConsoleLog(private val capacity: Int = 20) {

    private val entries = ArrayDeque<String>()

    @Synchronized
    fun add(level: String, message: String, line: Int, source: String?) {
        val where = source?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val suffix = when {
            where != null && line > 0 -> " ($where:$line)"
            line > 0 -> " (line $line)"
            else -> ""
        }
        entries.addLast("[$level] ${message.trim()}$suffix")
        while (entries.size > capacity) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()

    val size: Int
        @Synchronized get() = entries.size
}

object DiagProbe {

    /**
     * Live DOM probe. Returns a JSON string (evaluateJavascript hands it
     * back JSON-encoded once more — see [parse]). Every field is guarded so
     * the probe itself can never throw on a half-booted page.
     */
    const val SCRIPT: String =
        "(function(){try{return JSON.stringify({" +
            "title:document.title||''," +
            "ready:document.readyState||''," +
            "textLen:(document.body&&document.body.innerText)?document.body.innerText.length:-1," +
            "children:document.body?document.body.childElementCount:-1," +
            "htmlLen:document.documentElement?document.documentElement.innerHTML.length:-1," +
            "w:window.innerWidth||0,h:window.innerHeight||0," +
            "dpr:window.devicePixelRatio||0," +
            "sw:!!(navigator&&navigator.serviceWorker)," +
            "ua:navigator.userAgent||''" +
            "});}catch(e){return JSON.stringify({error:String(e)});}})()"

    /**
     * Parses an evaluateJavascript result. When the JS returns a string,
     * Android delivers it as a JSON-encoded string literal, so the payload
     * is decoded twice. Returns null for "null"/blank/garbage.
     */
    fun parse(raw: String?): Map<String, Any?>? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        val once = runCatching { JsonLite.parse(trimmed) }.getOrNull() ?: return null
        val inner = when (once) {
            is String -> runCatching { JsonLite.parse(once) }.getOrNull()
            else -> once
        }
        @Suppress("UNCHECKED_CAST")
        return inner as? Map<String, Any?>
    }

    /** Human-readable probe block for the Diagnostics dialog. */
    fun format(probe: Map<String, Any?>?): String {
        if (probe == null) return "Page probe: no reply (JS not answering)"
        probe["error"]?.let { return "Page probe error: $it" }
        fun num(key: String): String {
            val v = probe[key] ?: return "?"
            return if (v is Number && v.toDouble() == v.toLong().toDouble()) {
                v.toLong().toString()
            } else {
                v.toString()
            }
        }
        return buildString {
            append("Page probe:\n")
            append("· title: \"${probe["title"] ?: ""}\"\n")
            append("· readyState: ${probe["ready"] ?: "?"} · body text: ${num("textLen")} chars" +
                " · body children: ${num("children")} · html: ${num("htmlLen")} chars\n")
            append("· viewport: ${num("w")}×${num("h")} @${num("dpr")}x" +
                " · serviceWorker: ${if (probe["sw"] == true) "yes" else "no"}")
        }
    }
}
