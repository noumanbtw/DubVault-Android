package com.nouman.dubvault.quick

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * The cross-process job state file (Phase 11).
 *
 * Quick Mode now runs in a separate `:dub` process (foreground
 * service). The two processes share NOTHING in memory — this JSON
 * file in filesDir is the single channel between them:
 *  - the :dub process is the ONLY writer (single-writer = no locks);
 *  - it rewrites the file on every stage change and heartbeat tick;
 *  - the UI process polls it, and can tell "still working" from
 *    "pipeline process died" via [StageHeartbeat.isDead];
 *  - writes are atomic (tmp file + rename) so a kill mid-write can
 *    never leave the UI reading half a JSON document.
 */
object DubState {

    private fun file(context: Context) = File(context.filesDir, "quick_state.json")

    fun write(
        context: Context,
        status: String,
        stage: String,
        progress: Int,
        pairCode: String = "",
        sourceName: String = "",
        resultUri: String = "",
        resultName: String = "",
        error: String = "",
        detail: String = "",
        engines: String? = null
    ) {
        try {
            val j = JSONObject()
            j.put("status", status) // running | done | failed | tested
            j.put("stage", stage)
            j.put("progress", progress)
            j.put("heartbeat", System.currentTimeMillis())
            j.put("pair", pairCode)
            j.put("source", sourceName)
            j.put("resultUri", resultUri)
            j.put("resultName", resultName)
            j.put("error", error)
            j.put("detail", detail)
            // Phase 13: the engine self-test summary ("Whisper ✓ ·
            // Translate ✓ · Voice ✓"). Most writes (heartbeat ticks,
            // stage changes) pass engines = null and must NOT erase
            // the last known summary, so it is carried over from the
            // previous state file; only the self-test writes it
            // explicitly as results land.
            val enginesValue = engines ?: read(context)?.optString("engines", "") ?: ""
            j.put("engines", enginesValue)
            val f = file(context)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(j.toString())
            if (!tmp.renameTo(f)) { // same-dir rename should not fail; fall back to a direct write
                f.writeText(j.toString())
                tmp.delete()
            }
        } catch (e: Exception) {
            // State reporting must never kill the pipeline itself.
        }
    }

    fun read(context: Context): JSONObject? = try {
        val f = file(context)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    fun clear(context: Context) {
        try { file(context).delete() } catch (e: Exception) {}
    }
}
