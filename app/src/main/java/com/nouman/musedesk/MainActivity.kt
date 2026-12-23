package com.nouman.musedesk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.nouman.musedesk.model.ACCOUNT_COLORS
import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.AccountStore
import com.nouman.musedesk.model.Broadcast
import com.nouman.musedesk.model.PresetCategory
import com.nouman.musedesk.model.ProxyPolicy
import com.nouman.musedesk.model.ProxyType
import com.nouman.musedesk.model.URL_PRESETS
import com.nouman.musedesk.model.UaMode
import com.nouman.musedesk.model.UrlPreset
import com.nouman.musedesk.model.isPlausibleUrl
import com.nouman.musedesk.model.normalizeUrl
import com.nouman.musedesk.ui.Folio
import com.nouman.musedesk.ui.Palette
import com.nouman.musedesk.ui.circleBg
import com.nouman.musedesk.ui.dp
import com.nouman.musedesk.ui.hBox
import com.nouman.musedesk.ui.lastOpenedLabel
import com.nouman.musedesk.ui.margins
import com.nouman.musedesk.ui.matchWrapParams
import com.nouman.musedesk.ui.rippleBg
import com.nouman.musedesk.ui.roundedBg
import com.nouman.musedesk.ui.setPaddingDp
import com.nouman.musedesk.ui.text
import com.nouman.musedesk.ui.vBox
import com.nouman.musedesk.ui.wrapParams
import com.nouman.musedesk.web.WebEngine
import java.io.File

/**
 * MuseDesk for Android — a multi-account studio shell.
 *
 * Each account lives in its own isolated WebView profile (cookies/storage),
 * exactly like muse-desk's Electron session partitions on desktop. The owner
 * signs into each of his own accounts himself inside that account's WebView;
 * this app never asks for, stores, or transmits site credentials.
 *
 * v0.2.0: blank-page hardening + diagnostics, working edit/rename,
 * per-account proxy (applied while the account is active — Android's proxy
 * override is app-wide), Prompt Broadcast to 2–5 accounts, split view.
 * There is no multi-account group voice/video call to embed; broadcast +
 * split are the real equivalents (see About).
 *
 * Single-activity, programmatic Warm Folio UI.
 */
class MainActivity : Activity(), WebEngine.Host {

    private lateinit var store: AccountStore
    private val accounts = ArrayList<Account>()
    private lateinit var palette: Palette
    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())

    private enum class Screen { HOME, ACCOUNT, ADD_EDIT, ABOUT, BROADCAST, SPLIT }
    private var screen = Screen.HOME
    private var currentAccountId: String? = null

    // Account-screen chrome refs (rebuilt per show)
    private var progressBar: ProgressBar? = null
    private var errorBanner: LinearLayout? = null
    private var errorText: TextView? = null
    private var subtitleView: TextView? = null

    // Popup (OAuth) overlay
    private var popupOverlay: FrameLayout? = null
    private var popupWebView: WebView? = null

    // File chooser / web permission plumbing
    private var fileCallback: ValueCallback<Array<Uri>?>? = null
    private var pendingPermission: PermissionRequest? = null

    // Add/edit form state — one holder so rebuilds never lose typed text.
    private class FormState {
        var name: String = ""
        var url: String = ""
        var preset: UrlPreset? = null
        var color: String = Account.DEFAULT_COLOR
        var uaMode: UaMode = UaMode.MOBILE
        var proxyEnabled: Boolean = false
        var proxyType: ProxyType = ProxyType.HTTP
        var proxyHost: String = ""
        var proxyPort: String = ""
        var proxyUsername: String = ""
        var proxyPassword: String = ""
    }
    private var editingAccount: Account? = null
    private var form = FormState()
    // Live field refs for harvesting before a rebuild.
    private var fName: EditText? = null
    private var fUrl: EditText? = null
    private var fProxyHost: EditText? = null
    private var fProxyPort: EditText? = null
    private var fProxyUser: EditText? = null
    private var fProxyPass: EditText? = null

    // Broadcast state
    private val broadcastSelected = LinkedHashSet<String>()
    private var broadcastMessage: String = ""
    private val broadcastResults = LinkedHashMap<String, String>()
    private var broadcastSending = false
    private var broadcastStatusView: TextView? = null

    // Split state
    private var splitTopId: String? = null
    private var splitBottomId: String? = null
    private var splitRatio = 0.5f

    // Blank-page watchdog
    private val watchdog = object : Runnable {
        override fun run() {
            if (screen != Screen.ACCOUNT) return
            val account = currentAccount() ?: return
            val diag = WebEngine.diagnostics(account.id)
            val started = diag.loadStartedAt
            if (started > 0 && !diag.commitVisible &&
                System.currentTimeMillis() - started > 12_000
            ) {
                showError(
                    "Page hasn't painted yet (${diag.progress}%, " +
                        "${diag.currentUrl ?: account.url}). " +
                        (diag.lastError ?: diag.lastHttpError ?: "No error reported by the engine.") +
                        " Tap Retry, or check Diagnostics in the ⋮ menu."
                )
            }
            handler.postDelayed(this, 4_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = Folio.palette(this)
        applyWindowColors()

        val storeFile = File(filesDir, "accounts.json")
        store = AccountStore(storeFile)
        val firstRun = !storeFile.exists()
        // Read before any persist(): saving stamps the current schema.
        val storedSchemaVersion = store.loadSchemaVersion()
        accounts.addAll(store.load())
        if (firstRun && accounts.isEmpty()) {
            accounts.add(
                Account(
                    name = "Muse 1",
                    url = "https://muse.ai",
                    presetLabel = "Muse AI",
                    colorHex = "#2F5D46",
                    uaMode = UaMode.MOBILE,
                )
            )
            persist()
        }

        root = FrameLayout(this)
        setContentView(root)
        showHome()
        maybePromptIdentityReset(storedSchemaVersion)

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        palette = Folio.palette(this)
        applyWindowColors()
        when (screen) {
            Screen.HOME -> showHome()
            Screen.ABOUT -> showAbout()
            Screen.ADD_EDIT -> showAddEdit(editingAccount, keepFormState = true)
            Screen.BROADCAST -> showBroadcast(keepState = true)
            Screen.SPLIT -> showSplit()
            Screen.ACCOUNT -> currentAccount()?.let { showAccount(it) } ?: showHome()
        }
    }

    override fun onPause() {
        super.onPause()
        WebEngine.flushCookies()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        if (isFinishing) WebEngine.destroyAll()
        super.onDestroy()
    }

    @Deprecated("Legacy back path for API < 33; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) handleBack()
    }

    private fun handleBack() {
        if (popupOverlay != null) {
            closePopup()
            return
        }
        when (screen) {
            Screen.ACCOUNT -> {
                val webView = currentAccountId?.let { WebEngine.peek(it) }
                if (webView != null && webView.canGoBack()) webView.goBack()
                else showHome()
            }
            Screen.ADD_EDIT -> {
                val back = editingAccount
                if (back != null && currentAccountId == back.id) showAccount(back)
                else showHome()
            }
            Screen.ABOUT, Screen.BROADCAST, Screen.SPLIT -> showHome()
            Screen.HOME -> finish()
        }
    }

    private fun applyWindowColors() {
        window.statusBarColor = palette.canvas
        window.navigationBarColor = palette.canvas
        val lightBars = if (palette.dark) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = lightBars
    }

    private fun persist() = store.save(accounts)

    /**
     * One-time upgrade prompt (schema v1 -> v2): accounts saved by
     * v<=0.2.0 with Desktop identity render blank/tiny at phone width,
     * and a stored DESKTOP cannot be told apart from an accidental tap on
     * the ⋮ menu's first item — so ask once, never silently override.
     * Either answer persists (stamping schema v2), so it never re-asks.
     */
    private fun maybePromptIdentityReset(storedSchemaVersion: Int) {
        if (!AccountStore.needsIdentityPrompt(storedSchemaVersion, accounts)) return
        val count = accounts.count { it.uaMode == UaMode.DESKTOP }
        AlertDialog.Builder(this)
            .setTitle("Switch to Mobile identity?")
            .setMessage(
                "$count account(s) are set to Desktop browser identity, which " +
                    "can render blank or tiny on a phone. Switch them to Mobile? " +
                    "Desktop stays available any time in Edit or the ⋮ menu."
            )
            .setPositiveButton("Switch to Mobile") { _, _ ->
                val updated = AccountStore.resetDesktopToMobile(accounts)
                accounts.clear()
                accounts.addAll(updated)
                persist()
                showHome()
                toast("Accounts switched to Mobile identity")
            }
            .setNegativeButton("Keep Desktop") { _, _ -> persist() }
            .setCancelable(false)
            .show()
    }

    private fun currentAccount(): Account? =
        accounts.firstOrNull { it.id == currentAccountId }

    private fun accountById(id: String?): Account? =
        accounts.firstOrNull { it.id == id }

    private fun setScreen(view: View, which: Screen) {
        screen = which
        handler.removeCallbacks(watchdog)
        root.removeAllViews()
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        popupOverlay = null
        popupWebView = null
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------- home screen

    private fun showHome() {
        currentAccountId = null
        WebEngine.setCurrent(null)
        WebEngine.setVisible(emptySet())
        WebEngine.applyProxyFor(null)
        val p = palette

        val column = vBox().apply { setPaddingDp(20, 24, 20, 28) }

        val title = SpannableString("MuseDesk").apply {
            setSpan(StyleSpan(Typeface.ITALIC), 4, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(p.accent), 4, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val header = hBox().apply {
            addView(text(title, 32f, p.ink, Folio.serif), wrapParams())
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(chipButton("About", filled = false) { showAbout() }, wrapParams())
        }
        column.addView(header, matchWrapParams())
        column.addView(
            text(
                "Your AI accounts, each in its own folio — signed in separately, switched instantly.",
                14f, p.secondary, Folio.sans,
            ).apply { setLineSpacing(0f, 1.35f) },
            matchWrapParams().margins(this, t = 6),
        )

        if (!WebEngine.multiProfileSupported) {
            column.addView(warningBanner(
                "This phone's WebView doesn't support isolated profiles, so accounts " +
                    "would share one sign-in session. Updating Android System WebView " +
                    "(or Chrome) usually fixes this."
            ), matchWrapParams().margins(this, t = 16))
        }

        // Group actions: broadcast + split (the real "group" tools).
        if (accounts.size >= 2) {
            val actions = hBox().apply {
                addView(
                    chipButton("📣  Broadcast", filled = true) { showBroadcast() },
                    wrapParams().margins(this@MainActivity, r = 10),
                )
                addView(
                    chipButton("▦  Split view", filled = false) { pickSplitAccounts() },
                    wrapParams(),
                )
            }
            column.addView(actions, matchWrapParams().margins(this, t = 18))
            column.addView(
                text(
                    "Broadcast sends one instruction to 2–5 accounts at once. " +
                        "Split shows two accounts together.",
                    12.5f, p.tertiary, Folio.sans,
                ).apply { setLineSpacing(0f, 1.35f) },
                matchWrapParams().margins(this, t = 8),
            )
        }

        column.addView(eyebrow("ACCOUNTS"), matchWrapParams().margins(this, t = 26, b = 10))

        if (accounts.isEmpty()) {
            column.addView(emptyState(), matchWrapParams())
        } else {
            for (account in accounts) {
                column.addView(accountCard(account), matchWrapParams().margins(this, b = 12))
            }
        }

        column.addView(
            primaryButton("+  Add account") { showAddEdit(null) },
            matchWrapParams().margins(this, t = 8),
        )
        column.addView(
            text(
                "You sign into each account yourself, inside its own isolated session. " +
                    "MuseDesk never sees your passwords.",
                12.5f, p.tertiary, Folio.sans, Gravity.CENTER,
            ).apply { setLineSpacing(0f, 1.35f) },
            matchWrapParams().margins(this, t = 16),
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.canvas)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        setScreen(scroll, Screen.HOME)

        // Idle preload: warm the most recently opened account so the first
        // tap paints instantly. One account only — memory stays bounded.
        handler.postDelayed({
            if (screen == Screen.HOME) {
                accounts.filter { it.lastOpenedAt > 0 }
                    .maxByOrNull { it.lastOpenedAt }
                    ?.let { WebEngine.preload(this, it, this) }
            }
        }, 1_500)
    }

    private fun accountCard(account: Account): View {
        val p = palette
        val card = hBox().apply {
            background = rippleBg(p.page, dp(20).toFloat(), p.accentSoft, p.hairline)
            setPaddingDp(16, 16, 10, 16)
            isClickable = true
            setOnClickListener { openAccount(account) }
            setOnLongClickListener { accountMenu(account); true }
        }
        card.addView(avatar(account, 52), wrapParams())

        val texts = vBox().apply {
            addView(text(account.name, 19f, p.ink, Folio.serif), matchWrapParams())
            val meta = listOfNotNull(
                account.presetLabel ?: account.hostLabel,
                lastOpenedLabel(account.lastOpenedAt),
                if (WebEngine.isAlive(account.id)) "open" else null,
                if (account.hasUsableProxy) "proxy" else null,
            ).joinToString("  ·  ")
            addView(
                text(meta, 12.5f, p.secondary, Folio.sans),
                matchWrapParams().margins(this@MainActivity, t = 3),
            )
        }
        card.addView(
            texts,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .margins(this, l = 14),
        )
        card.addView(
            text("⋮", 22f, p.tertiary, Folio.sans, Gravity.CENTER).apply {
                setPaddingDp(10, 6, 10, 6)
                isClickable = true
                setOnClickListener { accountMenu(account) }
            },
            wrapParams(),
        )
        return card
    }

    private fun emptyState(): View {
        val p = palette
        return vBox().apply {
            background = roundedBg(p.page, dp(20).toFloat(), p.hairline)
            setPaddingDp(20, 22, 20, 22)
            addView(text("No folios yet", 19f, p.ink, Folio.serif), matchWrapParams())
            addView(
                text(
                    "Add your first account — Muse AI, ChatGPT, Gemini, or any custom URL. " +
                        "Each one keeps its own sign-in, completely separate from the others.",
                    14f, p.secondary, Folio.sans,
                ).apply { setLineSpacing(0f, 1.4f) },
                matchWrapParams().margins(this@MainActivity, t = 8),
            )
        }
    }

    private fun warningBanner(message: String): View {
        val p = palette
        return text(message, 13f, p.flag, Folio.sansMedium).apply {
            background = roundedBg(p.well, dp(14).toFloat(), p.flag)
            setPaddingDp(14, 12, 14, 12)
            setLineSpacing(0f, 1.35f)
        }
    }

    private fun accountMenu(account: Account) {
        val items = arrayOf(
            "Open",
            "Edit / rename account",
            "Diagnostics",
            "Open in external browser",
            "Clear site data (sign out)",
            "Delete account",
        )
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openAccount(account)
                    1 -> showAddEdit(account)
                    2 -> showDiagnostics(account)
                    3 -> onExternalLink(account.url)
                    4 -> confirmClearData(account)
                    5 -> confirmDelete(account)
                }
            }
            .show()
    }

    private fun showDiagnostics(account: Account) {
        WebEngine.refreshViewSize(account.id)
        val diag = WebEngine.diagnostics(account.id)
        val base = diag.summary(account)
        val dialog = AlertDialog.Builder(this)
            .setTitle("${account.name} — diagnostics")
            .setMessage("$base\n\nProbing page…")
            .setPositiveButton("Reload page") { _, _ ->
                if (WebEngine.peek(account.id) != null) {
                    WebEngine.loadHome(account)
                    if (screen != Screen.ACCOUNT) openAccount(account)
                } else {
                    openAccount(account)
                }
            }
            .setNeutralButton("Load test page") { _, _ ->
                // Isolation test: if example.com renders but the account
                // site doesn't, the plumbing is fine and the site is the
                // problem (and vice versa).
                if (screen != Screen.ACCOUNT) openAccount(account)
                handler.postDelayed(
                    { WebEngine.loadUrl(account, "https://example.com") }, 800,
                )
                toast("Loading example.com in ${account.name}")
            }
            .setNegativeButton("Close", null)
            .show()
        // Live JS probe: title/DOM/viewport — decisive when a page loads
        // to 100% and still shows blank.
        WebEngine.probe(account) { probeText ->
            if (dialog.isShowing) {
                dialog.findViewById<android.widget.TextView>(android.R.id.message)
                    ?.text = "$base\n\n$probeText"
            }
        }
    }

    private fun confirmClearData(account: Account) {
        AlertDialog.Builder(this)
            .setTitle("Clear site data?")
            .setMessage(
                "This signs \"${account.name}\" out and deletes its cookies and site " +
                    "storage. Other accounts are untouched."
            )
            .setPositiveButton("Clear data") { _, _ ->
                WebEngine.clearAccountData(account)
                WebEngine.peek(account.id)?.let { WebEngine.loadHome(account) }
                toast("Signed out of ${account.name}")
                if (screen == Screen.HOME) showHome()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(account: Account) {
        AlertDialog.Builder(this)
            .setTitle("Delete \"${account.name}\"?")
            .setMessage(
                "The account card and its isolated profile — cookies, sign-in, site " +
                    "data — are deleted from this phone. This cannot be undone."
            )
            .setPositiveButton("Delete") { _, _ -> deleteAccount(account) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteAccount(account: Account) {
        WebEngine.destroyAccount(account.id)
        val profileDeleted = WebEngine.deleteProfile(account)
        accounts.removeAll { it.id == account.id }
        broadcastSelected.remove(account.id)
        persist()
        toast(
            if (profileDeleted) "Deleted ${account.name}"
            else "Deleted ${account.name} (profile data will clear on next restart)"
        )
        showHome()
    }

    // ---------------------------------------------------------- shared widgets

    private fun eyebrow(label: String): View =
        text(label, 11f, palette.tertiary, Folio.sansMedium).apply {
            letterSpacing = 0.14f
        }

    private fun avatar(account: Account, sizeDp: Int): View {
        val color = runCatching { Color.parseColor(account.colorHex) }
            .getOrDefault(palette.accent)
        return text(account.initial, sizeDp * 0.42f, Color.WHITE, Folio.serifBold, Gravity.CENTER)
            .apply {
                background = circleBg(color)
                layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            }
    }

    private fun chipButton(label: String, filled: Boolean, onClick: () -> Unit): View {
        val p = palette
        return text(
            label, 13.5f,
            if (filled) p.onAccent else p.accent,
            Folio.sansMedium, Gravity.CENTER,
        ).apply {
            background = rippleBg(
                if (filled) p.accent else p.chip,
                dp(999).toFloat(), p.accentSoft,
                if (filled) null else p.hairline,
            )
            setPaddingDp(16, 9, 16, 9)
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun primaryButton(label: String, onClick: () -> Unit): View {
        val p = palette
        return text(label, 16f, p.onAccent, Folio.sansMedium, Gravity.CENTER).apply {
            background = rippleBg(p.accent, dp(999).toFloat(), p.accentSoft)
            setPaddingDp(20, 15, 20, 15)
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun hairline(): View = View(this).apply {
        setBackgroundColor(palette.hairline)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    // ---------------------------------------------------------- account screen

    private fun openAccount(account: Account) {
        val updated = account.copy(lastOpenedAt = System.currentTimeMillis())
        val idx = accounts.indexOfFirst { it.id == account.id }
        if (idx >= 0) accounts[idx] = updated
        persist()
        WebEngine.updateAccount(updated)
        showAccount(updated)
    }

    private fun showAccount(account: Account) {
        val p = palette
        currentAccountId = account.id
        WebEngine.setCurrent(account.id)
        // Proxy first, then load — the first request must already be routed.
        WebEngine.applyProxyFor(account)

        val column = vBox().apply {
            setBackgroundColor(p.canvas)
            weightSum = 1f
        }

        val topBar = hBox().apply {
            setBackgroundColor(p.page)
            setPaddingDp(8, 10, 10, 10)
            minimumHeight = dp(56)
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(10, 2, 12, 4)
                    isClickable = true
                    setOnClickListener { showHome() }
                },
                wrapParams(),
            )
            addView(avatar(account, 36), wrapParams())
            val titles = vBox().apply {
                addView(text(account.name, 17f, p.ink, Folio.serif), matchWrapParams())
                subtitleView = text(account.hostLabel, 11.5f, p.tertiary, Folio.sans).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                addView(subtitleView, matchWrapParams())
            }
            addView(
                titles,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .margins(this@MainActivity, l = 10),
            )
            addView(chipButton("Reload", filled = false) {
                hideError()
                val existing = WebEngine.peek(account.id)
                if (existing != null && !existing.url.isNullOrBlank() &&
                    existing.url != "about:blank"
                ) existing.reload() else WebEngine.loadHome(account)
            }, wrapParams())
            addView(
                text("⋮", 22f, p.secondary, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(12, 6, 8, 6)
                    isClickable = true
                    setOnClickListener { accountScreenMenu(account) }
                },
                wrapParams(),
            )
        }
        column.addView(topBar, matchWrapParams())
        column.addView(hairline(), matchWrapParams())

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = WebEngine.diagnostics(account.id).progress
            progressTintList = android.content.res.ColorStateList.valueOf(p.accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(p.well)
            visibility = if (progress in 1..99) View.VISIBLE else View.GONE
        }
        column.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)),
        )

        errorText = text("", 13f, p.flag, Folio.sansMedium).apply {
            setLineSpacing(0f, 1.3f)
        }
        errorBanner = hBox().apply {
            setBackgroundColor(p.well)
            setPaddingDp(16, 10, 12, 10)
            visibility = View.GONE
            addView(
                errorText,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(chipButton("Retry", filled = true) {
                hideError()
                if (WebEngine.peek(account.id) != null) WebEngine.loadHome(account)
                else showAccount(account)
            }, wrapParams())
        }
        column.addView(errorBanner, matchWrapParams())

        // WebView stage — attached full-size BEFORE any load is triggered.
        val stage = FrameLayout(this).apply { setBackgroundColor(p.page) }
        val webView = WebEngine.obtain(this, account, this)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.visibility = View.VISIBLE
        stage.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        column.addView(
            stage,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        column.addView(hairline(), matchWrapParams())
        // Explicit switcher height: wrap-content siblings must never be
        // able to starve the weighted stage (owner v0.2.3: stage 720x0,
        // switcher invisible — the column collapsed around the header).
        column.addView(
            switcherBar(account),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)),
        )

        setScreen(column, Screen.ACCOUNT)
        WebEngine.setVisible(setOf(account.id))
        WebEngine.ensureLoaded(account)
        handler.postDelayed(watchdog, 4_000)
    }

    private fun switcherBar(current: Account): View {
        val p = palette
        val row = hBox().apply { setPaddingDp(12, 10, 12, 12) }
        for (account in accounts) {
            val isCurrent = account.id == current.id
            val chip = hBox().apply {
                background = rippleBg(
                    if (isCurrent) p.accentSoft else p.chip,
                    dp(999).toFloat(), p.accentSoft,
                    if (isCurrent) p.accent else p.hairline,
                )
                setPaddingDp(6, 5, 14, 5)
                isClickable = true
                setOnClickListener {
                    if (!isCurrent) openAccount(account)
                }
                addView(avatar(account, 28), wrapParams())
                addView(
                    text(
                        account.name, 13.5f,
                        if (isCurrent) p.accent else p.secondary,
                        Folio.sansMedium,
                    ).apply { maxLines = 1 },
                    wrapParams().margins(this@MainActivity, l = 8),
                )
                if (WebEngine.isAlive(account.id) && !isCurrent) {
                    addView(
                        View(this@MainActivity).apply {
                            background = circleBg(p.accent)
                            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7))
                        },
                        wrapParams().margins(this@MainActivity, l = 7),
                    )
                }
            }
            row.addView(chip, wrapParams().margins(this, r = 8))
        }
        row.addView(
            text("+", 18f, p.accent, Folio.sansMedium, Gravity.CENTER).apply {
                background = rippleBg(p.chip, dp(999).toFloat(), p.accentSoft, p.hairline)
                setPaddingDp(16, 7, 16, 9)
                isClickable = true
                setOnClickListener { showAddEdit(null) }
            },
            wrapParams(),
        )
        return HorizontalScrollView(this).apply {
            setBackgroundColor(p.page)
            isHorizontalScrollBarEnabled = false
            addView(row, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
    }

    private fun accountScreenMenu(account: Account) {
        val desktop = account.uaMode == UaMode.DESKTOP
        val items = arrayOf(
            if (desktop) "Desktop site  ✓" else "Desktop site",
            "Reload",
            "Edit / rename account",
            "Diagnostics",
            "Split with another account",
            "Broadcast to accounts",
            "Clear site data (sign out)",
            "Open in external browser",
            "About MuseDesk",
        )
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleDesktopSite(account)
                    1 -> WebEngine.peek(account.id)?.reload()
                    2 -> showAddEdit(account)
                    3 -> showDiagnostics(account)
                    4 -> pickSplitPartner(account)
                    5 -> showBroadcast(preselect = account.id)
                    6 -> confirmClearData(account)
                    7 -> {
                        val url = WebEngine.peek(account.id)?.url ?: account.url
                        onExternalLink(url)
                    }
                    8 -> showAbout()
                }
            }
            .show()
    }

    private fun toggleDesktopSite(account: Account) {
        val updated = account.copy(
            uaMode = if (account.uaMode == UaMode.DESKTOP) UaMode.MOBILE else UaMode.DESKTOP
        )
        val idx = accounts.indexOfFirst { it.id == account.id }
        if (idx >= 0) accounts[idx] = updated
        persist()
        WebEngine.applyUaMode(updated)
        toast(if (updated.uaMode == UaMode.DESKTOP) "Desktop site on" else "Mobile site on")
        showAccount(updated)
    }

    private fun hideError() {
        errorBanner?.visibility = View.GONE
    }

    private fun showError(message: String) {
        errorText?.text = message
        errorBanner?.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------- split view

    private fun pickSplitAccounts() {
        if (accounts.size < 2) {
            toast("Add a second account first")
            return
        }
        val names = accounts.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Split view — top account")
            .setItems(names) { _, which ->
                val top = accounts[which]
                pickSplitPartner(top)
            }
            .show()
    }

    private fun pickSplitPartner(top: Account) {
        val others = accounts.filter { it.id != top.id }
        if (others.isEmpty()) {
            toast("Add a second account first")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Split with — bottom account")
            .setItems(others.map { it.name }.toTypedArray()) { _, which ->
                splitTopId = top.id
                splitBottomId = others[which].id
                splitRatio = 0.5f
                showSplit()
            }
            .show()
    }

    private fun showSplit() {
        val top = accountById(splitTopId)
        val bottom = accountById(splitBottomId)
        if (top == null || bottom == null) {
            showHome()
            return
        }
        val p = palette
        currentAccountId = top.id
        WebEngine.setCurrent(top.id)
        // Proxy is app-wide: the top account's setting wins in split view.
        WebEngine.applyProxyFor(top)

        val column = vBox().apply {
            setBackgroundColor(p.canvas)
            weightSum = 1f
        }

        val topBar = hBox().apply {
            setBackgroundColor(p.page)
            setPaddingDp(8, 10, 10, 10)
            minimumHeight = dp(56)
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(10, 2, 12, 4)
                    isClickable = true
                    setOnClickListener { showHome() }
                },
                wrapParams(),
            )
            addView(
                text("Split view", 17f, p.ink, Folio.serif),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(chipButton("Swap", filled = false) {
                val t = splitTopId
                splitTopId = splitBottomId
                splitBottomId = t
                showSplit()
            }, wrapParams())
        }
        column.addView(topBar, matchWrapParams())
        column.addView(hairline(), matchWrapParams())

        if (top.hasUsableProxy != bottom.hasUsableProxy ||
            (top.hasUsableProxy && ProxyPolicy.ruleFor(top) != ProxyPolicy.ruleFor(bottom))
        ) {
            column.addView(
                text(
                    "Proxy note: Android applies one proxy app-wide, so ${top.name}'s " +
                        "setting is active for both panes. Swap to use ${bottom.name}'s.",
                    12f, p.secondary, Folio.sans,
                ).apply {
                    setBackgroundColor(p.well)
                    setPaddingDp(14, 8, 14, 8)
                },
                matchWrapParams(),
            )
        }

        val topPane = splitPane(top)
        val bottomPane = splitPane(bottom)
        val topParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, splitRatio,
        )
        val bottomParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f - splitRatio,
        )

        val divider = View(this).apply {
            setBackgroundColor(p.accentSoft)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(18),
            )
        }
        var dragStartY = 0f
        var dragStartRatio = splitRatio
        divider.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartY = event.rawY
                    dragStartRatio = splitRatio
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val total = (column.height - dp(120)).coerceAtLeast(1)
                    val delta = (event.rawY - dragStartY) / total
                    splitRatio = (dragStartRatio + delta).coerceIn(0.2f, 0.8f)
                    topParams.weight = splitRatio
                    bottomParams.weight = 1f - splitRatio
                    topPane.layoutParams = topParams
                    bottomPane.layoutParams = bottomParams
                    v.parent.requestLayout()
                    true
                }
                else -> false
            }
        }

        column.addView(topPane, topParams)
        column.addView(divider)
        column.addView(bottomPane, bottomParams)

        setScreen(column, Screen.SPLIT)
        WebEngine.setVisible(setOf(top.id, bottom.id))
        WebEngine.ensureLoaded(top)
        WebEngine.ensureLoaded(bottom)
    }

    private fun splitPane(account: Account): View {
        val p = palette
        val pane = vBox().apply {
            setBackgroundColor(p.page)
            weightSum = 1f
        }
        val bar = hBox().apply {
            setPaddingDp(10, 7, 8, 7)
            addView(avatar(account, 26), wrapParams())
            addView(
                text(account.name, 14.5f, p.ink, Folio.serif).apply { maxLines = 1 },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .margins(this@MainActivity, l = 8),
            )
            addView(chipButton("Full", filled = false) { openAccount(account) }, wrapParams())
            addView(
                text("⋮", 20f, p.secondary, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(10, 4, 6, 4)
                    isClickable = true
                    setOnClickListener { accountMenu(account) }
                },
                wrapParams(),
            )
        }
        pane.addView(bar, matchWrapParams())
        pane.addView(hairline(), matchWrapParams())
        val stage = FrameLayout(this).apply { setBackgroundColor(p.page) }
        val webView = WebEngine.obtain(this, account, this)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.visibility = View.VISIBLE
        stage.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        pane.addView(
            stage,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return pane
    }

    // --------------------------------------------------------------- broadcast

    private fun showBroadcast(preselect: String? = null, keepState: Boolean = false) {
        if (!keepState) {
            broadcastResults.clear()
            if (preselect != null) {
                broadcastSelected.clear()
                broadcastSelected.add(preselect)
            }
        }
        val p = palette
        val column = vBox().apply { setPaddingDp(20, 20, 20, 28) }

        val header = hBox().apply {
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(2, 2, 14, 4)
                    isClickable = true
                    setOnClickListener { showHome() }
                },
                wrapParams(),
            )
            addView(text("Broadcast", 26f, p.ink, Folio.serif), wrapParams())
        }
        column.addView(header, matchWrapParams())
        column.addView(
            text(
                "One instruction, sent into 2–5 accounts at the same time — like " +
                    "instructing the whole group at once. Each account receives it in " +
                    "its own chat. Sending is best-effort: the result for every " +
                    "account is reported below, honestly.",
                13.5f, p.secondary, Folio.sans,
            ).apply { setLineSpacing(0f, 1.4f) },
            matchWrapParams().margins(this, t = 8),
        )

        column.addView(eyebrow("ACCOUNTS (PICK 2–5)"), matchWrapParams().margins(this, t = 22, b = 10))
        for (account in accounts) {
            val row = hBox().apply {
                background = rippleBg(p.page, dp(16).toFloat(), p.accentSoft, p.hairline)
                setPaddingDp(12, 10, 14, 10)
                isClickable = true
                setOnClickListener {
                    val before = broadcastSelected.size
                    val next = Broadcast.toggle(broadcastSelected, account.id)
                    if (next.size == before && account.id !in broadcastSelected) {
                        toast("Broadcast reaches at most ${Broadcast.MAX_TARGETS} accounts")
                    }
                    broadcastSelected.clear()
                    broadcastSelected.addAll(next)
                    showBroadcast(keepState = true)
                }
                addView(CheckBox(this@MainActivity).apply {
                    isChecked = account.id in broadcastSelected
                    isClickable = false
                }, wrapParams())
                addView(avatar(account, 34), wrapParams().margins(this@MainActivity, l = 8))
                val texts = vBox().apply {
                    addView(text(account.name, 16f, p.ink, Folio.serif), matchWrapParams())
                    addView(
                        text(
                            account.presetLabel ?: account.hostLabel,
                            12f, p.secondary, Folio.sans,
                        ),
                        matchWrapParams(),
                    )
                }
                addView(
                    texts,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .margins(this@MainActivity, l = 10),
                )
                broadcastResults[account.id]?.let { result ->
                    addView(
                        text(result, 12.5f, p.secondary, Folio.sansMedium),
                        wrapParams(),
                    )
                }
            }
            column.addView(row, matchWrapParams().margins(this, b = 10))
        }

        column.addView(eyebrow("INSTRUCTION"), matchWrapParams().margins(this, t = 14, b = 8))
        val messageField = EditText(this).apply {
            hint = "Type one instruction for all selected accounts… (keyboard mic works too)"
            setHintTextColor(p.tertiary)
            setTextColor(p.ink)
            textSize = 15.5f
            typeface = Folio.sans
            background = roundedBg(p.well, dp(14).toFloat(), p.hairline)
            setPaddingDp(16, 14, 16, 14)
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setText(broadcastMessage)
        }
        column.addView(messageField, matchWrapParams())

        broadcastStatusView = text("", 13f, p.secondary, Folio.sansMedium).apply {
            setLineSpacing(0f, 1.35f)
        }
        column.addView(broadcastStatusView, matchWrapParams().margins(this, t = 12))

        column.addView(
            primaryButton(if (broadcastSending) "Sending…" else "Send to selected accounts") {
                if (!broadcastSending) {
                    broadcastMessage = messageField.text.toString()
                    startBroadcast()
                }
            },
            matchWrapParams().margins(this, t = 16),
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.canvas)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        setScreen(scroll, Screen.BROADCAST)
    }

    private fun startBroadcast() {
        val problem = Broadcast.selectionProblem(broadcastSelected, broadcastMessage)
        if (problem != null) {
            toast(problem)
            return
        }
        val targets = accounts.filter { it.id in broadcastSelected }
        broadcastSending = true
        broadcastResults.clear()
        for (t in targets) broadcastResults[t.id] = "Waiting…"
        showBroadcast(keepState = true)

        fun sendNext(index: Int) {
            if (index >= targets.size) {
                broadcastSending = false
                val sent = broadcastResults.values.count { it.startsWith("Sent") }
                broadcastStatusView?.text =
                    "Done — $sent of ${targets.size} sent. " +
                        "Open any account to watch its reply; use Split view to see two at once."
                // Restore proxy for wherever the owner goes next (home=direct).
                WebEngine.applyProxyFor(currentAccount())
                showBroadcast(keepState = true)
                broadcastStatusView?.text =
                    "Done — $sent of ${targets.size} sent. " +
                        "Open any account to watch its reply; use Split view to see two at once."
                return
            }
            val account = targets[index]
            broadcastResults[account.id] = "Sending…"
            broadcastStatusView?.text = "Sending to ${account.name} (${index + 1}/${targets.size})…"
            showBroadcast(keepState = true)
            broadcastStatusView?.text = "Sending to ${account.name} (${index + 1}/${targets.size})…"
            WebEngine.broadcastTo(this, account, broadcastMessage.trim(), this) { token ->
                broadcastResults[account.id] = Broadcast.describeResult(token)
                sendNext(index + 1)
            }
        }
        sendNext(0)
    }

    // ------------------------------------------------------------- popup window

    override fun onShowPopup(popup: WebView, account: Account) {
        closePopup()
        val p = palette
        popupWebView = popup
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(140, 20, 16, 8))
            isClickable = true
        }
        val card = vBox().apply {
            background = roundedBg(p.page, dp(20).toFloat(), p.hairline)
            weightSum = 1f
            val bar = hBox().apply {
                setPaddingDp(16, 12, 10, 12)
                addView(
                    text("${account.name} · sign-in window", 15f, p.ink, Folio.serif),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(chipButton("Close", filled = false) { closePopup() }, wrapParams())
            }
            addView(bar, matchWrapParams())
            addView(hairline(), matchWrapParams())
            (popup.parent as? ViewGroup)?.removeView(popup)
            addView(
                popup,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
        overlay.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ).apply {
                setMargins(dp(14), dp(36), dp(14), dp(36))
            },
        )
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        popupOverlay = overlay
        // Zero-size guard: a popup laid out at zero height paints blank.
        // Repair the params chain, don't just requestLayout (v0.2.4).
        popup.post {
            if (popup.width <= 0 || popup.height <= 0) {
                WebEngine.repairLayout(popup)
                popup.postDelayed({
                    if (popup.width <= 0 || popup.height <= 0) {
                        WebEngine.pinStageHeight(popup)
                    }
                }, 1_500)
            }
        }
    }

    override fun onClosePopup(popup: WebView) {
        if (popup === popupWebView) closePopup()
    }

    private fun closePopup() {
        popupOverlay?.let { root.removeView(it) }
        popupWebView?.let { popup ->
            (popup.parent as? ViewGroup)?.removeView(popup)
            popup.stopLoading()
            popup.destroy()
        }
        popupOverlay = null
        popupWebView = null
    }

    // ---------------------------------------------------------- add / edit screen

    private fun harvestForm() {
        fName?.let { form.name = it.text.toString() }
        fUrl?.let { form.url = it.text.toString() }
        fProxyHost?.let { form.proxyHost = it.text.toString() }
        fProxyPort?.let { form.proxyPort = it.text.toString() }
        fProxyUser?.let { form.proxyUsername = it.text.toString() }
        fProxyPass?.let { form.proxyPassword = it.text.toString() }
    }

    private fun showAddEdit(existing: Account?, keepFormState: Boolean = false) {
        val p = palette
        if (!keepFormState) {
            editingAccount = existing
            form = FormState().apply {
                name = existing?.name ?: ""
                url = existing?.url ?: ""
                preset = existing?.presetLabel?.let { label ->
                    URL_PRESETS.firstOrNull { it.label == label }
                }
                color = existing?.colorHex ?: Account.DEFAULT_COLOR
                uaMode = existing?.uaMode ?: UaMode.MOBILE
                proxyEnabled = existing?.proxyEnabled ?: false
                proxyType = existing?.proxyType ?: ProxyType.HTTP
                proxyHost = existing?.proxyHost ?: ""
                proxyPort = existing?.proxyPort?.takeIf { it > 0 }?.toString() ?: ""
                proxyUsername = existing?.proxyUsername ?: ""
                proxyPassword = existing?.proxyPassword ?: ""
            }
        } else {
            harvestForm()
        }

        val column = vBox().apply { setPaddingDp(20, 20, 20, 28) }

        val header = hBox().apply {
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(2, 2, 14, 4)
                    isClickable = true
                    setOnClickListener { handleBack() }
                },
                wrapParams(),
            )
            addView(
                text(
                    if (existing == null) "Add account" else "Edit account",
                    26f, p.ink, Folio.serif,
                ),
                wrapParams(),
            )
        }
        column.addView(header, matchWrapParams())

        // Name (rename) + URL
        val nameField = formField("Account name — e.g. Muse 2, Work ChatGPT").apply {
            setText(form.name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        fName = nameField
        val urlField = formField("https://…").apply {
            setText(form.url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        fUrl = urlField

        column.addView(eyebrow("NAME — RENAME HERE"), matchWrapParams().margins(this, t = 22, b = 8))
        column.addView(nameField, matchWrapParams())

        column.addView(eyebrow("SERVICE"), matchWrapParams().margins(this, t = 22, b = 4))
        val presetContainer = vBox()
        for (category in PresetCategory.values()) {
            presetContainer.addView(
                text(category.title, 12.5f, p.secondary, Folio.sansMedium),
                matchWrapParams().margins(this, t = 12, b = 8),
            )
            val row = hBox()
            for (preset in URL_PRESETS.filter { it.category == category }) {
                val selected = form.preset?.label == preset.label
                row.addView(
                    presetChip(preset.label, selected) {
                        harvestForm()
                        form.preset = preset
                        form.color = preset.colorHex
                        form.url = preset.url
                        if (form.name.isBlank() ||
                            URL_PRESETS.any { it.label == form.name }
                        ) {
                            form.name = preset.label
                        }
                        showAddEdit(existing, keepFormState = true)
                    },
                    wrapParams().margins(this, r = 8),
                )
            }
            presetContainer.addView(
                HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(row, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ))
                },
                matchWrapParams(),
            )
        }
        presetContainer.addView(
            text("Custom", 12.5f, p.secondary, Folio.sansMedium),
            matchWrapParams().margins(this, t = 12, b = 8),
        )
        presetContainer.addView(
            presetChip("Custom URL", form.preset == null) {
                harvestForm()
                form.preset = null
                showAddEdit(existing, keepFormState = true)
            },
            wrapParams(),
        )
        column.addView(presetContainer, matchWrapParams())

        column.addView(eyebrow("ADDRESS"), matchWrapParams().margins(this, t = 22, b = 8))
        column.addView(urlField, matchWrapParams())

        // Colour swatches
        column.addView(eyebrow("COLOUR"), matchWrapParams().margins(this, t = 22, b = 10))
        val swatchRow = hBox()
        for (hex in ACCOUNT_COLORS) {
            val selected = hex.equals(form.color, ignoreCase = true)
            val swatch = View(this).apply {
                background = if (selected) {
                    android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor(hex))
                        setStroke(dp(3), p.ink)
                    }
                } else circleBg(Color.parseColor(hex))
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                isClickable = true
                setOnClickListener {
                    harvestForm()
                    form.color = hex
                    showAddEdit(existing, keepFormState = true)
                }
            }
            swatchRow.addView(swatch, wrapParams().margins(this, r = 12))
        }
        column.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(swatchRow, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
            },
            matchWrapParams(),
        )

        // Browser identity (UA mode)
        column.addView(eyebrow("BROWSER IDENTITY"), matchWrapParams().margins(this, t = 22, b = 10))
        val uaRow = hBox()
        val uaOptions = listOf(
            UaMode.MOBILE to "Mobile ✓ recommended",
            UaMode.AUTO to "Auto",
            UaMode.DESKTOP to "Desktop",
        )
        for ((mode, label) in uaOptions) {
            uaRow.addView(
                presetChip(label, form.uaMode == mode) {
                    harvestForm()
                    form.uaMode = mode
                    showAddEdit(existing, keepFormState = true)
                },
                wrapParams().margins(this, r = 8),
            )
        }
        column.addView(uaRow, matchWrapParams())
        column.addView(
            text(
                "Mobile (recommended) presents as mobile Chrome so sites render " +
                    "their phone layout. Auto is Mobile plus a Firefox identity on " +
                    "Google sign-in pages so Google accepts the login. Desktop asks " +
                    "for the full desktop layout — on a phone it can render tiny " +
                    "or blank, so only use it if a site truly needs it.",
                12.5f, p.tertiary, Folio.sans,
            ).apply { setLineSpacing(0f, 1.35f) },
            matchWrapParams().margins(this, t = 10),
        )

        // ---- Proxy section ----
        column.addView(eyebrow("PROXY FOR THIS ACCOUNT"), matchWrapParams().margins(this, t = 26, b = 10))
        val proxyToggleRow = hBox().apply {
            background = roundedBg(p.page, dp(16).toFloat(), p.hairline)
            setPaddingDp(16, 12, 16, 12)
            addView(
                vBox().apply {
                    addView(text("Use a proxy", 15.5f, p.ink, Folio.sansMedium), matchWrapParams())
                    addView(
                        text(
                            "Applies while this account is active (Android applies " +
                                "proxy app-wide, so MuseDesk switches it per account).",
                            12.5f, p.secondary, Folio.sans,
                        ).apply { setLineSpacing(0f, 1.35f) },
                        matchWrapParams().margins(this@MainActivity, t = 3),
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(Switch(this@MainActivity).apply {
                isChecked = form.proxyEnabled
                setOnCheckedChangeListener { _, checked ->
                    harvestForm()
                    form.proxyEnabled = checked
                    showAddEdit(existing, keepFormState = true)
                }
            }, wrapParams().margins(this@MainActivity, l = 12))
        }
        column.addView(proxyToggleRow, matchWrapParams())

        if (form.proxyEnabled) {
            val typeRow = hBox()
            for ((type, label) in listOf(ProxyType.HTTP to "HTTP", ProxyType.SOCKS5 to "SOCKS5")) {
                typeRow.addView(
                    presetChip(label, form.proxyType == type) {
                        harvestForm()
                        form.proxyType = type
                        showAddEdit(existing, keepFormState = true)
                    },
                    wrapParams().margins(this, r = 8),
                )
            }
            column.addView(typeRow, matchWrapParams().margins(this, t = 14))
            column.addView(
                text(
                    "HTTP proxies work on every WebView. SOCKS5 depends on the " +
                        "phone's WebView provider — use Test proxy to verify.",
                    12.5f, p.tertiary, Folio.sans,
                ).apply { setLineSpacing(0f, 1.35f) },
                matchWrapParams().margins(this, t = 8),
            )

            val hostField = formField("Proxy host — e.g. 203.0.113.10 or proxy.example.com").apply {
                setText(form.proxyHost)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            fProxyHost = hostField
            val portField = formField("Port — e.g. 8080").apply {
                setText(form.proxyPort)
                inputType = InputType.TYPE_CLASS_NUMBER
            }
            fProxyPort = portField
            val hostPortRow = hBox().apply {
                addView(
                    hostField,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f),
                )
                addView(
                    portField,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .margins(this@MainActivity, l = 10),
                )
            }
            column.addView(hostPortRow, matchWrapParams().margins(this, t = 12))

            val userField = formField("Username (only if the proxy needs one)").apply {
                setText(form.proxyUsername)
                inputType = InputType.TYPE_CLASS_TEXT
            }
            fProxyUser = userField
            val passField = formField("Password (stored only in this app)").apply {
                setText(form.proxyPassword)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            fProxyPass = passField
            column.addView(userField, matchWrapParams().margins(this, t = 10))
            column.addView(passField, matchWrapParams().margins(this, t = 10))

            column.addView(
                chipButton("Test proxy", filled = false) { testFormProxy(existing) },
                wrapParams().margins(this, t = 14),
            )
            if (!WebEngine.proxySupported) {
                column.addView(warningBanner(
                    "This phone's WebView doesn't support proxy override — updating " +
                        "Android System WebView (or Chrome) usually fixes this."
                ), matchWrapParams().margins(this, t = 12))
            }
        } else {
            fProxyHost = null; fProxyPort = null; fProxyUser = null; fProxyPass = null
        }

        column.addView(
            primaryButton(if (existing == null) "Add account" else "Save changes") {
                harvestForm()
                saveAccountForm(existing)
            },
            matchWrapParams().margins(this, t = 26),
        )

        if (existing != null) {
            column.addView(
                text("Delete account", 15f, p.flag, Folio.sansMedium, Gravity.CENTER).apply {
                    background = rippleBg(p.page, dp(999).toFloat(), p.well, p.flag)
                    setPaddingDp(20, 14, 20, 14)
                    isClickable = true
                    setOnClickListener { confirmDelete(existing) }
                },
                matchWrapParams().margins(this, t = 12),
            )
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.canvas)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        setScreen(scroll, Screen.ADD_EDIT)
    }

    /** Builds a throwaway account from the form (for proxy test / save). */
    private fun formAccount(existing: Account?): Account {
        // Allow pasting "host:port" into the host field.
        var host = form.proxyHost.trim()
        var port = ProxyPolicy.parsePort(form.proxyPort) ?: 0
        if (port == 0) {
            ProxyPolicy.parseHostPort(host)?.let { (h, p) ->
                host = h
                port = p
            }
        }
        val base = existing ?: Account(name = form.name, url = normalizeUrl(form.url))
        return base.copy(
            name = form.name.trim().ifBlank { form.preset?.label ?: "Account" },
            url = normalizeUrl(form.url),
            presetLabel = form.preset?.label,
            colorHex = form.color,
            uaMode = form.uaMode,
            proxyEnabled = form.proxyEnabled,
            proxyType = form.proxyType,
            proxyHost = host,
            proxyPort = port,
            proxyUsername = form.proxyUsername.trim(),
            proxyPassword = form.proxyPassword,
        )
    }

    private fun testFormProxy(existing: Account?) {
        harvestForm()
        val candidate = formAccount(existing)
        if (!candidate.hasUsableProxy) {
            toast("Enter a valid proxy host and port first")
            return
        }
        toast("Testing proxy…")
        WebEngine.testProxy(this, candidate, this, restoreTo = currentAccount()) { ok, detail ->
            AlertDialog.Builder(this)
                .setTitle(if (ok) "Proxy works ✓" else "Proxy test failed")
                .setMessage(detail)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun formField(hint: String): EditText {
        val p = palette
        return EditText(this).apply {
            this.hint = hint
            setHintTextColor(p.tertiary)
            setTextColor(p.ink)
            textSize = 15.5f
            typeface = Folio.sans
            background = roundedBg(p.well, dp(14).toFloat(), p.hairline)
            setPaddingDp(16, 14, 16, 14)
            isSingleLine = true
        }
    }

    private fun presetChip(label: String, selected: Boolean, onClick: () -> Unit): View {
        val p = palette
        return text(
            label, 13.5f,
            if (selected) p.onAccent else p.secondary,
            Folio.sansMedium, Gravity.CENTER,
        ).apply {
            background = rippleBg(
                if (selected) p.accent else p.chip,
                dp(999).toFloat(), p.accentSoft,
                if (selected) null else p.hairline,
            )
            setPaddingDp(15, 9, 15, 9)
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun saveAccountForm(existing: Account?) {
        val candidate = formAccount(existing)
        if (!isPlausibleUrl(candidate.url)) {
            toast("That address doesn't look right — check the URL")
            return
        }
        if (candidate.proxyEnabled && !candidate.hasUsableProxy) {
            toast("Proxy is on but host/port aren't valid — fix them or turn proxy off")
            return
        }
        if (existing == null) {
            accounts.add(candidate)
            persist()
            toast("Added ${candidate.name} — tap it to sign in")
            openAccount(candidate)
        } else {
            val idx = accounts.indexOfFirst { it.id == existing.id }
            if (idx >= 0) accounts[idx] = candidate
            persist()
            val uaChanged = existing.uaMode != candidate.uaMode
            val proxyChanged = existing.proxyEnabled != candidate.proxyEnabled ||
                existing.proxyType != candidate.proxyType ||
                existing.proxyHost != candidate.proxyHost ||
                existing.proxyPort != candidate.proxyPort ||
                existing.proxyUsername != candidate.proxyUsername ||
                existing.proxyPassword != candidate.proxyPassword
            val urlChanged = existing.url != candidate.url
            WebEngine.updateAccount(candidate)
            if (uaChanged) WebEngine.applyUaMode(candidate)
            toast("Saved ${candidate.name}")
            if (currentAccountId == candidate.id) {
                if (proxyChanged) {
                    WebEngine.applyProxyFor(candidate) {
                        WebEngine.loadHome(candidate)
                    }
                } else if (urlChanged) {
                    WebEngine.loadHome(candidate)
                }
                showAccount(candidate)
            } else {
                showHome()
            }
        }
    }

    // --------------------------------------------------------------- about screen

    private fun showAbout() {
        val p = palette
        val column = vBox().apply { setPaddingDp(20, 20, 20, 28) }

        val header = hBox().apply {
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(2, 2, 14, 4)
                    isClickable = true
                    setOnClickListener {
                        val current = currentAccount()
                        if (current != null && screen == Screen.ABOUT) showAccount(current)
                        else showHome()
                    }
                },
                wrapParams(),
            )
            addView(text("About MuseDesk", 26f, p.ink, Folio.serif), wrapParams())
        }
        column.addView(header, matchWrapParams())

        fun aboutCard(title: String, body: String) {
            column.addView(
                vBox().apply {
                    background = roundedBg(p.page, dp(20).toFloat(), p.hairline)
                    setPaddingDp(18, 16, 18, 16)
                    addView(text(title, 17f, p.ink, Folio.serif), matchWrapParams())
                    addView(
                        text(body, 14f, p.secondary, Folio.sans).apply {
                            setLineSpacing(0f, 1.45f)
                        },
                        matchWrapParams().margins(this@MainActivity, t = 8),
                    )
                },
                matchWrapParams().margins(this, t = 14),
            )
        }

        aboutCard(
            "What this is",
            "MuseDesk for Android is a multi-account studio for Muse AI and other " +
                "web AIs. Every account runs in its own isolated session — separate " +
                "cookies and storage — so you can stay signed into several accounts " +
                "at once and switch between them instantly, without reloading."
        )
        aboutCard(
            "Group tools: Broadcast + Split",
            "Muse offers no multi-account group voice/video call to embed, so " +
                "MuseDesk does the real equivalents: Broadcast sends one instruction " +
                "into 2–5 accounts at the same time, and Split view shows two " +
                "accounts together so you can watch both reply. Inside a single " +
                "account, camera/mic are forwarded — if the site offers voice chat, " +
                "it works there."
        )
        aboutCard(
            "Per-account proxy",
            "Each account can carry its own proxy (HTTP or SOCKS5, with optional " +
                "username/password). Android applies proxy settings app-wide, so " +
                "MuseDesk applies the active account's proxy while you use it and " +
                "switches as you switch accounts. Use Test proxy in Edit account " +
                "to verify before relying on it."
        )
        aboutCard(
            "Your accounts stay yours",
            "You sign into each account yourself, inside that account's own session. " +
                "MuseDesk never asks for, stores, or transmits your site passwords — " +
                "logins live only in each account's private WebView profile on this " +
                "phone. Proxy passwords you set stay in this app's private storage. " +
                "Deleting an account deletes its profile data with it."
        )
        aboutCard(
            "Credits",
            "Based on MuseDesk by Uki1206 (github.com/Uki1206/muse-desk), used " +
                "under the MIT License — preset list, Warm Folio design language, " +
                "and smart sign-in user-agent switching come from the original. " +
                "Android build by M Nouman.\n\nVersion 0.2.0"
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.canvas)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        setScreen(scroll, Screen.ABOUT)
    }

    // ------------------------------------------------------------- Host plumbing

    override fun activityContext() = this

    override fun onProgress(accountId: String, progress: Int) {
        if (accountId != currentAccountId || screen != Screen.ACCOUNT) return
        progressBar?.apply {
            this.progress = progress
            visibility = if (progress in 1..99) View.VISIBLE else View.GONE
        }
    }

    override fun onPageTitle(accountId: String, title: String?) {
        if (accountId != currentAccountId || screen != Screen.ACCOUNT) return
        val account = currentAccount() ?: return
        subtitleView?.text = title?.takeIf { it.isNotBlank() } ?: account.hostLabel
    }

    override fun onMainFrameError(accountId: String, description: String) {
        if (accountId != currentAccountId || screen != Screen.ACCOUNT) return
        val diag = WebEngine.diagnostics(accountId)
        showError(
            "Couldn't load the page ($description). " +
                "${diag.currentUrl ?: ""} Check the connection and tap Retry."
        )
    }

    override fun onLoadStateChanged(accountId: String) {
        if (accountId != currentAccountId || screen != Screen.ACCOUNT) return
        val diag = WebEngine.diagnostics(accountId)
        if (diag.commitVisible) hideError()
        // HTTP errors on the main frame with nothing painted: name it.
        if (!diag.commitVisible && diag.pageFinished && diag.lastHttpError != null) {
            showError("The site answered with ${diag.lastHttpError}. Tap Retry, or check Diagnostics in the ⋮ menu.")
        }
    }

    override fun onRendererGone(accountId: String) {
        if (accountId == currentAccountId && screen == Screen.ACCOUNT) {
            showError("The page engine restarted (memory). Tap Retry to reload this account — your sign-in is safe.")
        }
    }

    override fun onShowFileChooser(
        params: WebChromeClient.FileChooserParams,
        callback: ValueCallback<Array<Uri>?>,
    ): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback

        val accept = params.acceptTypes?.filter { it.isNotBlank() }.orEmpty()
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = when {
                accept.isEmpty() -> "*/*"
                accept.size == 1 -> accept[0]
                else -> "*/*"
            }
            if (accept.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
            }
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        return try {
            startActivityForResult(
                Intent.createChooser(intent, "Choose a file"),
                REQ_FILE_CHOOSER,
            )
            true
        } catch (e: Exception) {
            fileCallback = null
            callback.onReceiveValue(null)
            toast("No file picker available")
            false
        }
    }

    override fun onWebPermissionRequest(request: PermissionRequest) {
        // Only grant camera/mic to secure origins, and only with the
        // matching Android runtime permission actually granted by the user.
        if (request.origin?.scheme != "https") {
            request.deny()
            return
        }
        val wanted = request.resources.toSet()
        val androidPerms = ArrayList<String>()
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in wanted) {
            androidPerms.add(Manifest.permission.CAMERA)
        }
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in wanted) {
            androidPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (androidPerms.isEmpty()) {
            request.deny()
            return
        }
        val missing = androidPerms.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            request.grant(request.resources)
        } else {
            pendingPermission?.deny()
            pendingPermission = request
            requestPermissions(missing.toTypedArray(), REQ_WEB_PERMISSION)
        }
    }

    override fun onDownload(
        account: Account,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
    ) {
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(fileName)
                setDescription("Downloading from ${account.name}")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setMimeType(mimeType)
                WebEngine.cookieFor(account, url)?.let { addRequestHeader("Cookie", it) }
                userAgent?.let { addRequestHeader("User-Agent", it) }
            }
            val dm = getSystemService(DownloadManager::class.java)
            dm.enqueue(request)
            toast("Downloading $fileName")
        } catch (e: Exception) {
            toast("Download failed — opening in browser instead")
            onExternalLink(url)
        }
    }

    override fun onExternalLink(url: String) {
        try {
            val intent = if (url.startsWith("intent://")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    component = null
                    selector = null
                }
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            startActivity(intent)
        } catch (e: Exception) {
            val fallback = runCatching {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                    .getStringExtra("browser_fallback_url")
            }.getOrNull()
            if (fallback != null) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback))) }
                    .onFailure { toast("No app found for this link") }
            } else {
                toast("No app found for this link")
            }
        }
    }

    @Deprecated("startActivityForResult result path (file chooser)")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_CHOOSER) return
        val callback = fileCallback
        fileCallback = null
        if (callback == null) return
        if (resultCode != RESULT_OK || data == null) {
            callback.onReceiveValue(null)
            return
        }
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_WEB_PERMISSION) return
        val request = pendingPermission
        pendingPermission = null
        if (request == null) return
        val granted = permissions.filterIndexed { i, _ ->
            grantResults.getOrElse(i) { PackageManager.PERMISSION_DENIED } ==
                PackageManager.PERMISSION_GRANTED
        }.toSet()
        val grantResources = request.resources.filter { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    Manifest.permission.CAMERA in granted ||
                        checkSelfPermission(Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    Manifest.permission.RECORD_AUDIO in granted ||
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }
        if (grantResources.isEmpty()) request.deny()
        else request.grant(grantResources.toTypedArray())
    }

    companion object {
        private const val REQ_FILE_CHOOSER = 4101
        private const val REQ_WEB_PERMISSION = 4102
    }
}
