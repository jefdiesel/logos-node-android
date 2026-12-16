package io.github.jefdiesel.logosnode

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watch screen: look up any LNS name or LEZ account address strictly through this phone's own
 * local LEZ reader (127.0.0.1 indexer RPC) and the node's private socket (Logos height).
 * Native views only, no outside network, no wallet keys.
 *
 * Opens only while the wallet is unlocked, and closes immediately if the wallet locks
 * ([NodeGate] + [WalletLock]). Remembers the last 10 lookups on this phone only
 * (`SharedPreferences("watch")`, never included in wallet backups).
 */
class WatchActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "watch-action").apply { isDaemon = true } }
    private val refreshIo = Executors.newSingleThreadExecutor { r -> Thread(r, "watch-refresh").apply { isDaemon = true } }
    private val refreshInFlight = AtomicBoolean(false)
    private val gate = NodeGate { WalletLock.ask(this) }

    private lateinit var look: AppLook
    private lateinit var nodeFiles: NodeFiles

    private lateinit var content: LinearLayout
    private lateinit var inputField: EditText
    private lateinit var lookupButton: Button
    private lateinit var pasteButton: Button
    private lateinit var historySection: LinearLayout
    private lateinit var savedCard: LinearLayout
    private lateinit var savedList: LinearLayout
    private lateinit var historyChips: ChipFlowLayout
    private lateinit var readerNoticeCard: LinearLayout
    private lateinit var readerNoticeText: TextView
    private lateinit var openNodeButton: Button
    private lateinit var feedbackView: TextView
    private lateinit var catchingUpView: TextView
    private lateinit var resultCard: LinearLayout
    private lateinit var activityCard: LinearLayout
    private lateinit var activityList: LinearLayout
    private lateinit var showMoreButton: Button
    private lateinit var sourceLineView: TextView
    private lateinit var heightsLineView: TextView

    private var visible = false
    private var launchingChild = false
    private var busyLookup = false
    private var busyMore = false
    private var currentLookup: WatchReader.LookupData? = null
    private val loadedActivity = mutableListOf<WatchReader.ActivityItem>()
    private var hasMoreActivity = false
    private var activityNextBefore = 0L
    private var activityError: String? = null
    private var history: List<String> = emptyList()
    private var saved: List<String> = emptyList()
    private var currentSaveButton: Button? = null

    private val refresh = object : Runnable {
        override fun run() {
            if (!visible || isFinishing || isDestroyed) return
            if (refreshInFlight.compareAndSet(false, true)) {
                try {
                    refreshIo.execute {
                        try {
                            if (!visible || isFinishing || isDestroyed) return@execute
                            val screen = gate.refresh()
                            if (screen == NodeGate.Screen.FULL) {
                                WalletLock.report(this@WatchActivity, "visible")
                                val status = readReaderState()
                                main.post { renderReaderBanner(status) }
                            } else {
                                main.post { closeLocked() }
                            }
                        } finally {
                            refreshInFlight.set(false)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    refreshInFlight.set(false)
                }
            }
            main.postDelayed(this, 3000)
        }
    }

    private sealed class ReaderState {
        data class Ready(val port: Int) : ReaderState()
        object Starting : ReaderState()
        object OffOrUnavailable : ReaderState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nodeFiles = NodeFiles(this)
        look = AppLook(this)
        history = loadHistory()
        saved = loadSaved()

        val root = layout()
        Insets.pad(root)
        look.applyWindow(root)
        content.visibility = View.INVISIBLE
        setContentView(root)
        renderHistory()
        renderSaved()

        runAction {
            val screen = gate.enter()
            val status = if (screen == NodeGate.Screen.FULL) readReaderState() else ReaderState.OffOrUnavailable
            main.post {
                if (isFinishing || isDestroyed) return@post
                if (screen != NodeGate.Screen.FULL) {
                    closeLocked()
                } else {
                    content.visibility = View.VISIBLE
                    renderReaderBanner(status)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        launchingChild = false
        runAction {
            val screen = gate.enter()
            val status = if (screen == NodeGate.Screen.FULL) readReaderState() else ReaderState.OffOrUnavailable
            main.post {
                if (isFinishing || isDestroyed) return@post
                if (screen != NodeGate.Screen.FULL) {
                    closeLocked()
                } else {
                    content.visibility = View.VISIBLE
                    renderReaderBanner(status)
                    main.removeCallbacks(refresh)
                    main.post(refresh)
                }
            }
        }
    }

    override fun onPause() {
        visible = false
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onStop() {
        if (!isFinishing && !launchingChild && gate.screen == NodeGate.Screen.FULL) {
            runAction { WalletLock.report(this, "hidden") }
        }
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(refresh)
        actionIo.shutdownNow()
        refreshIo.shutdownNow()
        super.onDestroy()
    }

    private fun closeLocked() {
        if (isFinishing || isDestroyed) return
        content.visibility = View.INVISIBLE
        finish()
    }

    private fun runAction(block: () -> Unit) {
        if (isFinishing || isDestroyed || actionIo.isShutdown) return
        try {
            actionIo.execute {
                if (isFinishing || isDestroyed) return@execute
                block()
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun guarded(onDenied: () -> Unit = {}, action: () -> Unit) {
        if (isFinishing || isDestroyed || actionIo.isShutdown) {
            onDenied()
            return
        }
        try {
            actionIo.execute {
                val ok = gate.allowed()
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    if (ok) {
                        action()
                    } else {
                        onDenied()
                        closeLocked()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            onDenied()
        }
    }

    private fun readReaderState(): ReaderState {
        val profile = LezReaderSupervisor.loadProfile(this)
        val unavailable = LezReaderConfig.unavailableReason(
            binaryPresent = LezReaderFiles.binary(applicationInfo.nativeLibraryDir).isFile,
            hasPrivateSocket = NodeApi.onSocket,
            channelId = profile.lezChannelId,
        )
        val enabled = NodeService.lezReaderEnabled(this)
        if (unavailable != null || !enabled) return ReaderState.OffOrUnavailable
        val snap = NodeService.lezReader?.snapshot(enabled)
        if (snap != null && snap.processRunning && snap.rpcPort in 1..65535) {
            return ReaderState.Ready(snap.rpcPort)
        }
        return ReaderState.Starting
    }

    private fun renderReaderBanner(state: ReaderState) {
        if (isFinishing || isDestroyed) return
        when (state) {
            is ReaderState.Ready -> {
                readerNoticeCard.visibility = View.GONE
            }
            is ReaderState.Starting -> {
                readerNoticeText.text = "The LEZ reader is starting on this phone. Wait a moment and try again."
                readerNoticeCard.visibility = View.VISIBLE
            }
            is ReaderState.OffOrUnavailable -> {
                readerNoticeText.text = WatchText.READER_OFF_LINE
                readerNoticeCard.visibility = View.VISIBLE
            }
        }
    }

    private fun layout(): LinearLayout {
        val p = look.p
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(look.bar("Watch") { finish() }, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(12), look.dp(16), look.dp(32))
        }

        // 1. Reader-off / starting notice (hidden while ready)
        readerNoticeCard = look.card().apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams()) }
        readerNoticeText = look.body(WatchText.READER_OFF_LINE).also { readerNoticeCard.addView(it) }
        openNodeButton = look.secondary("Open Node screen").apply {
            setOnClickListener { openNodeScreen() }
        }.also { readerNoticeCard.addView(it, look.buttonParams(10)) }

        // 2. Saved wallets (bookmarks, on this phone only): tap one to look it up
        savedCard = look.card().apply { visibility = View.GONE }.also { content.addView(it, look.cardParams()) }
        savedCard.addView(look.heading("Saved"))
        savedList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            .also { savedCard.addView(it, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) }

        // 3. Top input + Look up / Paste + recent chips
        val searchCard = look.card().also { content.addView(it, look.cardParams()) }
        inputField = look.field("LNS name or LEZ address").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    startLookup(text.toString())
                    true
                } else false
            }
        }.also { searchCard.addView(it, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lookupButton = look.primary("Look up").apply {
            setOnClickListener { startLookup(inputField.text.toString()) }
        }
        pasteButton = look.secondary("Paste").apply {
            setOnClickListener { pasteFromClipboard() }
        }
        buttonRow.addView(lookupButton, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f).apply {
            marginEnd = look.dp(10)
        })
        buttonRow.addView(pasteButton, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
        searchCard.addView(buttonRow, look.buttonParams(12))

        // Recent lookups (last 10, on this phone only)
        historySection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, look.dp(12), 0, 0)
        }
        val histHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        histHeader.addView(
            look.body("Recent", dim = true, size = 13f).apply { setPadding(0, 0, 0, 0) },
            LinearLayout.LayoutParams(0, AppLook.WRAP, 1f),
        )
        val clearBtn = TextView(this).apply {
            text = "Clear"
            setTextColor(p.accentText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(look.dp(8), look.dp(6), look.dp(4), look.dp(6))
            minHeight = look.dp(40)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { clearHistory() }
        }
        histHeader.addView(clearBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
        historySection.addView(histHeader, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

        historyChips = ChipFlowLayout(this, look.dp(8), look.dp(8))
        historySection.addView(
            historyChips,
            LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP).apply { topMargin = look.dp(4) },
        )
        searchCard.addView(historySection, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

        // Live feedback (errors, copy confirmations)
        feedbackView = look.live().apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams(bottomDp = 10)) }

        // Catching-up notice (shown alongside results when reader is Syncing/Starting)
        catchingUpView = look.body(dim = true, size = 14f).apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams(bottomDp = 10)) }

        // 3. Result card
        resultCard = look.card().apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams()) }

        // 4. Recent activity card
        activityCard = look.card().apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams()) }
        activityCard.addView(look.heading("Recent activity"))
        activityList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        activityCard.addView(activityList, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        showMoreButton = look.secondary("Show more").apply {
            visibility = View.GONE
            setOnClickListener { loadMoreActivity() }
        }.also { activityCard.addView(it, look.buttonParams(12)) }

        // 5. Quiet source line + heights line under the card
        sourceLineView = look.body(dim = true, size = 13f).apply { visibility = View.GONE }
            .also { content.addView(it) }
        heightsLineView = look.body(dim = true, size = 12f).apply { visibility = View.GONE }
            .also { content.addView(it) }

        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(content, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
            },
            LinearLayout.LayoutParams(AppLook.MATCH, 0, 1f),
        )
        return root
    }

    private fun openNodeScreen() {
        openNodeButton.isEnabled = false
        openNodeButton.text = "Opening…"
        guarded(
            onDenied = {
                openNodeButton.isEnabled = true
                openNodeButton.text = "Open Node screen"
            },
        ) {
            launchingChild = true
            startActivity(Intent(this, NodeActivity::class.java))
            openNodeButton.isEnabled = true
            openNodeButton.text = "Open Node screen"
        }
    }

    private fun pasteFromClipboard() {
        if (busyLookup) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        val pasted = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        } else ""
        if (pasted.isEmpty()) {
            showFeedback("Clipboard is empty.")
            return
        }
        inputField.setText(pasted)
        inputField.setSelection(pasted.length)
        hideFeedback()
    }

    private fun startLookup(rawQuery: String) {
        if (busyLookup) return
        hideKeyboard()

        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            showFeedback(WatchReader.ERR_BAD_INPUT)
            return
        }

        // Immediate press feedback before any background work.
        busyLookup = true
        lookupButton.isEnabled = false
        lookupButton.text = "Looking up…"
        pasteButton.isEnabled = false
        hideFeedback()

        guarded(
            onDenied = { finishLookupUi() },
        ) {
            runAction {
                val state = readReaderState()
                if (state !is ReaderState.Ready) {
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        renderReaderBanner(state)
                        finishLookupUi()
                        if (state is ReaderState.OffOrUnavailable) {
                            showFeedback(WatchText.READER_OFF_LINE)
                        } else {
                            showFeedback("The LEZ reader is starting on this phone. Wait a moment and try again.")
                        }
                    }
                    return@runAction
                }

                val profile = LezReaderSupervisor.loadProfile(this)
                val reader = WatchReader(
                    rpc = LezReaderRpc.watchCaller(state.port),
                    profile = profile,
                    logosHeightProvider = { readLogosHeight() },
                )
                val res = reader.lookup(trimmed)
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    renderReaderBanner(state)
                    finishLookupUi()
                    when (res) {
                        is WatchReader.LookupResult.Error -> {
                            clearResult()
                            showFeedback(res.message)
                        }
                        is WatchReader.LookupResult.Ok -> {
                            hideFeedback()
                            recordHistory(res.data.query)
                            renderLookup(res.data)
                        }
                    }
                }
            }
        }
    }

    private fun finishLookupUi() {
        busyLookup = false
        lookupButton.isEnabled = true
        lookupButton.text = "Look up"
        pasteButton.isEnabled = true
    }

    private fun loadMoreActivity() {
        val current = currentLookup ?: return
        if (busyMore || busyLookup || !hasMoreActivity) return
        busyMore = true
        showMoreButton.isEnabled = false
        showMoreButton.text = "Loading…"

        guarded(
            onDenied = {
                busyMore = false
                showMoreButton.isEnabled = true
                showMoreButton.text = "Show more"
            },
        ) {
            val before = activityNextBefore
            val address = current.address
            val tokenProgram = current.tokenProgram
            runAction {
                val state = readReaderState()
                if (state !is ReaderState.Ready) {
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        busyMore = false
                        showMoreButton.isEnabled = true
                        showMoreButton.text = "Show more"
                        renderReaderBanner(state)
                        showFeedback(WatchText.READER_OFF_LINE)
                    }
                    return@runAction
                }
                val profile = LezReaderSupervisor.loadProfile(this)
                val reader = WatchReader(
                    rpc = LezReaderRpc.watchCaller(state.port),
                    profile = profile,
                )
                val res = reader.loadActivityPage(address, before, tokenProgram)
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    busyMore = false
                    showMoreButton.isEnabled = true
                    showMoreButton.text = "Show more"
                    if (currentLookup?.address != address) return@post
                    when (res) {
                        is WatchReader.ActivityResult.Error -> showFeedback(res.message)
                        is WatchReader.ActivityResult.Ok -> {
                            hideFeedback()
                            loadedActivity.addAll(res.page.items)
                            hasMoreActivity = res.page.hasMore
                            activityNextBefore = res.page.nextBefore
                            renderActivityRows()
                        }
                    }
                }
            }
        }
    }

    private fun readLogosHeight(): Long? {
        if (!NodeApi.onSocket) return null
        val info = NodeApi.json(nodeFiles, "/cryptarchia/info", 3000) ?: return null
        val h = info.opt("height") ?: return null
        return (h as? Number)?.toLong() ?: h.toString().toLongOrNull()
    }

    private fun renderLookup(data: WatchReader.LookupData) {
        currentLookup = data
        loadedActivity.clear()
        loadedActivity.addAll(data.activity)
        hasMoreActivity = data.hasMoreActivity
        activityNextBefore = data.activityNextBefore
        activityError = data.activityError

        val catchingUp = WatchText.catchingUpLine(data.indexerState, data.lezBlock)
        if (catchingUp != null) {
            catchingUpView.text = catchingUp
            catchingUpView.visibility = View.VISIBLE
        } else {
            catchingUpView.visibility = View.GONE
        }

        // Build result card contents
        resultCard.removeAllViews()
        if (data.name != null) {
            resultCard.addView(TextView(this).apply {
                text = data.name
                setTextColor(look.p.ink)
                setTypeface(typeface, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(0, 0, 0, look.dp(4))
            })
        }

        // Address short + Copy button
        val addrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val addrText = TextView(this).apply {
            text = WatchText.shortId(data.address)
            setTextColor(look.p.dim)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextIsSelectable(true)
        }
        val copyAddrBtn = compactCopyButton("Copy", "Copy address") { btn ->
            copyToClipboard("LEZ address", data.address, btn)
        }
        // Save / Saved: the name when one was typed (its address can change), else the address
        val saveEntry = data.name ?: data.address
        val saveBtn = compactCopyButton(
            if (WatchBookmarks.contains(saved, saveEntry)) "Saved" else "Save",
            "Save this wallet",
        ) { btn -> toggleSaved(saveEntry, btn) }
        currentSaveButton = saveBtn
        addrRow.addView(addrText, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
        addrRow.addView(saveBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP).apply { marginEnd = look.dp(8) })
        addrRow.addView(copyAddrBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
        resultCard.addView(addrRow, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

        when (val acct = data.account) {
            is WatchReader.AccountState.NeverUsed -> {
                resultCard.addView(
                    look.body(WatchReader.MSG_NEVER_USED).apply {
                        setPadding(0, look.dp(12), 0, look.dp(2))
                    }
                )
            }
            is WatchReader.AccountState.Active -> {
                resultCard.addView(TextView(this).apply {
                    text = "${acct.nativeFormatted} LEZ"
                    setTextColor(look.p.ink)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                    setTextIsSelectable(true)
                    setPadding(0, look.dp(12), 0, look.dp(4))
                })

                if (acct.tokens.isNotEmpty()) {
                    for (tok in acct.tokens) {
                        resultCard.addView(look.divider(), look.dividerParams().apply {
                            topMargin = look.dp(6)
                            bottomMargin = look.dp(6)
                        })
                        val tokRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        left.addView(TextView(this).apply {
                            text = tok.label
                            setTextColor(look.p.ink)
                            setTypeface(typeface, Typeface.BOLD)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        })
                        if (!tok.name.isNullOrBlank()) {
                            left.addView(look.body(tok.name, dim = true, size = 13f).apply {
                                setPadding(0, 0, 0, 0)
                            })
                        }
                        val right = TextView(this).apply {
                            text = tok.formattedAmount
                            setTextColor(look.p.ink)
                            setTypeface(typeface, Typeface.BOLD)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                            setTextIsSelectable(true)
                        }
                        tokRow.addView(left, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
                        tokRow.addView(right, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
                        resultCard.addView(tokRow, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
                    }
                }

                resultCard.addView(
                    look.body(WatchText.nonceLine(acct.nonce), dim = true, size = 14f).apply {
                        setPadding(0, look.dp(8), 0, 0)
                    }
                )
            }
        }
        resultCard.visibility = View.VISIBLE

        renderActivityRows()
        activityCard.visibility = View.VISIBLE

        sourceLineView.text = WatchText.sourceLine(data.lezBlock)
        sourceLineView.visibility = View.VISIBLE

        val heights = WatchText.heightsLine(data.lezBlock, data.logosHeight)
        if (heights != null) {
            heightsLineView.text = heights
            heightsLineView.visibility = View.VISIBLE
        } else {
            heightsLineView.visibility = View.GONE
        }
    }

    private fun renderActivityRows() {
        activityList.removeAllViews()
        if (loadedActivity.isEmpty()) {
            val empty = if (activityError != null) "Couldn't read recent activity." else "No transactions yet."
            activityList.addView(look.body(empty, dim = true, size = 14f))
        } else {
            for ((index, item) in loadedActivity.withIndex()) {
                if (index > 0) {
                    activityList.addView(look.divider(), look.dividerParams())
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, look.dp(10), 0, look.dp(10))
                }
                val top = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val labelView = TextView(this).apply {
                    text = item.label
                    setTextColor(look.p.ink)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                }
                top.addView(labelView, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
                if (item.signedByWatched) {
                    top.addView(TextView(this).apply {
                        text = "Signed by this wallet"
                        setTextColor(look.p.accentText)
                        setTypeface(typeface, Typeface.BOLD)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    })
                }
                row.addView(top, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

                val bottom = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, look.dp(4), 0, 0)
                }
                val hashView = TextView(this).apply {
                    text = WatchText.shortHash(item.hash)
                    setTextColor(look.p.dim)
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextIsSelectable(true)
                }
                val copyHashBtn = compactCopyButton("Copy", "Copy transaction hash") { btn ->
                    copyToClipboard("Transaction hash", item.hash, btn)
                }
                bottom.addView(hashView, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
                bottom.addView(copyHashBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
                // an item too big to read here has no hash to show or copy
                if (item.hash.isNotBlank()) row.addView(bottom, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

                activityList.addView(row, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
            }
        }
        showMoreButton.visibility = if (hasMoreActivity) View.VISIBLE else View.GONE
    }

    private fun compactCopyButton(label: String, desc: String, onClick: (Button) -> Unit): Button =
        Button(this).apply {
            text = label
            contentDescription = desc
            isAllCaps = false
            setTextColor(look.p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = look.dp(36)
            minimumHeight = look.dp(36)
            minWidth = look.dp(60)
            minimumWidth = look.dp(60)
            stateListAnimator = null
            setPadding(look.dp(12), look.dp(4), look.dp(12), look.dp(4))
            background = look.pressable(look.shape(look.p.card, look.p.fieldLine, 8f))
            setOnClickListener { onClick(this) }
        }

    private fun copyToClipboard(label: String, value: String, button: Button) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        button.text = "Copied"
        main.postDelayed({
            if (!isFinishing && !isDestroyed) button.text = "Copy"
        }, 1500)
    }

    private fun clearResult() {
        currentLookup = null
        loadedActivity.clear()
        hasMoreActivity = false
        activityNextBefore = 0L
        activityError = null
        catchingUpView.visibility = View.GONE
        resultCard.visibility = View.GONE
        activityCard.visibility = View.GONE
        sourceLineView.visibility = View.GONE
        heightsLineView.visibility = View.GONE
    }

    private fun showFeedback(message: String) {
        feedbackView.text = message
        feedbackView.visibility = View.VISIBLE
    }

    private fun hideFeedback() {
        feedbackView.text = ""
        feedbackView.visibility = View.GONE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
    }

    // ---- Recent lookups (last 10 on this phone only, SharedPreferences("watch")) ----

    private fun watchPrefs() = getSharedPreferences(WatchHistory.PREFS_NAME, MODE_PRIVATE)

    private fun loadHistory(): List<String> =
        WatchHistory.parse(watchPrefs().getString(WatchHistory.KEY_RECENT, null))

    private fun saveHistory(items: List<String>) {
        history = items
        watchPrefs().edit().putString(WatchHistory.KEY_RECENT, WatchHistory.serialize(items)).apply()
        renderHistory()
    }

    private fun recordHistory(entry: String) {
        saveHistory(WatchHistory.add(history, entry))
    }

    private fun removeHistoryEntry(entry: String) {
        saveHistory(WatchHistory.remove(history, entry))
    }

    private fun clearHistory() {
        saveHistory(emptyList())
    }

    private fun loadSaved(): List<String> =
        WatchBookmarks.parse(watchPrefs().getString(WatchBookmarks.KEY_SAVED, null))

    private fun storeSaved(items: List<String>) {
        saved = items
        watchPrefs().edit().putString(WatchBookmarks.KEY_SAVED, WatchBookmarks.serialize(items)).apply()
        renderSaved()
    }

    private fun toggleSaved(entry: String, button: Button) {
        val before = saved
        val after = WatchBookmarks.toggle(before, entry)
        if (after == before) {
            showFeedback("You can save up to ${WatchBookmarks.MAX_ITEMS} wallets. Remove one first.")
            return
        }
        storeSaved(after)
        val nowSaved = WatchBookmarks.contains(after, entry)
        button.text = if (nowSaved) "Saved" else "Save"
        showFeedback(if (nowSaved) "Saved. It's at the top of Watch." else "Removed from Saved.")
    }

    private fun renderSaved() {
        savedList.removeAllViews()
        savedCard.visibility = if (saved.isEmpty()) View.GONE else View.VISIBLE
        for ((index, entry) in saved.withIndex()) {
            if (index > 0) savedList.addView(look.divider(), look.dividerParams())
            val isAddress = WatchReader.parseAccountAddress(entry) != null
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = look.dp(48)
            }
            val label = TextView(this).apply {
                text = if (isAddress) WatchText.shortId(entry) else entry
                setTextColor(look.p.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                if (isAddress) typeface = Typeface.MONOSPACE else setTypeface(typeface, Typeface.BOLD)
                setPadding(0, look.dp(10), look.dp(8), look.dp(10))
                isClickable = true
                isFocusable = true
                contentDescription = "Look up $entry"
                setOnClickListener {
                    inputField.setText(entry)
                    inputField.setSelection(entry.length)
                    startLookup(entry)
                }
            }
            val removeBtn = TextView(this).apply {
                text = "✕"
                contentDescription = "Remove $entry from Saved"
                setTextColor(look.p.dim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                minWidth = look.dp(44)
                minHeight = look.dp(44)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    storeSaved(WatchBookmarks.remove(saved, entry))
                    showFeedback("Removed from Saved.")
                    currentLookup?.let { d ->
                        if ((d.name ?: d.address) == entry) currentSaveButton?.text = "Save"
                    }
                }
            }
            row.addView(label, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
            row.addView(removeBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
            savedList.addView(row, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }
    }

    private fun renderHistory() {
        historyChips.removeAllViews()
        if (history.isEmpty()) {
            historySection.visibility = View.GONE
            return
        }
        historySection.visibility = View.VISIBLE
        for (entry in history) {
            val display = if (WatchReader.parseAccountAddress(entry) != null) WatchText.shortId(entry) else entry
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = look.shape(look.p.field, look.p.line, 18f)
                setPadding(look.dp(12), look.dp(2), look.dp(4), look.dp(2))
                minimumHeight = look.dp(38)
            }
            val textBtn = TextView(this).apply {
                text = display
                setTextColor(look.p.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, look.dp(6), look.dp(6), look.dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    inputField.setText(entry)
                    inputField.setSelection(entry.length)
                    startLookup(entry)
                }
            }
            val removeBtn = TextView(this).apply {
                text = "✕"
                contentDescription = "Remove $display"
                setTextColor(look.p.dim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                minWidth = look.dp(32)
                minHeight = look.dp(32)
                setPadding(look.dp(4), look.dp(4), look.dp(4), look.dp(4))
                isClickable = true
                isFocusable = true
                setOnClickListener { removeHistoryEntry(entry) }
            }
            chip.addView(textBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
            chip.addView(removeBtn, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP))
            historyChips.addView(chip, ViewGroup.LayoutParams(AppLook.WRAP, AppLook.WRAP))
        }
    }

    /** Simple wrapping row layout for recent lookup chips. */
    private class ChipFlowLayout(
        context: Context,
        private val hGap: Int,
        private val vGap: Int,
    ) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val childSpecW = MeasureSpec.makeMeasureSpec(maxOf(0, maxW), MeasureSpec.AT_MOST)
            val childSpecH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            var x = 0
            var y = 0
            var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                c.measure(childSpecW, childSpecH)
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > 0 && x + cw > maxW) {
                    x = 0
                    y += rowH + vGap
                    rowH = 0
                }
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
            val totalH = y + rowH + paddingTop + paddingBottom
            setMeasuredDimension(resolveSize(MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec), resolveSize(totalH, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l - paddingLeft - paddingRight
            var x = 0
            var y = 0
            var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > 0 && x + cw > maxW) {
                    x = 0
                    y += rowH + vGap
                    rowH = 0
                }
                val left = paddingLeft + x
                val top = paddingTop + y
                c.layout(left, top, left + cw, top + ch)
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
        }
    }
}
