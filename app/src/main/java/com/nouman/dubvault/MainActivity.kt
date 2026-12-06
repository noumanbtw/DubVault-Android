package com.nouman.dubvault

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.nouman.dubvault.quick.QuickDub
import com.nouman.dubvault.quick.QuickModels
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * DubVault for Android — two ways to dub, both fully local:
 *
 *  1. **Forge Link (Same-Voice):** the phone uploads the picked video to
 *     the DubVault engine on the owner's PC (same Wi-Fi), the PC does
 *     the full dub (XTTS same-voice clone, music/SFX preserved), and
 *     the phone downloads the finished MP4 into Downloads/DubVault.
 *  2. **Quick Mode (on-device):** the whole dub happens on the phone —
 *     Whisper ASR + Opus-MT translation + Piper voice via sherpa-onnx /
 *     ONNX Runtime. The voice is the target language's own phone voice,
 *     NOT the speaker's; the UI says so, plainly, before you start.
 *
 * No cloud, no API keys, no analytics. Designed & Developed by M Nouman.
 *
 * UI: one design system for the whole app — Material-3-shaped dark
 * theme derived from the DubVault seed blue, 8dp spacing grid, 16dp
 * card radius, ≥48dp touch targets, explicit empty/loading/error
 * states on every card.
 */
class MainActivity : Activity() {

    // ---------------- design tokens (single source of truth) ----------------
    private object T {
        val bg = Color.parseColor("#0B0E13")
        val surface = Color.parseColor("#14181F")
        val surfaceHi = Color.parseColor("#1C212B")
        val outline = Color.parseColor("#2A303C")
        val text = Color.parseColor("#E8EAF0")
        val textDim = Color.parseColor("#A7B0C0")
        val textFaint = Color.parseColor("#626B7D")
        val primary = Color.parseColor("#4F7CFF")
        val primaryContainer = Color.parseColor("#22335C")
        val onPrimaryContainer = Color.parseColor("#B9CCFF")
        val success = Color.parseColor("#6BD99A")
        val successBg = Color.parseColor("#14351F")
        val error = Color.parseColor("#FF8A8A")
        val errorBg = Color.parseColor("#3A1D1D")
        val warning = Color.parseColor("#FFC46B")
    }

    private val io = Executors.newSingleThreadExecutor()
    private val quickIo = Executors.newSingleThreadExecutor()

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
    private lateinit var burnCheck: CheckBox
    private lateinit var modeGroup: RadioGroup
    private val langChecks = LinkedHashMap<String, CheckBox>()
    private var polling = false

    // quick mode
    private lateinit var quickLangGroup: RadioGroup
    private lateinit var quickModelStatus: TextView
    private lateinit var quickDownloadBtn: Button
    private lateinit var quickDownloadBar: ProgressBar
    private lateinit var quickDubBtn: Button
    private lateinit var quickStage: TextView
    private lateinit var quickBar: ProgressBar
    private lateinit var quickResultList: LinearLayout
    private lateinit var quickError: TextView
    private var quickDownloading = false
    private var quickRunning = false

    private data class Lang(val code: String, val name: String, val tag: String)
    private val provenClone = listOf(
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

    // ---------------- small view builders ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) g.setStroke(dp(1), strokeColor)
        return g
    }

    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(18), dp(16), dp(18), dp(16))
        l.background = rounded(T.surface, 16, T.outline)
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
            badge.typeface = Typeface.DEFAULT_BOLD
            badge.gravity = Gravity.CENTER
            badge.background = rounded(T.primary, 10)
            val blp = LinearLayout.LayoutParams(dp(26), dp(26))
            blp.setMargins(0, 0, dp(10), 0)
            badge.layoutParams = blp
            row.addView(badge)
        }
        val t = TextView(this)
        t.text = titleText
        t.textSize = 17f
        t.setTextColor(T.text)
        t.typeface = Typeface.DEFAULT_BOLD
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
        b.typeface = Typeface.DEFAULT_BOLD
        b.setTextColor(Color.WHITE)
        b.background = rounded(T.primary, 12)
        b.minHeight = dp(52)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(12), 0, 0)
        b.layoutParams = lp
        return b
    }

    private fun secondaryButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 14f
        b.setTextColor(T.onPrimaryContainer)
        b.background = rounded(T.surfaceHi, 12, T.outline)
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
        t.typeface = Typeface.DEFAULT_BOLD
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
        cb.minHeight = dp(44)
        return cb
    }

    private fun styledRadio(text: String, id: Int): RadioButton {
        val rb = RadioButton(this)
        rb.text = text
        rb.id = id
        rb.textSize = 14.5f
        rb.setTextColor(T.text)
        rb.minHeight = dp(44)
        return rb
    }

    // ---------------- onCreate ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = T.bg

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(20), dp(20), dp(20))
        root.setBackgroundColor(T.bg)

        // ---- header ----
        val headRow = LinearLayout(this)
        headRow.orientation = LinearLayout.HORIZONTAL
        headRow.gravity = Gravity.CENTER_VERTICAL
        val logo = TextView(this)
        logo.text = "🎙"
        logo.textSize = 22f
        logo.gravity = Gravity.CENTER
        logo.background = rounded(T.primaryContainer, 12)
        logo.layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        headRow.addView(logo)
        val headTexts = LinearLayout(this)
        headTexts.orientation = LinearLayout.VERTICAL
        headTexts.setPadding(dp(12), 0, 0, 0)
        val appName = TextView(this)
        appName.text = "DubVault"
        appName.textSize = 26f
        appName.setTextColor(T.text)
        appName.typeface = Typeface.DEFAULT_BOLD
        headTexts.addView(appName)
        headTexts.addView(caption("Your video, speaking every language — fully local."))
        headRow.addView(headTexts)
        root.addView(headRow)
        val credit = caption("Designed & Developed by M Nouman")
        credit.typeface = Typeface.DEFAULT_BOLD
        credit.setPadding(dp(58), dp(2), 0, 0)
        root.addView(credit)
        spacer(root, 16)

        // ---- Card: video (shared by both modes) ----
        val cVideo = card()
        sectionHeader(cVideo, "1", "Video", "One video, two ways to dub it — pick once, use either mode below.")
        val pickBtn = secondaryButton("Pick a video")
        pickBtn.setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.type = "video/*"
            i.addCategory(Intent.CATEGORY_OPENABLE)
            startActivityForResult(i, 42)
        }
        cVideo.addView(pickBtn)
        videoName = body("No video picked yet.")
        videoName.setPadding(0, dp(8), 0, 0)
        cVideo.addView(videoName)
        root.addView(cVideo)

        buildForgeCard(root)
        buildQuickCard(root)

        val about = caption("DubVault v0.2.0 · No cloud, no API keys, no analytics — " +
            "Forge Link talks only to your own PC; Quick Mode never leaves the phone.\n" +
            "Designed & Developed by M Nouman")
        root.addView(about)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(T.bg)
        scroll.addView(root)
        setContentView(scroll)
        refreshQuickState()
    }

    // ---------------- Forge Link card ----------------

    private fun buildForgeCard(root: LinearLayout) {
        val c = card()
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
        hostInput.setPadding(dp(12), dp(10), dp(12), dp(10))
        hostInput.background = rounded(T.surfaceHi, 10, T.outline)
        val prefs = getSharedPreferences("dubvault", MODE_PRIVATE)
        hostInput.setText(prefs.getString("host", ""))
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
        c.addView(body("Languages").apply { setTextColor(T.text); typeface = Typeface.DEFAULT_BOLD })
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

    // ---------------- Quick Mode card ----------------

    private fun buildQuickCard(root: LinearLayout) {
        val c = card()
        sectionHeader(c, "3", "Quick Mode — dub on this phone",
            "No PC needed. The phone transcribes, translates and speaks the dub itself, " +
            "in the language's own phone voice — not the speaker's voice. For the speaker's " +
            "real voice, use Forge Link above.")
        spacer(c, 6)
        c.addView(body("How it sounds: the original audio is turned down under each dubbed " +
            "line (not removed), so music and effects stay — lowered, not separated. " +
            "Clips up to 2½ minutes, English speech."))
        spacer(c, 8)

        quickLangGroup = RadioGroup(this)
        quickLangGroup.orientation = RadioGroup.HORIZONTAL
        val rbEs = styledRadio("Spanish", 11)
        val rbHi = styledRadio("Hindi", 12)
        quickLangGroup.addView(rbEs)
        quickLangGroup.addView(rbHi)
        quickLangGroup.check(11)
        quickLangGroup.setOnCheckedChangeListener { _, _ -> refreshQuickState() }
        c.addView(quickLangGroup)

        quickModelStatus = body("")
        c.addView(quickModelStatus)
        quickDownloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        quickDownloadBar.max = 100
        quickDownloadBar.visibility = View.GONE
        c.addView(quickDownloadBar)
        quickDownloadBtn = secondaryButton("Download models")
        quickDownloadBtn.setOnClickListener { startModelDownload() }
        c.addView(quickDownloadBtn)

        quickDubBtn = primaryButton("Dub on this phone")
        quickDubBtn.setOnClickListener { startQuickDub() }
        c.addView(quickDubBtn)
        quickBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        quickBar.max = 100
        quickBar.visibility = View.GONE
        c.addView(quickBar)
        quickStage = body("")
        c.addView(quickStage)
        quickResultList = LinearLayout(this)
        quickResultList.orientation = LinearLayout.VERTICAL
        c.addView(quickResultList)
        quickError = body("")
        quickError.setTextColor(T.error)
        c.addView(quickError)
        spacer(c, 6)
        c.addView(caption("Urdu is not in Quick Mode yet: no proven offline English→Urdu " +
            "translation model exists to ship honestly. Forge Link dubs Urdu on the PC today."))
        root.addView(c)
    }

    private fun quickPack(): QuickModels.LangPack =
        QuickModels.lang(if (quickLangGroup.checkedRadioButtonId == 12) "hi" else "es")

    private fun refreshQuickState() {
        if (!::quickModelStatus.isInitialized) return
        val pack = quickPack()
        val ready = QuickModels.ready(this, pack)
        val sharedReady = QuickModels.sharedReady(this)
        val needBytes = (if (sharedReady) 0 else QuickModels.sharedBytes) +
            if (QuickModels.langReady(this, pack)) 0 else pack.totalBytes
        quickModelStatus.text = when {
            ready -> "✅ Models ready on this phone — ${pack.displayName} Quick Mode can run offline."
            quickDownloading -> "Downloading models…"
            else -> "One-time model download for ${pack.displayName}: " +
                "${QuickModels.mb(needBytes)} (shared speech pack " +
                "${QuickModels.mb(QuickModels.sharedBytes)} + ${pack.displayName} " +
                "${QuickModels.mb(pack.totalBytes)}). Wi-Fi recommended; " +
                "models are stored on the phone and work offline afterwards."
        }
        quickDownloadBtn.visibility = if (ready || quickDownloading) View.GONE else View.VISIBLE
        quickDubBtn.isEnabled = ready && !quickRunning && videoUri != null
        quickDubBtn.alpha = if (quickDubBtn.isEnabled) 1f else 0.45f
    }

    private fun startModelDownload() {
        val pack = quickPack()
        quickDownloading = true
        quickError.text = ""
        quickDownloadBar.visibility = View.VISIBLE
        quickDownloadBar.progress = 0
        refreshQuickState()
        quickIo.execute {
            try {
                QuickModels.download(this, pack) { done, total ->
                    runOnUiThread {
                        if (total > 0) quickDownloadBar.progress = (done * 100 / total).toInt()
                        quickModelStatus.text = "Downloading models… ${QuickModels.mb(done)} of ${QuickModels.mb(total)}"
                    }
                }
                runOnUiThread {
                    quickDownloading = false
                    quickDownloadBar.visibility = View.GONE
                    toast("Models ready — ${pack.displayName} Quick Mode is unlocked.")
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

    private fun startQuickDub() {
        val uri = videoUri
        if (uri == null) { toast("Pick a video first (card 1)."); return }
        val pack = quickPack()
        quickRunning = true
        quickError.text = ""
        quickResultList.removeAllViews()
        quickBar.visibility = View.VISIBLE
        quickBar.progress = 0
        quickStage.text = "Starting…"
        refreshQuickState()
        quickIo.execute {
            try {
                val out = QuickDub(this).run(uri, pack,
                    onStage = { s -> runOnUiThread { quickStage.text = s } },
                    onProgress = { p -> runOnUiThread { quickBar.progress = p } })
                val name = "DubVault_${pack.code.uppercase()}_quick_" +
                    videoDisplayName.substringBeforeLast('.') + ".mp4"
                val savedUri = out.inputStream().use { saveStreamToDownloads(name, it) }
                out.delete()
                runOnUiThread {
                    quickRunning = false
                    quickBar.visibility = View.GONE
                    quickStage.text = "✅ Done — saved to Downloads/DubVault"
                    val open = secondaryButton("▶️ Open $name")
                    open.setOnClickListener { openVideo(savedUri) }
                    quickResultList.addView(open)
                    refreshQuickState()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    quickRunning = false
                    quickBar.visibility = View.GONE
                    quickStage.text = ""
                    quickError.text = "Quick Mode stopped: ${e.message}"
                    refreshQuickState()
                }
            }
        }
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
        getSharedPreferences("dubvault", MODE_PRIVATE).edit()
            .putString("host", hostInput.text.toString().trim()).apply()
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

        io.execute {
            try {
                val jobId = uploadVideo(base!!, uri!!, langs, mode, preset, burn)
                runOnUiThread {
                    uploadBar.visibility = View.GONE
                    jobStatus.text = "On the PC — dubbing… (this can take a while)"
                }
                pollJob(base, jobId)
            } catch (e: Exception) {
                runOnUiThread {
                    uploadBar.visibility = View.GONE
                    dubButton.isEnabled = true
                    jobStatus.text = "Upload failed."
                    errorText.text = "Could not send the video to the PC: ${e.message}\n" +
                        "Check the PC address, same Wi-Fi, and that DubVault is running with --host 0.0.0.0."
                }
            }
        }
    }

    private fun uploadVideo(base: String, uri: Uri, langs: List<String>,
                            mode: String, preset: String, burn: Boolean): String {
        val boundary = "DubVaultBoundary" + System.currentTimeMillis()
        val conn = URL("$base/api/jobs").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        if (videoSize > 0) conn.setFixedLengthStreamingMode(
            estimateMultipartSize(boundary, langs, mode, preset, burn))
        else conn.setChunkedStreamingMode(64 * 1024)

        val out: OutputStream = conn.outputStream
        fun w(s: String) { out.write(s.toByteArray(Charsets.UTF_8)) }
        fun field(name: String, value: String) {
            w("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
        }
        for (l in langs) field("lang", l)
        field("mode", mode)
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
                                      mode: String, preset: String, burn: Boolean): Long {
        var total = 0L
        fun fieldSize(name: String, value: String): Long =
            ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                .toByteArray(Charsets.UTF_8).size.toLong()
        for (l in langs) total += fieldSize("lang", l)
        total += fieldSize("mode", mode)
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
                        val err = j.optString("error", "job failed")
                        val tail = j.optString("log_tail", "")
                        runOnUiThread {
                            dubButton.isEnabled = true
                            errorText.text = "PC error: $err" +
                                if (tail.isNotEmpty()) "\n\nLast log lines:\n$tail" else ""
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        jobStatus.text = "Lost contact with the PC while polling (${e.javaClass.simpleName}) — still retrying…"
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
