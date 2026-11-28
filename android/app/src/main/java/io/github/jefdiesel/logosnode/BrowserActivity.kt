package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Locked-down LNS Browser screen for Names Wallet on Android.
 *
 * Security & verification guarantees:
 * - Resolves LNS names on LEZ 0.4 using the app's configured LEZ 0.4 RPC (`lez04.json` /
 *   `wallet-net04-config.json`), deriving name IDs and decryption keys on-device.
 * - Fetches site files from Logos Storage if configured and reachable, otherwise from the public
 *   gateway (`https://<name>.lnsweb.online/`) strictly as an untrusted byte source.
 * - Verifies every file's SHA-256 against the on-chain record/folder list/manifest before display.
 *   Unverified or tampered files are refused with a plain error and never rendered.
 * - Renders verified HTML in a locked-down WebView: JavaScript off, no cookies/DOM storage, no file
 *   or content access, zero network egress (`shouldInterceptRequest` serves only verified files of
 *   the active site on `https://lns-site.invalid/` and blocks everything else).
 * - Other `lns://` links navigate inside this browser; `https://` links open externally only after
 *   explicit user confirmation.
 * - Unregistered names, names with no site, expired names, and `gateway=off` (without Storage)
 *   display one identical line: `There's no site at lns://NAME`.
 */
class BrowserActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val navGen = AtomicLong(0L)
    private val history = LnsLinkPolicy.BrowserHistory()

    private lateinit var root: LinearLayout
    private lateinit var addressBar: EditText
    private lateinit var goButton: Button
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private lateinit var reloadButton: Button
    private lateinit var badgeButton: Button
    private lateinit var contentHost: FrameLayout
    private lateinit var webView: WebView
    private lateinit var homeView: ScrollView
    private lateinit var statusView: ScrollView
    private lateinit var statusTitle: TextView
    private lateinit var statusBody: TextView
    private lateinit var statusRetry: Button
    private lateinit var storageHintText: TextView

    private lateinit var verifiedCache: LnsVerifier.VerifiedCache
    private var activeSession: LnsVerifier.VerifiedSiteSession? = null
    private var activeSiteName: String = ""
    private var activeSitePath: String = "/"
    private var activeCanonicalUrl: String = ""
    private var activeFile: LnsVerifier.VerifiedFile? = null
    private var activeRpcHost: String = LnsNameResolver.loadConfig(null, null).rpcHost
    private var currentStatus: LnsVerifier.VerificationStatus = LnsVerifier.VerificationStatus.NONE
    private var lastErrorMessage: String? = null
    private var loading = false
    private var darkMode = false
    private var backCallback: android.window.OnBackInvokedCallback? = null

    private data class Palette(
        val bg: Int,
        val card: Int,
        val ink: Int,
        val dim: Int,
        val line: Int,
        val field: Int,
        val fieldLine: Int,
        val accent: Int,
        val accentInk: Int,
        val accentText: Int,
        val warn: Int,
        val bad: Int,
    )

    private val palette: Palette
        get() = if (darkMode) {
            Palette(
                bg = Color.rgb(0x11, 0x11, 0x0F),
                card = Color.rgb(0x20, 0x1F, 0x1B),
                ink = Color.rgb(0xED, 0xEA, 0xE2),
                dim = Color.rgb(0xA2, 0x9D, 0x91),
                line = Color.rgb(0x3A, 0x38, 0x32),
                field = Color.rgb(0x16, 0x16, 0x13),
                fieldLine = Color.rgb(0x7D, 0x78, 0x6E),
                accent = Color.rgb(0xF0, 0x79, 0x4A),
                accentInk = Color.rgb(0x1B, 0x1A, 0x17),
                accentText = Color.rgb(0xF0, 0x79, 0x4A),
                warn = Color.rgb(0xD9, 0xB4, 0x5F),
                bad = Color.rgb(0xE8, 0x80, 0x6F),
            )
        } else {
            Palette(
                bg = Color.rgb(0xF4, 0xF2, 0xEC),
                card = Color.rgb(0xFF, 0xFE, 0xFB),
                ink = Color.rgb(0x1B, 0x1A, 0x17),
                dim = Color.rgb(0x6D, 0x69, 0x60),
                line = Color.rgb(0xD6, 0xD1, 0xC4),
                field = Color.rgb(0xF7, 0xF5, 0xEF),
                fieldLine = Color.rgb(0x8A, 0x84, 0x76),
                accent = Color.rgb(0xE8, 0x66, 0x2F),
                accentInk = Color.rgb(0x1B, 0x1A, 0x17),
                accentText = Color.rgb(0xA8, 0x47, 0x0C),
                warn = Color.rgb(0x7F, 0x5D, 0x0C),
                bad = Color.rgb(0xA8, 0x32, 0x2A),
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        verifiedCache = LnsVerifier.VerifiedCache(File(cacheDir, "lns-verified"))
        activeRpcHost = currentLezConfig().rpcHost

        buildUi()
        Insets.pad(root)
        setContentView(root)
        applySystemBars()
        registerBackHandler()

        val initial = intent?.getStringExtra(EXTRA_INITIAL_URL)?.trim().orEmpty()
        if (initial.isNotEmpty()) {
            addressBar.setText(initial)
            navigate(initial, pushHistory = true)
        } else {
            showHome()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyTextScaling()
    }

    override fun onDestroy() {
        navGen.incrementAndGet()
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
        io.shutdownNow()
        try {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.clearHistory()
            webView.clearFormData()
            webView.clearCache(true)
            webView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ---- UI construction (standard Android views, no AndroidX, WCAG AA, >= 48dp targets) ----

    private fun buildUi() {
        val p = palette
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
        }

        val chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        // Row 1: Close (back to wallet), address field, Go
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val closeBtn = makeToolButton("✕", "Back to wallet") { finish() }
        addressBar = EditText(this).apply {
            hint = "lns://name or name"
            contentDescription = "LNS address"
            setTextColor(p.ink)
            setHintTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pillDrawable(p.field, p.fieldLine, dp(10).toFloat(), dp(1.5f))
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    submitAddressBar()
                    true
                } else {
                    false
                }
            }
        }
        goButton = Button(this).apply {
            text = "Go"
            isAllCaps = false
            contentDescription = "Open address"
            setTextColor(p.accentInk)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minWidth = dp(52)
            minimumWidth = dp(52)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = pillDrawable(p.accent, p.accent, dp(10).toFloat(), 0)
            setOnClickListener { submitAddressBar() }
        }

        row1.addView(closeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        row1.addView(
            addressBar,
            LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            },
        )
        row1.addView(goButton, LinearLayout.LayoutParams(WRAP, dp(48)))
        chrome.addView(row1, LinearLayout.LayoutParams(MATCH, WRAP))

        // Row 2: Back, Forward, Reload/Stop, Verification badge
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        backButton = makeToolButton("‹", "Back") { goBackInHistory() }
        forwardButton = makeToolButton("›", "Forward") { goForwardInHistory() }
        reloadButton = makeToolButton("↻", "Reload page") { onReloadOrStop() }

        badgeButton = Button(this).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(44)
            minimumHeight = dp(44)
            minWidth = dp(48)
            minimumWidth = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            setOnClickListener { showVerificationDetails() }
        }

        row2.addView(backButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        row2.addView(forwardButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        row2.addView(reloadButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        row2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        row2.addView(badgeButton, LinearLayout.LayoutParams(WRAP, dp(44)))
        chrome.addView(row2, LinearLayout.LayoutParams(MATCH, WRAP))

        val divider = View(this).apply { setBackgroundColor(p.line) }
        root.addView(chrome, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(divider, LinearLayout.LayoutParams(MATCH, dp(1)))

        // Main content container: Home, Locked-down WebView, or Status/No-site/Error view
        contentHost = FrameLayout(this).apply { setBackgroundColor(p.bg) }
        webView = createLockedWebView()
        homeView = buildHomeView()
        statusView = buildStatusView()

        contentHost.addView(webView, FrameLayout.LayoutParams(MATCH, MATCH))
        contentHost.addView(homeView, FrameLayout.LayoutParams(MATCH, MATCH))
        contentHost.addView(statusView, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(contentHost, LinearLayout.LayoutParams(MATCH, 0, 1f))

        updateHistoryButtons()
        applyBadge(LnsVerifier.VerificationStatus.NONE)
    }

    private fun buildHomeView(): ScrollView {
        val p = palette
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = pillDrawable(p.card, p.line, dp(14).toFloat(), dp(1))
        }
        val heading = TextView(this).apply {
            text = "LNS Browser"
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextIsSelectable(true)
        }
        val intro = TextView(this).apply {
            text = "Enter an LNS name above, such as alice or lns://alice/docs. " +
                "Every file is checked against the SHA-256 hash in the LNS record returned by your LEZ RPC before it is shown. " +
                "JavaScript and external network requests are turned off."
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(12))
            setTextIsSelectable(true)
        }
        storageHintText = TextView(this).apply {
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, 0, 0, dp(12))
            setTextIsSelectable(true)
        }
        refreshStorageHint()

        val storageBtn = Button(this).apply {
            text = "Storage node settings"
            isAllCaps = false
            contentDescription = "Configure optional Logos Storage node address"
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = pillDrawable(p.field, p.fieldLine, dp(10).toFloat(), dp(1))
            setOnClickListener { showStorageSettingsDialog() }
        }

        card.addView(heading, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(intro, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(storageHintText, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(storageBtn, LinearLayout.LayoutParams(WRAP, WRAP))
        box.addView(card, LinearLayout.LayoutParams(MATCH, WRAP))

        return ScrollView(this).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
            addView(box, FrameLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun buildStatusView(): ScrollView {
        val p = palette
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(36), dp(24), dp(24))
        }
        statusTitle = TextView(this).apply {
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }
        statusBody = TextView(this).apply {
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(4).toFloat(), 1f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(18))
            setTextIsSelectable(true)
        }
        statusRetry = Button(this).apply {
            text = "Try again"
            isAllCaps = false
            contentDescription = "Try loading this address again"
            setTextColor(p.accentInk)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = pillDrawable(p.accent, p.accent, dp(10).toFloat(), 0)
            visibility = View.GONE
            setOnClickListener { reloadCurrent() }
        }
        box.addView(statusTitle, LinearLayout.LayoutParams(MATCH, WRAP))
        box.addView(statusBody, LinearLayout.LayoutParams(MATCH, WRAP))
        box.addView(statusRetry, LinearLayout.LayoutParams(WRAP, WRAP))

        return ScrollView(this).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
            visibility = View.GONE
            addView(box, FrameLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun makeToolButton(symbol: String, desc: String, onClick: () -> Unit): Button {
        val p = palette
        return Button(this).apply {
            text = symbol
            isAllCaps = false
            contentDescription = desc
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(0, 0, 0, 0)
            background = pillDrawable(p.field, p.line, dp(10).toFloat(), dp(1))
            setOnClickListener { onClick() }
        }
    }

    // ---- Locked-down WebView ----

    @Suppress("DEPRECATION")
    private fun createLockedWebView(): WebView = WebView(this).apply {
        setBackgroundColor(palette.bg)
        settings.javaScriptEnabled = false
        settings.domStorageEnabled = false
        settings.databaseEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.saveFormData = false
        settings.setGeolocationEnabled(false)
        settings.mediaPlaybackRequiresUserGesture = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.loadsImagesAutomatically = true
        settings.textZoom = computeTextZoom()
        // The browser has its own process and WebView folder (LogosApp), so no cookies at all: the wallet's
        // app key cookie lives in the wallet's WebView folder and is never in reach of a site.
        CookieManager.getInstance().setAcceptCookie(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        clearCache(true)
        clearHistory()
        webViewClient = LockedWebViewClient()
        visibility = View.GONE
    }

    private fun computeTextZoom(): Int =
        (resources.configuration.fontScale * 100f).toInt().coerceIn(50, 300)

    private fun applyTextScaling() {
        if (::webView.isInitialized) {
            webView.settings.textZoom = computeTextZoom()
        }
    }

    private inner class LockedWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url?.toString().orEmpty()
            val decision = LnsLinkPolicy.decideNavigation(url, activeSiteName, activeSitePath)
            return when (decision) {
                is LnsLinkPolicy.NavDecision.NavigateLns -> {
                    main.post { navigate(decision.target.canonical, pushHistory = true) }
                    true
                }
                is LnsLinkPolicy.NavDecision.SamePageAnchor -> {
                    // Allow in-page #section scrolling on the currently loaded verified page.
                    false
                }
                is LnsLinkPolicy.NavDecision.ConfirmExternalHttps -> {
                    main.post { confirmExternalLink(decision.url) }
                    true
                }
                is LnsLinkPolicy.NavDecision.Block -> {
                    main.post {
                        Toast.makeText(this@BrowserActivity, decision.reason, Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val url = request.url?.toString().orEmpty()
            val decision = LnsLinkPolicy.decideSubresourceRequest(url)
            if (decision !is LnsLinkPolicy.SubresourceDecision.ServeSiteFile) {
                return blockedResponse()
            }
            val session = activeSession ?: return blockedResponse()
            val outcome = session.loadSubresource(decision.sitePath)
            if (outcome !is LnsVerifier.FileOutcome.Ready) {
                return blockedResponse()
            }
            val file = outcome.file
            val encoding = if (file.mime.startsWith("text/") || file.mime == "image/svg+xml" || file.mime == "application/json") {
                "UTF-8"
            } else {
                null
            }
            val headers = mapOf(
                "Content-Security-Policy" to LnsHtmlSanitizer.STRICT_CSP,
                "X-Content-Type-Options" to "nosniff",
                "Cache-Control" to "no-store",
            )
            return WebResourceResponse(
                file.mime,
                encoding,
                200,
                "OK",
                headers,
                ByteArrayInputStream(file.bytes),
            )
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === webView) {
                main.post {
                    contentHost.removeView(webView)
                    try { webView.destroy() } catch (_: Exception) {}
                    webView = createLockedWebView()
                    contentHost.addView(webView, 0, FrameLayout.LayoutParams(MATCH, MATCH))
                    showError(
                        title = "Page viewer stopped",
                        body = "The page viewer was stopped by Android. Tap Try again to reload.",
                        badge = LnsVerifier.VerificationStatus.UNVERIFIED,
                        showRetry = activeCanonicalUrl.isNotEmpty(),
                    )
                }
            }
            return true
        }
    }

    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Blocked",
        mapOf("X-Content-Type-Options" to "nosniff"),
        ByteArrayInputStream(ByteArray(0)),
    )

    // ---- Navigation & verification pipeline ----

    private fun submitAddressBar() {
        hideKeyboard()
        val raw = addressBar.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) {
            showHome()
            return
        }
        navigate(raw, pushHistory = true)
    }

    private fun navigate(rawInput: String, pushHistory: Boolean) {
        val gen = navGen.incrementAndGet()
        loading = true
        activeFile = null
        lastErrorMessage = null
        // Always reset verification badge & hide stale verified content before starting a new load
        clearWebViewContent()
        applyBadge(LnsVerifier.VerificationStatus.LOADING)
        updateReloadButton()

        val preview = when (val parsed = LnsUrl.parseUrl(rawInput)) {
            is LnsUrl.ParsedUrl.Lns -> {
                addressBar.setText(parsed.canonical)
                activeCanonicalUrl = parsed.canonical
                if (pushHistory) history.push(parsed.canonical)
                parsed.canonical
            }
            is LnsUrl.ParsedUrl.Cid -> {
                addressBar.setText(parsed.canonical)
                activeCanonicalUrl = parsed.canonical
                parsed.canonical
            }
            is LnsUrl.ParsedUrl.Invalid -> {
                rawInput
            }
        }
        updateHistoryButtons()
        showLoading("Checking $preview…")

        val config = currentLezConfig()
        activeRpcHost = config.rpcHost
        val storageUrl = readStorageUrl()

        io.execute {
            val resolver = LnsNameResolver(
                registry = config.lnsRegistry,
                rpcHost = config.rpcHost,
                fetcher = HttpLez04AccountFetcher(config.rpcUrl, config.chainId),
            )
            val loader = LnsVerifier.SiteLoader(
                resolver = resolver,
                storageSourceProvider = {
                    storageUrl?.let {
                        try {
                            LnsVerifier.LogosStorageByteSource(it)
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    }
                },
                gatewaySourceProvider = { LnsVerifier.GatewayByteSource() },
                cache = verifiedCache,
            )
            val outcome = loader.open(rawInput)
            main.post {
                if (navGen.get() != gen) return@post // stale request superseded
                loading = false
                updateReloadButton()
                handleOutcome(outcome)
            }
        }
    }

    private fun handleOutcome(outcome: LnsVerifier.SiteLoadOutcome) {
        when (outcome) {
            is LnsVerifier.SiteLoadOutcome.Loaded -> {
                activeSession = outcome.session
                activeSiteName = outcome.url.name
                activeSitePath = outcome.file.canonicalPath
                activeCanonicalUrl = outcome.url.canonical
                activeFile = outcome.file
                activeRpcHost = outcome.session.rpcHost
                lastErrorMessage = null
                addressBar.setText(outcome.url.canonical)

                val prepared = LnsHtmlSanitizer.prepareForWebView(outcome.file, darkMode)
                val baseUrl = LnsLinkPolicy.baseUrlForSitePath(outcome.file.canonicalPath)
                applyBadge(outcome.file.status)
                showWebPage(baseUrl, prepared.html)
                announce("Loaded ${prepared.title ?: outcome.url.canonical}, ${LnsLinkPolicy.badgeFor(outcome.file.status).label}")
            }
            is LnsVerifier.SiteLoadOutcome.NoSite -> {
                activeSession = null
                activeSiteName = outcome.name
                activeSitePath = "/"
                activeFile = null
                lastErrorMessage = null
                // Exact single line, identical for unregistered, no site, expired, and gateway=off; no badge
                applyBadge(LnsVerifier.VerificationStatus.NONE)
                showNoSite(outcome.message)
                announce(outcome.message)
            }
            is LnsVerifier.SiteLoadOutcome.NotFound -> {
                activeSession = outcome.session
                activeSiteName = outcome.url.name
                activeSitePath = outcome.url.path
                activeFile = null
                lastErrorMessage = outcome.message
                applyBadge(LnsVerifier.VerificationStatus.UNVERIFIED)
                showError("Page not found", outcome.message, LnsVerifier.VerificationStatus.UNVERIFIED, showRetry = false)
                announce(outcome.message)
            }
            is LnsVerifier.SiteLoadOutcome.Unverified -> {
                activeSession = null
                activeFile = null
                outcome.rpcHost?.let { activeRpcHost = it }
                lastErrorMessage = outcome.message
                applyBadge(LnsVerifier.VerificationStatus.UNVERIFIED)
                showError("Unverified file refused", outcome.message, LnsVerifier.VerificationStatus.UNVERIFIED, showRetry = true)
                announce("Unverified file refused. ${outcome.message}")
            }
            is LnsVerifier.SiteLoadOutcome.LoadError -> {
                activeSession = null
                activeFile = null
                outcome.rpcHost?.let { activeRpcHost = it }
                lastErrorMessage = outcome.message
                applyBadge(LnsVerifier.VerificationStatus.UNVERIFIED)
                showError("Could not open site", outcome.message, LnsVerifier.VerificationStatus.UNVERIFIED, showRetry = true)
                announce(outcome.message)
            }
        }
        updateHistoryButtons()
    }

    private fun onReloadOrStop() {
        if (loading) {
            navGen.incrementAndGet()
            loading = false
            updateReloadButton()
            clearWebViewContent()
            applyBadge(LnsVerifier.VerificationStatus.UNVERIFIED)
            showError("Stopped", "Loading was stopped before verification finished.", LnsVerifier.VerificationStatus.UNVERIFIED, showRetry = true)
            announce("Loading stopped")
        } else {
            reloadCurrent()
        }
    }

    private fun reloadCurrent() {
        val target = activeCanonicalUrl.ifEmpty { addressBar.text?.toString().orEmpty().trim() }
        if (target.isEmpty()) {
            showHome()
        } else {
            navigate(target, pushHistory = false)
        }
    }

    private fun goBackInHistory() {
        val prev = history.goBack() ?: return
        navigate(prev, pushHistory = false)
    }

    private fun goForwardInHistory() {
        val next = history.goForward() ?: return
        navigate(next, pushHistory = false)
    }

    // ---- View state switching ----

    private fun showHome() {
        navGen.incrementAndGet()
        loading = false
        activeSession = null
        activeFile = null
        activeCanonicalUrl = ""
        clearWebViewContent()
        applyBadge(LnsVerifier.VerificationStatus.NONE)
        updateReloadButton()
        updateHistoryButtons()
        refreshStorageHint()
        homeView.visibility = View.VISIBLE
        webView.visibility = View.GONE
        statusView.visibility = View.GONE
    }

    private fun showLoading(message: String) {
        homeView.visibility = View.GONE
        webView.visibility = View.GONE
        statusView.visibility = View.VISIBLE
        statusTitle.text = message
        statusTitle.setTextColor(palette.ink)
        statusBody.text = ""
        statusBody.visibility = View.GONE
        statusRetry.visibility = View.GONE
    }

    private fun showNoSite(singleLine: String) {
        homeView.visibility = View.GONE
        webView.visibility = View.GONE
        statusView.visibility = View.VISIBLE
        statusTitle.text = singleLine
        statusTitle.setTextColor(palette.ink)
        statusBody.text = ""
        statusBody.visibility = View.GONE
        statusRetry.visibility = View.GONE
    }

    private fun showError(
        title: String,
        body: String,
        badge: LnsVerifier.VerificationStatus,
        showRetry: Boolean,
    ) {
        homeView.visibility = View.GONE
        webView.visibility = View.GONE
        statusView.visibility = View.VISIBLE
        statusTitle.text = title
        statusTitle.setTextColor(if (badge == LnsVerifier.VerificationStatus.UNVERIFIED) palette.bad else palette.ink)
        statusBody.text = body
        statusBody.visibility = View.VISIBLE
        statusRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    private fun showWebPage(baseUrl: String, sanitizedHtml: String) {
        homeView.visibility = View.GONE
        statusView.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.settings.textZoom = computeTextZoom()
        webView.loadDataWithBaseURL(baseUrl, sanitizedHtml, "text/html", "UTF-8", null)
    }

    private fun clearWebViewContent() {
        if (!::webView.isInitialized) return
        webView.stopLoading()
        webView.loadUrl("about:blank")
    }

    private fun applyBadge(status: LnsVerifier.VerificationStatus) {
        currentStatus = status
        val ui = LnsLinkPolicy.badgeFor(status)
        val p = palette
        if (!ui.visible) {
            badgeButton.visibility = View.GONE
            return
        }
        badgeButton.visibility = View.VISIBLE
        badgeButton.text = ui.label
        badgeButton.contentDescription = ui.contentDescription
        when (ui.kind) {
            LnsLinkPolicy.BadgeKind.VERIFIED, LnsLinkPolicy.BadgeKind.ON_CHAIN -> {
                badgeButton.setTextColor(p.ink)
                badgeButton.background = pillDrawable(p.field, p.ink, dp(999).toFloat(), dp(1.5f))
            }
            LnsLinkPolicy.BadgeKind.LOADING -> {
                badgeButton.setTextColor(p.dim)
                badgeButton.background = pillDrawable(p.field, p.line, dp(999).toFloat(), dp(1))
            }
            LnsLinkPolicy.BadgeKind.UNVERIFIED -> {
                badgeButton.setTextColor(p.bad)
                badgeButton.background = pillDrawable(p.field, p.bad, dp(999).toFloat(), dp(1.5f))
            }
            LnsLinkPolicy.BadgeKind.HIDDEN -> badgeButton.visibility = View.GONE
        }
    }

    private fun updateReloadButton() {
        if (loading) {
            reloadButton.text = "✕"
            reloadButton.contentDescription = "Stop loading"
        } else {
            reloadButton.text = "↻"
            reloadButton.contentDescription = "Reload page"
        }
    }

    private fun updateHistoryButtons() {
        backButton.isEnabled = history.canGoBack
        backButton.alpha = if (history.canGoBack) 1f else 0.4f
        forwardButton.isEnabled = history.canGoForward
        forwardButton.alpha = if (history.canGoForward) 1f else 0.4f
    }

    // ---- Dialogs (external link confirmation, verification details, Storage node URL) ----

    private fun confirmExternalLink(url: String) {
        val messageView = TextView(this).apply {
            text = "This link leaves the LNS browser and opens in your phone's web browser. " +
                "External websites are not checked against LNS.\n\n$url"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(dp(22), dp(14), dp(22), dp(6))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Open external link?")
            .setView(messageView)
            .setPositiveButton("Open") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                    Toast.makeText(this, "No web browser is available to open this link.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Copy link") { _, _ ->
                copyToClipboard("External link", url)
                Toast.makeText(this, "Link copied.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showVerificationDetails() {
        val ui = LnsLinkPolicy.badgeFor(currentStatus)
        val file = activeFile
        val lines = ArrayList<String>()
        if (activeCanonicalUrl.isNotEmpty()) lines.add("Address: $activeCanonicalUrl")
        lines.add("Status: ${ui.label}")
        when (currentStatus) {
            LnsVerifier.VerificationStatus.VERIFIED -> {
                lines.add("Every file shown matched the SHA-256 hash in the LNS record returned by your LEZ RPC.")
            }
            LnsVerifier.VerificationStatus.ON_CHAIN -> {
                lines.add("This page was stored directly in the LNS record returned by your LEZ RPC.")
            }
            LnsVerifier.VerificationStatus.UNVERIFIED -> {
                lines.add(lastErrorMessage ?: "This site could not be verified and was not shown.")
            }
            else -> Unit
        }
        lines.add("LEZ RPC: $activeRpcHost")
        if (file != null) {
            lines.add("Source: ${file.sourceLabel}")
            file.cid?.let { lines.add("CID: $it") }
            file.sha256?.let { lines.add("SHA-256: $it") }
        }
        val detailText = lines.joinToString("\n\n")
        val view = TextView(this).apply {
            text = detailText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(22), dp(14), dp(22), dp(8))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Verification details")
            .setView(view)
            .setPositiveButton("Close", null)
            .setNeutralButton("Storage node") { _, _ -> showStorageSettingsDialog() }
            .setNegativeButton("Copy details") { _, _ ->
                copyToClipboard("LNS verification", detailText)
                Toast.makeText(this, "Details copied.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showStorageSettingsDialog() {
        val current = readStorageUrl().orEmpty()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }
        val note = TextView(this).apply {
            text = "Optional Logos Storage node: its API address, such as https://storage.example/api/storage/v1, or " +
                "http://127.0.0.1:<port>/api/storage/v1 on this phone (port 8080 is not allowed). " +
                "Leave blank to use the public gateway as a byte source only."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(10))
            setTextIsSelectable(true)
        }
        val input = EditText(this).apply {
            setText(current)
            hint = "http://127.0.0.1:<port>/api/storage/v1"
            contentDescription = "Logos Storage node URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            minHeight = dp(48)
        }
        container.addView(note)
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("Logos Storage node")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isEmpty()) {
                    writeStorageUrl(null)
                    refreshStorageHint()
                    Toast.makeText(this, "Storage node cleared.", Toast.LENGTH_SHORT).show()
                } else {
                    val norm = LnsUrl.normalizeStorageUrl(raw)
                    if (norm == null) {
                        Toast.makeText(
                            this,
                            "Invalid Storage URL. Use https:// or http://127.0.0.1:<port>, and never port 8080.",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        writeStorageUrl(norm)
                        refreshStorageHint()
                        Toast.makeText(this, "Storage node saved.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Config & settings helpers ----

    private fun currentLezConfig(): LnsNameResolver.Lez04Config =
        LnsNameResolver.loadConfig(File(filesDir, "webapp"), WalletServer.dataDir(this))

    private fun settingsFile(): File = File(WalletServer.dataDir(this), "lns-browser-settings.json")

    private fun readStorageUrl(): String? = try {
        val f = settingsFile()
        if (!f.isFile) null
        else LnsUrl.normalizeStorageUrl(JSONObject(f.readText(StandardCharsets.UTF_8)).optString("storage_url", ""))
    } catch (_: Exception) {
        null
    }

    private fun writeStorageUrl(url: String?) {
        try {
            val f = settingsFile()
            f.parentFile?.mkdirs()
            if (url == null) {
                f.delete()
            } else {
                f.writeText(JSONObject().put("storage_url", url).toString(), StandardCharsets.UTF_8)
            }
        } catch (_: Exception) {
        }
    }

    private fun refreshStorageHint() {
        if (!::storageHintText.isInitialized) return
        val s = readStorageUrl()
        val cfg = currentLezConfig()
        storageHintText.text = if (s != null) {
            "LEZ RPC: ${cfg.rpcHost}\nStorage node: $s (public gateway fallback)"
        } else {
            "LEZ RPC: ${cfg.rpcHost}\nByte source: public gateway (verified locally by SHA-256)"
        }
    }

    // ---- System chrome, back button, keyboard, clipboard ----

    private fun applySystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            val light = !darkMode
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
        }
    }

    private fun registerBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = android.window.OnBackInvokedCallback {
                if (history.canGoBack) goBackInHistory() else finish()
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb,
            )
            backCallback = cb
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (history.canGoBack) {
            goBackInHistory()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(addressBar.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        try {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun announce(text: String) {
        if (::root.isInitialized) root.announceForAccessibility(text)
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusPx: Float, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (strokePx > 0) setStroke(strokePx, stroke)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_INITIAL_URL = "initial_url"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
