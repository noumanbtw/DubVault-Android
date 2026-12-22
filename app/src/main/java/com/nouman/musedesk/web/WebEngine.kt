package com.nouman.musedesk.web

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.nouman.musedesk.model.Account
import com.nouman.musedesk.model.UaPolicy

/**
 * Owns the account WebViews.
 *
 * Each account gets a WebView bound to its own AndroidX WebKit profile
 * (ProfileStore) — fully isolated cookies/storage/cache, the Android
 * equivalent of muse-desk's `persist:muse-acct-<id>` Electron partitions.
 * Recently used WebViews stay alive (LRU, max [MAX_ALIVE]) so switching
 * accounts is instant and never reloads the page — same as the desktop app.
 *
 * If the device's WebView provider does not support multi-profile, accounts
 * fall back to the shared default profile and [multiProfileSupported] is
 * false so the UI can warn honestly instead of pretending isolation exists.
 */
object WebEngine {

    const val MAX_ALIVE = 4

    val multiProfileSupported: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
            .getOrDefault(false)
    }

    interface Host {
        fun activityContext(): Context
        fun onProgress(accountId: String, progress: Int)
        fun onPageTitle(accountId: String, title: String?)
        fun onMainFrameError(accountId: String, description: String)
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
    private var currentAccountId: String? = null

    fun setCurrent(accountId: String?) {
        currentAccountId = accountId
    }

    fun isAlive(accountId: String): Boolean = alive.containsKey(accountId)

    fun peek(accountId: String): WebView? = alive[accountId]

    /**
     * Returns the account's WebView, creating (and profile-binding) it on
     * first use. A freshly created WebView loads the account URL; a kept-alive
     * one is returned exactly as it was left — no reload.
     */
    fun obtain(context: Context, account: Account, host: Host): WebView {
        accountsById[account.id] = account
        alive[account.id]?.let { return it }
        val webView = createWebView(context, account, host)
        alive[account.id] = webView
        evictOverflow()
        webView.loadUrl(account.url)
        return webView
    }

    /** Refresh stored metadata (name/UA mode edits) for a live account. */
    fun updateAccount(account: Account) {
        accountsById[account.id] = account
    }

    /** Re-applies UA/viewport after a UA-mode change and reloads the page. */
    fun applyUaMode(account: Account) {
        accountsById[account.id] = account
        val webView = alive[account.id] ?: return
        val url = webView.url ?: account.url
        applyUa(webView, account, url)
        webView.settings.useWideViewPort = UaPolicy.useWideViewport(account.uaMode)
        webView.settings.loadWithOverviewMode = UaPolicy.useWideViewport(account.uaMode)
        webView.reload()
    }

    fun destroyAccount(accountId: String) {
        alive.remove(accountId)?.let { destroy(it) }
        accountsById.remove(accountId)
        if (currentAccountId == accountId) currentAccountId = null
    }

    fun destroyAll() {
        alive.values.forEach { destroy(it) }
        alive.clear()
        accountsById.clear()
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
            val eldest = alive.keys.firstOrNull { it != currentAccountId } ?: break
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

    // ------------------------------------------------------------------ setup

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, account: Account, host: Host): WebView {
        val webView = WebView(context)

        // Bind the isolated profile BEFORE any navigation or settings use.
        if (multiProfileSupported) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(account.profileName)
                WebViewCompat.setProfile(webView, account.profileName)
            }
        }

        val cookieManager = if (multiProfileSupported) {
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
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = UaPolicy.useWideViewport(account.uaMode)
            loadWithOverviewMode = UaPolicy.useWideViewport(account.uaMode)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            safeBrowsingEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, true) }
        }
        applyUa(webView, account, account.url)

        webView.webViewClient = AccountClient(account.id, host)
        webView.webChromeClient = AccountChromeClient(account.id, host)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val acct = accountsById[account.id] ?: account
            host.onDownload(acct, url, userAgent, contentDisposition, mimeType)
        }
        return webView
    }

    private fun applyUa(webView: WebView, account: Account, url: String?) {
        val desired = UaPolicy.resolve(
            account.uaMode, url,
            WebSettings.getDefaultUserAgent(webView.context),
        )
        if (webView.settings.userAgentString != desired) {
            webView.settings.userAgentString = desired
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
            // Server redirects can land on Google sign-in without passing
            // through shouldOverrideUrlLoading; catch that here, once per URL.
            val account = accountsById[accountId] ?: return
            if (url == null) return
            val desired = desiredUa(view, account, url)
            if (view.settings.userAgentString != desired && uaReloadedFor.add(url)) {
                view.stopLoading()
                view.settings.userAgentString = desired
                view.loadUrl(url)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                host.onMainFrameError(
                    accountId,
                    error.description?.toString() ?: "Page failed to load",
                )
            }
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            // Renderer died (usually OOM with several accounts alive).
            // Drop the corpse; the account reloads fresh on next open and
            // its profile/session is untouched.
            alive.remove(accountId)
            runCatching { view.destroy() }
            host.onRendererGone(accountId)
            return true
        }
    }

    private class AccountChromeClient(
        private val accountId: String,
        private val host: Host,
    ) : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            host.onProgress(accountId, newProgress)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            host.onPageTitle(accountId, title)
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
                userAgentString = view.settings.userAgentString
            }
            popup.webViewClient = AccountClient(accountId, host)
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView) {
                    host.onClosePopup(window)
                }
                override fun onProgressChanged(v: WebView, p: Int) {
                    host.onProgress(accountId, p)
                }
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
