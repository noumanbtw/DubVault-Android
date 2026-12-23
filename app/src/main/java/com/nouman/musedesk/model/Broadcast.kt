package com.nouman.musedesk.model

/**
 * Prompt Broadcast + split-view selection logic (pure, unit-tested).
 *
 * There is no multi-account group voice/video call to embed — Muse (and the
 * other presets) offer no such API. The real equivalents, matching desktop
 * muse-desk, are: broadcast one instruction into 2–5 accounts at once, and
 * split view with two accounts side by side. Broadcast works by DOM
 * injection into each account's composer — best-effort by nature, and the UI
 * reports per-account success/failure honestly.
 */
object Broadcast {

    const val MIN_TARGETS = 2
    const val MAX_TARGETS = 5

    /** Why a selection can't broadcast yet, or null when it's valid. */
    fun selectionProblem(selectedIds: Collection<String>, message: String): String? = when {
        selectedIds.size < MIN_TARGETS ->
            "Pick at least $MIN_TARGETS accounts to broadcast to"
        selectedIds.size > MAX_TARGETS ->
            "Broadcast reaches at most $MAX_TARGETS accounts at a time"
        message.isBlank() -> "Write the instruction first"
        else -> null
    }

    fun isValidSelection(selectedIds: Collection<String>, message: String): Boolean =
        selectionProblem(selectedIds, message) == null

    /** Toggle helper that refuses to grow past [MAX_TARGETS]. */
    fun toggle(selected: Set<String>, id: String): Set<String> = when {
        id in selected -> selected - id
        selected.size >= MAX_TARGETS -> selected
        else -> selected + id
    }

    /** Escapes text for embedding in a double-quoted JS string literal. */
    fun jsString(text: String): String = buildString {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '<' -> append("\\u003c")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private const val VISIBLE_FN = """
            function visible(el) {
              if (!el) return false;
              var r = el.getBoundingClientRect();
              var s = window.getComputedStyle(el);
              return r.width > 40 && r.height > 12 &&
                s.visibility !== 'hidden' && s.display !== 'none';
            }
    """

    private const val FIND_COMPOSER = """
            var candidates = [];
            var sels = [
              'div[contenteditable="true"][role="textbox"]',
              'div[contenteditable="true"]',
              'textarea[placeholder]',
              'textarea',
              '[role="textbox"]'
            ];
            for (var i = 0; i < sels.length; i++) {
              var found = document.querySelectorAll(sels[i]);
              for (var j = 0; j < found.length; j++) {
                if (visible(found[j])) candidates.push(found[j]);
              }
              if (candidates.length) break;
            }
            if (!candidates.length) return 'no-composer';
            // The composer is normally the lowest large input on the page.
            candidates.sort(function(a, b) {
              return b.getBoundingClientRect().bottom - a.getBoundingClientRect().bottom;
            });
            var el = candidates[0];
    """

    /**
     * Step 1: find the chat composer and insert [message].
     * Returns "filled", "no-composer", or "error:…". Muse's composer is
     * matched first; a generic textarea/contenteditable fallback covers the
     * other presets. (Two steps because evaluateJavascript cannot await a
     * JS Promise — the app waits a beat between insert and send so web
     * frameworks can enable their send button.)
     */
    fun insertScript(message: String): String {
        val msg = jsString(message)
        return """
        (function() {
          try {
            var msg = $msg;
            $VISIBLE_FN
            $FIND_COMPOSER
            el.focus();
            if (el.isContentEditable) {
              document.execCommand('selectAll', false, null);
              var ok = document.execCommand('insertText', false, msg);
              if (!ok) { el.textContent = msg; }
              el.dispatchEvent(new InputEvent('input', {bubbles: true, data: msg}));
            } else {
              var proto = window.HTMLTextAreaElement.prototype;
              var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
              setter.call(el, msg);
              el.dispatchEvent(new Event('input', {bubbles: true}));
              el.dispatchEvent(new Event('change', {bubbles: true}));
            }
            return 'filled';
          } catch (e) {
            return 'error:' + (e && e.message ? e.message : 'unknown');
          }
        })();
        """.trimIndent()
    }

    /**
     * Step 2: submit. Returns "sent" when a send control was clicked, or
     * "filled" when only an Enter keypress could be dispatched (the owner
     * may need to tap Send in that account).
     */
    fun sendScript(): String = """
        (function() {
          try {
            $VISIBLE_FN
            var btn = null;
            var btnSels = [
              'button[aria-label*="Send" i]',
              'button[aria-label*="send message" i]',
              'button[type="submit"]',
              'button[data-testid*="send" i]'
            ];
            for (var i = 0; i < btnSels.length && !btn; i++) {
              var bs = document.querySelectorAll(btnSels[i]);
              for (var j = 0; j < bs.length; j++) {
                if (visible(bs[j]) && !bs[j].disabled) { btn = bs[j]; break; }
              }
            }
            if (btn) { btn.click(); return 'sent'; }
            $FIND_COMPOSER
            el.focus();
            el.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
            }));
            return 'filled';
          } catch (e) {
            return 'error:' + (e && e.message ? e.message : 'unknown');
          }
        })();
    """.trimIndent()

    /** Maps the raw evaluateJavascript result to an honest per-account line. */
    fun describeResult(raw: String?): String {
        val token = raw?.trim()?.trim('"')?.trim().orEmpty()
        return when {
            token == "sent" -> "Sent ✓"
            token == "filled" -> "Typed in — tap Send in that account"
            token == "no-composer" -> "No message box found (sign in / open a chat first)"
            token.startsWith("error:") -> "Failed: ${token.removePrefix("error:")}"
            token.isEmpty() || token == "null" -> "No response from page"
            else -> "Page replied: $token"
        }
    }

    fun isSuccess(raw: String?): Boolean =
        raw?.trim()?.trim('"') == "sent"
}
