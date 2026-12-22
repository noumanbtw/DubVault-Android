package com.nouman.musedesk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Toast
import com.nouman.musedesk.model.ACCOUNT_COLORS
import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.AccountStore
import com.nouman.musedesk.model.PresetCategory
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
 * this app never asks for, stores, or transmits credentials.
 *
 * Single-activity, programmatic Warm Folio UI. Screens: account home,
 * account WebView (with instant switcher bar), add/edit account, about.
 */
class MainActivity : Activity(), WebEngine.Host {

    private lateinit var store: AccountStore
    private val accounts = ArrayList<Account>()
    private lateinit var palette: Palette
    private lateinit var root: FrameLayout

    private enum class Screen { HOME, ACCOUNT, ADD_EDIT, ABOUT }
    private var screen = Screen.HOME
    private var currentAccountId: String? = null

    // Account-screen chrome refs (rebuilt per show)
    private var progressBar: ProgressBar? = null
    private var errorBanner: LinearLayout? = null
    private var errorText: android.widget.TextView? = null
    private var subtitleView: android.widget.TextView? = null

    // Popup (OAuth) overlay
    private var popupOverlay: FrameLayout? = null
    private var popupWebView: WebView? = null

    // File chooser / web permission plumbing
    private var fileCallback: ValueCallback<Array<Uri>?>? = null
    private var pendingPermission: PermissionRequest? = null

    // Add/edit form state
    private var editingAccount: Account? = null
    private var formPreset: UrlPreset? = null
    private var formColor: String = Account.DEFAULT_COLOR
    private var formUaMode: UaMode = UaMode.AUTO

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = Folio.palette(this)
        applyWindowColors()

        val storeFile = File(filesDir, "accounts.json")
        store = AccountStore(storeFile)
        val firstRun = !storeFile.exists()
        accounts.addAll(store.load())
        if (firstRun && accounts.isEmpty()) {
            // muse-desk starts with Muse 1 / Muse 2; seed one Muse folio.
            accounts.add(
                Account(
                    name = "Muse 1",
                    url = "https://muse.ai",
                    presetLabel = "Muse AI",
                    colorHex = "#2F5D46",
                )
            )
            persist()
        }

        root = FrameLayout(this)
        setContentView(root)
        showHome()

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
        // Rebuild the visible screen in the new palette; WebViews (and their
        // sessions) are kept alive in WebEngine and simply re-attached.
        when (screen) {
            Screen.HOME -> showHome()
            Screen.ABOUT -> showAbout()
            Screen.ADD_EDIT -> showAddEdit(editingAccount, keepFormState = true)
            Screen.ACCOUNT -> currentAccount()?.let { showAccount(it, touchOpened = false) }
                ?: showHome()
        }
    }

    override fun onPause() {
        super.onPause()
        WebEngine.flushCookies()
    }

    override fun onDestroy() {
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
            Screen.ADD_EDIT, Screen.ABOUT -> showHome()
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

    private fun currentAccount(): Account? =
        accounts.firstOrNull { it.id == currentAccountId }

    private fun setScreen(view: View, which: Screen) {
        screen = which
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
        val p = palette

        val column = vBox().apply {
            setPaddingDp(20, 24, 20, 28)
        }

        // Header: Muse*Desk* — one italic accent word, Warm Folio style.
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
        val items = arrayOf("Open", "Edit account", "Clear site data (sign out)", "Delete account")
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openAccount(account)
                    1 -> showAddEdit(account)
                    2 -> confirmClearData(account)
                    3 -> confirmDelete(account)
                }
            }
            .show()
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
                WebEngine.peek(account.id)?.loadUrl(account.url)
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
        val wasCurrent = currentAccountId == account.id
        WebEngine.destroyAccount(account.id)
        val profileDeleted = WebEngine.deleteProfile(account)
        accounts.removeAll { it.id == account.id }
        persist()
        toast(
            if (profileDeleted) "Deleted ${account.name}"
            else "Deleted ${account.name} (profile data will clear on next restart)"
        )
        if (wasCurrent || screen != Screen.HOME) showHome() else showHome()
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

    // ---------------------------------------------------------- account screen

    private fun openAccount(account: Account) {
        val updated = account.copy(lastOpenedAt = System.currentTimeMillis())
        val idx = accounts.indexOfFirst { it.id == account.id }
        if (idx >= 0) accounts[idx] = updated
        persist()
        WebEngine.updateAccount(updated)
        showAccount(updated, touchOpened = false)
    }

    private fun showAccount(account: Account, touchOpened: Boolean) {
        if (touchOpened) {
            openAccount(account)
            return
        }
        val p = palette
        currentAccountId = account.id
        WebEngine.setCurrent(account.id)

        val column = vBox().apply { setBackgroundColor(p.canvas) }

        // Top bar
        val topBar = hBox().apply {
            setBackgroundColor(p.page)
            setPaddingDp(8, 10, 10, 10)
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
                WebEngine.peek(account.id)?.reload()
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

        // Progress
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(p.accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(p.well)
            visibility = View.GONE
        }
        column.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)),
        )

        // Error banner (hidden until a main-frame load fails)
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
                val existing = WebEngine.peek(account.id)
                if (existing != null) existing.reload()
                else showAccount(account, touchOpened = false)
            }, wrapParams())
        }
        column.addView(errorBanner, matchWrapParams())

        // WebView stage
        val stage = FrameLayout(this).apply { setBackgroundColor(p.page) }
        val webView = WebEngine.obtain(this, account, this)
        (webView.parent as? ViewGroup)?.removeView(webView)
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

        // Instant account switcher
        column.addView(hairline(), matchWrapParams())
        column.addView(switcherBar(account), matchWrapParams())

        setScreen(column, Screen.ACCOUNT)
    }

    private fun hairline(): View = View(this).apply {
        setBackgroundColor(palette.hairline)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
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
            "Edit account",
            "Clear site data (sign out)",
            "Open in browser",
            "About MuseDesk",
        )
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleDesktopSite(account)
                    1 -> WebEngine.peek(account.id)?.reload()
                    2 -> showAddEdit(account)
                    3 -> confirmClearData(account)
                    4 -> {
                        val url = WebEngine.peek(account.id)?.url ?: account.url
                        onExternalLink(url)
                    }
                    5 -> showAbout()
                }
            }
            .show()
    }

    private fun toggleDesktopSite(account: Account) {
        val updated = account.copy(
            uaMode = if (account.uaMode == UaMode.DESKTOP) UaMode.AUTO else UaMode.DESKTOP
        )
        val idx = accounts.indexOfFirst { it.id == account.id }
        if (idx >= 0) accounts[idx] = updated
        persist()
        WebEngine.applyUaMode(updated)
        toast(if (updated.uaMode == UaMode.DESKTOP) "Desktop site on" else "Mobile site on")
    }

    private fun hideError() {
        errorBanner?.visibility = View.GONE
    }

    private fun showError(message: String) {
        errorText?.text = message
        errorBanner?.visibility = View.VISIBLE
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

    private fun showAddEdit(existing: Account?, keepFormState: Boolean = false) {
        val p = palette
        if (!keepFormState) {
            editingAccount = existing
            formPreset = existing?.presetLabel?.let { label ->
                URL_PRESETS.firstOrNull { it.label == label }
            }
            formColor = existing?.colorHex ?: Account.DEFAULT_COLOR
            formUaMode = existing?.uaMode ?: UaMode.AUTO
        }

        val column = vBox().apply { setPaddingDp(20, 20, 20, 28) }

        val header = hBox().apply {
            addView(
                text("‹", 28f, p.accent, Folio.sans, Gravity.CENTER).apply {
                    setPaddingDp(2, 2, 14, 4)
                    isClickable = true
                    setOnClickListener {
                        val back = editingAccount
                        if (back != null && currentAccountId == back.id) {
                            showAccount(back, touchOpened = false)
                        } else showHome()
                    }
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

        // Name + URL fields (refs kept local; preset chips write into them)
        val nameField = formField("Account name — e.g. Muse 2, Work ChatGPT").apply {
            setText(existing?.name ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val urlField = formField("https://…").apply {
            setText(existing?.url ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }

        column.addView(eyebrow("NAME"), matchWrapParams().margins(this, t = 22, b = 8))
        column.addView(nameField, matchWrapParams())

        column.addView(eyebrow("SERVICE"), matchWrapParams().margins(this, t = 22, b = 4))
        // Preset chips, grouped by category; rebuilt on selection change.
        val presetContainer = vBox()
        fun rebuildPresets() {
            presetContainer.removeAllViews()
            for (category in PresetCategory.values()) {
                presetContainer.addView(
                    text(category.title, 12.5f, p.secondary, Folio.sansMedium),
                    matchWrapParams().margins(this, t = 12, b = 8),
                )
                val row = hBox()
                for (preset in URL_PRESETS.filter { it.category == category }) {
                    val selected = formPreset?.label == preset.label
                    row.addView(
                        presetChip(preset.label, selected) {
                            formPreset = preset
                            formColor = preset.colorHex
                            urlField.setText(preset.url)
                            if (nameField.text.isNullOrBlank() ||
                                URL_PRESETS.any { it.label == nameField.text.toString() }
                            ) {
                                nameField.setText(preset.label)
                            }
                            showAddEditPreserving(existing, nameField, urlField)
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
                presetChip("Custom URL", formPreset == null) {
                    formPreset = null
                    showAddEditPreserving(existing, nameField, urlField)
                },
                wrapParams(),
            )
        }
        rebuildPresets()
        column.addView(presetContainer, matchWrapParams())

        column.addView(eyebrow("ADDRESS"), matchWrapParams().margins(this, t = 22, b = 8))
        column.addView(urlField, matchWrapParams())

        // Colour swatches
        column.addView(eyebrow("COLOUR"), matchWrapParams().margins(this, t = 22, b = 10))
        val swatchRow = hBox()
        for (hex in ACCOUNT_COLORS) {
            val selected = hex.equals(formColor, ignoreCase = true)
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
                    formColor = hex
                    showAddEditPreserving(existing, nameField, urlField)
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
            UaMode.AUTO to "Auto",
            UaMode.MOBILE to "Mobile",
            UaMode.DESKTOP to "Desktop",
        )
        for ((mode, label) in uaOptions) {
            val selected = formUaMode == mode
            uaRow.addView(
                presetChip(label, selected) {
                    formUaMode = mode
                    showAddEditPreserving(existing, nameField, urlField)
                },
                wrapParams().margins(this, r = 8),
            )
        }
        column.addView(uaRow, matchWrapParams())
        column.addView(
            text(
                "Auto presents as mobile Chrome, switching to Firefox on Google " +
                    "sign-in pages so Google accepts the login. Desktop asks sites " +
                    "for their full desktop layout.",
                12.5f, p.tertiary, Folio.sans,
            ).apply { setLineSpacing(0f, 1.35f) },
            matchWrapParams().margins(this, t = 10),
        )

        column.addView(
            primaryButton(if (existing == null) "Add account" else "Save changes") {
                saveAccountForm(existing, nameField.text.toString(), urlField.text.toString())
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

    /** Re-renders the form (selection states) without losing typed text. */
    private fun showAddEditPreserving(
        existing: Account?,
        nameField: EditText,
        urlField: EditText,
    ) {
        val name = nameField.text.toString()
        val url = urlField.text.toString()
        showAddEdit(existing, keepFormState = true)
        // Restore typed values into the freshly built fields.
        val fields = ArrayList<EditText>()
        collectEditTexts(root, fields)
        if (fields.size >= 2) {
            fields[0].setText(name)
            fields[1].setText(url)
        }
    }

    private fun collectEditTexts(view: View, out: MutableList<EditText>) {
        if (view is EditText) out.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectEditTexts(view.getChildAt(i), out)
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

    private fun saveAccountForm(existing: Account?, rawName: String, rawUrl: String) {
        val url = normalizeUrl(rawUrl)
        if (!isPlausibleUrl(url)) {
            toast("That address doesn't look right — check the URL")
            return
        }
        val name = rawName.trim().ifBlank { formPreset?.label ?: "Account" }
        if (existing == null) {
            val account = Account(
                name = name,
                url = url,
                presetLabel = formPreset?.label,
                colorHex = formColor,
                uaMode = formUaMode,
            )
            accounts.add(account)
            persist()
            toast("Added $name — tap it to sign in")
            openAccount(account)
        } else {
            val updated = existing.copy(
                name = name,
                url = url,
                presetLabel = formPreset?.label,
                colorHex = formColor,
                uaMode = formUaMode,
            )
            val idx = accounts.indexOfFirst { it.id == existing.id }
            if (idx >= 0) accounts[idx] = updated
            persist()
            val uaChanged = existing.uaMode != updated.uaMode
            WebEngine.updateAccount(updated)
            if (uaChanged) WebEngine.applyUaMode(updated)
            toast("Saved $name")
            if (currentAccountId == updated.id) showAccount(updated, touchOpened = false)
            else showHome()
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
                        if (current != null) showAccount(current, touchOpened = false)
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
            "Your accounts stay yours",
            "You sign into each account yourself, inside that account's own session. " +
                "MuseDesk never asks for, stores, or transmits your passwords — " +
                "logins live only in each account's private WebView profile on this " +
                "phone. Deleting an account deletes its profile data with it."
        )
        aboutCard(
            "Credits",
            "Based on MuseDesk by Uki1206 (github.com/Uki1206/muse-desk), used " +
                "under the MIT License — preset list, Warm Folio design language, " +
                "and smart sign-in user-agent switching come from the original. " +
                "Android build by M Nouman.\n\nVersion 0.1.0"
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
        if (accountId != currentAccountId) return
        progressBar?.apply {
            this.progress = progress
            visibility = if (progress in 1..99) View.VISIBLE else View.GONE
        }
        if (progress >= 100) hideError()
    }

    override fun onPageTitle(accountId: String, title: String?) {
        if (accountId != currentAccountId) return
        val account = currentAccount() ?: return
        subtitleView?.text = title?.takeIf { it.isNotBlank() } ?: account.hostLabel
    }

    override fun onMainFrameError(accountId: String, description: String) {
        if (accountId != currentAccountId) return
        showError("Couldn't load the page ($description). Check the connection and retry.")
    }

    override fun onRendererGone(accountId: String) {
        if (accountId == currentAccountId) {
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
            // intent:// fallback URL, if the site provided one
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
