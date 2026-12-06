package com.nouman.dubvault

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.nouman.dubvault.quick.DubState
import com.nouman.dubvault.quick.EngineTest
import com.nouman.dubvault.quick.QuickDub
import com.nouman.dubvault.quick.QuickDubService
import com.nouman.dubvault.quick.QuickModels
import com.nouman.dubvault.quick.StageHeartbeat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * DubVault for Android — two ways to dub, both fully local:
 *
 *  1. **Forge Link (Same-Voice):** the phone uploads the picked video to
 *     the DubVault engine on the owner's PC (same Wi-Fi), the PC does
 *     the full dub (XTTS same-voice clone incl. INTO English, music/SFX
 *     preserved), and the phone downloads the finished MP4 into
 *     Downloads/DubVault.
 *  2. **Quick Mode (on-device):** the whole dub happens on the phone —
 *     Whisper ASR + Opus-MT translation + Piper voice via sherpa-onnx /
 *     ONNX Runtime. Proven pairs: en→es, en→hi, hi→en, es→en. The voice
 *     is the target language's own phone voice, NOT the speaker's; the
 *     UI says so, plainly, before you start.
 *
 * Phase 10: crash-hardened Quick Mode (streaming, stage breadcrumbs,
 * in-app error screen), real brand logo + fonts + 3D-style design,
 * English as a target with a source picker, completion notifications,
 * a persisted History of dubs, and close-proof jobs (Forge Link
 * reattaches to the PC job; Quick Mode offers Resume after an
 * interruption — a finished dub is never silently lost).
 *
 * No cloud, no API keys, no analytics. Designed & Developed by M Nouman.
 */
class MainActivity : Activity() {

    // ---------------- design tokens (single source of truth) ----------------
    private object T {
        val bg = Color.parseColor("#0B0E13")
        val bgDeep = Color.parseColor("#07090D")
        val surface = Color.parseColor("#14181F")
        val surfaceHi = Color.parseColor("#1C212B")
        val surfaceTop = Color.parseColor("#1A2130")
        val outline = Color.parseColor("#2A303C")
        val text = Color.parseColor("#E8EAF0")
        val textDim = Color.parseColor("#A7B0C0")
        val textFaint = Color.parseColor("#626B7D")
        val primary = Color.parseColor("#4F7CFF")
        val primaryDeep = Color.parseColor("#2B4BD8")
        val accent = Color.parseColor("#38BDF8")
        // Phase 11 bolder design: colour-coded mode accents —
        // Forge Link = violet (PC power), Quick Mode = teal (on-device).
        val forgeA = Color.parseColor("#8B7CFF")
        val forgeB = Color.parseColor("#5B3DF0")
        val quickA = Color.parseColor("#2DD4A7")
        val quickB = Color.parseColor("#0E9F7A")
        val primaryContainer = Color.parseColor("#22335C")
        val onPrimaryContainer = Color.parseColor("#B9CCFF")
        val success = Color.parseColor("#6BD99A")
        val successBg = Color.parseColor("#14351F")
        val error = Color.parseColor("#FF8A8A")
        val errorBg = Color.parseColor("#3A1D1D")
        val warning = Color.parseColor("#FFC46B")
        val shadow = Color.parseColor("#40000000")
    }

    // ---------------- fonts (Space Grotesk + Inter, both OFL) ----------------
    // Phase 11b: the TTFs ship INSIDE the APK as base64 text assets
    // (assets/fontdata/*.b64 — static weights served by Google Fonts:
    // Space Grotesk 700, Inter 400) and are decoded once, on first
    // use, into the app's private files dir. No network, no build
    // script tricks. (v0.3.0 fetched TTFs over HTTP at runtime and
    // the owner never saw them; every Gradle-side fetch/decode
    // variant failed CI in ~30 s while no-font bisects went green —
    // the decode therefore lives here, in app code, where
    // android.util.Base64 is guaranteed to work.)
    private fun brandFont(b64Parts: List<String>, outName: String, fallback: Typeface): Typeface {
        return try {
            val dir = java.io.File(filesDir, "fonts").apply { mkdirs() }
            val out = java.io.File(dir, outName)
            if (!out.exists() || out.length() < 10_000L) {
                val sb = StringBuilder()
                for (part in b64Parts) {
                    sb.append(assets.open("fontdata/$part").bufferedReader().use { it.readText() })
                }
                val clean = sb.toString().replace(Regex("\\s"), "")
                val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
                out.writeBytes(bytes)
            }
            Typeface.createFromFile(out) ?: fallback
        } catch (e: Exception) { fallback }
    }
    private val interParts = listOf("inter_part1.b64", "inter_part2.b64", "inter_part3.b64", "inter_part4.b64")
    private val fontHead: Typeface by lazy { brandFont(listOf("space_grotesk.b64"), "space_grotesk.ttf", Typeface.DEFAULT_BOLD) }
    private val fontHeadMed: Typeface by lazy { brandFont(listOf("space_grotesk.b64"), "space_grotesk.ttf", Typeface.DEFAULT_BOLD) }
    private val fontBody: Typeface by lazy { brandFont(interParts, "inter.ttf", Typeface.DEFAULT) }
    private val fontBodySemi: Typeface by lazy { brandFont(interParts, "inter.ttf", Typeface.DEFAULT_BOLD) }

    private val io = Executors.newSingleThreadExecutor()
    private val quickIo = Executors.newSingleThreadExecutor()

    // Phase 12 notification channels — MUST match QuickDubService's
    // ids so both processes post into the same channels.
    private companion object {
        const val CHANNEL_JOBS = "dubvault_jobs_v2"
        const val CHANNEL_RESULTS = "dubvault_results_v2"
        const val NOTIF_QUICK_FAILURE = 4102 // same id the :dub service uses — posts merge, not duplicate
    }

    // shared
    private lateinit var videoName: TextView
    private var videoUri: Uri? = null
    private var videoDisplayName: String = "video.mp4"
    private var videoSize: Long = -1

    // forge link
    private lateinit var hostInput: EditText
    private lateinit var connChip: TextView
    private lateinit var connStatus: TextView
    private lateinit var dubButton: Button
    private lateinit var uploadBar: ProgressBar
    private lateinit var jobCard: LinearLayout
    private lateinit var jobStatus: TextView
    private lateinit var stageList: LinearLayout
    private lateinit var resultList: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var urduNote: TextView
    private lateinit var presetSpinner: Spinner
    private lateinit var sourceSpinner: Spinner
    private lateinit var burnCheck: CheckBox
    private lateinit var modeGroup: RadioGroup
    private val langChecks = LinkedHashMap<String, CheckBox>()
    private var polling = false

    // quick mode
    private lateinit var quickSrcGroup: RadioGroup
    private lateinit var quickTgtGroup: RadioGroup
    private lateinit var quickModelStatus: TextView
    private lateinit var quickDownloadBtn: Button
    private lateinit var quickDownloadBar: ProgressBar
    private lateinit var quickEngines: TextView
    private lateinit var quickTestBtn: Button
    private lateinit var quickDubBtn: Button
    private lateinit var quickStage: TextView
    private lateinit var quickBar: ProgressBar
    private lateinit var quickResultList: LinearLayout
    private lateinit var quickError: TextView
    private lateinit var quickResumeBox: LinearLayout
    private lateinit var quickResumeText: TextView
    private var quickDownloading = false
    private var quickRunning = false

    // history + error overlay
    private lateinit var historyList: LinearLayout
    private lateinit var historyEmpty: TextView
    private lateinit var errorOverlay: FrameLayout
    private lateinit var errorStage: TextView
    private lateinit var errorDetails: TextView
    private var lastErrorText: String = ""

    private data class Lang(val code: String, val name: String, val tag: String)
    private val provenClone = listOf(
        Lang("en", "English", "same-voice ✓"),
        Lang("es", "Spanish", "same-voice ✓"),
        Lang("hi", "Hindi", "same-voice ✓"),
        Lang("tr", "Turkish", "same-voice ✓"),
        Lang("fr", "French", "same-voice ✓"),
        Lang("ar", "Arabic", "same-voice ✓"),
    )
    private val plainOnly = listOf(
        Lang("ur", "Urdu", "plain voice only"),
    )
    private val availableClone = listOf(
        Lang("de", "German", "components tested"),
        Lang("it", "Italian", "components tested"),
        Lang("pt", "Portuguese", "components tested"),
        Lang("ru", "Russian", "components tested"),
        Lang("ko", "Korean", "components tested"),
        Lang("zh", "Chinese", "components tested"),
        Lang("pl", "Polish", "components tested"),
        Lang("nl", "Dutch", "components tested"),
        Lang("cs", "Czech", "components tested"),
        Lang("hu", "Hungarian", "components tested"),
    )
    private val sourceOptions = listOf(
        "auto" to "Auto-detect",
        "en" to "English", "ur" to "Urdu", "hi" to "Hindi",
        "es" to "Spanish", "tr" to "Turkish", "fr" to "French", "ar" to "Arabic"
    )

    // ---------------- small view builders ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) g.setStroke(dp(1), strokeColor)
        return g
    }

    private fun gradientDrawable(c1: Int, c2: Int, radiusDp: Int, orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR): GradientDrawable {
        val g = GradientDrawable(orientation, intArrayOf(c1, c2))
        g.cornerRadius = dp(radiusDp).toFloat()
        return g
    }

    /** 3D-style card: soft drop shadow layer + diagonal gradient face + hairline stroke.
     *  Phase 11: turned UP — deeper shadow offset, higher elevation,
     *  brighter top light, thicker highlight stroke. */
    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(18), dp(16), dp(18), dp(16))
        val shadow = GradientDrawable()
        shadow.setColor(Color.parseColor("#66000000"))
        shadow.cornerRadius = dp(18).toFloat()
        val face = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#27334E"), T.surfaceTop, T.surface))
        face.cornerRadius = dp(18).toFloat()
        face.setStroke(dp(1), Color.parseColor("#3D4A66"))
        val layers = LayerDrawable(arrayOf(shadow, face))
        layers.setLayerInset(0, dp(3), dp(8), dp(3), 0)
        layers.setLayerInset(1, 0, 0, 0, dp(8))
        l.background = layers
        l.elevation = dp(12).toFloat()
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, 0, 0, dp(14))
        l.layoutParams = lp
        return l
    }

    private fun sectionHeader(parent: LinearLayout, step: String?, titleText: String, subtitle: String? = null) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        if (step != null) {
            val badge = TextView(this)
            badge.text = step
            badge.textSize = 13f
            badge.setTextColor(Color.WHITE)
            badge.typeface = fontBodySemi
            badge.gravity = Gravity.CENTER
            badge.background = gradientDrawable(T.primary, T.primaryDeep, 10, GradientDrawable.Orientation.TOP_BOTTOM)
            badge.elevation = dp(3).toFloat()
            val blp = LinearLayout.LayoutParams(dp(26), dp(26))
            blp.setMargins(0, 0, dp(10), 0)
            badge.layoutParams = blp
            row.addView(badge)
        }
        val t = TextView(this)
        t.text = titleText
        t.textSize = 17f
        t.setTextColor(T.text)
        t.typeface = fontHead
        row.addView(t)
        parent.addView(row)
        if (subtitle != null) {
            val s = body(subtitle)
            s.setPadding(dp(if (step != null) 36 else 0), dp(4), 0, 0)
            parent.addView(s)
        }
    }

    private fun body(text: String, size: Float = 14f): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(T.textDim)
        t.typeface = fontBody
        t.setLineSpacing(0f, 1.15f)
        return t
    }

    private fun caption(text: String): TextView = body(text, 12.5f).apply { setTextColor(T.textFaint) }

    private fun spacer(parent: LinearLayout, hDp: Int) {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(1, dp(hDp))
        parent.addView(v)
    }

    private fun primaryButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 15f
        b.typeface = fontHeadMed
        b.setTextColor(Color.WHITE)
        val grad = gradientDrawable(T.primary, T.primaryDeep, 12, GradientDrawable.Orientation.LEFT_RIGHT)
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), grad, null)
        b.minHeight = dp(52)
        b.elevation = dp(4).toFloat()
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(12), 0, 0)
        b.layoutParams = lp
        return b
    }

    /** Phase 11: thick gradient accent strip — the colour-coding
     *  that makes each mode card unmistakably its own (violet Forge
     *  Link vs teal Quick Mode). */
    private fun accentStrip(a: Int, b: Int): View {
        val v = View(this)
        val g = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(a, b))
        g.cornerRadius = dp(3).toFloat()
        v.background = g
        v.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5))
        return v
    }

    /** Big Space Grotesk display line for the brand band. */
    private fun displayText(text: String, sizeSp: Float, color: Int): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sizeSp
        t.typeface = fontHead
        t.letterSpacing = 0.01f
        t.setTextColor(color)
        return t
    }

    private fun secondaryButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 14f
        b.typeface = fontBodySemi
        b.setTextColor(T.onPrimaryContainer)
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#22FFFFFF")),
            gradientDrawable(T.surfaceHi, T.surface, 12), null)
        b.minHeight = dp(48)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(10), 0, 0)
        b.layoutParams = lp
        return b
    }

    private fun chip(text: String, bg: Int, fg: Int): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = 11.5f
        t.setTextColor(fg)
        t.typeface = fontBodySemi
        t.setPadding(dp(8), dp(3), dp(8), dp(3))
        t.background = rounded(bg, 8)
        return t
    }

    private fun setChip(chipView: TextView, text: String, bg: Int, fg: Int) {
        chipView.text = text
        chipView.setTextColor(fg)
        chipView.background = rounded(bg, 8)
    }

    private fun styledCheck(text: String): CheckBox {
        val cb = CheckBox(this)
        cb.text = text
        cb.textSize = 14.5f
        cb.setTextColor(T.text)
        cb.typeface = fontBody
        cb.minHeight = dp(44)
        return cb
    }

    private fun styledRadio(text: String, id: Int): RadioButton {
        val rb = RadioButton(this)
        rb.text = text
        rb.id = id
        rb.textSize = 14.5f
        rb.setTextColor(T.text)
        rb.typeface = fontBody
        rb.minHeight = dp(44)
        return rb
    }

    // ---------------- persistence helpers ----------------

    private fun prefs() = getSharedPreferences("dubvault", MODE_PRIVATE)

    private fun crumbFile(): File = File(filesDir, "last_run.json")
    private fun crashFile(): File = File(filesDir, "last_crash.txt")
    private fun historyFile(): File = File(filesDir, "history.json")

    /** Breadcrumb: written before every risky stage so a sudden death
     *  still leaves "stopped at stage X" evidence for the next launch. */
    private fun writeCrumb(mode: String, stage: String, finished: Boolean, detail: String = "") {
        try {
            val j = JSONObject()
            j.put("mode", mode); j.put("stage", stage); j.put("finished", finished)
            j.put("detail", detail); j.put("ts", System.currentTimeMillis())
            crumbFile().writeText(j.toString())
        } catch (e: Exception) { /* breadcrumb must never break the job */ }
    }

    private fun readCrumb(): JSONObject? = try {
        if (crumbFile().exists()) JSONObject(crumbFile().readText()) else null
    } catch (e: Exception) { null }

    // ---------------- history ----------------

    private fun loadHistory(): JSONArray = try {
        if (historyFile().exists()) JSONArray(historyFile().readText()) else JSONArray()
    } catch (e: Exception) { JSONArray() }

    private fun saveHistory(arr: JSONArray) {
        try { historyFile().writeText(arr.toString()) } catch (e: Exception) {}
    }

    private fun addHistory(mode: String, langLabel: String, sourceName: String,
                           status: String, uriStr: String?, fileName: String?) {
        val arr = loadHistory()
        val j = JSONObject()
        j.put("mode", mode); j.put("lang", langLabel); j.put("source", sourceName)
        j.put("status", status); j.put("ts", System.currentTimeMillis())
        if (uriStr != null) j.put("uri", uriStr)
        if (fileName != null) j.put("file", fileName)
        val out = JSONArray()
        out.put(j)
        for (i in 0 until minOf(arr.length(), 49)) out.put(arr.get(i))
        saveHistory(out)
        runOnUiThread { refreshHistory() }
    }

    private fun refreshHistory() {
        if (!::historyList.isInitialized) return
        historyList.removeAllViews()
        val arr = loadHistory()
        historyEmpty.visibility = if (arr.length() == 0) View.VISIBLE else View.GONE
        val fmt = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault())
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(7), 0, dp(7))
            val texts = LinearLayout(this)
            texts.orientation = LinearLayout.VERTICAL
            texts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            val status = j.optString("status", "done")
            val title = TextView(this)
            title.text = (if (status == "done") "✅ " else "❌ ") +
                "${j.optString("mode")} · ${j.optString("lang")}"
            title.textSize = 14.5f
            title.setTextColor(T.text)
            title.typeface = fontBodySemi
            texts.addView(title)
            val sub = caption("${j.optString("source")} · ${fmt.format(Date(j.optLong("ts")))}" +
                if (status != "done") " · failed" else "")
            texts.addView(sub)
            row.addView(texts)
            val uriStr = j.optString("uri", "")
            if (status == "done" && uriStr.isNotEmpty()) {
                val open = Button(this)
                open.text = "Open"
                open.textSize = 13f
                open.typeface = fontBodySemi
                open.setTextColor(T.onPrimaryContainer)
                open.background = rounded(T.surfaceHi, 10, T.outline)
                open.setOnClickListener { openVideo(Uri.parse(uriStr)) }
                row.addView(open)
            }
            val del = Button(this)
            del.text = "✕"
            del.textSize = 13f
            del.setTextColor(T.error)
            del.background = rounded(T.surfaceHi, 10, T.outline)
            val dlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            dlp.setMargins(dp(8), 0, 0, 0)
            del.layoutParams = dlp
            val idx = i
            del.setOnClickListener {
                if (uriStr.isNotEmpty()) {
                    try { contentResolver.delete(Uri.parse(uriStr), null, null) } catch (e: Exception) {}
                }
                val a2 = loadHistory()
                val out = JSONArray()
                for (k in 0 until a2.length()) if (k != idx) out.put(a2.get(k))
                saveHistory(out)
                refreshHistory()
                toast("History entry removed.")
            }
            row.addView(del)
            historyList.addView(row)
        }
    }

    // ---------------- notifications ----------------

    /** Phase 12: BOTH notification channels are created here (UI
     *  process) as well as in QuickDubService (:dub process), with
     *  the SAME _v2 ids, before anything posts. The _v2 ids exist
     *  because a channel's importance is frozen at first creation:
     *  v0.4.0's progress channel was IMPORTANCE_LOW (silent shade
     *  section — the owner granted permission and still never saw a
     *  notification), and no upgrade could raise it under the old
     *  id. Progress = DEFAULT, results = HIGH. */
    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_JOBS) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL_JOBS, "Dub in progress", NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Live stage + progress while Quick Mode dubs on this phone." })
            }
            if (nm.getNotificationChannel(CHANNEL_RESULTS) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL_RESULTS, "Dub results", NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Tells you when a dub is finished and ready to open." })
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 77) }
            catch (e: Exception) { /* notifications are optional — never block a dub */ }
        }
    }

    private fun notifyResult(title: String, uri: Uri) {
        try {
            ensureNotificationChannel()
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(uri, "video/mp4")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(this, uri.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = android.app.Notification.Builder(this, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("DubVault — dub finished")
                .setContentText(title)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(uri.hashCode(), n)
        } catch (e: Exception) { /* a failed notification must not fail the dub */ }
    }

    /** Phase 12 UI-process BACKUP poster for Quick Mode outcomes.
     *  The :dub service posts its own result/failure notifications;
     *  when the poller here observes a terminal DubState (done /
     *  failed / engine died), the UI posts too — same channel, same
     *  notification id as the service where one exists, so the two
     *  posters collapse into ONE visible notification instead of
     *  double-posting. Two independent processes, one must land. */
    private fun notifyQuickFailure(stage: String) {
        try {
            ensureNotificationChannel()
            val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
            val pi = PendingIntent.getActivity(this, 1, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = android.app.Notification.Builder(this, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("DubVault — dub stopped")
                .setContentText("Stopped at $stage — open DubVault for details and Resume.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_QUICK_FAILURE, n)
        } catch (e: Exception) { /* a failed notification must not fail the UI */ }
    }

    // ---------------- error screen ----------------

    private fun showError(stage: String, details: String) {
        lastErrorText = "Stage: $stage\n$details"
        runOnUiThread {
            errorStage.text = stage
            errorDetails.text = details
            errorOverlay.visibility = View.VISIBLE
        }
    }

    private fun installCrashRecorder() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                crashFile().writeText("Uncaught ${e.javaClass.name}: ${e.message}\n$sw")
            } catch (ignored: Exception) {}
            prev?.uncaughtException(thread, e)
        }
    }

    // ---------------- onCreate ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashRecorder()
        ensureNotificationChannel() // Phase 12: channels exist before anything can post
        window.statusBarColor = T.bgDeep

        val frame = FrameLayout(this)
        frame.setBackgroundColor(T.bgDeep)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(20), dp(20), dp(20))
        val bgGrad = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(T.bg, T.bgDeep))
        root.background = bgGrad

        // ---- brand band (Phase 11: logo-forward gradient header) ----
        val band = LinearLayout(this)
        band.orientation = LinearLayout.VERTICAL
        band.setPadding(dp(18), dp(18), dp(18), dp(14))
        val bandShadow = GradientDrawable()
        bandShadow.setColor(Color.parseColor("#66000000"))
        bandShadow.cornerRadius = dp(20).toFloat()
        val bandFace = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(T.primary, T.primaryDeep, Color.parseColor("#10182E")))
        bandFace.cornerRadius = dp(20).toFloat()
        bandFace.setStroke(dp(1), Color.parseColor("#7C9BFF"))
        val bandLayers = LayerDrawable(arrayOf(bandShadow, bandFace))
        bandLayers.setLayerInset(0, dp(3), dp(9), dp(3), 0)
        bandLayers.setLayerInset(1, 0, 0, 0, dp(9))
        band.background = bandLayers
        band.elevation = dp(14).toFloat()
        val headRow = LinearLayout(this)
        headRow.orientation = LinearLayout.HORIZONTAL
        headRow.gravity = Gravity.CENTER_VERTICAL
        val logoBox = FrameLayout(this)
        val logoRing = GradientDrawable()
        logoRing.shape = GradientDrawable.OVAL
        logoRing.setColor(Color.parseColor("#22FFFFFF"))
        logoRing.setStroke(dp(2), Color.parseColor("#9DB8FF"))
        logoBox.background = logoRing
        logoBox.elevation = dp(8).toFloat()
        logoBox.layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        val logoImg = ImageView(this)
        logoImg.setImageResource(R.drawable.ic_logo_foreground)
        logoImg.contentDescription = "DubVault logo"
        logoImg.layoutParams = FrameLayout.LayoutParams(dp(72), dp(72))
        logoBox.addView(logoImg)
        headRow.addView(logoBox)
        val headTexts = LinearLayout(this)
        headTexts.orientation = LinearLayout.VERTICAL
        headTexts.setPadding(dp(14), 0, 0, 0)
        headTexts.addView(displayText("DubVault", 36f, Color.WHITE))
        val tagline = body("Your video, speaking every language — fully local.", 13.5f)
        tagline.setTextColor(Color.parseColor("#D7E2FF"))
        headTexts.addView(tagline)
        headRow.addView(headTexts)
        band.addView(headRow)
        val credit = caption("Designed & Developed by M Nouman")
        credit.typeface = fontBodySemi
        credit.setTextColor(Color.parseColor("#B9CCFF"))
        credit.setPadding(dp(86), dp(6), 0, 0)
        band.addView(credit)
        root.addView(band)
        spacer(root, 16)

        // ---- Card: video (shared by both modes) ----
        val cVideo = card()
        sectionHeader(cVideo, "1", "Video", "One video, two ways to dub it — pick once, use either mode below.")
        val pickBtn = secondaryButton("Pick a video")
        pickBtn.setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.type = "video/*"
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            startActivityForResult(i, 42)
        }
        cVideo.addView(pickBtn)
        videoName = body("No video picked yet.")
        videoName.setPadding(0, dp(8), 0, 0)
        cVideo.addView(videoName)
        root.addView(cVideo)

        buildForgeCard(root)
        buildQuickCard(root)
        buildHistoryCard(root)

        // ---- About ----
        val aboutCard = card()
        sectionHeader(aboutCard, null, "About")
        aboutCard.addView(body("DubVault v0.4.1 · No cloud, no API keys, no analytics — " +
            "Forge Link talks only to your own PC; Quick Mode never leaves the phone " +
            "and now runs in its own protected process, so a bad file can never " +
            "take the app down with it.\n" +
            "Designed & Developed by M Nouman"))
        root.addView(aboutCard)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(T.bgDeep)
        scroll.addView(root)
        frame.addView(scroll)
        buildErrorOverlay(frame)
        setContentView(frame)

        refreshQuickState()
        refreshHistory()
        restoreInterruptedWork()
        showCrashReportIfAny()
    }

    private fun buildErrorOverlay(frame: FrameLayout) {
        errorOverlay = FrameLayout(this)
        errorOverlay.setBackgroundColor(Color.parseColor("#E607090D"))
        errorOverlay.visibility = View.GONE
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(18), dp(20), dp(18))
        val shadow = GradientDrawable()
        shadow.setColor(T.shadow); shadow.cornerRadius = dp(16).toFloat()
        val face = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(T.surfaceTop, T.surface))
        face.cornerRadius = dp(16).toFloat()
        face.setStroke(dp(1), T.error)
        val layers = LayerDrawable(arrayOf(shadow, face))
        layers.setLayerInset(0, dp(2), dp(5), dp(2), 0)
        layers.setLayerInset(1, 0, 0, 0, dp(5))
        box.background = layers
        val blp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        blp.setMargins(dp(20), dp(60), dp(20), 0)
        box.layoutParams = blp
        val title = TextView(this)
        title.text = "Something stopped the dub"
        title.textSize = 19f
        title.setTextColor(T.error)
        title.typeface = fontHead
        box.addView(title)
        errorStage = body("")
        errorStage.typeface = fontBodySemi
        errorStage.setTextColor(T.warning)
        errorStage.setPadding(0, dp(8), 0, 0)
        box.addView(errorStage)
        val detailScroll = ScrollView(this)
        detailScroll.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(260))
        errorDetails = body("")
        errorDetails.textSize = 13f
        detailScroll.addView(errorDetails)
        box.addView(detailScroll)
        val copyBtn = secondaryButton("Copy details")
        copyBtn.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("DubVault error", lastErrorText))
            toast("Error details copied — you can paste them anywhere.")
        }
        box.addView(copyBtn)
        val dismissBtn = primaryButton("Dismiss")
        dismissBtn.setOnClickListener { errorOverlay.visibility = View.GONE }
        box.addView(dismissBtn)
        errorOverlay.addView(box)
        frame.addView(errorOverlay)
    }

    private fun showCrashReportIfAny() {
        try {
            if (crashFile().exists()) {
                val text = crashFile().readText()
                crashFile().delete()
                showError("Previous session ended unexpectedly",
                    "The app was closed by the system or crashed last time. Details:\n\n$text")
            }
        } catch (e: Exception) {}
    }

    /** Close-proof jobs: reattach Forge Link, offer Quick Mode resume. */
    private fun restoreInterruptedWork() {
        // Quick Mode interruption?
        try {
            val q = prefs().getString("quick_job", null)
            if (q != null) {
                val j = JSONObject(q)
                val uriStr = j.optString("uri", "")
                if (uriStr.isNotEmpty()) {
                    videoUri = Uri.parse(uriStr)
                    videoDisplayName = j.optString("name", "video.mp4")
                    videoName.text = "Picked: $videoDisplayName"
                    quickResumeText.text = "Interrupted dub — ${j.optString("name")} " +
                        "(${QuickModels.pair(j.optString("pair", "en-es")).label}). " +
                        "The dub restarts from the beginning; finished dubs are never lost (see History)."
                    quickResumeBox.visibility = View.VISIBLE
                }
            }
        } catch (e: Exception) {}
        // Phase 11: a Quick job may have finished, failed, or lost
        // its :dub process while the app was closed — the DubState
        // file knows. Reattach the poller and let it present the
        // outcome (including "died at stage X" + Resume).
        try {
            val st = DubState.read(this)
            if (st != null) {
                val status = st.optString("status")
                if (status == "running" || status == "done" || status == "failed") {
                    quickBar.visibility = View.VISIBLE
                    startQuickPolling()
                }
            }
        } catch (e: Exception) {}
        // Forge Link job still running on the PC?
        try {
            val f = prefs().getString("forge_job", null)
            if (f != null) {
                val j = JSONObject(f)
                val jobId = j.optString("jobId", "")
                val base = j.optString("base", "")
                if (jobId.isNotEmpty() && base.isNotEmpty()) {
                    jobCard.visibility = View.VISIBLE
                    jobStatus.text = "Reattached to your PC job for ${j.optString("name")} — checking its status…"
                    stageList.removeAllViews()
                    resultList.removeAllViews()
                    pollJob(base, jobId)
                }
            }
        } catch (e: Exception) {}
        refreshQuickState()
    }

    // ---------------- Forge Link card ----------------

    private fun buildForgeCard(root: LinearLayout) {
        val c = card()
        c.addView(accentStrip(T.forgeA, T.forgeB))
        spacer(c, 10)
        sectionHeader(c, "2", "Same-Voice — Forge Link (PC)",
            "Your real voice, cloned on your PC. Best quality, music & effects preserved.")

        spacer(c, 10)
        val addrRow = LinearLayout(this)
        addrRow.orientation = LinearLayout.HORIZONTAL
        addrRow.gravity = Gravity.CENTER_VERTICAL
        addrRow.addView(body("PC address"))
        val spacerView = View(this)
        spacerView.layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        addrRow.addView(spacerView)
        connChip = chip("Not tested", T.surfaceHi, T.textDim)
        addrRow.addView(connChip)
        c.addView(addrRow)

        hostInput = EditText(this)
        hostInput.hint = "e.g. 192.168.1.10:8765"
        hostInput.setTextColor(T.text)
        hostInput.setHintTextColor(T.textFaint)
        hostInput.setSingleLine(true)
        hostInput.textSize = 15f
        hostInput.typeface = fontBody
        hostInput.setPadding(dp(12), dp(10), dp(12), dp(10))
        hostInput.background = rounded(T.surfaceHi, 10, T.outline)
        hostInput.setText(prefs().getString("host", ""))
        val hlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hlp.setMargins(0, dp(8), 0, 0)
        hostInput.layoutParams = hlp
        c.addView(hostInput)
        c.addView(caption("On the PC, start DubVault with Wi-Fi access:  ui/app.py --host 0.0.0.0  — same Wi-Fi as this phone."))
        val testBtn = secondaryButton("Test connection")
        testBtn.setOnClickListener { testConnection() }
        c.addView(testBtn)
        connStatus = body("")
        connStatus.setPadding(0, dp(6), 0, 0)
        c.addView(connStatus)

        spacer(c, 14)
        val srcRow = LinearLayout(this)
        srcRow.orientation = LinearLayout.HORIZONTAL
        srcRow.gravity = Gravity.CENTER_VERTICAL
        srcRow.addView(body("Spoken in the video:  "))
        sourceSpinner = Spinner(this)
        sourceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            sourceOptions.map { it.second })
        srcRow.addView(sourceSpinner)
        c.addView(srcRow)
        c.addView(caption("Set this when dubbing INTO English — pick the language the video speaks. Auto-detect works too."))

        spacer(c, 10)
        c.addView(body("Target languages").apply { setTextColor(T.text); typeface = fontHeadMed })
        c.addView(caption("Proven — full dub tested end-to-end on the PC:"))
        for (l in provenClone) c.addView(langRow(l))
        for (l in plainOnly) c.addView(langRow(l))
        spacer(c, 6)
        c.addView(caption("Available — clone parts tested on the PC:"))
        for (l in availableClone) c.addView(langRow(l))
        c.addView(caption("Japanese is translation-only on the PC today, so it is not offered."))

        spacer(c, 8)
        modeGroup = RadioGroup(this)
        modeGroup.addView(styledRadio("Same-Voice clone — your voice, new language", 1))
        modeGroup.addView(styledRadio("Plain — native voice per language", 2))
        modeGroup.check(1)
        modeGroup.setOnCheckedChangeListener { _, _ -> refreshUrduNote() }
        c.addView(modeGroup)
        urduNote = body("")
        urduNote.setTextColor(T.warning)
        c.addView(urduNote)

        val presetRow = LinearLayout(this)
        presetRow.orientation = LinearLayout.HORIZONTAL
        presetRow.gravity = Gravity.CENTER_VERTICAL
        presetRow.addView(body("Preset  "))
        presetSpinner = Spinner(this)
        presetSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Original", "YouTube", "Shorts / Reels (9:16)"))
        presetRow.addView(presetSpinner)
        c.addView(presetRow)
        burnCheck = styledCheck("Burn captions into the video")
        c.addView(burnCheck)

        dubButton = primaryButton("Send to PC & dub")
        dubButton.setOnClickListener { startJob() }
        c.addView(dubButton)
        uploadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        uploadBar.max = 100
        uploadBar.visibility = View.GONE
        c.addView(uploadBar)
        root.addView(c)

        // ---- job status card ----
        jobCard = card()
        sectionHeader(jobCard, null, "Job on PC")
        jobStatus = body("Idle.")
        jobCard.addView(jobStatus)
        stageList = LinearLayout(this)
        stageList.orientation = LinearLayout.VERTICAL
        jobCard.addView(stageList)
        resultList = LinearLayout(this)
        resultList.orientation = LinearLayout.VERTICAL
        jobCard.addView(resultList)
        errorText = body("")
        errorText.setTextColor(T.error)
        jobCard.addView(errorText)
        jobCard.visibility = View.GONE
        root.addView(jobCard)
    }

    private fun langRow(l: Lang): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val cb = styledCheck(l.name)
        cb.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        cb.setOnCheckedChangeListener { _, _ -> refreshUrduNote() }
        langChecks[l.code] = cb
        row.addView(cb)
        row.addView(chip(l.tag, T.primaryContainer, T.onPrimaryContainer))
        return row
    }

    private fun refreshUrduNote() {
        val ur = langChecks["ur"]?.isChecked == true
        val clone = modeGroup.checkedRadioButtonId == 1
        urduNote.text = if (ur && clone)
            "Note: Urdu has no same-voice clone yet — the PC will use Urdu's plain native voice for it."
        else ""
    }

    private fun selectedSource(): String =
        sourceOptions.getOrNull(sourceSpinner.selectedItemPosition)?.first ?: "auto"

    // ---------------- Quick Mode card ----------------

    private fun buildQuickCard(root: LinearLayout) {
        val c = card()
        c.addView(accentStrip(T.quickA, T.quickB))
        spacer(c, 10)
        sectionHeader(c, "3", "Quick Mode — dub on this phone",
            "No PC needed. The phone transcribes, translates and speaks the dub itself, " +
            "in the target language's own phone voice — not the speaker's voice. For the " +
            "speaker's real voice, use Forge Link above.")
        spacer(c, 6)
        c.addView(body("How it sounds: the original audio is turned down under each dubbed " +
            "line (not removed), so music and effects stay — lowered, not separated. " +
            "Clips up to 2½ minutes."))
        spacer(c, 8)

        // resume box (shown when a previous Quick dub was interrupted)
        quickResumeBox = LinearLayout(this)
        quickResumeBox.orientation = LinearLayout.VERTICAL
        quickResumeBox.setPadding(dp(12), dp(10), dp(12), dp(10))
        quickResumeBox.background = rounded(T.errorBg, 12, T.error)
        quickResumeBox.visibility = View.GONE
        quickResumeText = body("")
        quickResumeText.setTextColor(T.text)
        quickResumeBox.addView(quickResumeText)
        val resumeBtn = secondaryButton("Resume this dub")
        resumeBtn.setOnClickListener { resumeQuickDub() }
        quickResumeBox.addView(resumeBtn)
        val dismissBtn = secondaryButton("Dismiss")
        dismissBtn.setOnClickListener {
            prefs().edit().remove("quick_job").apply()
            quickResumeBox.visibility = View.GONE
        }
        quickResumeBox.addView(dismissBtn)
        c.addView(quickResumeBox)
        spacer(c, 6)

        c.addView(body("Video language").apply { setTextColor(T.text); typeface = fontHeadMed })
        quickSrcGroup = RadioGroup(this)
        quickSrcGroup.orientation = RadioGroup.HORIZONTAL
        quickSrcGroup.addView(styledRadio("English", 21))
        quickSrcGroup.addView(styledRadio("Hindi", 22))
        quickSrcGroup.addView(styledRadio("Spanish", 23))
        quickSrcGroup.check(21)
        quickSrcGroup.setOnCheckedChangeListener { _, _ -> rebuildQuickTargets(); refreshQuickState() }
        c.addView(quickSrcGroup)
        c.addView(body("Dub into").apply { setTextColor(T.text); typeface = fontHeadMed })
        quickTgtGroup = RadioGroup(this)
        quickTgtGroup.orientation = RadioGroup.HORIZONTAL
        quickTgtGroup.setOnCheckedChangeListener { _, _ -> refreshQuickState() }
        c.addView(quickTgtGroup)
        rebuildQuickTargets()

        quickModelStatus = body("")
        c.addView(quickModelStatus)
        quickDownloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        quickDownloadBar.max = 100
        quickDownloadBar.visibility = View.GONE
        c.addView(quickDownloadBar)
        quickDownloadBtn = secondaryButton("Download models")
        quickDownloadBtn.setOnClickListener { startModelDownload() }
        c.addView(quickDownloadBtn)

        // Phase 13: engine self-test line + manual test button.
        // Every Quick Mode job also runs this test automatically
        // before dubbing (cached after the first all-pass).
        quickEngines = body("")
        quickEngines.typeface = fontBodySemi
        c.addView(quickEngines)
        quickTestBtn = secondaryButton("Test speech engines")
        quickTestBtn.setOnClickListener { startEngineTest() }
        c.addView(quickTestBtn)

        quickDubBtn = primaryButton("Dub on this phone")
        quickDubBtn.setOnClickListener { startQuickDub() }
        c.addView(quickDubBtn)
        quickBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        quickBar.max = 100
        quickBar.visibility = View.GONE
        quickBar.progressTintList = ColorStateList.valueOf(T.quickA)
        quickBar.progressBackgroundTintList = ColorStateList.valueOf(T.surfaceHi)
        val qblp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10))
        qblp.setMargins(0, dp(10), 0, 0)
        quickBar.layoutParams = qblp
        c.addView(quickBar)
        quickStage = body("")
        quickStage.typeface = fontBodySemi
        quickStage.setTextColor(T.text)
        c.addView(quickStage)
        quickResultList = LinearLayout(this)
        quickResultList.orientation = LinearLayout.VERTICAL
        c.addView(quickResultList)
        quickError = body("")
        quickError.setTextColor(T.error)
        c.addView(quickError)
        spacer(c, 6)
        c.addView(caption("Urdu → English is not in Quick Mode: no proven offline Urdu→English " +
            "translation model exists to ship honestly (checked again for v0.4.2). " +
            "Forge Link dubs Urdu → English on the PC."))
        root.addView(c)
    }

    private fun buildHistoryCard(root: LinearLayout) {
        val c = card()
        sectionHeader(c, "4", "History", "Every dub this phone has finished or attempted — kept across restarts.")
        historyEmpty = body("No dubs yet.")
        c.addView(historyEmpty)
        historyList = LinearLayout(this)
        historyList.orientation = LinearLayout.VERTICAL
        c.addView(historyList)
        root.addView(c)
    }

    private fun quickSrcCode(): String = when (quickSrcGroup.checkedRadioButtonId) {
        22 -> "hi"; 23 -> "es"; else -> "en"
    }

    private fun rebuildQuickTargets() {
        if (!::quickTgtGroup.isInitialized) return
        quickTgtGroup.removeAllViews()
        val targets = QuickModels.targetsFor(quickSrcCode())
        targets.forEachIndexed { i, p ->
            quickTgtGroup.addView(styledRadio(QuickModels.langName(p.tgt), 100 + i))
        }
        if (targets.isNotEmpty()) quickTgtGroup.check(100)
    }

    private fun quickPair(): QuickModels.PairPack {
        val targets = QuickModels.targetsFor(quickSrcCode())
        val idx = (quickTgtGroup.checkedRadioButtonId - 100).coerceIn(0, maxOf(0, targets.size - 1))
        return targets[idx]
    }

    private fun refreshQuickState() {
        if (!::quickModelStatus.isInitialized) return
        val pair = quickPair()
        val ready = QuickModels.ready(this, pair)
        val needBytes = QuickModels.missingBytes(this, pair)
        quickModelStatus.text = when {
            ready -> "✅ Models ready on this phone — ${pair.label} Quick Mode can run offline."
            quickDownloading -> "Downloading models…"
            else -> "One-time model download for ${pair.label}: ${QuickModels.mb(needBytes)} " +
                "(speech pack ${QuickModels.mb(QuickModels.sharedBytes)} is shared by all pairs). " +
                "Wi-Fi recommended; models are stored on the phone and work offline afterwards."
        }
        quickDownloadBtn.visibility = if (ready || quickDownloading) View.GONE else View.VISIBLE
        quickDubBtn.isEnabled = ready && !quickRunning && videoUri != null
        quickDubBtn.alpha = if (quickDubBtn.isEnabled) 1f else 0.45f
        // Phase 13: Engines line — the LIVE DubState summary wins
        // while a job/test is running (this method is called by the
        // poller every second and must not clobber it); otherwise
        // the persisted self-test cache for the selected pair.
        if (::quickEngines.isInitialized) {
            val st = DubState.read(this)
            val liveEngines = if (st != null && st.optString("status") == "running")
                st.optString("engines") else ""
            val persisted = if (ready) EngineTest.persisted(this, pair) else null
            quickEngines.text = when {
                liveEngines.isNotEmpty() -> "Engines: $liveEngines"
                persisted != null -> "Engines: ${EngineTest.summary(persisted)}"
                ready -> "Engines: not tested yet on this phone — " +
                    "the first dub runs a quick self-test first."
                else -> ""
            }
            quickTestBtn.visibility = if (ready && !quickRunning) View.VISIBLE else View.GONE
        }
    }

    /** Manual engine self-test (Phase 13): runs in the :dub process
     *  via the service's test-only mode; the poller renders the
     *  outcome from DubState ("tested" terminal state). */
    private fun startEngineTest() {
        val pair = quickPair()
        if (!QuickModels.ready(this, pair)) { toast("Download the models first."); return }
        quickError.text = ""
        quickBar.visibility = View.VISIBLE
        quickBar.progress = 0
        quickStage.text = "🧪 Testing engines…"
        maybeRequestNotificationPermission()
        try {
            DubState.write(this, "running", "Engine check", 0, pair.code, "engine self-test")
            QuickDubService.startTest(this, pair.code)
        } catch (e: Exception) {
            quickBar.visibility = View.GONE
            quickStage.text = ""
            showError("Engine check", "Could not start the engine test: ${e.message}")
            return
        }
        startQuickPolling()
    }

    private fun startModelDownload() {
        val pair = quickPair()
        quickDownloading = true
        quickError.text = ""
        quickDownloadBar.visibility = View.VISIBLE
        quickDownloadBar.progress = 0
        refreshQuickState()
        quickIo.execute {
            try {
                QuickModels.download(this, pair) { done, total ->
                    runOnUiThread {
                        if (total > 0) quickDownloadBar.progress = (done * 100 / total).toInt()
                        quickModelStatus.text = "Downloading models… ${QuickModels.mb(done)} of ${QuickModels.mb(total)}"
                    }
                }
                runOnUiThread {
                    quickDownloading = false
                    quickDownloadBar.visibility = View.GONE
                    toast("Models ready — ${pair.label} Quick Mode is unlocked.")
                    refreshQuickState()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    quickDownloading = false
                    quickDownloadBar.visibility = View.GONE
                    quickError.text = "Model download failed: ${e.message}\nCheck the internet connection and try again — completed files are kept."
                    refreshQuickState()
                }
            }
        }
    }

    private fun resumeQuickDub() {
        try {
            val j = JSONObject(prefs().getString("quick_job", "{}"))
            val uriStr = j.optString("uri", "")
            if (uriStr.isEmpty()) { quickResumeBox.visibility = View.GONE; return }
            videoUri = Uri.parse(uriStr)
            videoDisplayName = j.optString("name", "video.mp4")
            videoName.text = "Picked: $videoDisplayName"
            // restore the pair selection
            val pair = QuickModels.pair(j.optString("pair", "en-es"))
            quickSrcGroup.check(when (pair.src) { "hi" -> 22; "es" -> 23; else -> 21 })
            rebuildQuickTargets()
            val idx = QuickModels.targetsFor(pair.src).indexOfFirst { it.code == pair.code }
            if (idx >= 0) quickTgtGroup.check(100 + idx)
            quickResumeBox.visibility = View.GONE
            refreshQuickState()
            startQuickDub()
        } catch (e: Exception) {
            toast("Could not resume — pick the video again.")
        }
    }

    private fun startQuickDub() {
        val uri = videoUri
        if (uri == null) { toast("Pick a video first (card 1)."); return }
        val pair = quickPair()
        val nameSnapshot = videoDisplayName
        quickError.text = ""
        quickResultList.removeAllViews()
        quickBar.visibility = View.VISIBLE
        quickBar.progress = 0
        quickStage.text = "▶ Starting…"
        quickResumeBox.visibility = View.GONE
        // Close-proof: persist the job BEFORE starting, so a closed app
        // can offer Resume on the next launch.
        try {
            val j = JSONObject()
            j.put("uri", uri.toString()); j.put("name", nameSnapshot)
            j.put("pair", pair.code); j.put("ts", System.currentTimeMillis())
            prefs().edit().putString("quick_job", j.toString()).apply()
        } catch (e: Exception) {}
        writeCrumb("quick", "Starting", false, "${pair.label} · $nameSnapshot")
        maybeRequestNotificationPermission()
        // Phase 11: the pipeline runs in the :dub foreground service
        // (its own process). The UI just starts it and polls the
        // DubState file — a native death in the pipeline can no
        // longer take this UI down; a stale heartbeat is detected
        // and reported with the stage it died at.
        try {
            DubState.write(this, "running", "Starting", 0, pair.code, nameSnapshot)
            QuickDubService.start(this, uri, pair.code, nameSnapshot)
        } catch (e: Exception) {
            quickBar.visibility = View.GONE
            quickStage.text = ""
            showError("Quick Mode", "Could not start the dub service: ${e.message}")
            return
        }
        refreshQuickState()
        startQuickPolling()
    }

    // ---------------- :dub state polling (Phase 11) ----------------

    private val quickHandler = Handler(Looper.getMainLooper())
    private var quickPolling = false
    private var quickConsumed = false

    private fun startQuickPolling() {
        quickConsumed = false
        if (quickPolling) return
        quickPolling = true
        quickHandler.post(quickPollRunnable)
    }

    private val quickPollRunnable = object : Runnable {
        override fun run() {
            pollQuickState()
            if (quickPolling) quickHandler.postDelayed(this, 1000)
        }
    }

    private fun stopQuickPolling() {
        quickPolling = false
        quickHandler.removeCallbacks(quickPollRunnable)
    }

    private fun stageIcon(stage: String): String = when {
        stage.contains("Engine check") -> "🧪"
        stage.contains("Reading") -> "🔍"
        stage.contains("Extracting") -> "🎧"
        stage.contains("Finding speech") -> "👂"
        stage.contains("Listening") -> "👂"
        stage.contains("Transcribing") -> "🎙️"
        stage.contains("Translating") -> "🌐"
        stage.contains("Voicing") -> "🗣️"
        stage.contains("Fitting") -> "🎚️"
        stage.contains("Mixing") -> "🎛️"
        stage.contains("Building") -> "🎬"
        stage.contains("Done") -> "✅"
        else -> "⚙️"
    }

    /** Read the DubState file once and reflect it in the UI. Handles
     *  all four outcomes: running (live progress), done (consume into
     *  History + result button, exactly once), failed (error card +
     *  Resume offer), and pipeline-dead (stale heartbeat). */
    private fun pollQuickState() {
        val st = DubState.read(this) ?: run { stopQuickPolling(); return }
        val status = st.optString("status")
        val stage = st.optString("stage")
        val progress = st.optInt("progress", 0)
        if (status == "running") {
            val hb = st.optLong("heartbeat", 0)
            if (StageHeartbeat.isDead(status, hb, System.currentTimeMillis())) {
                stopQuickPolling()
                val pairLabel = try { QuickModels.pair(st.optString("pair", "en-es")).label }
                    catch (e: Exception) { st.optString("pair") }
                val detail = "The dub engine process stopped unexpectedly at \"$stage\" " +
                    "(stage $progress% complete).\n\nThis is exactly the failure v0.4.0 is built " +
                    "to survive: the app itself is fine, nothing else was lost, and the job is " +
                    "saved below — tap Resume to run it again.\n\nIf it stops at the same stage " +
                    "again, note the stage name — it tells us precisely which part to fix next." +
                    if (stage.contains("Engine check"))
                        "\n\nThis happened during the pre-flight engine self-test: the engine " +
                            "named in the stage above is the one that stopped the process — " +
                            "that is the exact engine the next build will replace."
                    else ""
                writeCrumb("quick", stage, false, "pipeline process died (heartbeat stale) · $pairLabel")
                quickBar.visibility = View.GONE
                quickStage.text = ""
                quickError.text = "Quick Mode stopped at $stage — the engine process died, " +
                    "but the app survived. Full details above; tap Resume to retry."
                quickResumeBox.visibility = View.VISIBLE
                refreshQuickState()
                notifyQuickFailure(stage) // Phase 12: UI-process backup poster
                showError("Quick Mode — engine stopped at $stage", detail)
                return
            }
            quickRunning = true
            quickBar.visibility = View.VISIBLE
            quickBar.progress = progress
            quickStage.text = "${stageIcon(stage)} $stage…"
            // Phase 13: live engine summary while the self-test runs
            // (or rides along at a job's start).
            val liveEngines = st.optString("engines")
            if (liveEngines.isNotEmpty() && ::quickEngines.isInitialized) {
                quickEngines.text = "Engines: $liveEngines"
            }
            refreshQuickState()
            return
        }
        quickRunning = false
        stopQuickPolling()
        if (quickConsumed) return
        if (status == "tested") {
            // Phase 13: terminal state of a MANUAL engine self-test.
            // Not a dub — no History entry, no result button; the
            // Engines line + detail text are the whole outcome.
            quickConsumed = true
            val engines = st.optString("engines")
            val detail = st.optString("detail")
            if (::quickEngines.isInitialized && engines.isNotEmpty()) {
                quickEngines.text = "Engines: $engines"
            }
            quickBar.visibility = View.GONE
            val allOk = engines.isNotEmpty() && !engines.contains("✗")
            quickStage.text = if (allOk) "🧪 Engine check complete — all engines passed."
                else "🧪 Engine check complete — see which engine failed below."
            if (detail.isNotEmpty()) quickError.text = detail
            DubState.clear(this)
            refreshQuickState()
            return
        }
        if (status == "done") {
            quickConsumed = true
            val resultUriStr = st.optString("resultUri")
            val resultName = st.optString("resultName")
            val pairLabel = try { QuickModels.pair(st.optString("pair", "en-es")).label }
                catch (e: Exception) { st.optString("pair") }
            val srcName = st.optString("source")
            writeCrumb("quick", "Done", true, "$pairLabel · $srcName")
            prefs().edit().remove("quick_job").apply()
            addHistory("Quick Mode", pairLabel, srcName, "done",
                if (resultUriStr.isNotEmpty()) resultUriStr else null, resultName)
            DubState.clear(this)
            quickBar.visibility = View.GONE
            quickStage.text = "✅ Done — saved to Downloads/DubVault"
            if (resultUriStr.isNotEmpty()) {
                val savedUri = Uri.parse(resultUriStr)
                // Phase 12: UI-process backup completion notification
                // (the :dub service posts its own; same id/channel
                // means they merge into one visible notification).
                notifyResult("$srcName → $pairLabel (Quick Mode)", savedUri)
                val open = secondaryButton("▶️ Open $resultName")
                open.setOnClickListener { openVideo(savedUri) }
                quickResultList.addView(open)
            }
            refreshQuickState()
        } else if (status == "failed") {
            quickConsumed = true
            val failedStage = st.optString("error").ifEmpty { stage }
            val detail = st.optString("detail")
            val pairLabel = try { QuickModels.pair(st.optString("pair", "en-es")).label }
                catch (e: Exception) { st.optString("pair") }
            val srcName = st.optString("source")
            writeCrumb("quick", failedStage, false, detail)
            addHistory("Quick Mode", pairLabel, srcName, "failed", null, null)
            DubState.clear(this)
            quickBar.visibility = View.GONE
            quickStage.text = ""
            quickError.text = "Quick Mode stopped at $failedStage — full details shown above; the dub can be resumed."
            quickResumeBox.visibility = View.VISIBLE
            refreshQuickState()
            notifyQuickFailure(failedStage) // Phase 12: UI-process backup poster
            showError(failedStage, detail +
                "\n\nTip: the interrupted dub is saved — reopen the app any time and tap Resume.")
        }
    }

    override fun onResume() {
        super.onResume()
        // Came back to the app while a dub runs (or finished) in the
        // :dub process — reattach the live progress view.
        try {
            val st = DubState.read(this)
            if (st != null && st.optString("status") == "running" && !quickPolling) {
                quickBar.visibility = View.VISIBLE
                startQuickPolling()
            }
        } catch (e: Exception) {}
    }

    override fun onDestroy() {
        stopQuickPolling()
        super.onDestroy()
    }

    // ---------------- video picking ----------------

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* picker grant for this session is enough */ }
            videoUri = uri
            var name = "video.mp4"
            var size = -1L
            val c: Cursor? = contentResolver.query(uri, null, null, null, null)
            c?.use {
                if (it.moveToFirst()) {
                    val ni = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = it.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = it.getString(ni) ?: name
                    if (si >= 0 && !it.isNull(si)) size = it.getLong(si)
                }
            }
            videoDisplayName = name
            videoSize = size
            videoName.text = if (size > 0) "Picked: $name (${size / 1024} KB)" else "Picked: $name"
            refreshQuickState()
        }
    }

    // ---------------- Forge Link flow ----------------

    private fun baseUrl(): String? {
        var h = hostInput.text.toString().trim()
        if (h.isEmpty()) return null
        if (!h.startsWith("http://") && !h.startsWith("https://")) h = "http://$h"
        return h.trimEnd('/')
    }

    private fun saveHost() {
        prefs().edit().putString("host", hostInput.text.toString().trim()).apply()
    }

    private fun testConnection() {
        val base = baseUrl()
        if (base == null) {
            connStatus.text = "Type the PC address first (e.g. 192.168.1.10:8765)."
            setChip(connChip, "No address", T.errorBg, T.error)
            return
        }
        saveHost()
        connStatus.text = "Checking…"
        setChip(connChip, "Checking…", T.surfaceHi, T.textDim)
        io.execute {
            var ok = false
            val msg = try {
                val conn = URL("$base/api/ping").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val code = conn.responseCode
                val txt = BufferedReader(InputStreamReader(
                    if (code in 200..299) conn.inputStream else conn.errorStream)).readText()
                if (code == 200 && txt.contains("DubVault")) {
                    ok = true
                    "DubVault PC is reachable at $base."
                } else "PC answered (HTTP $code) but it does not look like DubVault."
            } catch (e: Exception) {
                "Cannot reach the PC. Check: same Wi-Fi, the address is right, and DubVault is running on the PC with --host 0.0.0.0. (${e.javaClass.simpleName})"
            }
            runOnUiThread {
                connStatus.text = msg
                if (ok) setChip(connChip, "● Connected", T.successBg, T.success)
                else setChip(connChip, "● Can't reach PC", T.errorBg, T.error)
            }
        }
    }

    private fun startJob() {
        val base = baseUrl()
        val uri = videoUri
        val langs = langChecks.filterValues { it.isChecked }.keys.toList()
        when {
            base == null -> { toast("Type the PC address first."); return }
            uri == null -> { toast("Pick a video first (card 1)."); return }
            langs.isEmpty() -> { toast("Tick at least one language."); return }
        }
        saveHost()
        errorText.text = ""
        resultList.removeAllViews()
        stageList.removeAllViews()
        jobCard.visibility = View.VISIBLE
        jobStatus.text = "Uploading video to your PC…"
        dubButton.isEnabled = false
        uploadBar.visibility = View.VISIBLE
        uploadBar.progress = 0

        val mode = if (modeGroup.checkedRadioButtonId == 1) "clone" else "plain"
        val preset = when (presetSpinner.selectedItemPosition) {
            1 -> "youtube"; 2 -> "shorts"; else -> "original"
        }
        val burn = burnCheck.isChecked
        val source = selectedSource()
        val nameSnapshot = videoDisplayName
        maybeRequestNotificationPermission()
        writeCrumb("forge", "Uploading", false, "$nameSnapshot → ${langs.joinToString()}")

        io.execute {
            try {
                val jobId = uploadVideo(base!!, uri!!, langs, mode, preset, burn, source)
                // Close-proof: the PC holds this job — persist its id so a
                // relaunched app reattaches instead of losing the result.
                try {
                    val j = JSONObject()
                    j.put("jobId", jobId); j.put("base", base); j.put("name", nameSnapshot)
                    j.put("langs", langs.joinToString(","))
                    j.put("ts", System.currentTimeMillis())
                    prefs().edit().putString("forge_job", j.toString()).apply()
                } catch (e: Exception) {}
                writeCrumb("forge", "Dubbing on PC", false, "job $jobId")
                runOnUiThread {
                    uploadBar.visibility = View.GONE
                    jobStatus.text = "On the PC — dubbing… (this can take a while)"
                }
                pollJob(base, jobId)
            } catch (e: Exception) {
                writeCrumb("forge", "Upload failed", false, "${e.message}")
                addHistory("Forge Link", langs.joinToString(", "), nameSnapshot, "failed", null, null)
                runOnUiThread {
                    uploadBar.visibility = View.GONE
                    dubButton.isEnabled = true
                    jobStatus.text = "Upload failed."
                    errorText.text = "Could not send the video to the PC: ${e.message}\n" +
                        "Check the PC address, same Wi-Fi, and that DubVault is running with --host 0.0.0.0."
                }
                showError("Uploading to PC", "Could not send the video to the PC: ${e.message}\n" +
                    "Check the PC address, same Wi-Fi, and that DubVault is running with --host 0.0.0.0.")
            }
        }
    }

    private fun uploadVideo(base: String, uri: Uri, langs: List<String>,
                            mode: String, preset: String, burn: Boolean, source: String): String {
        val boundary = "DubVaultBoundary" + System.currentTimeMillis()
        val conn = URL("$base/api/jobs").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        if (videoSize > 0) conn.setFixedLengthStreamingMode(
            estimateMultipartSize(boundary, langs, mode, preset, burn, source))
        else conn.setChunkedStreamingMode(64 * 1024)

        val out: OutputStream = conn.outputStream
        fun w(s: String) { out.write(s.toByteArray(Charsets.UTF_8)) }
        fun field(name: String, value: String) {
            w("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
        }
        for (l in langs) field("lang", l)
        field("mode", mode)
        field("source", source)
        field("preset", preset)
        if (burn) field("burn", "1")

        w("--$boundary\r\nContent-Disposition: form-data; name=\"video\"; filename=\"$videoDisplayName\"\r\n")
        w("Content-Type: video/mp4\r\n\r\n")
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("cannot open the picked video")
        val buf = ByteArray(64 * 1024)
        var sent = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            sent += n
            if (videoSize > 0) {
                val pct = (sent * 100 / videoSize).toInt()
                runOnUiThread { uploadBar.progress = pct }
            }
        }
        input.close()
        w("\r\n--$boundary--\r\n")
        out.flush()
        out.close()

        val code = conn.responseCode
        val txt = BufferedReader(InputStreamReader(
            if (code in 200..299) conn.inputStream else conn.errorStream)).readText()
        if (code !in 200..299) throw IllegalStateException("PC said HTTP $code: $txt")
        return JSONObject(txt).getString("job_id")
    }

    private fun estimateMultipartSize(boundary: String, langs: List<String>,
                                      mode: String, preset: String, burn: Boolean, source: String): Long {
        var total = 0L
        fun fieldSize(name: String, value: String): Long =
            ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                .toByteArray(Charsets.UTF_8).size.toLong()
        for (l in langs) total += fieldSize("lang", l)
        total += fieldSize("mode", mode)
        total += fieldSize("source", source)
        total += fieldSize("preset", preset)
        if (burn) total += fieldSize("burn", "1")
        total += ("--$boundary\r\nContent-Disposition: form-data; name=\"video\"; filename=\"$videoDisplayName\"\r\n" +
            "Content-Type: video/mp4\r\n\r\n").toByteArray(Charsets.UTF_8).size
        total += videoSize
        total += ("\r\n--$boundary--\r\n").toByteArray(Charsets.UTF_8).size
        return total
    }

    private fun pollJob(base: String, jobId: String) {
        if (polling) return
        polling = true
        io.execute {
            var done = false
            var failCount = 0
            while (!done) {
                try {
                    Thread.sleep(3000)
                } catch (e: InterruptedException) { break }
                try {
                    val conn = URL("$base/api/jobs/$jobId").openConnection() as HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    val code = conn.responseCode
                    val txt = BufferedReader(InputStreamReader(
                        if (code in 200..299) conn.inputStream else conn.errorStream)).readText()
                    if (code != 200) throw IllegalStateException("HTTP $code")
                    val j = JSONObject(txt)
                    failCount = 0
                    val status = j.getString("status")
                    val stages = j.optJSONArray("stages")
                    runOnUiThread {
                        stageList.removeAllViews()
                        if (stages != null) {
                            for (i in 0 until stages.length()) {
                                val s = stages.getJSONObject(i)
                                stageList.addView(body(
                                    (if (s.optBoolean("ok")) "✅ " else "⚠️ ") + s.optString("name")))
                            }
                        }
                        jobStatus.text = when (status) {
                            "queued" -> "Queued on the PC…"
                            "running" -> "Dubbing on the PC…"
                            "done" -> "✅ Done — download your dub(s):"
                            "failed" -> "❌ The PC job failed."
                            else -> status
                        }
                    }
                    if (status == "done") {
                        done = true
                        writeCrumb("forge", "Done", true, "job $jobId")
                        val files = j.getJSONArray("files")
                        runOnUiThread {
                            dubButton.isEnabled = true
                            resultList.removeAllViews()
                            for (i in 0 until files.length()) {
                                val f = files.getJSONObject(i)
                                val path = f.getString("path")
                                if (path.endsWith(".mp4")) {
                                    val b = secondaryButton("⬇️ Download $path")
                                    b.setOnClickListener { downloadResult(base, f.getString("url"), path) }
                                    resultList.addView(b)
                                } else {
                                    resultList.addView(body("Also on PC: $path"))
                                }
                            }
                            if (files.length() == 0) jobStatus.text =
                                "Job finished but the PC reported no files — check the PC job folder."
                        }
                    } else if (status == "failed") {
                        done = true
                        prefs().edit().remove("forge_job").apply()
                        val err = j.optString("error", "job failed")
                        val tail = j.optString("log_tail", "")
                        writeCrumb("forge", "PC job failed", false, err)
                        runOnUiThread {
                            dubButton.isEnabled = true
                            errorText.text = "PC error: $err" +
                                if (tail.isNotEmpty()) "\n\nLast log lines:\n$tail" else ""
                        }
                    }
                } catch (e: Exception) {
                    failCount++
                    if (failCount > 20) {
                        done = true
                        runOnUiThread {
                            dubButton.isEnabled = true
                            jobStatus.text = "Can't reach the PC job right now. It stays saved — " +
                                "reopen the app when the PC is on and DubVault is running, and it will reattach."
                        }
                    } else {
                        runOnUiThread {
                            jobStatus.text = "Lost contact with the PC while polling (${e.javaClass.simpleName}) — still retrying…"
                        }
                    }
                }
            }
            polling = false
        }
    }

    private fun downloadResult(base: String, relUrl: String, name: String) {
        toast("Downloading $name…")
        io.execute {
            try {
                val conn = URL(base + relUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 120000
                val code = conn.responseCode
                if (code != 200) throw IllegalStateException("HTTP $code")
                val uri = conn.inputStream.use { saveStreamToDownloads(name, it) }
                addHistory("Forge Link", name, videoDisplayName, "done", uri.toString(), name)
                notifyResult(name, uri)
                runOnUiThread {
                    toast("Saved to Downloads/DubVault")
                    val open = secondaryButton("▶️ Open $name")
                    open.setOnClickListener { openVideo(uri) }
                    resultList.addView(open)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Download failed: ${e.message}") }
            }
        }
    }

    private fun openVideo(uri: Uri) {
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(uri, "video/mp4")
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) } catch (e: Exception) {
            toast("No video player found — find it in Downloads/DubVault.")
        }
    }

    /** Save a stream into Downloads/DubVault via MediaStore (API 29+);
     *  older devices fall back to the app folder. */
    private fun saveStreamToDownloads(name: String, input: InputStream): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/DubVault")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            val out = contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("cannot open Downloads file")
            input.copyTo(out)
            out.close()
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        val f = File(dir, name)
        val out = java.io.FileOutputStream(f)
        input.copyTo(out)
        out.close()
        return Uri.fromFile(f)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
