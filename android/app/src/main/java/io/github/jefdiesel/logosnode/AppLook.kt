package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Light or dark for the app's native screens, as the wallet page's Settings > Appearance chose it (System, Light,
 * Dark). The page reports its background after each load and each theme change (WalletActivity: PAGE_CHECK and
 * setTheme); the wallet's process writes "light" or "dark" to files/appearance.txt, which the other processes read
 * when a screen opens. Before the page has ever reported, the phone's own dark setting.
 */
object AppAppearance {
    private fun file(context: Context) = File(context.filesDir, "appearance.txt")

    /** "light" / "dark" from the page's background colour. */
    fun fromBackground(color: Int): String = if (WalletPage.isLight(color)) "light" else "dark"

    /** Parses what the file holds; null for anything else (then the phone's setting). */
    fun parse(text: String?): Boolean? = when (text?.trim()) {
        "dark" -> true
        "light" -> false
        else -> null
    }

    fun save(context: Context, background: Int) {
        val value = fromBackground(background)
        try {
            val f = file(context)
            if (f.isFile && f.readText().trim() == value) return
            AtomicFiles.writePrivate(f, value)
        } catch (_: Exception) {
        }
    }

    fun isDark(context: Context): Boolean =
        parse(try { file(context).readText() } catch (_: Exception) { null })
            ?: ((context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
}

/**
 * The app's look for native screens built in code (Connections, Pair a device, Node): the web app's colours
 * (BrowserPalette, the same values as app/index.html's CSS variables, checked for AA contrast by BrowserPaletteTest),
 * a top bar with a Back chevron like the web Settings, rounded cards, rows, and buttons of 48 dp or more.
 */
class AppLook(private val activity: Activity, val p: BrowserPalette = BrowserPalette.of(AppAppearance.isDark(activity))) {

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
    fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density).toInt()

    /** The window behind everything and the system bars' icons, in the palette. */
    fun applyWindow(root: View) {
        root.setBackgroundColor(p.bg)
        activity.window.decorView.setBackgroundColor(p.bg)
        if (Build.VERSION.SDK_INT >= 30) {
            val light = p == BrowserPalette.LIGHT
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            activity.window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
        }
    }

    fun shape(fill: Int, stroke: Int, radiusDp: Float, strokeDp: Float = 1f) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0f) setStroke(maxOf(1, dp(strokeDp)), stroke)
    }

    /** A pressed state in the field colour over [base]. */
    fun pressable(base: GradientDrawable): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(p.line), base, null)

    /** The top bar: a Back chevron (48 dp) and the title beside it, on the card colour with a line under it. */
    fun bar(title: String, onBack: () -> Unit): LinearLayout {
        val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            setPadding(0, 0, 0, dp(4))
            background = pressable(shape(p.card, p.card, 24f, 0f))
            setOnClickListener { onBack() }
        }
        val t = TextView(activity).apply {
            text = title
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(6), 0, 0, 0)
            isSingleLine = true
            isFocusable = true
            isAccessibilityHeading = true
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        wrap.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        wrap.addView(View(activity).apply { setBackgroundColor(p.line) }, LinearLayout.LayoutParams(MATCH, maxOf(1, dp(1))))
        return wrap
    }

    /** A rounded white (dark: card) card with a 1 dp line, 16 dp inside. */
    fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = shape(p.card, p.line, 14f)
    }

    fun cardParams(topDp: Int = 0, bottomDp: Int = 14) =
        LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(topDp); bottomMargin = dp(bottomDp) }

    /** A section's title above its card: 17 sp, bold, left. */
    fun section(t: String): TextView = TextView(activity).apply {
        text = t
        setTextColor(p.ink)
        setTypeface(typeface, Typeface.BOLD)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setPadding(dp(2), dp(10), 0, dp(8))
        isAccessibilityHeading = true
    }

    /** A heading inside a card. */
    fun heading(t: String): TextView = TextView(activity).apply {
        text = t
        setTextColor(p.ink)
        setTypeface(typeface, Typeface.BOLD)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(0, 0, 0, dp(4))
    }

    fun body(t: String = "", dim: Boolean = false, size: Float = 15f): TextView = TextView(activity).apply {
        text = t
        setTextColor(if (dim) p.dim else p.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(0, dp(3), 0, dp(3))
    }

    /** A line that TalkBack reads when it changes (results, progress). */
    fun live(t: String = ""): TextView = body(t).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun baseButton(t: String) = Button(activity).apply {
        text = t
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTypeface(typeface, Typeface.BOLD)
        minHeight = dp(50); minimumHeight = dp(50)
        stateListAnimator = null
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }

    /** The one main action: accent fill, dark ink (AA on the accent: BrowserPaletteTest), full width. */
    fun primary(t: String): Button = baseButton(t).apply {
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(p.dim, p.accentInk)))
        background = pressable(shape(p.accent, p.accent, 10f))
    }

    /** Any other action: no fill, a line around it, ink text. */
    fun secondary(t: String): Button = baseButton(t).apply {
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(p.dim, p.ink)))
        background = pressable(shape(p.card, p.fieldLine, 10f))
    }

    fun buttonParams(topDp: Int = 12) = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(topDp) }

    /** A text field in the palette (the system's dark theme would draw light-on-light in Light). */
    fun field(hint: String): EditText = EditText(activity).apply {
        this.hint = hint
        setTextColor(p.ink); setHintTextColor(p.dim)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        isSingleLine = true
        minHeight = dp(50)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = shape(p.field, p.fieldLine, 10f, 1.5f)
        backgroundTintList = null
    }

    /**
     * A selectable card (the Mode choices): title and one line, the chosen one with an accent border and a filled
     * dot, as a radio button for TalkBack.
     */
    fun choice(title: String, line: String, onClick: () -> Unit): Choice {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(66)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        val dot = View(activity)
        box.addView(dot, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) })
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val t = TextView(activity).apply {
            text = title
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        val l = TextView(activity).apply {
            text = line
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(2), 0, 0)
        }
        texts.addView(t); texts.addView(l)
        box.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        return Choice(box, dot, title, line).also { it.set(selected = false, enabled = true) }
    }

    inner class Choice(val view: LinearLayout, private val dot: View, private val title: String, private val line: String) {
        private var lastSet: Pair<Boolean, Boolean>? = null

        fun set(selected: Boolean, enabled: Boolean) {
            if (lastSet == (selected to enabled)) return   // a screen refreshing every few seconds must not repaint an unchanged card
            lastSet = selected to enabled
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.5f
            view.background = pressable(shape(p.card, if (selected) p.accent else p.line, 14f, if (selected) 2f else 1f))
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (selected) p.accent else p.card)
                setStroke(dp(2), if (selected) p.accent else p.fieldLine)
            }
            view.contentDescription = "$title. $line. " + (if (selected) "Selected" else "Not selected") + (if (enabled) "" else ", not available")
            view.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.RadioButton::class.java.name
                    info.isCheckable = true
                    info.isChecked = selected
                }
            }
        }
    }

    /** A tappable row inside a card (a paired device): its lines left, a chevron right, a line above it. */
    fun row(onClick: () -> Unit): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(2), dp(12), dp(2), dp(12))
        isClickable = true; isFocusable = true
        background = pressable(shape(p.card, p.card, 8f, 0f))
        setOnClickListener { onClick() }
    }

    fun divider(): View = View(activity).apply { setBackgroundColor(p.line) }
    fun dividerParams() = LinearLayout.LayoutParams(MATCH, maxOf(1, dp(1)))

    /** Shows a dialog in the palette: card behind, ink text, buttons in the accent text colour (BrowserActivity.styled). */
    fun show(d: AlertDialog): AlertDialog {
        d.setOnShowListener {
            d.window?.setBackgroundDrawable(shape(p.card, p.line, 16f))
            d.findViewById<TextView>(android.R.id.message)?.setTextColor(p.ink)
            val titleId = activity.resources.getIdentifier("alertTitle", "id", "android")
            if (titleId != 0) d.findViewById<TextView>(titleId)?.setTextColor(p.ink)
            for (w in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
                d.getButton(w)?.apply { setTextColor(p.accentText); setBackgroundColor(p.card); minHeight = dp(48); isAllCaps = false }
            }
        }
        d.show()
        return d
    }

    /** A dialog's title view in the palette. */
    fun dialogTitle(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(p.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(22), dp(20), dp(22), dp(4))
    }

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
