package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.Log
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
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
 * - Other `lns://` links navigate inside this browser, and so do gateway links to LNS sites
 *   (`https://<name>.lnsweb.online/...`, `.nameswallet.app`: LnsLinkPolicy.gatewayLinkToLns); other `https://` links
 *   open externally only after explicit user confirmation.
 * - Unregistered names, names with no site, expired names, and `gateway=off` (without Storage)
 *   display one identical line: `There's no site at lns://NAME`.
 * - Video and audio (LnsMedia): same-site files only, tap to play, a size cap shown before playing, the WebView's own
 *   player; on the tap the file is downloaded in full, hashed, and only then served to the player from that checked
 *   copy (with byte ranges), at a per-page-view address no page can guess.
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
    private lateinit var mediaStatus: TextView
    private lateinit var chromeBox: View
    private lateinit var chromeLine: View
    /** Browser settings, in place of the page while it shows (the browser's chrome steps aside); Back closes it. */
    private lateinit var settingsScreen: BrowserSettingsScreen
    private val settingsIo = Executors.newSingleThreadExecutor()
    /** Native PDF viewer, in place of the page while it shows (Back returns to the page or card). */
    private lateinit var pdfViewerScreen: PdfViewerScreen
    private lateinit var pdfProgressOverlay: FrameLayout
    private lateinit var pdfProgressText: TextView
    private lateinit var pdfProgressBar: ProgressBar
    private val pdfIo = Executors.newSingleThreadExecutor()
    private val pdfGen = AtomicLong(0L)
    private val pdfCancelled = AtomicBoolean(false)
    private lateinit var pdfCache: LnsPdf.PdfCache
    private lateinit var mediaDir: File

    private lateinit var verifiedCache: LnsVerifier.VerifiedCache
    private var activeSession: LnsVerifier.VerifiedSiteSession? = null
    private var activeSiteName: String = ""
    private var activeSitePath: String = "/"
    private var activeCanonicalUrl: String = ""
    private var activeFile: LnsVerifier.VerifiedFile? = null
    /** Which byte sources delivered bytes for the page shown (LnsFetchPath); null while loading and on the home screen. */
    private var activeFetchLoad: LnsFetchPath.Load? = null
    private var activeRpcHost: String = ""
    private var currentStatus: LnsVerifier.VerificationStatus = LnsVerifier.VerificationStatus.NONE
    private var lastErrorMessage: String? = null
    private var loading = false
    private var darkMode = false
    private var backCallback: android.window.OnBackInvokedCallback? = null

    /**
     * The verified page the WebView is opening: its `https://lns-site.invalid/...` URL and the sanitized HTML.
     * The page is loaded with `loadUrl` and its main-frame request is answered here in `shouldInterceptRequest`,
     * never through a `data:` URL (current WebViews send `loadDataWithBaseURL`'s `data:` navigation to
     * `shouldInterceptRequest`, where a refusal broke every page with ERR_HTTP_RESPONSE_CODE_FAILURE).
     */
    private class PageDoc(
        val url: String,
        val html: ByteArray,
        val assetPath: String? = null,
        val assetMime: String? = null,
        val assetBytes: ByteArray? = null,
    )
    @Volatile private var pageDoc: PageDoc? = null

    /** One playable video or audio file of the page shown, by its player token (LnsMedia). */
    private class MediaItem(
        val token: String,
        val gen: Long,
        val kind: LnsMedia.Kind,
        val mime: String,
        val ref: LnsVerifier.FileRef,
        val sizeHint: Long?,
        val capBytes: Long,
        val session: LnsVerifier.VerifiedSiteSession,
    ) {
        val lock = Any()
        @Volatile var file: File? = null
        @Volatile var refused: String? = null
        @Volatile var approved = false
        @Volatile var lastUsed = 0L
    }

    private class PreparedMedia(val plans: Map<String, LnsMedia.Plan>, val items: Map<String, MediaItem>)

    private class PreparedPdfs(
        val plans: Map<LnsPdf.PdfTarget, LnsPdf.PdfPlan>,
        val titles: Map<LnsPdf.PdfTarget, String>,
        val sizes: Map<LnsPdf.PdfTarget, Long>,
    )

    private val mediaItems = ConcurrentHashMap<String, MediaItem>()
    private val pdfTitles = ConcurrentHashMap<LnsPdf.PdfTarget, String>()
    private val pdfSizes = ConcurrentHashMap<LnsPdf.PdfTarget, Long>()
    private var activeLezConfig: LnsNameResolver.Lez04Config? = null
    private val consentLatches: MutableSet<CountDownLatch> = Collections.synchronizedSet(HashSet())
    private var consentDialog: AlertDialog? = null
    @Volatile private var destroyed = false
    private val hideMediaStatus = Runnable { if (::mediaStatus.isInitialized) mediaStatus.visibility = View.GONE }

    // its colours, light and dark: BrowserPalette (checked for WCAG AA contrast by BrowserPaletteTest)
    private val palette: BrowserPalette
        get() = BrowserPalette.of(darkMode)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        // Debug builds, and the emulator test's release-type build (`e2e`, never shipped), let the test read the page.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG || BuildConfig.E2E_DEVTOOLS)
        verifiedCache = LnsVerifier.VerifiedCache(File(cacheDir, "lns-verified"))
        mediaDir = File(cacheDir, "lns-media")
        clearMediaFiles()
        pdfCache = LnsPdf.PdfCache(File(cacheDir, "lns-pdf"))
        pdfCache.cleanStaleParts()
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

    // ---- in the app: while this screen shows, the wallet isn't "left" (its one-minute leave grace doesn't run), so X
    // goes back to it open (Jef 2026-11-28: "closing the Browser with X must return to the app's wallet, not the lock
    // screen"): "visible" every few seconds, through WalletLock's provider in the wallet's process
    // (server.native_visibility); it never unlocks a locked wallet. Only the person's own touches count as use
    // ("browsing", onUserInteraction, at most every few seconds), so the idle auto-lock still runs while the browser
    // just sits in front (review 2). Leaving the app from here (Home, the screen off) reports "hidden".
    private val inApp = object : Runnable {
        override fun run() {
            io.execute { WalletLock.report(this@BrowserActivity, "visible", onlyIfRunning = true) }
            main.postDelayed(this, IN_APP_EVERY_MS)
        }
    }
    @Volatile private var lastUse = 0L

    override fun onUserInteraction() {
        super.onUserInteraction()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastUse >= IN_APP_EVERY_MS) {
            lastUse = now
            io.execute { WalletLock.report(this, "browsing", onlyIfRunning = true) }
        }
    }

    override fun onStart() {
        super.onStart()
        main.removeCallbacks(inApp)
        main.post(inApp)
    }

    override fun onStop() {
        main.removeCallbacks(inApp)
        // left the app from here; not when going back to the wallet's screen (finishing): that screen reports itself
        if (!isFinishing) io.execute { WalletLock.report(this, "hidden", onlyIfRunning = true) }
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(inApp)
        destroyed = true
        navGen.incrementAndGet()
        pdfGen.incrementAndGet()
        pdfCancelled.set(true)
        releaseConsent()
        mediaItems.clear()
        clearMediaFiles()
        if (::pdfViewerScreen.isInitialized) pdfViewerScreen.destroy()
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
        io.shutdownNow()
        pdfIo.shutdownNow()
        settingsIo.shutdown()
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
        // the gear (top right, as on every screen of the app): a small menu, Browser settings or the app's main Settings,
        // so both are one tap away from any page
        lateinit var gearButton: Button
        gearButton = makeToolButton("⚙\uFE0E", "Settings") { showSettingsMenu(gearButton) }
        row2.addView(gearButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) })
        chrome.addView(row2, LinearLayout.LayoutParams(MATCH, WRAP))

        val divider = View(this).apply { setBackgroundColor(p.line) }
        chromeBox = chrome
        chromeLine = divider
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
        settingsScreen = BrowserSettingsScreen(
            this, p, WalletServer.dataDir(this), settingsIo,
            onBack = { closeBrowserSettings() },
            onAllSettings = { openMainSettings() },
        )
        settingsScreen.view.visibility = View.GONE
        contentHost.addView(settingsScreen.view, FrameLayout.LayoutParams(MATCH, MATCH))
        pdfViewerScreen = PdfViewerScreen(
            this, p,
            onBack = { closePdfViewer() },
        )
        pdfViewerScreen.view.visibility = View.GONE
        contentHost.addView(pdfViewerScreen.view, FrameLayout.LayoutParams(MATCH, MATCH))
        pdfProgressOverlay = buildPdfProgressOverlay()
        contentHost.addView(pdfProgressOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        // One line about the video or audio being checked (or refused), over the bottom of the page so nothing moves
        mediaStatus = TextView(this).apply {
            setTextColor(p.ink)
            background = pillDrawable(p.card, p.line, dp(10).toFloat(), dp(1))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        contentHost.addView(
            mediaStatus,
            FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) },
        )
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
            text = "Enter an LNS name above, like alice or lns://alice/docs. " +
                "Every file is checked against its on-chain record. " +
                "JavaScript and outside requests are off."
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(12))
            setTextIsSelectable(true)
        }
        card.addView(heading, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(intro, LinearLayout.LayoutParams(MATCH, WRAP))
        box.addView(card, LinearLayout.LayoutParams(MATCH, WRAP))
        // the Browser's own settings, at the end of its page (as Wallet settings and Messages settings on theirs)
        val settingsRow = Button(this).apply {
            text = "Browser settings  ›"
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            contentDescription = "Browser settings"
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = dp(56)
            minimumHeight = dp(56)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = pillDrawable(p.card, p.line, dp(14).toFloat(), dp(1))
            setOnClickListener { openBrowserSettings() }
        }
        box.addView(settingsRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) })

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
        // White behind every page, as in any browser: a page that sets no background keeps its default black
        // text readable in the dark theme (a ChunkTech folder site showed black on black).
        setBackgroundColor(Color.WHITE)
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
            if (url == "${LnsLinkPolicy.SITE_ORIGIN}${LnsPdf.PATH_PREFIX}current" && activeFile?.mime == "application/pdf") {
                val file = activeFile!!
                main.post { openStandaloneVerifiedPdf(file) }
                return true
            }
            val decision = LnsLinkPolicy.decideNavigation(url, activeSiteName, activeSitePath)
            return when (decision) {
                is LnsLinkPolicy.NavDecision.NavigateLns -> {
                    main.post { navigate(decision.target.canonical, pushHistory = true) }
                    true
                }
                is LnsLinkPolicy.NavDecision.OpenPdf -> {
                    main.post { openPdf(decision.target) }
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

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url?.toString().orEmpty()
            if (request.isForMainFrame) {
                // Only the verified page being opened, from memory; any other top-level load is refused.
                val doc = pageDoc
                if (doc == null || !LnsLinkPolicy.isSamePageUrl(url, doc.url)) return blockedResponse()
                return WebResourceResponse(
                    "text/html",
                    "UTF-8",
                    200,
                    "OK",
                    mapOf(
                        "Content-Security-Policy" to LnsHtmlSanitizer.STRICT_CSP,
                        "X-Content-Type-Options" to "nosniff",
                        "Cache-Control" to "no-store",
                    ),
                    ByteArrayInputStream(doc.html),
                )
            }
            // `data:` images and fonts (the page's CSP allows them) never touch the network: the WebView decodes them.
            if (LnsLinkPolicy.isDataUrl(url)) return null
            // The tap-to-play player of a video or audio file of this page (LnsMedia), and nothing else, may ask for one.
            LnsMedia.tokenFromUrl(url)?.let { token -> return serveMedia(token, request) }
            if (LnsMedia.isRangeRequest(request.requestHeaders)) return blockedResponse()
            val decision = LnsLinkPolicy.decideSubresourceRequest(url)
            if (decision !is LnsLinkPolicy.SubresourceDecision.ServeSiteFile) {
                return blockedResponse()
            }
            val doc = pageDoc
            if (doc != null && doc.assetPath == decision.sitePath && doc.assetMime != null && doc.assetBytes != null) {
                val encoding = if (doc.assetMime == "image/svg+xml") "UTF-8" else null
                val headers = mapOf(
                    "Content-Security-Policy" to LnsHtmlSanitizer.STRICT_CSP,
                    "X-Content-Type-Options" to "nosniff",
                    "Cache-Control" to "no-store",
                )
                return WebResourceResponse(
                    doc.assetMime,
                    encoding,
                    200,
                    "OK",
                    headers,
                    ByteArrayInputStream(doc.assetBytes),
                )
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

    private fun navigate(input: String, pushHistory: Boolean) {
        // https://<name>.lnsweb.online/... (or .nameswallet.app) opens as lns://<name>/... (LnsLinkPolicy.gatewayLinkToLns)
        val rawInput = LnsLinkPolicy.addressInput(input)
        val gen = navGen.incrementAndGet()
        resetMedia()
        resetPdf()
        loading = true
        activeFile = null
        activeFetchLoad = null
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
                if (pushHistory && LezChunk.hashFromCid(parsed.cid) != null) history.push(parsed.canonical)
                parsed.canonical
            }
            is LnsUrl.ParsedUrl.Invalid -> {
                rawInput
            }
        }
        updateHistoryButtons()
        showLoading("Checking $preview…")

        val config = currentLezConfig()
        activeLezConfig = config
        activeRpcHost = config.rpcHost
        val storageUrl = readStorageUrl()
        val gatewayTemplate = gatewayRawUrlTemplate()
        val mediaCapMb = LnsBrowserSettings.mediaCapMb(WalletServer.dataDir(this))
        // This navigation's own record: a superseded load or a late request of the last page marks only its own.
        val fetchLoad = LnsFetchPath.Load()

        io.execute {
            val resolver = LnsNameResolver(
                registry = config.lnsRegistry,
                rpcHost = config.rpcHost,
                fetcher = HttpLez04AccountFetcher(config.rpcUrl, config.chainId, config.zoneId),
            )
            val loader = LnsVerifier.SiteLoader(
                resolver = resolver,
                storageSourceProvider = {
                    val own = storageUrl?.let {
                        try {
                            LnsVerifier.LogosStorageByteSource(it)
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    }
                    LnsFetchPath.wrap(own, LnsFetchPath.Path.OWN_NODE, fetchLoad)
                },
                gatewaySourceProvider = {
                    LnsFetchPath.wrap(LnsVerifier.GatewayByteSource(gatewayTemplate), LnsFetchPath.Path.GATEWAY, fetchLoad)
                },
                cache = verifiedCache,
                lezSourceProvider = { allowedPrograms ->
                    if (config.rpcUrl.isBlank()) {
                        null
                    } else {
                        LnsFetchPath.wrap(
                            LnsVerifier.LezChunkByteSource(
                                fetcher = LezChunk.HttpTransactionFetcher(config.rpcUrl, config.chainId, config.zoneId),
                                allowedProgramIds = allowedPrograms,
                                cache = verifiedCache,
                            ),
                            LnsFetchPath.Path.LEZ,
                            fetchLoad,
                        )
                    }
                },
                defaultChunkPrograms = config.lezChunkPrograms,
            )
            val outcome = loader.open(rawInput)
            val media = try {
                prepareMedia(outcome, gen, mediaCapMb)
            } catch (e: Exception) {
                Log.w(TAG, "media plan: $e")
                PreparedMedia(emptyMap(), emptyMap())
            }
            val pdfs = try {
                preparePdfs(outcome, gen, config)
            } catch (e: Exception) {
                Log.w(TAG, "pdf plan: $e")
                PreparedPdfs(emptyMap(), emptyMap(), emptyMap())
            }
            main.post {
                if (navGen.get() != gen) return@post // stale request superseded
                activeFetchLoad = fetchLoad // for every outcome: a refused load may still have fetched
                loading = false
                updateReloadButton()
                handleOutcome(outcome, media, pdfs)
            }
        }
    }

    private fun handleOutcome(
        outcome: LnsVerifier.SiteLoadOutcome,
        media: PreparedMedia,
        pdfs: PreparedPdfs,
    ) {
        when (outcome) {
            is LnsVerifier.SiteLoadOutcome.Loaded -> {
                activeSession = outcome.session
                activeSiteName = (outcome.url as? LnsUrl.ParsedUrl.Lns)?.name.orEmpty()
                activeSitePath = outcome.file.canonicalPath
                activeCanonicalUrl = outcome.url.canonical
                activeFile = outcome.file
                activeRpcHost = outcome.session.rpcHost
                lastErrorMessage = null
                addressBar.setText(outcome.url.canonical)

                mediaItems.clear()
                mediaItems.putAll(media.items)
                pdfTitles.clear()
                pdfTitles.putAll(pdfs.titles)
                pdfSizes.clear()
                pdfSizes.putAll(pdfs.sizes)
                val prepared = LnsHtmlSanitizer.prepareForWebView(outcome.file, darkMode, media.plans, pdfs.plans)
                val pageUrl = LnsLinkPolicy.pageUrlForSitePath(outcome.file.canonicalPath)
                applyBadge(outcome.file.status)
                showWebPage(pageUrl, prepared.html, outcome.file)
                announce("Loaded ${prepared.title ?: outcome.url.canonical}, ${LnsLinkPolicy.badgeFor(outcome.file.status).label}")

                val autoPdf = prepared.autoOpenPdf
                if (autoPdf != null) {
                    openPdf(autoPdf.target, autoPdf.title, pdfs.sizes[autoPdf.target])
                } else if (outcome.file.mime == "application/pdf") {
                    openStandaloneVerifiedPdf(outcome.file)
                }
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
                activeSiteName = (outcome.url as? LnsUrl.ParsedUrl.Lns)?.name.orEmpty()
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
            is LnsVerifier.SiteLoadOutcome.LargePdf -> {
                activeSession = null
                activeSiteName = (outcome.url as? LnsUrl.ParsedUrl.Lns)?.name.orEmpty()
                activeSitePath = "/"
                activeCanonicalUrl = outcome.url.canonical
                activeFile = null
                outcome.rpcHost?.let { activeRpcHost = it }
                lastErrorMessage = null
                addressBar.setText(outcome.url.canonical)
                largePdfPrograms = outcome.allowedChunkPrograms
                announce("Opening PDF ${outcome.title ?: outcome.url.canonical}")
                openPdf(LnsPdf.PdfTarget.LezCid(outcome.cid), outcome.title, outcome.sizeBytes)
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
            activeFetchLoad = null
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

    // ---- Browser settings and the app's main Settings ----

    private fun openBrowserSettings() {
        if (::settingsScreen.isInitialized && settingsScreen.view.visibility == View.VISIBLE) return
        hideKeyboard()
        settingsScreen.refresh()
        settingsScreen.view.visibility = View.VISIBLE
        chromeBox.visibility = View.GONE
        chromeLine.visibility = View.GONE
        announce(BrowserSettingsText.TITLE)
    }

    /** Back from Browser settings: up to the Browser, as it was (the page under it was never touched). */
    private fun closeBrowserSettings() {
        settingsScreen.view.visibility = View.GONE
        chromeBox.visibility = View.VISIBLE
        chromeLine.visibility = View.VISIBLE
    }

    /** The gear's menu: "Browser settings" (this Browser's own) and "All settings" (the app's main Settings). */
    private fun showSettingsMenu(anchor: View) {
        val menu = PopupMenu(this, anchor, Gravity.END)
        menu.menu.add(0, 1, 0, BrowserSettingsText.TITLE)
        menu.menu.add(0, 2, 1, BrowserSettingsText.ALL_SETTINGS)
        menu.setOnMenuItemClickListener { item ->
            if (item.itemId == 1) openBrowserSettings() else openMainSettings()
            true
        }
        menu.show()
    }

    private fun settingsOpen() = ::settingsScreen.isInitialized && settingsScreen.view.visibility == View.VISIBLE

    /**
     * The gear, and "All settings": the app's main Settings, in the wallet's screen (WalletActivity opened this one
     * for a result). The site shown goes with it, so Back from there opens the Browser again at it.
     */
    private fun openMainSettings() {
        setResult(RESULT_OK, Intent().putExtra(RESULT_SETTINGS, "main").putExtra(RESULT_URL, activeCanonicalUrl))
        finish()
    }

    // ---- View state switching ----

    private fun showHome() {
        navGen.incrementAndGet()
        resetMedia()
        resetPdf()
        loading = false
        activeSession = null
        activeFile = null
        activeFetchLoad = null
        activeCanonicalUrl = ""
        clearWebViewContent()
        applyBadge(LnsVerifier.VerificationStatus.NONE)
        updateReloadButton()
        updateHistoryButtons()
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

    private fun showWebPage(pageUrl: String, sanitizedHtml: String, file: LnsVerifier.VerifiedFile? = null) {
        homeView.visibility = View.GONE
        statusView.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.settings.textZoom = computeTextZoom()
        val hasImageAsset = file != null && LnsHtmlSanitizer.isDisplayImageMime(file.mime)
        pageDoc = PageDoc(
            url = pageUrl,
            html = sanitizedHtml.toByteArray(StandardCharsets.UTF_8),
            assetPath = if (hasImageAsset) LnsHtmlSanitizer.SINGLE_ASSET_PATH else null,
            assetMime = if (hasImageAsset) file!!.mime else null,
            assetBytes = if (hasImageAsset) file!!.bytes else null,
        )
        webView.loadUrl(pageUrl)
    }

    private fun clearWebViewContent() {
        pageDoc = null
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

    // ---- Video and audio (LnsMedia): plan before the page shows, download and check on the tap, serve the copy ----

    /** For each video and audio file of a loaded HTML page: where it is, its size if known, and a player or a line. */
    private fun prepareMedia(outcome: LnsVerifier.SiteLoadOutcome, gen: Long, capMb: Int): PreparedMedia {
        if (outcome !is LnsVerifier.SiteLoadOutcome.Loaded) {
            return PreparedMedia(emptyMap(), emptyMap())
        }
        val standaloneKind = LnsMedia.kindForMime(outcome.file.mime)
        if (standaloneKind != null) {
            val mediaPath = LnsMedia.syntheticPathForMime(outcome.file.mime, outcome.file.titleHint)
                ?: return PreparedMedia(emptyMap(), emptyMap())
            val cap = LnsMedia.capBytes(capMb)
            val size = outcome.file.bytes.size.toLong()
            val token = LnsMedia.newToken()
            val plan = LnsMedia.planFor(outcome.file.mime, size, cap, gatewayTooBig = false, token = token)
            if (plan !is LnsMedia.Plan.Playable) {
                return PreparedMedia(mapOf(mediaPath to plan), emptyMap())
            }
            if (navGen.get() != gen || destroyed) return PreparedMedia(emptyMap(), emptyMap())
            mediaDir.mkdirs()
            val verifiedFile = File(mediaDir, "$token.media")
            verifiedFile.writeBytes(outcome.file.bytes)
            val ref = LnsVerifier.FileRef(
                sitePath = mediaPath,
                cid = outcome.file.cid.orEmpty(),
                sha256 = outcome.file.sha256,
                size = size,
            )
            val item = MediaItem(token, gen, standaloneKind, outcome.file.mime, ref, size, cap, outcome.session).apply {
                file = verifiedFile
                approved = true
            }
            return PreparedMedia(mapOf(mediaPath to plan), mapOf(token to item))
        }
        if (outcome.file.mime != "text/html") {
            return PreparedMedia(emptyMap(), emptyMap())
        }
        val pagePath = outcome.file.canonicalPath
        val elements = LnsMedia.scan(String(outcome.file.bytes, StandardCharsets.UTF_8), pagePath)
        if (elements.isEmpty()) return PreparedMedia(emptyMap(), emptyMap())
        val cap = LnsMedia.capBytes(capMb)
        val session = outcome.session
        val plans = HashMap<String, LnsMedia.Plan>()
        val items = HashMap<String, MediaItem>()
        val deadline = System.currentTimeMillis() + 6_000
        var counted = 0
        for (el in elements) {
            val path = el.sitePath ?: continue
            if (plans.containsKey(path)) continue
            val mime = LnsMedia.mimeForMediaPath(path) ?: continue
            if (cap <= 0) {
                plans[path] = LnsMedia.Plan.Refused("video and audio are off in Browser settings")
                continue
            }
            if (++counted > LnsMedia.MAX_MEDIA_PER_PAGE) {
                plans[path] = LnsMedia.Plan.Refused("this page has more than ${LnsMedia.MAX_MEDIA_PER_PAGE} video and audio files")
                continue
            }
            plans[path] = when (val lk = session.lookupFile(path)) {
                is LnsVerifier.FileLookup.Found -> {
                    val ref = lk.ref
                    val probe = when {
                        ref.size != null -> LnsVerifier.SizeProbe(ref.size, false)
                        System.currentTimeMillis() < deadline -> session.probeSize(ref.cid, deadline)
                        else -> LnsVerifier.SizeProbe(null, false)
                    }
                    val token = LnsMedia.newToken()
                    val plan = LnsMedia.planFor(mime, probe.size, cap, probe.sourceTooBig, token)
                    if (plan is LnsMedia.Plan.Playable) {
                        items[token] = MediaItem(token, gen, el.kind, mime, ref, probe.size, cap, session)
                    }
                    plan
                }
                is LnsVerifier.FileLookup.NotFound -> LnsMedia.Plan.Refused("it is not a file of this site")
                is LnsVerifier.FileLookup.Unverified -> LnsMedia.Plan.Refused("its folder list could not be checked")
                is LnsVerifier.FileLookup.Error -> LnsMedia.Plan.Refused("its folder list could not be fetched")
            }
        }
        Log.i(TAG, "media on $pagePath: " + plans.entries.joinToString { (k, v) ->
            "$k " + when (v) {
                is LnsMedia.Plan.Playable -> "playable size=${v.size}"
                is LnsMedia.Plan.TooBig -> "too-big size=${v.size} cap=${v.capBytes}"
                is LnsMedia.Plan.GatewayTooBig -> "gateway-too-big"
                is LnsMedia.Plan.Refused -> "refused (${v.reason})"
            }
        })
        return PreparedMedia(plans, items)
    }

    /** A player request: the checked copy (downloaded and hashed now, on the first request after the tap), in ranges. */
    private fun serveMedia(token: String, request: WebResourceRequest): WebResourceResponse {
        val item = mediaItems[token] ?: return blockedResponse()
        if (item.gen != navGen.get()) return blockedResponse()
        val file = ensureMediaVerified(item) ?: return blockedResponse()
        item.lastUsed = System.currentTimeMillis()
        val total = file.length()
        val headers = HashMap<String, String>()
        headers["Accept-Ranges"] = "bytes"
        headers["Cache-Control"] = "no-store"
        headers["X-Content-Type-Options"] = "nosniff"
        val rangeHeader = LnsMedia.header(request.requestHeaders, "Range")
        val answer = LnsMedia.parseRange(rangeHeader, total)
        Log.i(TAG, "media ${item.ref.sitePath}: served from the checked copy, Range ${rangeHeader ?: "none"} -> " + when (answer) {
            is LnsMedia.RangeAnswer.Full -> "200, $total bytes"
            is LnsMedia.RangeAnswer.Partial -> "206, bytes ${answer.start}-${answer.end}/$total"
            is LnsMedia.RangeAnswer.Unsatisfiable -> "416"
        })
        return try {
            when (val r = answer) {
                is LnsMedia.RangeAnswer.Full -> WebResourceResponse(item.mime, null, 200, "OK", headers, FileInputStream(file))
                is LnsMedia.RangeAnswer.Partial -> {
                    headers["Content-Range"] = "bytes ${r.start}-${r.end}/$total"
                    WebResourceResponse(item.mime, null, 206, "Partial Content", headers, rangeStream(file, r.start, r.end))
                }
                is LnsMedia.RangeAnswer.Unsatisfiable -> {
                    headers["Content-Range"] = "bytes */$total"
                    WebResourceResponse(item.mime, null, 416, "Range Not Satisfiable", headers, ByteArrayInputStream(ByteArray(0)))
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "media ${item.ref.sitePath}: could not open the checked copy: $e")
            blockedResponse()
        }
    }

    /**
     * The body for a 206. The WebView applies the request's Range to the stream it is given (it skips to the start and
     * stops at the end itself), so it gets the whole checked file; see MEDIA_STREAM_SLICED.
     */
    private fun rangeStream(file: File, start: Long, end: Long): InputStream {
        if (!MEDIA_STREAM_SLICED) return FileInputStream(file)
        val raf = java.io.RandomAccessFile(file, "r")
        raf.seek(start)
        var left = end - start + 1
        return object : InputStream() {
            override fun read(): Int {
                if (left <= 0) return -1
                val b = raf.read()
                if (b >= 0) left--
                return b
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = raf.read(b, off, minOf(len.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
            override fun available(): Int = minOf(left, Int.MAX_VALUE.toLong()).toInt()
            override fun close() = raf.close()
        }
    }

    /** The checked copy of [item]'s file, downloading and hashing it first; null (and one plain line) if refused. */
    private fun ensureMediaVerified(item: MediaItem): File? = synchronized(item.lock) {
        val held = item.file
        if (held != null) {
            if (held.isFile) return held
            item.file = null
        }
        if (item.refused != null) return null
        val word = item.kind.word
        val lower = word.lowercase()
        if (LnsMedia.needsMeteredConsent(isMetered(), item.sizeHint) && !item.approved) {
            if (!askMeteredConsent(item)) {
                Log.i(TAG, "media ${item.ref.sitePath}: not downloaded (declined on a metered network)")
                showMediaStatus(item.gen, "$word not downloaded. Reload the page to be asked again.", bad = false, hideAfterMs = 8_000)
                return null
            }
            item.approved = true
        }
        if (item.gen != navGen.get() || destroyed) return null
        makeRoomForMedia(item)
        val sizeText = item.sizeHint?.let { " (${LnsMedia.formatSize(it)})" }.orEmpty()
        showMediaStatus(item.gen, "Checking the $lower$sizeText before it plays…", bad = false, hideAfterMs = 0)
        var lastShown = 0L
        val res = LnsMedia.downloadVerified(
            name = item.session.name,
            cid = item.ref.cid,
            sha256 = item.ref.sha256,
            pinnedSize = item.ref.size,
            capBytes = item.capBytes,
            sources = item.session.sourcesFor(item.ref.cid),
            dir = mediaDir,
            stem = item.token,
            progress = { n, total ->
                val now = System.currentTimeMillis()
                if (now - lastShown > 500) {
                    lastShown = now
                    val done = if (total != null && total > 0) "${(n * 100 / total).coerceIn(0, 100)}%" else LnsMedia.formatSize(n)
                    showMediaStatus(item.gen, "Checking the $lower before it plays… $done", bad = false, hideAfterMs = 0)
                }
            },
            cancelled = { item.gen != navGen.get() || destroyed },
        )
        val cap = LnsMedia.formatSize(item.capBytes)
        Log.i(TAG, "media ${item.ref.sitePath}: " + when (res) {
            is LnsMedia.Download.Ok -> "verified ${res.size} bytes from ${res.sourceLabel}, sha256 ${item.ref.sha256 ?: "self-verified"}"
            is LnsMedia.Download.TooBig -> "refused: over the $cap cap"
            is LnsMedia.Download.GatewayTooBig -> "refused: the gateway won't serve it (too big)"
            is LnsMedia.Download.Unverified -> "refused: ${res.message}"
            is LnsMedia.Download.NotFound -> "refused: not found"
            is LnsMedia.Download.Error -> "error: ${res.message}"
            is LnsMedia.Download.Cancelled -> "cancelled"
        })
        val refuse = { line: String ->
            item.refused = line
            showMediaStatus(item.gen, line, bad = true, hideAfterMs = 0)
            null
        }
        when (res) {
            is LnsMedia.Download.Ok -> {
                item.file = res.file
                showMediaStatus(item.gen, "$word checked: it matches the site's hash.", bad = false, hideAfterMs = 4_000)
                res.file
            }
            is LnsMedia.Download.TooBig -> refuse("$word not played: it is over this browser's $cap limit (Browser settings).")
            is LnsMedia.Download.GatewayTooBig ->
                refuse("$word not played: the public gateway doesn't serve files this big. Your own Storage node can (Browser settings).")
            is LnsMedia.Download.Unverified -> refuse("$word refused: it doesn't match the hash in the site's record.")
            is LnsMedia.Download.NotFound -> refuse("$word not played: no source has the file.")
            is LnsMedia.Download.Error -> {
                showMediaStatus(item.gen, "$word not played: ${res.message} Reload the page to try again.", bad = true, hideAfterMs = 0)
                null
            }
            is LnsMedia.Download.Cancelled -> null
        }
    }

    /** Keeps the checked copies of this page under max(2 x cap, 100 MB): the least recently played go first. */
    private fun makeRoomForMedia(next: MediaItem) {
        val budget = maxOf(2 * next.capBytes, 100 * LnsMedia.MB)
        val need = next.sizeHint ?: next.capBytes
        val held = mediaItems.values.filter { it !== next && it.file != null }.sortedBy { it.lastUsed }
        var used = held.sumOf { it.file?.length() ?: 0L }
        for (o in held) {
            if (used + need <= budget) break
            val f = o.file ?: continue
            used -= f.length()
            o.file = null
            f.delete()
        }
    }

    private fun isMetered(): Boolean = try {
        getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true
    } catch (_: Exception) {
        true
    }

    /** On a metered network: "Download on mobile data?", asked on the screen while the player waits. */
    private fun askMeteredConsent(item: MediaItem): Boolean {
        val latch = CountDownLatch(1)
        val yes = AtomicBoolean(false)
        consentLatches.add(latch)
        val lower = item.kind.word.lowercase()
        main.post {
            if (destroyed || item.gen != navGen.get()) {
                latch.countDown()
                return@post
            }
            val size = item.sizeHint?.let { "It is ${LnsMedia.formatSize(it)}." }
                ?: "Its size isn't known; it can be up to ${LnsMedia.formatSize(item.capBytes)}."
            consentDialog?.dismiss()
            // (drawn in the browser's palette, AA in light and dark: styled(); the text is its own view, not setMessage,
            // so its colour is the palette's ink on the palette's card)
            val body = TextView(this).apply {
                text = "You're on mobile data or a metered network. $size The $lower is downloaded and checked before it plays."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setPadding(dp(22), dp(14), dp(22), dp(6))
                setTextColor(palette.ink)
            }
            consentDialog = AlertDialog.Builder(this)
                .setCustomTitle(dialogTitle("Download on mobile data?"))
                .setView(body)
                .setPositiveButton("Download") { _, _ -> yes.set(true); latch.countDown() }
                .setNegativeButton("Not now") { _, _ -> latch.countDown() }
                .setOnDismissListener { latch.countDown() }
                .create().also { styled(it) }
        }
        try {
            latch.await(120, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        consentLatches.remove(latch)
        return yes.get() && !destroyed && item.gen == navGen.get()
    }

    private fun releaseConsent() {
        synchronized(consentLatches) { consentLatches.forEach { it.countDown() } }
        try { consentDialog?.dismiss() } catch (_: Exception) {}
        consentDialog = null
    }

    /** A new page (or none): no players, no question waiting, no copies kept. */
    private fun resetMedia() {
        releaseConsent()
        mediaItems.clear()
        main.removeCallbacks(hideMediaStatus)
        if (::mediaStatus.isInitialized) mediaStatus.visibility = View.GONE
        clearMediaFiles()
    }

    private fun clearMediaFiles() {
        if (!::mediaDir.isInitialized) return
        try {
            mediaDir.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    private fun showMediaStatus(gen: Long, text: String, bad: Boolean, hideAfterMs: Long) {
        main.post {
            if (navGen.get() != gen || destroyed) return@post
            main.removeCallbacks(hideMediaStatus)
            mediaStatus.text = text
            mediaStatus.setTextColor(if (bad) palette.bad else palette.ink)
            mediaStatus.visibility = View.VISIBLE
            if (hideAfterMs > 0) main.postDelayed(hideMediaStatus, hideAfterMs)
        }
    }

    // ---- PDF documents (LnsPdf + PdfViewerScreen): streamed verified fetch to cache, native PdfRenderer ----

    private fun buildPdfProgressOverlay(): FrameLayout {
        val p = palette
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(18))
            background = pillDrawable(p.card, p.line, dp(14).toFloat(), dp(1))
        }
        pdfProgressText = TextView(this).apply {
            text = "Loading PDF…"
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        pdfProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            progressTintList = ColorStateList.valueOf(p.accent)
            indeterminateTintList = ColorStateList.valueOf(p.accent)
            progressBackgroundTintList = ColorStateList.valueOf(p.line)
        }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            contentDescription = "Cancel loading PDF"
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = pillDrawable(p.field, p.fieldLine, dp(10).toFloat(), dp(1))
            setOnClickListener { cancelPdfLoad() }
        }
        card.addView(pdfProgressText, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(
            pdfProgressBar,
            LinearLayout.LayoutParams(MATCH, dp(8)).apply {
                topMargin = dp(14)
                bottomMargin = dp(16)
            },
        )
        card.addView(cancelBtn, LinearLayout.LayoutParams(MATCH, WRAP))
        overlay.addView(
            card,
            FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            },
        )
        return overlay
    }

    /** Probes PDF frames found in a loaded HTML page so each card shows its size before opening. */
    private fun preparePdfs(
        outcome: LnsVerifier.SiteLoadOutcome,
        gen: Long,
        config: LnsNameResolver.Lez04Config,
    ): PreparedPdfs {
        if (outcome !is LnsVerifier.SiteLoadOutcome.Loaded || outcome.file.mime != "text/html") {
            return PreparedPdfs(emptyMap(), emptyMap(), emptyMap())
        }
        val rawHtml = String(outcome.file.bytes, StandardCharsets.UTF_8)
        val pagePath = outcome.file.canonicalPath
        val frames = LnsPdf.scanFrames(rawHtml, pagePath)
        val links = LnsPdf.scanLinks(rawHtml, pagePath)
        if (frames.isEmpty() && links.isEmpty()) {
            return PreparedPdfs(emptyMap(), emptyMap(), emptyMap())
        }

        val titles = HashMap<LnsPdf.PdfTarget, String>()
        for (link in links) {
            if (!titles.containsKey(link.target) && link.title != "PDF") {
                titles[link.target] = link.title
            }
        }
        for (frame in frames) {
            if (frame.title != "PDF" || !titles.containsKey(frame.target)) {
                titles[frame.target] = frame.title
            }
        }

        val plans = HashMap<LnsPdf.PdfTarget, LnsPdf.PdfPlan>()
        val sizes = HashMap<LnsPdf.PdfTarget, Long>()
        val session = outcome.session
        val allowedPrograms = session.allowedChunkPrograms.takeIf { it.isNotEmpty() } ?: config.lezChunkPrograms
        val rpcFetcher = if (config.rpcUrl.isBlank()) {
            null
        } else {
            LezChunk.HttpTransactionFetcher(config.rpcUrl, config.chainId, config.zoneId)
        }
        val deadline = System.currentTimeMillis() + 6_000L
        var counted = 0
        for (frame in frames) {
            if (navGen.get() != gen || destroyed) break
            val target = frame.target
            if (plans.containsKey(target)) continue
            if (++counted > 16) break
            plans[target] = when (target) {
                is LnsPdf.PdfTarget.LezCid -> {
                    val hashHex = LezChunk.hashFromCid(target.cid)
                    val manifest = if (hashHex != null && rpcFetcher != null && System.currentTimeMillis() < deadline) {
                        try {
                            LezChunk.probeManifest(hashHex, rpcFetcher, allowedPrograms)
                        } catch (_: IOException) {
                            null
                        }
                    } else {
                        null
                    }
                    if (manifest != null) {
                        if (manifest.totalSize > LnsPdf.VIEWER_MAX_BYTES ||
                            manifest.originalSize > LnsPdf.VIEWER_MAX_BYTES ||
                            manifest.total > LnsPdf.VIEWER_MAX_PIECES
                        ) {
                            LnsPdf.PdfPlan.TooBig(maxOf(manifest.totalSize, manifest.originalSize))
                        } else {
                            sizes[target] = manifest.originalSize
                            LnsPdf.PdfPlan.Openable(manifest.originalSize)
                        }
                    } else {
                        LnsPdf.PdfPlan.Openable(null)
                    }
                }
                is LnsPdf.PdfTarget.SiteFile -> {
                    when (val lk = session.lookupFile(target.sitePath)) {
                        is LnsVerifier.FileLookup.Found -> {
                            val ref = lk.ref
                            val size = when {
                                ref.size != null -> ref.size
                                System.currentTimeMillis() < deadline -> session.probeSize(ref.cid, deadline).size
                                else -> null
                            }
                            if (size != null && size > LnsPdf.VIEWER_MAX_BYTES) {
                                LnsPdf.PdfPlan.TooBig(size)
                            } else {
                                if (size != null) sizes[target] = size
                                LnsPdf.PdfPlan.Openable(size)
                            }
                        }
                        is LnsVerifier.FileLookup.NotFound -> LnsPdf.PdfPlan.Refused("This PDF is not part of this site.")
                        is LnsVerifier.FileLookup.Unverified -> LnsPdf.PdfPlan.Refused("This PDF could not be checked.")
                        is LnsVerifier.FileLookup.Error -> LnsPdf.PdfPlan.Refused("This PDF could not be checked.")
                    }
                }
            }
        }
        return PreparedPdfs(plans, titles, sizes)
    }

    /** The chunk programs of the name whose root is one big PDF (SiteLoadOutcome.LargePdf); empty otherwise. */
    private var largePdfPrograms: List<String> = emptyList()

    private fun openPdf(
        target: LnsPdf.PdfTarget,
        titleHint: String? = null,
        sizeHint: Long? = null,
    ) {
        val pageGen = navGen.get()
        val thisPdfGen = pdfGen.incrementAndGet()
        pdfCancelled.set(false)
        val session = activeSession
        val fetchLoad = activeFetchLoad
        val config = activeLezConfig ?: currentLezConfig()
        val allowedPrograms = session?.allowedChunkPrograms?.takeIf { it.isNotEmpty() }
            ?: largePdfPrograms.takeIf { it.isNotEmpty() }
            ?: config.lezChunkPrograms
        val title = titleHint ?: pdfTitles[target] ?: LnsPdf.fallbackTitleFor(target)
        val knownSize = sizeHint ?: pdfSizes[target]

        showPdfProgress(LnsPdf.formatProgress(0L, knownSize), 0L, knownSize)

        pdfIo.execute {
            val isCancelled: () -> Boolean = {
                pdfCancelled.get() || pdfGen.get() != thisPdfGen || navGen.get() != pageGen || destroyed
            }
            var lastProgressMs = 0L
            val onProgress: (Long, Long?) -> Unit = { done, total ->
                val now = System.currentTimeMillis()
                if (now - lastProgressMs >= 150L || (total != null && done >= total)) {
                    lastProgressMs = now
                    val text = LnsPdf.formatProgress(done, total)
                    main.post {
                        if (!isCancelled()) showPdfProgress(text, done, total)
                    }
                }
            }
            val askMeteredIfNeeded: (Long?) -> Boolean = { sz ->
                if (!LnsPdf.needsMeteredConsent(isMetered(), sz)) {
                    true
                } else {
                    askPdfMeteredConsent(thisPdfGen, pageGen, sz)
                }
            }

            val rawRpc = if (config.rpcUrl.isBlank()) {
                null
            } else {
                LezChunk.HttpTransactionFetcher(config.rpcUrl, config.chainId, config.zoneId)
            }
            val rpc: LezChunk.TransactionFetcher? = if (rawRpc != null && fetchLoad != null) {
                LnsFetchPath.wrap(rawRpc, fetchLoad)
            } else {
                rawRpc
            }

            val result: LnsPdf.PdfDownload = when (target) {
                is LnsPdf.PdfTarget.LezCid -> {
                    if (rpc == null) {
                        LnsPdf.PdfDownload.Error("No LEZ RPC is configured.")
                    } else {
                        LnsPdf.downloadLezPdf(
                            cid = target.cid,
                            fetcher = rpc,
                            cache = pdfCache,
                            allowedProgramIds = allowedPrograms,
                            titleHint = title,
                            beforeDownload = { sz -> askMeteredIfNeeded(sz) },
                            progress = { d, t -> onProgress(d, t) },
                            cancelled = isCancelled,
                        )
                    }
                }
                is LnsPdf.PdfTarget.SiteFile -> {
                    if (session == null) {
                        LnsPdf.PdfDownload.Error("No active site.")
                    } else {
                        when (val lk = session.lookupFile(target.sitePath)) {
                            is LnsVerifier.FileLookup.NotFound -> LnsPdf.PdfDownload.NotFound
                            is LnsVerifier.FileLookup.Unverified -> LnsPdf.PdfDownload.Unverified("This PDF could not be checked.")
                            is LnsVerifier.FileLookup.Error -> LnsPdf.PdfDownload.Error(lk.message)
                            is LnsVerifier.FileLookup.Found -> {
                                val ref = lk.ref
                                if (LezChunk.hashFromCid(ref.cid) != null) {
                                    if (rpc == null) {
                                        LnsPdf.PdfDownload.Error("No LEZ RPC is configured.")
                                    } else {
                                        LnsPdf.downloadLezPdf(
                                            cid = ref.cid,
                                            fetcher = rpc,
                                            cache = pdfCache,
                                            allowedProgramIds = allowedPrograms,
                                            expectedSha256 = ref.sha256,
                                            expectedSize = ref.size,
                                            titleHint = title,
                                            beforeDownload = { sz -> askMeteredIfNeeded(sz) },
                                            progress = { d, t -> onProgress(d, t) },
                                            cancelled = isCancelled,
                                        )
                                    }
                                } else {
                                    val probedSize = ref.size ?: knownSize ?: session.probeSize(
                                        ref.cid,
                                        System.currentTimeMillis() + 4_000L,
                                    ).size
                                    LnsPdf.downloadSiteStoragePdf(
                                        siteName = session.name,
                                        ref = ref,
                                        sources = session.sourcesFor(ref.cid),
                                        cache = pdfCache,
                                        titleHint = title,
                                        sizeHint = probedSize,
                                        beforeDownload = { sz -> askMeteredIfNeeded(sz) },
                                        progress = onProgress,
                                        cancelled = isCancelled,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            main.post {
                if (pdfGen.get() != thisPdfGen || navGen.get() != pageGen || destroyed) return@post
                hidePdfProgress()
                when (result) {
                    is LnsPdf.PdfDownload.Ok -> showPdfViewer(result.file, result.title)
                    is LnsPdf.PdfDownload.TooBig -> showMediaStatus(
                        pageGen,
                        "This PDF is too large to open (limit ${LnsMedia.formatSize(result.maxBytes)}).",
                        bad = true,
                        hideAfterMs = 8_000,
                    )
                    is LnsPdf.PdfDownload.Unverified -> showMediaStatus(pageGen, result.message, bad = true, hideAfterMs = 8_000)
                    LnsPdf.PdfDownload.NotFound -> showMediaStatus(pageGen, "This PDF could not be found.", bad = true, hideAfterMs = 8_000)
                    is LnsPdf.PdfDownload.Error -> showMediaStatus(pageGen, "Could not load PDF: ${result.message}", bad = true, hideAfterMs = 8_000)
                    LnsPdf.PdfDownload.Cancelled -> Unit
                }
            }
        }
    }

    private fun openStandaloneVerifiedPdf(file: LnsVerifier.VerifiedFile) {
        val pageGen = navGen.get()
        val thisPdfGen = pdfGen.incrementAndGet()
        pdfCancelled.set(false)
        val title = file.titleHint?.takeIf { it.isNotBlank() } ?: "PDF"
        val sha = file.sha256 ?: LnsCrypto.sha256Hex(file.bytes)
        pdfIo.execute {
            if (pdfCancelled.get() || pdfGen.get() != thisPdfGen || navGen.get() != pageGen || destroyed) return@execute
            if (!LnsPdf.isPdfHeader(file.bytes)) {
                showMediaStatus(pageGen, "This file is not a valid PDF.", bad = true, hideAfterMs = 8_000)
                return@execute
            }
            val cached = try {
                pdfCache.putVerifiedBytes(file.bytes, sha)
            } catch (e: Exception) {
                showMediaStatus(pageGen, "Could not open PDF.", bad = true, hideAfterMs = 8_000)
                return@execute
            }
            main.post {
                if (pdfGen.get() != thisPdfGen || navGen.get() != pageGen || destroyed) return@post
                showPdfViewer(cached, title)
            }
        }
    }

    /** On mobile data: asks before downloading a PDF over 10 MB (or of unknown size). */
    private fun askPdfMeteredConsent(thisPdfGen: Long, pageGen: Long, sizeBytes: Long?): Boolean {
        val latch = CountDownLatch(1)
        val yes = AtomicBoolean(false)
        consentLatches.add(latch)
        main.post {
            if (destroyed || pdfCancelled.get() || pdfGen.get() != thisPdfGen || navGen.get() != pageGen) {
                latch.countDown()
                return@post
            }
            hidePdfProgress()
            val sizeText = sizeBytes?.let { "This PDF is ${LnsMedia.formatSize(it)}." }
                ?: "Its size isn't known; it can be up to ${LnsMedia.formatSize(LnsPdf.VIEWER_MAX_BYTES)}."
            consentDialog?.dismiss()
            val body = TextView(this).apply {
                text = "You're on mobile data or a metered network. $sizeText It is downloaded and checked before it opens."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setPadding(dp(22), dp(14), dp(22), dp(6))
                setTextColor(palette.ink)
            }
            consentDialog = AlertDialog.Builder(this)
                .setCustomTitle(dialogTitle("Download on mobile data?"))
                .setView(body)
                .setPositiveButton("Download") { _, _ ->
                    yes.set(true)
                    showPdfProgress(LnsPdf.formatProgress(0L, sizeBytes), 0L, sizeBytes)
                    latch.countDown()
                }
                .setNegativeButton("Not now") { _, _ -> latch.countDown() }
                .setOnDismissListener { latch.countDown() }
                .create().also { styled(it) }
        }
        try {
            latch.await(120, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        consentLatches.remove(latch)
        return yes.get() && !destroyed && !pdfCancelled.get() && pdfGen.get() == thisPdfGen && navGen.get() == pageGen
    }

    private fun showPdfProgress(text: String, doneBytes: Long, totalBytes: Long?) {
        if (!::pdfProgressOverlay.isInitialized) return
        pdfProgressText.text = text
        if (totalBytes != null && totalBytes > 0L) {
            pdfProgressBar.isIndeterminate = false
            pdfProgressBar.progress = ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            pdfProgressBar.isIndeterminate = true
        }
        pdfProgressOverlay.visibility = View.VISIBLE
    }

    private fun hidePdfProgress() {
        if (::pdfProgressOverlay.isInitialized) {
            pdfProgressOverlay.visibility = View.GONE
        }
    }

    private fun showPdfViewer(file: File, title: String) {
        if (!::pdfViewerScreen.isInitialized) return
        hideKeyboard()
        hidePdfProgress()
        main.removeCallbacks(hideMediaStatus)
        if (::mediaStatus.isInitialized) mediaStatus.visibility = View.GONE
        pdfViewerScreen.open(file, title)
        pdfViewerScreen.view.visibility = View.VISIBLE
        chromeBox.visibility = View.GONE
        chromeLine.visibility = View.GONE
        announce("Opened PDF $title")
    }

    private fun closePdfViewer() {
        if (!::pdfViewerScreen.isInitialized) return
        pdfViewerScreen.close()
        pdfViewerScreen.view.visibility = View.GONE
        if (!settingsOpen()) {
            chromeBox.visibility = View.VISIBLE
            chromeLine.visibility = View.VISIBLE
        }
    }

    private fun cancelPdfLoad() {
        pdfGen.incrementAndGet()
        pdfCancelled.set(true)
        releaseConsent()
        hidePdfProgress()
    }

    private fun resetPdf() {
        cancelPdfLoad()
        if (pdfViewerOpen()) closePdfViewer()
        pdfTitles.clear()
        pdfSizes.clear()
    }

    private fun pdfViewerOpen() = ::pdfViewerScreen.isInitialized && pdfViewerScreen.view.visibility == View.VISIBLE

    private fun pdfLoadingOpen() = ::pdfProgressOverlay.isInitialized && pdfProgressOverlay.visibility == View.VISIBLE

    // ---- Dialogs (external link confirmation, verification details); the Storage node is in Browser settings ----

    private fun confirmExternalLink(url: String) {
        val messageView = TextView(this).apply {
            text = "This link leaves the LNS browser and opens in your phone's web browser. " +
                "External websites are not checked against LNS.\n\n$url"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(dp(22), dp(14), dp(22), dp(6))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle("Open external link?"))
            .setView(messageView.also { it.setTextColor(palette.ink); it.setLinkTextColor(palette.accentText) })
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
            .create().also { styled(it) }
    }

    /** A dialog's title in the browser's colours (AA in light and dark: BrowserPaletteTest). */
    private fun dialogTitle(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(palette.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(dp(22), dp(20), dp(22), dp(4))
        isFocusable = true
        contentDescription = text
    }

    /**
     * Shows a dialog drawn in the browser's palette: its card colour behind, ink text, buttons in the accent text colour
     * (not the system dialog theme's orange on dark grey, about 3:1; Jef 2026-11-28, "WCAG AA in light and dark").
     */
    private fun styled(d: AlertDialog) {
        val p = palette
        d.setOnShowListener {
            d.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(p.card); cornerRadius = dp(16).toFloat() })
            for (w in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
                d.getButton(w)?.apply { setTextColor(p.accentText); setBackgroundColor(p.card); minHeight = dp(48) }
            }
        }
        d.show()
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
        // Where this load's bytes came from, read now (images, fonts and media may have come in since): neither path
        // is private. Plain text in this TextView, so TalkBack reads it and Copy details has it.
        activeFetchLoad?.lines()?.let { lines.addAll(it) }
        val detailText = lines.joinToString("\n\n")
        val view = TextView(this).apply {
            text = detailText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(22), dp(14), dp(22), dp(8))
            setTextIsSelectable(true)
        }
        view.setTextColor(palette.ink)
        AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle("Verification details"))
            .setView(view)
            .setPositiveButton("Close", null)
            .setNegativeButton("Copy details") { _, _ ->
                copyToClipboard("LNS verification", detailText)
                Toast.makeText(this, "Details copied.", Toast.LENGTH_SHORT).show()
            }
            .create().also { styled(it) }
    }

    // ---- Config & settings helpers ----

    private fun currentLezConfig(): LnsNameResolver.Lez04Config =
        LnsNameResolver.loadConfig(File(filesDir, "webapp"), WalletServer.dataDir(this), shippedProfile())

    /** The shipped network profile from the APK, for when the web app isn't unpacked into files/ yet. */
    private fun shippedProfile(): String? = try {
        assets.open("webapp/lez04.json").use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (_: Exception) {
        null
    }

    private fun readStorageUrl(): String? = LnsBrowserSettings.storageUrl(WalletServer.dataDir(this))

    private fun gatewayRawUrlTemplate(): String = LnsBrowserSettings.gatewayRawUrlTemplate(WalletServer.dataDir(this))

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
                when {
                    pdfViewerOpen() -> closePdfViewer()
                    pdfLoadingOpen() -> cancelPdfLoad()
                    settingsOpen() -> closeBrowserSettings()
                    history.canGoBack -> goBackInHistory()
                    else -> finish()
                }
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
        when {
            pdfViewerOpen() -> closePdfViewer()
            pdfLoadingOpen() -> cancelPdfLoad()
            settingsOpen() -> closeBrowserSettings()
            history.canGoBack -> goBackInHistory()
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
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
        /** The result for WalletActivity: "main" = open the app's main Settings; [RESULT_URL] the site that showed. */
        const val RESULT_SETTINGS = "open_settings"
        const val RESULT_URL = "url"
        const val IN_APP_EVERY_MS = 3_000L          // how often the browser tells the wallet it is still in front
        private const val TAG = "LnsMedia"
        /**
         * False: the WebView applies a request's Range to the stream it is given (it skips to the start itself), so a 206
         * gets the whole checked file. Seen in the emulator test (run 46163625123, API 30 and 35): `Range: bytes=655360-`
         * answered this way and the clip, whose index is at its end, played to the end.
         */
        private const val MEDIA_STREAM_SLICED = false
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
