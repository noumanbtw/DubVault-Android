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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * DubVault for Android — the phone front-end for the DubVault PC engine.
 *
 * Same-Voice mode works over "Forge Link": the phone uploads the picked
 * video to the DubVault UI running on the owner's PC (same Wi-Fi,
 * started with --host 0.0.0.0), the PC does the full dub (XTTS clone,
 * music/SFX preserved), and the phone polls job stages and downloads
 * the finished MP4 back into Downloads/DubVault.
 *
 * Quick Mode (fully on-device dubbing) is NOT in this build: the card
 * is shown disabled and labelled honestly. Nothing is faked.
 *
 * No cloud, no API keys, no analytics. Designed & Developed by M Nouman.
 */
class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()

    private lateinit var hostInput: EditText
    private lateinit var connStatus: TextView
    private lateinit var videoName: TextView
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

    private var videoUri: Uri? = null
    private var videoDisplayName: String = "video.mp4"
    private var videoSize: Long = -1
    private val langChecks = LinkedHashMap<String, CheckBox>()
    private var polling = false

    // code, display name, honest capability label
    private data class Lang(val code: String, val name: String, val tag: String)
    private val provenClone = listOf(
        Lang("es", "Spanish", "same-voice ✓"),
        Lang("hi", "Hindi", "same-voice ✓"),
        Lang("tr", "Turkish", "same-voice ✓"),
        Lang("fr", "French", "same-voice ✓"),
        Lang("ar", "Arabic", "same-voice ✓"),
    )
    private val plainOnly = listOf(
        Lang("ur", "Urdu", "plain voice only — no same-voice clone yet"),
    )
    private val availableClone = listOf(
        Lang("de", "German", "clone components tested"),
        Lang("it", "Italian", "clone components tested"),
        Lang("pt", "Portuguese", "clone components tested"),
        Lang("ru", "Russian", "clone components tested"),
        Lang("ko", "Korean", "clone components tested"),
        Lang("zh", "Chinese", "clone components tested"),
        Lang("pl", "Polish", "clone components tested"),
        Lang("nl", "Dutch", "clone components tested"),
        Lang("cs", "Czech", "clone components tested"),
        Lang("hu", "Hungarian", "clone components tested"),
    )

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(16), dp(14), dp(16), dp(14))
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#171A21"))
        bg.cornerRadius = dp(12).toFloat()
        bg.setStroke(dp(1), Color.parseColor("#262B36"))
        l.background = bg
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, 0, 0, dp(12))
        l.layoutParams = lp
        return l
    }

    private fun title(text: String, size: Float = 17f): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor("#E8EAF0"))
        t.typeface = Typeface.DEFAULT_BOLD
        return t
    }

    private fun body(text: String, size: Float = 14f): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor("#9AA3B2"))
        return t
    }

    private fun primaryButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 15f
        b.setTextColor(Color.WHITE)
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#4F7CFF"))
        bg.cornerRadius = dp(8).toFloat()
        b.background = bg
        b.setPadding(0, dp(10), 0, dp(10))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(10), 0, 0)
        b.layoutParams = lp
        return b
    }

    private fun ghostButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 14f
        b.setTextColor(Color.parseColor("#8FB0FF"))
        val bg = GradientDrawable()
        bg.setColor(Color.TRANSPARENT)
        bg.cornerRadius = dp(8).toFloat()
        bg.setStroke(dp(1), Color.parseColor("#262B36"))
        b.background = bg
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(8), 0, 0)
        b.layoutParams = lp
        return b
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))

        val header = TextView(this)
        header.text = "🎙️ DubVault"
        header.textSize = 28f
        header.setTextColor(Color.parseColor("#E8EAF0"))
        header.typeface = Typeface.DEFAULT_BOLD
        root.addView(header)
        val sub = body("Same voice, every language — dubbed on your PC, over your Wi-Fi. No cloud, no API keys.")
        root.addView(sub)
        val credit = body("Designed & Developed by M Nouman")
        credit.typeface = Typeface.DEFAULT_BOLD
        root.addView(credit)

        // ---- Card 1: PC connection (Forge Link) ----
        val c1 = card()
        c1.addView(title("1 · Your PC (Forge Link)"))
        c1.addView(body("On the PC, start DubVault with Wi-Fi access:\nui/app.py --host 0.0.0.0  — then type the PC's address here (same Wi-Fi)."))
        hostInput = EditText(this)
        hostInput.hint = "e.g. 192.168.1.10:8765"
        hostInput.setTextColor(Color.parseColor("#E8EAF0"))
        hostInput.setHintTextColor(Color.parseColor("#5A6272"))
        hostInput.setSingleLine(true)
        val prefs = getSharedPreferences("dubvault", MODE_PRIVATE)
        hostInput.setText(prefs.getString("host", ""))
        c1.addView(hostInput)
        val testBtn = ghostButton("Test connection")
        connStatus = body("")
        testBtn.setOnClickListener { testConnection() }
        c1.addView(testBtn)
        c1.addView(connStatus)
        root.addView(c1)

        // ---- Card 2: video ----
        val c2 = card()
        c2.addView(title("2 · Video"))
        val pickBtn = ghostButton("Pick a video")
        pickBtn.setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.type = "video/*"
            i.addCategory(Intent.CATEGORY_OPENABLE)
            startActivityForResult(i, 42)
        }
        c2.addView(pickBtn)
        videoName = body("No video picked yet.")
        c2.addView(videoName)
        root.addView(c2)

        // ---- Card 3: languages + mode ----
        val c3 = card()
        c3.addView(title("3 · Languages"))
        c3.addView(body("Proven — full dub tested on PC:"))
        for (l in provenClone) c3.addView(langRow(l))
        for (l in plainOnly) c3.addView(langRow(l))
        val availHead = body("Available — clone components tested on PC:")
        availHead.setPadding(0, dp(8), 0, 0)
        c3.addView(availHead)
        for (l in availableClone) c3.addView(langRow(l))
        c3.addView(body("Japanese is translation-only on the PC today, so it is not offered here."))
        modeGroup = RadioGroup(this)
        val rbClone = RadioButton(this)
        rbClone.text = "Same-Voice clone (your voice, new language)"
        rbClone.id = 1
        rbClone.setTextColor(Color.parseColor("#E8EAF0"))
        val rbPlain = RadioButton(this)
        rbPlain.text = "Plain (native voice per language)"
        rbPlain.id = 2
        rbPlain.setTextColor(Color.parseColor("#E8EAF0"))
        modeGroup.addView(rbClone)
        modeGroup.addView(rbPlain)
        modeGroup.check(1)
        c3.addView(modeGroup)
        urduNote = body("")
        urduNote.setTextColor(Color.parseColor("#FFC46B"))
        c3.addView(urduNote)
        val presetRow = LinearLayout(this)
        presetRow.orientation = LinearLayout.HORIZONTAL
        presetRow.gravity = Gravity.CENTER_VERTICAL
        presetRow.addView(body("Preset:  "))
        presetSpinner = Spinner(this)
        presetSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Original", "YouTube", "Shorts / Reels (9:16)"))
        presetRow.addView(presetSpinner)
        c3.addView(presetRow)
        burnCheck = CheckBox(this)
        burnCheck.text = "Burn captions into the video"
        burnCheck.setTextColor(Color.parseColor("#E8EAF0"))
        c3.addView(burnCheck)
        root.addView(c3)

        // ---- Card 4: run ----
        val c4 = card()
        c4.addView(title("4 · Dub it"))
        dubButton = primaryButton("Send to PC & dub")
        dubButton.setOnClickListener { startJob() }
        c4.addView(dubButton)
        uploadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        uploadBar.max = 100
        uploadBar.visibility = View.GONE
        c4.addView(uploadBar)
        root.addView(c4)

        // ---- Job status card ----
        jobCard = card()
        jobCard.addView(title("Job on PC"))
        jobStatus = body("Idle.")
        jobCard.addView(jobStatus)
        stageList = LinearLayout(this)
        stageList.orientation = LinearLayout.VERTICAL
        jobCard.addView(stageList)
        resultList = LinearLayout(this)
        resultList.orientation = LinearLayout.VERTICAL
        jobCard.addView(resultList)
        errorText = body("")
        errorText.setTextColor(Color.parseColor("#FF8A8A"))
        jobCard.addView(errorText)
        jobCard.visibility = View.GONE
        root.addView(jobCard)

        // ---- Quick Mode (honest, disabled) ----
        val c5 = card()
        c5.addView(title("Quick Mode (on-device)"))
        c5.addView(body("Dub short clips right on the phone, no PC. The on-device engine is not in this build yet — nothing is faked, the button stays off until it is real."))
        val q = ghostButton("Quick Mode — coming in the next build")
        q.isEnabled = false
        q.alpha = 0.45f
        c5.addView(q)
        root.addView(c5)

        val about = body("DubVault v0.1.0 · Fully local: your video goes only to your own PC on your Wi-Fi.\nDesigned & Developed by M Nouman")
        root.addView(about)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun langRow(l: Lang): CheckBox {
        val cb = CheckBox(this)
        cb.text = "${l.name} — ${l.tag}"
        cb.setTextColor(Color.parseColor("#E8EAF0"))
        cb.textSize = 14f
        cb.setOnCheckedChangeListener { _, _ -> refreshUrduNote() }
        langChecks[l.code] = cb
        return cb
    }

    private fun refreshUrduNote() {
        val ur = langChecks["ur"]?.isChecked == true
        val clone = modeGroup.checkedRadioButtonId == 1
        urduNote.text = if (ur && clone)
            "Note: Urdu has no same-voice clone yet — the PC will use Urdu's plain native voice for it."
        else ""
    }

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
        }
    }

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
            return
        }
        saveHost()
        connStatus.text = "Checking…"
        io.execute {
            val msg = try {
                val conn = URL("$base/api/ping").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val code = conn.responseCode
                val txt = BufferedReader(InputStreamReader(
                    if (code in 200..299) conn.inputStream else conn.errorStream)).readText()
                if (code == 200 && txt.contains("DubVault"))
                    "✅ Connected — DubVault PC is reachable."
                else "PC answered (HTTP $code) but it does not look like DubVault."
            } catch (e: Exception) {
                "❌ Cannot reach the PC. Check: same Wi-Fi, PC address is right, and DubVault is running on the PC with --host 0.0.0.0. (${e.javaClass.simpleName})"
            }
            runOnUiThread { connStatus.text = msg }
        }
    }

    // ---------- Forge Link job flow ----------

    private fun startJob() {
        val base = baseUrl()
        val uri = videoUri
        val langs = langChecks.filterValues { it.isChecked }.keys.toList()
        when {
            base == null -> { toast("Type the PC address first."); return }
            uri == null -> { toast("Pick a video first."); return }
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
        // Fixed-length mode needs the exact byte count; compute the same
        // framing uploadVideo writes. Video bytes dominate.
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
                                val line = body(
                                    (if (s.optBoolean("ok")) "✅ " else "⚠️ ") + s.optString("name"))
                                stageList.addView(line)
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
                                    val b = ghostButton("⬇️ Download $path")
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
                val uri = saveToDownloads(name, conn)
                runOnUiThread {
                    toast("Saved to Downloads/DubVault")
                    val open = ghostButton("▶️ Open $name")
                    open.setOnClickListener {
                        val i = Intent(Intent.ACTION_VIEW)
                        i.setDataAndType(uri, "video/mp4")
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try { startActivity(i) } catch (e: Exception) {
                            toast("No video player found — find it in Downloads/DubVault.")
                        }
                    }
                    resultList.addView(open)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Download failed: ${e.message}") }
            }
        }
    }

    /** Save the stream into Downloads/DubVault via MediaStore (API 29+).
     *  Older devices fall back to the app folder and return its file uri. */
    private fun saveToDownloads(name: String, conn: HttpURLConnection): Uri {
        val input = conn.inputStream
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
            input.close()
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        val f = java.io.File(dir, name)
        val out = java.io.FileOutputStream(f)
        input.copyTo(out)
        out.close()
        input.close()
        return Uri.fromFile(f)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
