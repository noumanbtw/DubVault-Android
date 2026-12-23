package com.nouman.musedesk.web

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.Broadcast
import com.nouman.musedesk.model.ConsoleLog
import com.nouman.musedesk.model.DiagProbe
import com.nouman.musedesk.model.ProxyPolicy
import com.nouman.musedesk.model.UaPolicy
import java.util.concurrent.Executors

/**
 * Owns the account WebViews.
 *
 * Each account gets a WebView bound to its own AndroidX WebKit profile
 * (ProfileStore) — fully isolated cookies/storage/cache, the Android
 * equivalent of muse-desk's `persist:muse-acct-<id>` Electron partitions.
 * Recently used WebViews stay alive (LRU, max [MAX_ALIVE]) so switching
 * accounts is instant and never reloads the page — same as the desktop app.
 *
 * v0.2.0 blank-page hardening (owner's phone showed header + blank beige):
 *  - Pages load AFTER the WebView is attached to the window, and every
 *    account show re-checks [ensureLoaded] — a kept-alive WebView whose
 *    first load never painted gets loaded instead of staying blank.
 *  - Shown WebViews are onResume()'d + invalidated; hidden ones onPause()'d.
 *  - offscreenPreRaster on, Safe Browsing off (its service init can stall
 *    first navigation on some providers), hardware acceleration in the
 *    manifest, renderer priority IMPORTANT for the visible account.
 *  - NOTHING fails silently: main-frame errors, HTTP errors, SSL errors and
 *    renderer deaths land in [Diagnostics] and are surfaced by the UI with
 *    the URL + error, plus a watchdog banner if a page never paints.
 *
 * Proxy: Android's proxy override is app-wide, so the ACTIVE account's proxy
 * is applied on activation and cleared for direct accounts (ProxyPolicy).
 */
object WebEngine {

    const val MAX_ALIVE = 4

    val multiProfileSupported: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
            .getOrDefault(false)
    }

    val proxySupported: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }
            .getOrDefault(false)
    }

    /** Everything the UI needs to name a failure instead of showing blank. */
    data class Diagnostics(
        var profileBound: Boolean = false,
        var profileError: String? = null,
        var currentUrl: String? = null,
        var progress: Int = 0,
        var loadStartedAt: Long = 0L,
        var commitVisible: Boolean = false,
        var pageFinished: Boolean = false,
        var lastError: String? = null,
        var lastHttpError: String? = null,
        var rendererRestarts: Int = 0,
        var userAgent: String? = null,
        /** Native WebView size at last check — 0x0 here = blank page. */
        var viewWidth: Int = 0,
        var viewHeight: Int = 0,
        /** Page was loaded while the WebView had no size (detached preload). */
        var loadedAtZeroSize: Boolean = false,
        /** Last zero-size guard intervention, for Diagnostics. */
        var layoutGuard: String? = null,
        /** Sizes of the WebView's ancestor chain, for Diagnostics. */
        var ancestorSizes: String? = null,
        /** Last ~20 page console messages — JS boot errors land here. */
        val consoleLog: ConsoleLog = ConsoleLog(),
    ) {
        fun summary(account: Account): String = buildString {
            append("Account: ${account.name}\n")
            append("Address: ${account.url}\n")
            append("Current URL: ${currentUrl ?: "(none — page never started)"}\n")
            append("Progress: $progress% · painted: ${if (commitVisible) "yes" else "NO"}" +
                " · finished: ${if (pageFinished) "yes" else "no"}\n")
            append("Isolated profile: ${when {
                !multiProfileSupported -> "NOT supported by this phone's WebView"
                profileBound -> "bound (${account.profileName})"
                else -> "FAILED to bind${profileError?.let { " — $it" } ?: ""}"
            }}\n")
            append("Proxy: ${ProxyPolicy.describe(account)}" +
                (if (proxySupported) "" else " (proxy override NOT supported by this WebView)") + "\n")
            append("Renderer restarts: $rendererRestarts\n")
            append("Native view: ${viewWidth}×${viewHeight}" +
                (if (loadedAtZeroSize) " · page loaded at 0×0 (will reload on show)" else "") + "\n")
            layoutGuard?.let { append("Layout guard: $it\n") }
            ancestorSizes?.let { append("Ancestors: $it\n") }
            lastError?.let { append("Last error: $it\n") }
            lastHttpError?.let { append("Last HTTP error: $it\n") }
            userAgent?.let { append("User agent: $it\n") }
            val console = consoleLog.snapshot()
            if (console.isEmpty()) {
                append("Console: (no messages)")
            } else {
                append("Console (last ${console.size}):")
                console.takeLast(8).forEach { append("\n· $it") }
            }
        }.trim()
    }

    interface Host {
        fun activityContext(): Context
        fun onProgress(accountId: String, progress: Int)
        fun onPageTitle(accountId: String, title: String?)
        fun onMainFrameError(accountId: String, description: String)
        /** Any load-state change (started/painted/finished/error). */
        fun onLoadStateChanged(accountId: String)
        fun onShowFileChooser(
            params: WebChromeClient.FileChooserParams,
            callback: ValueCallback<Array<Uri>?>,
        ): Boolean
        fun onWebPermissionRequest(request: PermissionRequest)
        fun onDownload(
            account: Account, url: String, userAgent: String?,
            contentDisposition: String?, mimeType: String?,
        )
        fun onExternalLink(url: String)
        fun onShowPopup(popup: WebView, account: Account)
        fun onClosePopup(popup: WebView)
        fun onRendererGone(accountId: String)
    }

    private val alive = LinkedHashMap<String, WebView>(16, 0.75f, true)
    private val accountsById = HashMap<String, Account>()
    private val diagnosticsById = HashMap<String, Diagnostics>()
    /** Accounts currently on screen (single view or split panes). */
    private val visibleIds = HashSet<String>()
    private var currentAccountId: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val proxyExecutor = Executors.newSingleThreadExecutor()

    /** The proxy decision currently applied app-wide (for auth + restore). */
    private var appliedProxyAccountId: String? = null

    fun setCurrent(accountId: String?) {
        currentAccountId = accountId
    }

    fun isAlive(accountId: String): Boolean = alive.containsKey(accountId)

    fun peek(accountId: String): WebView? = alive[accountId]

    fun diagnostics(accountId: String): Diagnostics =
        diagnosticsById.getOrPut(accountId) { Diagnostics() }

    /**
     * Returns the account's WebView, creating (and profile-binding) it on
     * first use. Does NOT load here — the caller attaches it first, then
     * calls [ensureLoaded] (load-before-attach was a blank-page suspect).
     * A kept-alive WebView is returned exactly as left — no reload.
     */
    fun obtain(context: Context, account: Account, host: Host): WebView {
        accountsById[account.id] = account
        alive[account.id]?.let { return it }
        val webView = createWebView(context, account, host)
        alive[account.id] = webView
        evictOverflow()
        return webView
    }

    /**
     * Loads the account page if this WebView has never (successfully)
     * started one. Call AFTER attaching to the window; the load itself is
     * posted so the view is attached and measured first. Also revives a
     * kept-alive WebView stuck unpainted at 100% (the v0.1.0 blank beige).
     */
    fun ensureLoaded(account: Account) {
        val webView = alive[account.id] ?: return
        val diag = diagnostics(account.id)
        webView.post {
            diag.viewWidth = webView.width
            diag.viewHeight = webView.height
            if (webView.width <= 0 || webView.height <= 0) {
                // Owner evidence (v0.2.3): Native view 720x0 — width fine,
                // HEIGHT zero, page fully loaded into a zero-height
                // viewport = blank beige. Never load at zero size, and
                // don't just log it: REPAIR the LayoutParams chain
                // (WebView fill-parent, stage weighted fill), then retry
                // once the view actually has bounds.
                diag.layoutGuard =
                    "view ${webView.width}x${webView.height} after attach — params repaired, load deferred"
                diag.ancestorSizes = ancestorChain(webView)
                repairLayout(webView)
                var retried = false
                fun retry() {
                    if (retried) return
                    retried = true
                    ensureLoaded(account)
                }
                val listener = object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, l: Int, t: Int, r: Int, b: Int,
                        ol: Int, ot: Int, orr: Int, ob: Int,
                    ) {
                        if (r - l > 0 && b - t > 0) {
                            v.removeOnLayoutChangeListener(this)
                            retry()
                        }
                    }
                }
                webView.addOnLayoutChangeListener(listener)
                // Bounded fallback: if layout STILL delivers zero height,
                // pin the stage to an explicit pixel height (3/4 of the
                // display) and manually measure/layout the WebView so the
                // page boots with a real viewport no matter what the
                // container measure pass decides.
                mainHandler.postDelayed({
                    webView.removeOnLayoutChangeListener(listener)
                    if (!retried && (webView.width <= 0 || webView.height <= 0)) {
                        diag.layoutGuard =
                            "still ${webView.width}x${webView.height} after repair — stage pinned to explicit height"
                        diag.ancestorSizes = ancestorChain(webView)
                        pinStageHeight(webView)
                    }
                    retry()
                }, 1_500)
                return@post
            }
            val url = webView.url
            when {
                url.isNullOrBlank() || url == "about:blank" -> {
                    diag.loadStartedAt = System.currentTimeMillis()
                    diag.loadedAtZeroSize = false
                    webView.loadUrl(account.url)
                }
                diag.loadedAtZeroSize -> {
                    // Page booted into a 0x0 viewport (detached preload /
                    // broadcast load): reload now that the view has size.
                    diag.loadedAtZeroSize = false
                    diag.loadStartedAt = System.currentTimeMillis()
                    diag.progress = 0
                    diag.commitVisible = false
                    webView.reload()
                }
                !diag.commitVisible && diag.progress >= 100 &&
                    System.currentTimeMillis() - diag.loadStartedAt > 4_000 -> {
                    // Finished loading but never painted: reload once attached.
                    diag.loadStartedAt = System.currentTimeMillis()
                    diag.progress = 0
                    webView.reload()
                }
            }
        }
    }

    /**
     * Gives a detached WebView real bounds (display size) so a page loaded
     * offscreen (broadcast) boots with a real viewport instead of 0x0.
     * No-op when the view already has size. Returns true if now sized.
     */
    fun ensureSized(webView: WebView): Boolean {
        if (webView.width > 0 && webView.height > 0) return true
        if (webView.parent != null) {
            // Attached but collapsed (owner: 720x0): repair the params
            // chain and, if that alone doesn't size it synchronously,
            // pin the stage to an explicit height + manual layout.
            repairLayout(webView)
            if (webView.width <= 0 || webView.height <= 0) {
                pinStageHeight(webView)
            }
            return webView.width > 0 && webView.height > 0
        }
        val dm = webView.context.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, w, h)
        return webView.width > 0 && webView.height > 0
    }

    /**
     * Rewrite the LayoutParams chain so the WebView cannot collapse:
     * WebView fills its stage; the stage takes all remaining height in
     * its (vertical LinearLayout) parent via weight. Then requestLayout
     * up the whole ancestor chain. Safe to call when params already look
     * correct — the owner's phone collapsed a textbook-correct chain
     * (720x0), so the guard rewrites rather than trusts.
     */
    fun repairLayout(webView: WebView) {
        val stage = webView.parent as? ViewGroup
        webView.layoutParams = when (stage) {
            is LinearLayout -> LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            else -> FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val column = stage?.parent as? ViewGroup
        if (stage != null && column is LinearLayout) {
            stage.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            if (column.weightSum <= 0f) column.weightSum = 1f
        }
        var v: View? = webView
        while (v != null) {
            v.requestLayout()
            v = v.parent as? View
        }
    }

    /**
     * Last-resort sizing when the container measure pass still delivers
     * zero height: pin the stage to an explicit pixel height (3/4 of
     * the display — header + switcher keep the rest) and manually
     * measure/layout the WebView to real bounds so the page viewport
     * is non-zero even before the next layout pass.
     */
    fun pinStageHeight(webView: WebView) {
        val dm = webView.context.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = (dm.heightPixels * 3 / 4).coerceAtLeast(1)
        val stage = webView.parent as? ViewGroup
        val column = stage?.parent as? ViewGroup
        if (stage != null && column is LinearLayout) {
            stage.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h,
            )
        } else if (stage != null) {
            stage.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h,
            )
        }
        webView.layoutParams = when (stage) {
            is LinearLayout -> LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h,
            )
            else -> FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        var v: View? = webView
        while (v != null) {
            v.requestLayout()
            v = v.parent as? View
        }
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, w, h)
    }

    /** "stage 720x0 · column 720x156 · root 720x1560" for Diagnostics. */
    fun ancestorChain(webView: WebView): String {
        val names = listOf("stage", "column", "root", "decor")
        val parts = mutableListOf<String>()
        var v = webView.parent as? View
        var i = 0
        while (v != null && i < names.size) {
            parts += "${names[i]} ${v.width}x${v.height}"
            v = v.parent as? View
            i++
        }
        return if (parts.isEmpty()) "(detached)" else parts.joinToString(" · ")
    }

    /** Refresh the native view size recorded for Diagnostics. */
    fun refreshViewSize(accountId: String) {
        val webView = alive[accountId] ?: return
        val diag = diagnostics(accountId)
        diag.viewWidth = webView.width
        diag.viewHeight = webView.height
        diag.ancestorSizes = ancestorChain(webView)
    }

    /** Force (re)load of the account's home address. */
    fun loadHome(account: Account) {
        val webView = alive[account.id] ?: return
        val diag = diagnostics(account.id)
        diag.loadStartedAt = System.currentTimeMillis()
        diag.commitVisible = false
        diag.pageFinished = false
        diag.lastError = null
        // Never boot a page at 0x0 (v0.2.3): size a detached view first,
        // and remember if it still had no bounds so ensureLoaded reloads
        // it once shown with real size.
        ensureSized(webView)
        diag.loadedAtZeroSize = webView.width <= 0 || webView.height <= 0
        webView.loadUrl(account.url)
    }

    /** Mark accounts on/off screen: resume+repaint shown, pause hidden. */
    fun setVisible(accountIds: Set<String>) {
        val previously = HashSet(visibleIds)
        visibleIds.clear()
        visibleIds.addAll(accountIds)
        for (id in previously - accountIds) {
            alive[id]?.onPause()
        }
        for (id in accountIds) {
            alive[id]?.apply {
                onResume()
                invalidate()
            }
        }
    }

    /**
     * Warm up an account offscreen (home-screen idle preload): create and
     * profile-bind the WebView ONLY. v0.2.3: this used to also loadUrl()
     * while detached and onPause() — the page booted into a 0x0 viewport
     * and this phone's WebView provider never recovered a real viewport
     * after attach (owner Diagnostics: viewport 0x0, blank beige at
     * 100%). The first load now happens in [ensureLoaded], attached and
     * sized.
     */
    fun preload(context: Context, account: Account, host: Host) {
        if (alive.containsKey(account.id)) return
        obtain(context, account, host)
    }

    /** Refresh stored metadata (name/UA/proxy edits) for a live account. */
    fun updateAccount(account: Account) {
        accountsById[account.id] = account
    }

    /** Re-applies UA/viewport after a UA-mode change and reloads the page. */
    fun applyUaMode(account: Account) {
        accountsById[account.id] = account
        val webView = alive[account.id] ?: return
        val url = webView.url ?: account.url
        applyUa(webView, account, url)
        applyViewport(webView)
        webView.reload()
    }

    fun destroyAccount(accountId: String) {
        alive.remove(accountId)?.let { destroy(it) }
        accountsById.remove(accountId)
        diagnosticsById.remove(accountId)
        visibleIds.remove(accountId)
        if (currentAccountId == accountId) currentAccountId = null
        if (appliedProxyAccountId == accountId) appliedProxyAccountId = null
    }

    fun destroyAll() {
        alive.values.forEach { destroy(it) }
        alive.clear()
        accountsById.clear()
        diagnosticsById.clear()
        visibleIds.clear()
        currentAccountId = null
    }

    private fun destroy(webView: WebView) {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.webChromeClient = null
        webView.destroy()
    }

    private fun evictOverflow() {
        while (alive.size > MAX_ALIVE) {
            val eldest = alive.keys.firstOrNull {
                it != currentAccountId && it !in visibleIds
            } ?: break
            alive.remove(eldest)?.let { destroy(it) }
        }
    }

    /** Signs the account out everywhere: profile cookies + storage + cache. */
    fun clearAccountData(account: Account) {
        if (multiProfileSupported) {
            runCatching {
                val profile = ProfileStore.getInstance().getOrCreateProfile(account.profileName)
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
            }
        } else {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        }
        alive[account.id]?.apply {
            clearCache(true)
            clearHistory()
            clearFormData()
        }
    }

    /**
     * Deletes the account's WebView profile (all its site data).
     * Returns false if the profile could not be deleted (e.g. still in use).
     */
    fun deleteProfile(account: Account): Boolean {
        if (!multiProfileSupported) {
            clearAccountData(account)
            return true
        }
        return runCatching {
            ProfileStore.getInstance().deleteProfile(account.profileName)
        }.getOrDefault(false)
    }

    /** Cookie header for a URL in the account's profile (for downloads). */
    fun cookieFor(account: Account, url: String): String? {
        val cm = if (multiProfileSupported) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(account.profileName).cookieManager
            }.getOrNull()
        } else {
            CookieManager.getInstance()
        }
        return cm?.getCookie(url)
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
        if (multiProfileSupported) {
            runCatching {
                val store = ProfileStore.getInstance()
                accountsById.values.forEach { account ->
                    runCatching { store.getProfile(account.profileName)?.cookieManager?.flush() }
                }
            }
        }
    }

    // ------------------------------------------------------------------ proxy

    /**
     * Applies [account]'s proxy app-wide (or clears it for a direct
     * account). Call whenever an account becomes active/foreground.
     * [onApplied] runs on the main thread once Chromium has the override.
     */
    fun applyProxyFor(account: Account?, onApplied: (() -> Unit)? = null) {
        if (!proxySupported) {
            onApplied?.invoke()
            return
        }
        when (val decision = ProxyPolicy.decisionFor(account)) {
            is ProxyPolicy.Decision.Direct -> {
                appliedProxyAccountId = null
                runCatching {
                    ProxyController.getInstance().clearProxyOverride(proxyExecutor) {
                        mainHandler.post { onApplied?.invoke() }
                    }
                }.onFailure { onApplied?.invoke() }
            }
            is ProxyPolicy.Decision.Via -> {
                appliedProxyAccountId = decision.accountId
                val config = ProxyConfig.Builder()
                    .addProxyRule(decision.rule)
                    .addDirect()
                    .build()
                runCatching {
                    ProxyController.getInstance()
                        .setProxyOverride(config, proxyExecutor) {
                            mainHandler.post { onApplied?.invoke() }
                        }
                }.onFailure { onApplied?.invoke() }
            }
        }
    }

    /**
     * Loads a tiny IP-echo page through [account]'s proxy (applied for the
     * test, then the previously active account's setting is restored) and
     * reports plainly. The check page is fetched in the account's own
     * profile so cookies/isolation behave exactly as browsing would.
     */
    fun testProxy(
        context: Context,
        account: Account,
        host: Host,
        restoreTo: Account?,
        callback: (ok: Boolean, detail: String) -> Unit,
    ) {
        if (!proxySupported) {
            callback(false, "This phone's WebView doesn't support proxy override — update Android System WebView/Chrome.")
            return
        }
        if (!account.hasUsableProxy) {
            callback(false, "Proxy is off or incomplete — set host and port first.")
            return
        }
        applyProxyFor(account) {
            val probe = WebView(context)
            if (multiProfileSupported) {
                runCatching { WebViewCompat.setProfile(probe, account.profileName) }
            }
            probe.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            var done = false
            fun finish(ok: Boolean, detail: String) {
                if (done) return
                done = true
                runCatching { probe.stopLoading(); probe.destroy() }
                applyProxyFor(restoreTo)
                callback(ok, detail)
            }
            mainHandler.postDelayed(
                { finish(false, "Timed out after 15 s — proxy unreachable or auth rejected.") },
                15_000,
            )
            probe.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(
                        "(document.body ? document.body.innerText : '').slice(0,200)"
                    ) { raw ->
                        val text = raw?.trim()?.trim('"').orEmpty()
                        if (text.contains("ip", ignoreCase = true) || text.any { it.isDigit() }) {
                            finish(true, "Proxy works — exit IP reply: $text")
                        } else {
                            finish(false, "Proxy answered but reply was unexpected: ${text.ifBlank { "(empty)" }}")
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView, request: WebResourceRequest, error: WebResourceError,
                ) {
                    if (request.isForMainFrame) {
                        finish(false, "Failed: ${error.description} (${error.errorCode})")
                    }
                }

                override fun onReceivedHttpAuthRequest(
                    view: WebView, handler: HttpAuthHandler, authHost: String?, realm: String?,
                ) {
                    if (!answerProxyAuth(account, handler, authHost)) handler.cancel()
                }
            }
            probe.loadUrl("https://api.ipify.org?format=json")
        }
    }

    /**
     * Answers an HTTP auth challenge with the account's proxy credentials
     * when the challenge host is that account's proxy host. Returns false
     * when this isn't our proxy asking (caller then cancels/defaults).
     */
    private fun answerProxyAuth(
        account: Account, handler: HttpAuthHandler, authHost: String?,
    ): Boolean {
        if (!account.hasUsableProxy) return false
        if (account.proxyUsername.isBlank()) return false
        val hostMatches = authHost != null &&
            authHost.equals(account.proxyHost.trim().trim('[', ']'), ignoreCase = true)
        if (!hostMatches) return false
        handler.proceed(account.proxyUsername, account.proxyPassword)
        return true
    }

    // -------------------------------------------------------------- broadcast

    /**
     * Injects [message] into [account]'s composer and submits, reporting a
     * Broadcast status token. Loads the account page first if needed and
     * applies the account's proxy for the duration. Best-effort by nature —
     * the token says exactly what happened.
     */
    fun broadcastTo(
        context: Context,
        account: Account,
        message: String,
        host: Host,
        callback: (token: String) -> Unit,
    ) {
        val webView = obtain(context, account, host)
        webView.onResume()
        // Broadcast targets are usually detached: give the view real
        // bounds before any load so the page boots with a real viewport,
        // not 0x0 (v0.2.3 blank-page root cause).
        ensureSized(webView)
        applyProxyFor(account) {
            val diag = diagnostics(account.id)
            val needsLoad = webView.url.isNullOrBlank() || webView.url == "about:blank"
            if (needsLoad) {
                diag.loadStartedAt = System.currentTimeMillis()
                diag.loadedAtZeroSize = webView.width <= 0 || webView.height <= 0
                webView.loadUrl(account.url)
            }
            // Wait (bounded) for the page to be usable, then insert + send.
            var waited = 0L
            fun attempt() {
                val ready = diag.pageFinished || diag.commitVisible || diag.progress >= 100
                if (!ready && waited < 20_000) {
                    waited += 500
                    mainHandler.postDelayed({ attempt() }, 500)
                    return
                }
                webView.evaluateJavascript(Broadcast.insertScript(message)) { raw ->
                    val token = raw?.trim()?.trim('"').orEmpty()
                    if (token != "filled") {
                        callback(token.ifBlank { "null" })
                        return@evaluateJavascript
                    }
                    mainHandler.postDelayed({
                        webView.evaluateJavascript(Broadcast.sendScript()) { sendRaw ->
                            callback(sendRaw?.trim()?.trim('"')?.ifBlank { "null" } ?: "null")
                        }
                    }, 450)
                }
            }
            attempt()
        }
    }

    // ------------------------------------------------------------------ setup

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, account: Account, host: Host): WebView {
        val webView = WebView(context)
        val diag = diagnostics(account.id)

        // Bind the isolated profile BEFORE any navigation or settings use.
        if (multiProfileSupported) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(account.profileName)
                WebViewCompat.setProfile(webView, account.profileName)
                diag.profileBound = true
                diag.profileError = null
            }.onFailure { e ->
                diag.profileBound = false
                diag.profileError = e.message ?: e.javaClass.simpleName
            }
        }

        val cookieManager = if (multiProfileSupported && diag.profileBound) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(account.profileName).cookieManager
            }.getOrNull() ?: CookieManager.getInstance()
        } else {
            CookieManager.getInstance()
        }
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            blockNetworkImage = false
            blockNetworkLoads = false
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // Wide viewport + overview in EVERY identity mode: the page's
            // viewport meta is honoured (mobile layout at device width),
            // and a desktop layout scales to fit the phone width instead
            // of rendering off-scale/invisible (v0.2.0 blank beige).
            useWideViewPort = true
            loadWithOverviewMode = true
            // Owner-chosen URLs in a browser shell (cleartext already allowed
            // in the manifest); compatibility mode left some pages half-blank.
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            // Safe Browsing's service init can stall first navigation on some
            // WebView providers; presets are well-known https sites.
            safeBrowsingEnabled = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // Never let the system font scale inflate page text (default is
            // already 100; explicit so a future edit can't drift it).
            textZoom = 100
            // Rasterise offscreen so a kept-alive account paints instantly
            // (and at all) when re-attached.
            offscreenPreRaster = true
        }
        // Pages theme themselves. Algorithmic darkening (v0.2.1 had it
        // ALLOWED) can force-darken a light SPA into invisibility on some
        // providers — off, always, for account and popup WebViews alike.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, false) }
        }
        // White until the page paints its own background: blank-vs-painted
        // stays visible against the ivory stage instead of blending in.
        webView.setBackgroundColor(Color.WHITE)
        ensureServiceWorkerSettings()
        runCatching {
            // Platform API (26+): keep the renderer important even when the
            // account is not visible, so switching back is instant.
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.setInitialScale(0)
        applyUa(webView, account, account.url)
        diag.userAgent = webView.settings.userAgentString

        webView.webViewClient = AccountClient(account.id, host)
        webView.webChromeClient = AccountChromeClient(account.id, host)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val acct = accountsById[account.id] ?: account
            host.onDownload(acct, url, userAgent, contentDisposition, mimeType)
        }
        return webView
    }

    /**
     * Viewport correctness in both identity modes: wide viewport honours
     * the page's viewport meta; overview mode scales wide (desktop) pages
     * to fit the phone width. Pinch zoom stays available via built-in
     * zoom controls (on-screen +/- hidden). Initial scale 0 = WebView
     * default (fit-to-width), never a fixed zoom.
     */
    private fun applyViewport(webView: WebView) {
        webView.settings.useWideViewPort = true
        webView.settings.loadWithOverviewMode = true
        webView.settings.builtInZoomControls = true
        webView.settings.displayZoomControls = false
        webView.setInitialScale(0)
    }

    private var serviceWorkerConfigured = false

    /**
     * SPA service workers must be allowed to run and cache: content access
     * on (some PWAs fetch app-shell assets through it), normal cache mode.
     * Process-wide, so configure once.
     */
    private fun ensureServiceWorkerSettings() {
        if (serviceWorkerConfigured) return
        serviceWorkerConfigured = true
        runCatching {
            ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
                allowContentAccess = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }
        }
    }

    /**
     * Live JS probe of the account's page for Diagnostics: title, DOM size,
     * viewport, service-worker presence. Callback gets the formatted block
     * (or a plain "no reply" line) on the main thread.
     */
    fun probe(account: Account, callback: (String) -> Unit) {
        val webView = alive[account.id]
        if (webView == null) {
            callback("Page probe: account not open yet")
            return
        }
        var done = false
        fun finish(text: String) {
            if (done) return
            done = true
            callback(text)
        }
        mainHandler.postDelayed(
            { finish("Page probe: timed out after 4 s (JS not answering)") }, 4_000,
        )
        runCatching {
            webView.evaluateJavascript(DiagProbe.SCRIPT) { raw ->
                finish(DiagProbe.format(DiagProbe.parse(raw)))
            }
        }.onFailure { finish("Page probe: failed to run (${it.message})") }
    }

    /** Loads an arbitrary URL in the account's WebView (test page). */
    fun loadUrl(account: Account, url: String) {
        val webView = alive[account.id] ?: return
        val diag = diagnostics(account.id)
        diag.loadStartedAt = System.currentTimeMillis()
        diag.commitVisible = false
        diag.pageFinished = false
        ensureSized(webView)
        diag.loadedAtZeroSize = webView.width <= 0 || webView.height <= 0
        webView.loadUrl(url)
    }

    private fun applyUa(webView: WebView, account: Account, url: String?) {
        val desired = desiredUa(webView, account, url)
        if (webView.settings.userAgentString != desired) {
            webView.settings.userAgentString = desired
            diagnostics(account.id).userAgent = desired
        }
    }

    private fun desiredUa(webView: WebView, account: Account, url: String?): String =
        UaPolicy.resolve(account.uaMode, url, WebSettings.getDefaultUserAgent(webView.context))

    // ---------------------------------------------------------------- clients

    private class AccountClient(
        private val accountId: String,
        private val host: Host,
    ) : WebViewClient() {

        /** URLs we already UA-switched+reloaded for (redirect-loop guard). */
        private val uaReloadedFor = HashSet<String>()

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url.toString()
            if (url.startsWith("http://") || url.startsWith("https://")) {
                // Smart UA: switch to Firefox UA for Google sign-in (and back
                // afterwards) by reloading the navigation under the new UA.
                val account = accountsById[accountId]
                if (account != null && request.isForMainFrame) {
                    val desired = desiredUa(view, account, url)
                    if (view.settings.userAgentString != desired) {
                        view.settings.userAgentString = desired
                        diagnostics(accountId).userAgent = desired
                        view.loadUrl(url)
                        return true
                    }
                }
                return false
            }
            host.onExternalLink(url)
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val diag = diagnostics(accountId)
            diag.currentUrl = url
            diag.commitVisible = false
            diag.pageFinished = false
            diag.progress = 0
            diag.consoleLog.clear()
            if (diag.loadStartedAt == 0L) diag.loadStartedAt = System.currentTimeMillis()
            host.onLoadStateChanged(accountId)
            // Server redirects can land on Google sign-in without passing
            // through shouldOverrideUrlLoading; catch that here, once per URL.
            val account = accountsById[accountId] ?: return
            if (url == null) return
            val desired = desiredUa(view, account, url)
            if (view.settings.userAgentString != desired && uaReloadedFor.add(url)) {
                view.stopLoading()
                view.settings.userAgentString = desired
                diag.userAgent = desired
                diag.loadStartedAt = System.currentTimeMillis()
                view.loadUrl(url)
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            val diag = diagnostics(accountId)
            diag.currentUrl = url ?: diag.currentUrl
            diag.commitVisible = true
            host.onLoadStateChanged(accountId)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            val diag = diagnostics(accountId)
            diag.currentUrl = url ?: diag.currentUrl
            diag.pageFinished = true
            diag.progress = 100
            host.onLoadStateChanged(accountId)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (url != null) diagnostics(accountId).currentUrl = url
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                val desc = error.description?.toString() ?: "Page failed to load"
                diagnostics(accountId).lastError =
                    "$desc (code ${error.errorCode}) at ${request.url}"
                host.onMainFrameError(accountId, desc)
                host.onLoadStateChanged(accountId)
            }
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (request.isForMainFrame) {
                diagnostics(accountId).lastHttpError =
                    "HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase ?: ""} at ${request.url}"
                host.onLoadStateChanged(accountId)
            }
        }

        override fun onReceivedSslError(
            view: WebView, handler: SslErrorHandler, error: SslError,
        ) {
            // Never silently proceed past a bad certificate — name it.
            diagnostics(accountId).lastError =
                "SSL error ${error.primaryError} at ${error.url}"
            handler.cancel()
            host.onMainFrameError(accountId, "SSL certificate error — page blocked")
            host.onLoadStateChanged(accountId)
        }

        override fun onReceivedHttpAuthRequest(
            view: WebView, handler: HttpAuthHandler, authHost: String?, realm: String?,
        ) {
            val account = accountsById[accountId]
            if (account == null || !answerProxyAuth(account, handler, authHost)) {
                handler.cancel()
            }
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            // Renderer died (usually OOM with several accounts alive).
            // Drop the corpse; the account reloads fresh on next open and
            // its profile/session is untouched.
            val diag = diagnostics(accountId)
            diag.rendererRestarts++
            diag.commitVisible = false
            diag.pageFinished = false
            diag.progress = 0
            diag.lastError = "Renderer process died (crash=${detail.didCrash()})"
            alive.remove(accountId)
            visibleIds.remove(accountId)
            runCatching { view.destroy() }
            host.onRendererGone(accountId)
            host.onLoadStateChanged(accountId)
            return true
        }
    }

    private class AccountChromeClient(
        private val accountId: String,
        private val host: Host,
    ) : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            diagnostics(accountId).progress = newProgress
            host.onProgress(accountId, newProgress)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            host.onPageTitle(accountId, title)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            // JS boot errors surface here — the decisive evidence when a
            // page loads to 100% and still shows blank.
            diagnostics(accountId).consoleLog.add(
                level = consoleMessage.messageLevel()?.name ?: "LOG",
                message = consoleMessage.message() ?: "",
                line = consoleMessage.lineNumber(),
                source = consoleMessage.sourceId(),
            )
            return true
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>?>,
            fileChooserParams: FileChooserParams,
        ): Boolean = host.onShowFileChooser(fileChooserParams, filePathCallback)

        override fun onPermissionRequest(request: PermissionRequest) {
            host.onWebPermissionRequest(request)
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            // Host drops its pending reference if it still holds this request.
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            // OAuth / sign-in popups: child WebView in the SAME profile so
            // the login lands in this account's session (muse-desk behaviour).
            val account = accountsById[accountId] ?: return false
            val popup = WebView(view.context)
            if (multiProfileSupported) {
                runCatching { WebViewCompat.setProfile(popup, account.profileName) }
            }
            popup.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                safeBrowsingEnabled = false
                offscreenPreRaster = true
                textZoom = 100
                userAgentString = view.settings.userAgentString
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                runCatching {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(popup.settings, false)
                }
            }
            popup.setBackgroundColor(Color.WHITE)
            popup.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            popup.webViewClient = AccountClient(accountId, host)
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView) {
                    host.onClosePopup(window)
                }
                override fun onProgressChanged(v: WebView, p: Int) {
                    host.onProgress(accountId, p)
                }
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    diagnostics(accountId).consoleLog.add(
                        level = consoleMessage.messageLevel()?.name ?: "LOG",
                        message = consoleMessage.message() ?: "",
                        line = consoleMessage.lineNumber(),
                        source = consoleMessage.sourceId(),
                    )
                    return true
                }
                override fun onPermissionRequest(request: PermissionRequest) {
                    host.onWebPermissionRequest(request)
                }
                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>?>,
                    fileChooserParams: FileChooserParams,
                ): Boolean = host.onShowFileChooser(fileChooserParams, filePathCallback)
            }
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            transport.webView = popup
            resultMsg.sendToTarget()
            host.onShowPopup(popup, account)
            return true
        }

        override fun onJsAlert(
            view: WebView, url: String?, message: String?,
            result: android.webkit.JsResult,
        ): Boolean {
            AlertDialog.Builder(host.activityContext())
                .setMessage(message ?: "")
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onJsConfirm(
            view: WebView, url: String?, message: String?,
            result: android.webkit.JsResult,
        ): Boolean {
            AlertDialog.Builder(host.activityContext())
                .setMessage(message ?: "")
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }
    }
}
