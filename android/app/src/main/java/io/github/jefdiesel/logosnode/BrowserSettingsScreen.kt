package io.github.jefdiesel.logosnode

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executor

/**
 * The words of Browser settings, apart from the views, so a JVM test can check them (BrowserSettingsTextTest).
 * The same words the wallet's Settings > Browser used before it moved into the Browser (Jef 2026-12-09).
 */
object BrowserSettingsText {
    const val TITLE = "Browser settings"
    const val ALL_SETTINGS = "All settings"

    /** What a Save of the Storage node address says: [ok] is false for a refusal. */
    fun storageSaved(r: LnsBrowserSettings.SaveResult): Pair<String, Boolean> = when (r) {
        is LnsBrowserSettings.SaveResult.Saved -> "Saved. The browser uses it from the next page you open." to true
        LnsBrowserSettings.SaveResult.Cleared -> "Cleared. The browser uses the public gateway." to true
        LnsBrowserSettings.SaveResult.Invalid ->
            "That address isn't allowed. Use https://, or http://127.0.0.1 on this phone, and not port 8080." to false
    }

    /** One choice of "Largest file to download". */
    fun capLabel(mb: Int): String = if (mb == 0) "Off: don't load video or audio" else "$mb MB"

    /** What a change of that choice says once saved. */
    fun capSaved(mb: Int): String = if (mb == 0) "Saved. Video and audio are off." else "Saved. Up to $mb MB per file, from the next page you open."
}

/**
 * Browser settings, inside the Browser (its own process): the optional own Storage node and the video and audio
 * cap, saved to [LnsBrowserSettings] (the file the browser reads at each page). A bar with Back and the title; at the
 * end, "All settings", which goes to the app's main Settings ([onAllSettings]). Back ([onBack]) goes up to the
 * Browser, where it was.
 */
class BrowserSettingsScreen(
    private val activity: Activity,
    private val p: BrowserPalette,
    private val dataDir: File,
    private val io: Executor,
    private val onBack: () -> Unit,
    private val onAllSettings: () -> Unit,
) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var storageField: EditText
    private lateinit var storageMsg: TextView
    private lateinit var capGroup: RadioGroup
    private lateinit var capMsg: TextView
    private var capShown = LnsMedia.DEFAULT_CAP_MB

    val view: View = build()

    /** Fills the fields from the file, as it is now. Called each time the screen opens. */
    fun refresh() {
        storageMsg.text = ""; capMsg.text = ""
        io.execute {
            val url = LnsBrowserSettings.storageUrl(dataDir).orEmpty()
            val cap = LnsBrowserSettings.mediaCapMb(dataDir)
            main.post {
                storageField.setText(url)
                capShown = cap
                capGroup.check(capId(cap))
            }
        }
    }

    private fun capId(mb: Int) = 1000 + mb

    private fun build(): View {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
        }
        // the bar: Back and the title, as the wallet's Settings
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            minimumHeight = dp(56)
        }
        val back = Button(activity).apply {
            text = "‹"
            isAllCaps = false
            contentDescription = "Back"
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            setPadding(0, 0, 0, 0)
            background = null
            setOnClickListener { hideKeyboard(); onBack() }
        }
        val title = TextView(activity).apply {
            text = BrowserSettingsText.TITLE
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(dp(4), 0, 0, 0)
            isSingleLine = true
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        column.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(View(activity).apply { setBackgroundColor(p.line) }, LinearLayout.LayoutParams(MATCH, dp(1)))

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        val card = card()
        card.addView(body("The LNS Browser checks every file against the hash in the name's on-chain record before it shows it. Nothing to set up.", p.ink))

        card.addView(heading("Advanced: own Storage node (optional)"))
        card.addView(body("If you run a Logos Storage node, the browser fetches files from it first. Without one it uses the public gateway. Either way, every file is checked.", p.dim))
        card.addView(label("Storage node API address"))
        storageField = EditText(activity).apply {
            hint = "http://127.0.0.1:<port>/api/storage/v1"
            contentDescription = "Storage node API address"
            setTextColor(p.ink); setHintTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pill(p.field, p.fieldLine, dp(10).toFloat(), dp(1.5f))
        }
        card.addView(storageField, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(body("https://, or http://127.0.0.1 on this phone. Port 8080 isn't allowed. Leave it empty to use none.", p.dim, 13f))
        val save = Button(activity).apply {
            text = "Save"
            isAllCaps = false
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48); minimumHeight = dp(48)
            background = pill(p.field, p.line, dp(10).toFloat(), dp(1))
        }
        storageMsg = message()
        save.setOnClickListener {
            val raw = storageField.text.toString()
            save.isEnabled = false; save.text = "Saving…"; storageMsg.text = ""
            hideKeyboard()
            io.execute {
                val r = try { LnsBrowserSettings.setStorageUrl(dataDir, raw) } catch (_: Exception) { null }
                main.post {
                    save.isEnabled = true; save.text = "Save"
                    if (r == null) say(storageMsg, "Couldn't save it. Please try again.", false)
                    else BrowserSettingsText.storageSaved(r).let { (t, ok) -> say(storageMsg, t, ok) }
                }
            }
        }
        card.addView(save, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        card.addView(storageMsg)

        card.addView(heading("Video and audio"))
        card.addView(body("A site's video or sound plays only when you tap play. It is downloaded first and checked against the site's hash; only then does it play. On mobile data the browser asks before downloading more than 10 MB.", p.dim))
        card.addView(label("Largest file to download"))
        capGroup = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL; contentDescription = "Largest file to download" }
        for (mb in LnsMedia.CAP_CHOICES_MB) {
            capGroup.addView(RadioButton(activity).apply {
                id = capId(mb)
                text = BrowserSettingsText.capLabel(mb)
                setTextColor(p.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minHeight = dp(48); minimumHeight = dp(48)
                buttonTintList = android.content.res.ColorStateList.valueOf(p.accent)
            }, RadioGroup.LayoutParams(MATCH, WRAP))
        }
        capMsg = message()
        capGroup.setOnCheckedChangeListener { _, checked ->
            val mb = checked - 1000
            if (mb == capShown || mb !in LnsMedia.CAP_CHOICES_MB) return@setOnCheckedChangeListener
            say(capMsg, "Saving…", true)
            io.execute {
                val ok = try { LnsBrowserSettings.setMediaCapMb(dataDir, mb) } catch (_: Exception) { false }
                main.post {
                    if (ok) { capShown = mb; say(capMsg, BrowserSettingsText.capSaved(mb), true) }
                    else { capGroup.check(capId(capShown)); say(capMsg, "Couldn't save it. Please try again.", false) }
                }
            }
        }
        card.addView(capGroup, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(capMsg)
        box.addView(card, LinearLayout.LayoutParams(MATCH, WRAP))

        // the last row: the app's main Settings, as at the end of the Wallet's and Messages' own settings
        val all = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(66)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = pill(p.card, p.line, dp(14).toFloat(), dp(1))
            isClickable = true; isFocusable = true
            contentDescription = BrowserSettingsText.ALL_SETTINGS
            setOnClickListener { hideKeyboard(); onAllSettings() }
        }
        all.addView(TextView(activity).apply {
            text = "⚙︎"
            gravity = Gravity.CENTER
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            background = pill(p.field, p.line, dp(11).toFloat(), dp(1))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        all.addView(TextView(activity).apply {
            text = BrowserSettingsText.ALL_SETTINGS
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), 0, 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        all.addView(TextView(activity).apply {
            text = "›"
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(WRAP, WRAP))
        box.addView(all, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) })

        column.addView(ScrollView(activity).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
            addView(box, ViewGroup.LayoutParams(MATCH, WRAP))
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return column
    }

    private fun card() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(18), dp(16), dp(18))
        background = pill(p.card, p.line, dp(14).toFloat(), dp(1))
    }

    private fun heading(t: String) = TextView(activity).apply {
        text = t
        setTextColor(p.ink)
        setTypeface(typeface, Typeface.BOLD)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(0, dp(18), 0, dp(4))
    }

    private fun label(t: String) = TextView(activity).apply {
        text = t
        setTextColor(p.dim)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(12), 0, dp(5))
    }

    private fun body(t: String, color: Int, size: Float = 15f) = TextView(activity).apply {
        text = t
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(0, dp(4), 0, 0)
    }

    private fun message() = TextView(activity).apply {
        setTextColor(p.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(0, dp(6), 0, 0)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun say(v: TextView, t: String, ok: Boolean) {
        v.text = t
        v.setTextColor(if (ok) p.ink else p.bad)
    }

    private fun hideKeyboard() {
        try { activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(storageField.windowToken, 0) } catch (_: Exception) {}
    }

    private fun pill(fill: Int, stroke: Int, radiusPx: Float, strokePx: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = radiusPx
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
    private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
