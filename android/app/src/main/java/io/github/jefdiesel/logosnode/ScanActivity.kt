package io.github.jefdiesel.logosnode

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size

/**
 * The QR scanner (the page's Scan buttons, pairing): the camera picture with a square frame in the middle (rounded
 * corner brackets in the app's orange, the rest dimmed), one line above it saying what to scan (the caller's
 * [EXTRA_PURPOSE], ScanPurpose), Back and Cancel, and the torch when the phone has a flash. When a code is read the
 * corners turn green with a check and "Got it", a short haptic tick, and the screen closes about 0.6 s later. QR codes
 * only, portrait. The camera stops the moment a code is read, and whenever this screen is left. The decoded text goes
 * back to the caller unchanged; nothing here acts on it (a code of the wrong kind is explained by the caller).
 * ZXing (Apache-2.0), all on the phone: no network, no Google Play services.
 */
class ScanActivity : Activity() {
    private lateinit var camera: BarcodeView
    private lateinit var frame: Reticle
    private val main = Handler(Looper.getMainLooper())
    private var finished = false
    private var readText: String? = null
    private var torchOn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val purpose = ScanPurpose.parse(intent?.getStringExtra(EXTRA_PURPOSE))
        val accent = BrowserPalette.DARK.accent
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val side = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.68f).toInt()
        camera = BarcodeView(this).apply {
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            framingRectSize = Size(side, side)            // decode where the frame is drawn (both centred in the view)
            addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() {}
                override fun previewStarted() {}
                override fun previewStopped() {}
                override fun cameraClosed() {}
                override fun cameraError(error: Exception) = finishWith(RESULT_CANCELED, error = QrScan.CAMERA_ERROR)
            })
        }
        root.addView(camera, FrameLayout.LayoutParams(MATCH, MATCH))
        frame = Reticle(this, side, accent, purpose.help)
        root.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH))

        // the top: Back (left), the torch (right) when there is a flash
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        top.addView(roundButton("‹", "Back", 26f) { cancel() }, LinearLayout.LayoutParams(dp(52), dp(52)))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            val torch = pillButton("Torch off")
            torch.contentDescription = "Torch, off"
            torch.setOnClickListener {
                torchOn = !torchOn
                try { camera.setTorch(torchOn) } catch (_: Exception) {}
                torch.text = if (torchOn) "Torch on" else "Torch off"
                torch.contentDescription = if (torchOn) "Torch, on" else "Torch, off"
            }
            top.addView(torch, LinearLayout.LayoutParams(WRAP, dp(52)))
        }
        root.addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        val cancel = pillButton("Cancel").apply { setOnClickListener { cancel() } }
        root.addView(cancel, FrameLayout.LayoutParams(dp(200), dp(54), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(36) })
        // edge to edge (targetSdk 35+): keep the buttons clear of the status and navigation bars
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        setContentView(root)
        camera.decodeSingle { result -> onRead(result.text ?: "") }
    }

    override fun onResume() {
        super.onResume()
        if (!finished && readText == null) camera.resume()
    }

    override fun onPause() {
        camera.pause()                                    // leaving the screen stops the camera
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** Back is a cancel, like the button (after a read, the read code still goes back). */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = cancel()

    private fun cancel() {
        val text = readText
        if (text != null) finishWith(RESULT_OK, text = text) else finishWith(RESULT_CANCELED)
    }

    /** A code was read: camera off, green corners and "Got it", a tick, then back to the caller. */
    private fun onRead(text: String) {
        if (finished || readText != null) return
        readText = text
        camera.pause()
        frame.success = true
        frame.announceForAccessibility("Got it")
        val tick = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
        frame.performHapticFeedback(tick)
        main.postDelayed({ finishWith(RESULT_OK, text = text) }, SUCCESS_MS)
    }

    private fun finishWith(code: Int, text: String? = null, error: String? = null) {
        if (finished) return
        finished = true
        camera.pause()                                    // a code was read (or the user left): camera off now
        setResult(code, Intent().apply {
            if (text != null) putExtra(EXTRA_TEXT, text)
            if (error != null) putExtra(EXTRA_ERROR, error)
        })
        finish()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pillButton(label: String) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTypeface(typeface, Typeface.BOLD)
        minHeight = dp(52); minimumHeight = dp(52)
        stateListAnimator = null
        setPadding(dp(18), 0, dp(18), 0)
        background = GradientDrawable().apply {
            setColor(0x99000000.toInt()); cornerRadius = dp(26).toFloat(); setStroke(dp(1), 0xCCFFFFFF.toInt())
        }
    }

    private fun roundButton(label: String, description: String, size: Float, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        contentDescription = description
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setPadding(0, 0, 0, dp(4))
        stateListAnimator = null
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
        setOnClickListener { onClick() }
    }

    /** The frame: dims everything but a centred square of [side] px, draws its corner brackets, the help line above. */
    private class Reticle(context: Context, private val side: Int, private val accent: Int, private val help: String) : View(context) {
        var success = false
            set(v) { field = v; invalidate() }
        private val d = context.resources.displayMetrics.density
        private val dim = Paint().apply { color = 0x99000000.toInt() }
        private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 5 * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 18 * context.resources.displayMetrics.scaledDensity
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GREEN }
        private val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 6 * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        init {
            contentDescription = help
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val l = (w - side) / 2f; val t = (h - side) / 2f; val r = l + side; val b = t + side
            c.drawRect(0f, 0f, w, t, dim); c.drawRect(0f, b, w, h, dim)
            c.drawRect(0f, t, l, b, dim); c.drawRect(r, t, w, b, dim)
            // the help line just above the frame, left-aligned with it (wrapped to two lines if long)
            val lines = wrap(help, side.toFloat())
            var y = t - 16 * d - (lines.size - 1) * text.textSize * 1.25f
            for (line in lines) { c.drawText(line, l, y, text); y += text.textSize * 1.25f }
            // the corner brackets, rounded
            corner.color = if (success) GREEN else accent
            val len = side * 0.16f; val rad = 14 * d
            path.reset()
            bracket(l, t, len, rad, 1f, 1f); bracket(r, t, len, rad, -1f, 1f)
            bracket(l, b, len, rad, 1f, -1f); bracket(r, b, len, rad, -1f, -1f)
            c.drawPath(path, corner)
            if (success) {
                val cx = w / 2f; val cy = h / 2f; val rr = 36 * d
                c.drawCircle(cx, cy, rr, badge)
                path.reset()
                path.moveTo(cx - rr * 0.45f, cy + rr * 0.02f)
                path.lineTo(cx - rr * 0.1f, cy + rr * 0.36f)
                path.lineTo(cx + rr * 0.48f, cy - rr * 0.32f)
                c.drawPath(path, check)
                val got = "Got it"
                c.drawText(got, cx - text.measureText(got) / 2f, cy + rr + 30 * d, text)
            }
        }

        /** One corner: from along the top/bottom edge, round the corner, down/up the side. */
        private fun bracket(x: Float, y: Float, len: Float, rad: Float, sx: Float, sy: Float) {
            path.moveTo(x + sx * len, y)
            path.lineTo(x + sx * rad, y)
            path.arcTo(RectF(minOf(x, x + sx * 2 * rad), minOf(y, y + sy * 2 * rad), maxOf(x, x + sx * 2 * rad), maxOf(y, y + sy * 2 * rad)),
                angle(sx, sy), sweep(sx, sy), false)
            path.lineTo(x, y + sy * len)
        }

        // start angle and sweep of each corner's quarter circle, from the edge along x to the edge along y
        private fun angle(sx: Float, sy: Float) = when {
            sx > 0 && sy > 0 -> 270f; sx < 0 && sy > 0 -> 270f; sx > 0 -> 90f; else -> 90f
        }
        private fun sweep(sx: Float, sy: Float) = if (sx * sy > 0) -90f else 90f

        private fun wrap(s: String, max: Float): List<String> {
            if (text.measureText(s) <= max) return listOf(s)
            val words = s.split(' ')
            val out = mutableListOf<String>(); var cur = ""
            for (word in words) {
                val next = if (cur.isEmpty()) word else "$cur $word"
                if (text.measureText(next) > max && cur.isNotEmpty()) { out += cur; cur = word } else cur = next
            }
            if (cur.isNotEmpty()) out += cur
            return out
        }

        companion object {
            const val GREEN = 0xFF2FB36A.toInt()
        }
    }

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_ERROR = "error"
        /** What the scan is for (ScanPurpose.key): the line of help above the frame. */
        const val EXTRA_PURPOSE = "purpose"
        /** How long "Got it" shows before the screen closes. */
        const val SUCCESS_MS = 600L
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT

        /** The scanner screen's answer, as QrScan's result. */
        fun result(resultCode: Int, data: Intent?): QrScan.Result {
            val text = data?.getStringExtra(EXTRA_TEXT)
            if (resultCode == RESULT_OK && text != null) return QrScan.Result.Scanned(text)
            val error = data?.getStringExtra(EXTRA_ERROR)
            return if (error != null) QrScan.Result.Failed(error) else QrScan.Result.Cancelled
        }
    }
}
