package io.github.jefdiesel.logosnode.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** The map: tiles from the core with words, names and photos over them. One finger moves it, two zoom. */
class MapView(context: Context, private val dark: Boolean) : View(context) {
    interface Listener {
        fun onPin(p: MapRules.Pin)
        fun onSpot(w: MapRules.Word)
        fun onPhoto(p: MapRules.Photo)
        fun onLook(v: JSONObject)
        fun onEmpty()
    }
    var listener: Listener? = null
    private val dp = resources.displayMetrics.density.toDouble()
    private val w get() = width / dp
    private val h get() = height / dp
    var cx = MapRules.WORLD * 0.29; private set
    var cy = MapRules.WORLD * 0.37; private set
    var zoom = 3.4; private set
    private val unit get() = MapRules.unitAt(zoom)
    var chosen = ""; set(v) { field = v; place(); invalidate() }
    var spot: Pair<Double, Double>? = null; set(v) { field = v; invalidate() }
    var me: Pair<Double, Double>? = null; set(v) { field = v; invalidate() }

    private var pins = listOf<MapRules.Pin>(); private var photos = listOf<MapRules.Photo>(); private var words = listOf<MapRules.Word>()
    private var shownPins = listOf<MapRules.Pin>(); private var shownPhotos = listOf<MapRules.Photo>()
    private val thumbs = HashMap<String, Bitmap?>()

    // ── the core, on a thread of its own: words first, then what LEZ says, then the nearest missing tile ──
    private class Shot(val bitmap: Bitmap?, val round: Int)
    private val tiles = LruCache<String, Shot>(56) // 1 MB each; a screen shows up to 28
    // once, on the graphics chip: a plain bitmap is there a second time while it is drawn
    private val onChip = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.HARDWARE }
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private var need = listOf<MapRules.Tile>()
    private var wordsFor: Pair<String, Double>? = null
    private var lookFor: Pair<String, Double>? = null
    private var round = 0
    private var drawing = "" // the tile the core is at, with its round
    private var stamp = -1L
    private var tag = ""
    @Volatile private var alive = false
    var drawn = 0; private set // tiles the core drew, for the speed check
    var drawnMs = 0L; private set

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        alive = true
        Thread({ while (alive) try { work() } catch (_: InterruptedException) { } }, "map").start()
        moved()
    }
    override fun onDetachedFromWindow() {
        alive = false
        synchronized(lock) { lock.notifyAll() }
        main.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun work() {
        var words: Pair<String, Double>? = null; var look: Pair<String, Double>? = null; var tile: MapRules.Tile? = null
        val mine: Int; val had: String
        synchronized(lock) {
            while (alive && wordsFor == null && lookFor == null && need.isEmpty()) lock.wait()
            mine = round; had = tag
            if (wordsFor != null) { words = wordsFor; wordsFor = null }
            else if (lookFor != null) { look = lookFor; lookFor = null }
            else if (need.isNotEmpty()) { tile = need.first(); need = need.drop(1); drawing = "${tile!!.key} $mine" }
        }
        if (!alive) return
        words?.let { (view, z) ->
            val v = try { MapRules.readWords(Engine.ask("labels", "world", "%.2f".format(java.util.Locale.US, z), view) as? JSONArray) } catch (_: Engine.Problem) { return }
            main.post { if (abs(z - zoom) < 0.3) { this.words = v; invalidate() } }
        }
        look?.let { (view, z) ->
            val v = try { Engine.ask("look_again", view, z, had) as? JSONObject } catch (_: Engine.Problem) { null } ?: return
            val pins = v.optJSONArray("nubs")?.let(MapRules::readPins); val photos = v.optJSONArray("photos")?.let(MapRules::readPhotos)
            main.post { looked(v, pins, photos) }
        }
        tile?.let { t ->
            val from = System.nanoTime()
            val png = try { (Engine.ask("tile", "world", t.z, t.x, t.y, if (dark) "1" else "0") as? JSONObject)?.let { if (it.isNull("png")) null else it.optString("png") } } catch (_: Engine.Problem) { synchronized(lock) { drawing = "" }; return }
            val b = png?.let { val raw = Base64.decode(it, Base64.DEFAULT); BitmapFactory.decodeByteArray(raw, 0, raw.size, onChip) }
            val took = (System.nanoTime() - from) / 1_000_000
            main.post { synchronized(lock) { drawing = "" }; drawn++; drawnMs += took; tiles.put(t.key, Shot(b, mine)); invalidate() }
        }
    }

    private fun looked(v: JSONObject, p: List<MapRules.Pin>?, f: List<MapRules.Photo>?) {
        if (!alive) return
        if (p != null) { pins = p; tag = v.optString("tag") }
        if (f != null) photos = f
        val s = v.optLong("stamp")
        if (s != stamp) { val first = stamp < 0; stamp = s; if (!first) redraw() }
        place()
        listener?.onLook(v)
        // while streets arrive, again soon; else now and then
        main.removeCallbacks(askAgain)
        main.postDelayed(askAgain, if (v.optBoolean("busy")) 600 else 20_000)
        invalidate()
    }
    private val askAgain = Runnable { askLook() }
    private fun view(): String { val u = unit; return listOf(cx - w / 2 * u, cy - h / 2 * u, cx + w / 2 * u, cy + h / 2 * u).joinToString(",") { it.toLong().toString() } }
    /** The app isn't on screen: the tiles go, and are drawn again when it comes back. */
    fun rest() = tiles.evictAll()
    fun wake() { if (width > 0) { refresh(); invalidate(); askLook() } }
    fun askLook() { if (width > 0 && isShown) synchronized(lock) { lookFor = view() to zoom; lock.notify() } }
    /** New streets are here: draw again what may have changed, leaving what is on screen until then. */
    fun redraw() { round++; refresh(); settled.run() }

    private val settled = Runnable { if (width > 0) { synchronized(lock) { wordsFor = view() to zoom; lookFor = view() to zoom; lock.notify() } } }
    private fun moved() {
        if (width == 0) return
        zoom = zoom.coerceIn(2.0, MapRules.MAX_ZOOM)
        cx = cx.coerceIn(0.0, MapRules.WORLD); cy = cy.coerceIn(0.0, MapRules.WORLD)
        refresh(); place(); invalidate()
        main.removeCallbacks(settled); main.postDelayed(settled, 140)
    }
    // 512 dots a tile: on a phone's screen one zoom less would be soft, so tiles are asked for by dots, not by dp
    private fun level() = (zoom + ln(dp / 2) / ln(2.0)).roundToInt().coerceIn(0, MapRules.MAX_ZOOM.toInt())
    private fun refresh() {
        val z = level()
        val want = MapRules.tilesIn(cx, cy, zoom, w, h, maxOf(0, z - 3)) + MapRules.tilesIn(cx, cy, zoom, w, h, z)
        synchronized(lock) { need = want.filter { t -> tiles.get(t.key).let { it == null || it.round != round } && drawing != "${t.key} $round" }; lock.notify() }
    }
    private fun place() {
        shownPins = MapRules.pinsInView(pins, chosen, cx, cy, zoom, w, h)
        shownPhotos = MapRules.photosInView(photos, cx, cy, zoom, w, h)
        for (p in shownPhotos) if (p.trusted && !thumbs.containsKey(p.file)) {
            thumbs[p.file] = null
            Thread {
                val b = photo(p.file)
                // one that didn't come is asked for again after half a minute, while it is still in view
                main.post { if (b != null) { thumbs[p.file] = b; invalidate() } else main.postDelayed({ thumbs.remove(p.file); if (isAttachedToWindow && isShown) place() }, 30_000) }
            }.start()
        }
    }
    /** A photo's picture, from here or from LEZ. Not on the main thread. */
    fun photo(file: String): Bitmap? = try {
        val src = (Engine.ask("post_photo", file) as? JSONObject)?.optString("src") ?: ""
        MapRules.PIC.matchAt(src, 0)?.let { val raw = Base64.decode(src.substring(it.value.length), Base64.DEFAULT); BitmapFactory.decodeByteArray(raw, 0, raw.size) }
    } catch (_: Engine.Problem) { null }

    fun goTo(x: Double, y: Double, z: Double) { scroller.forceFinished(true); cx = x; cy = y; if (zoom < z || zoom > z + 3) zoom = z; moved() }
    fun zoomAt(px: Double, py: Double, z: Double) {
        val x = cx + (px - w / 2) * unit; val y = cy + (py - h / 2) * unit
        zoom = z.coerceIn(2.0, MapRules.MAX_ZOOM)
        cx = x - (px - w / 2) * unit; cy = y - (py - h / 2) * unit
        moved()
    }
    override fun onSizeChanged(a: Int, b: Int, c: Int, d: Int) { super.onSizeChanged(a, b, c, d); tiles.resize(maxOf(140, (a / 256 + 2) * (b / 256 + 2) * 2)); moved() }

    // ── fingers ──
    private val scroller = OverScroller(context)
    private var flungX = 0; private var flungY = 0
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var fx = 0f; private var fy = 0f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { fx = d.focusX; fy = d.focusY; return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            cx -= (d.focusX - fx) / dp * unit; cy -= (d.focusY - fy) / dp * unit
            fx = d.focusX; fy = d.focusY
            zoomAt(fx / dp, fy / dp, zoom + ln(d.scaleFactor.toDouble()) / ln(2.0))
            return true
        }
    })
    private val hand = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(a: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale.isInProgress || e.pointerCount > 1) return true
            cx += dx / dp * unit; cy += dy / dp * unit; moved(); return true
        }
        override fun onFling(a: MotionEvent?, e: MotionEvent, vx: Float, vy: Float): Boolean {
            flungX = 0; flungY = 0
            scroller.fling(0, 0, vx.toInt(), vy.toInt(), -100_000, 100_000, -100_000, 100_000)
            postInvalidateOnAnimation(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomAt(e.x / dp, e.y / dp, zoom + 1); return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performClick(); tap(e.x / dp, e.y / dp); return true }
    })
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onTouchEvent(e: MotionEvent): Boolean { scale.onTouchEvent(e); hand.onTouchEvent(e); return true }
    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        cx -= (scroller.currX - flungX) / dp * unit; cy -= (scroller.currY - flungY) / dp * unit
        flungX = scroller.currX; flungY = scroller.currY
        moved(); postInvalidateOnAnimation()
    }
    private fun sx(x: Double) = ((x - cx) / unit + w / 2)
    private fun sy(y: Double) = ((y - cy) / unit + h / 2)
    /** The nearest thing under a finger: 48 dp round it, names before photos before places. */
    private fun tap(x: Double, y: Double) {
        val l = listener ?: return
        fun near(px: Double, py: Double, half: Double, up: Double, down: Double) = abs(x - px) < maxOf(24.0, half) && y > py - maxOf(up, 24.0) && y < py + maxOf(down, 24.0)
        fun far(px: Double, py: Double) = (x - px).pow(2) + (y - py).pow(2)
        shownPins.filter { near(sx(it.x), sy(it.y), it.text.length * it.size * 0.3 + 6, 14.0, 30.0) }.minByOrNull { far(sx(it.x), sy(it.y)) }?.let { return l.onPin(it) }
        shownPhotos.firstOrNull { near(sx(it.x), sy(it.y) - 28, 24.0, 24.0, 28.0) }?.let { return l.onPhoto(it) }
        words.filter { it.kind == "spot" && near(sx(it.x), sy(it.y), it.text.length * 3.4, 12.0, 26.0) }.minByOrNull { far(sx(it.x), sy(it.y)) }?.let { return l.onSpot(it) }
        l.onEmpty()
    }

    // ── drawing ──
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val flat = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; strokeJoin = Paint.Join.ROUND }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val where = RectF()
    private val sea = Color.parseColor(if (dark) "#14303f" else "#a9d3e8")
    private val halo = Color.parseColor(if (dark) "#1d211f" else "#fbf9f4")
    private fun px(v: Double) = (v * dp).toFloat()
    private fun write(c: Canvas, t: String, x: Float, y: Float, color: Int, line: Boolean) {
        // the letters' middle stands on y
        val base = y - (pen.ascent() + pen.descent()) / 2
        pen.style = Paint.Style.STROKE; pen.strokeWidth = px(3.0); pen.color = halo; pen.isUnderlineText = false
        c.drawText(t, x, base, pen)
        pen.style = Paint.Style.FILL; pen.color = color; pen.isUnderlineText = line
        c.drawText(t, x, base, pen)
    }
    override fun onDraw(c: Canvas) {
        c.drawColor(sea)
        val z = level()
        for (level in listOf(maxOf(0, z - 3), z)) {
            val side = MapRules.WORLD / 2.0.pow(level)
            for (t in MapRules.tilesIn(cx, cy, zoom, w, h, level)) {
                val b = tiles.get(t.key)?.bitmap ?: continue
                // to the next tile's edge, so no seam shows between two
                where.set(floor(px(sx(t.x * side))), floor(px(sy(t.y * side))), floor(px(sx((t.x + 1) * side))), floor(px(sy((t.y + 1) * side))))
                c.drawBitmap(b, null, where, smooth)
            }
        }
        val u = unit
        for (t in words) {
            val x = px(sx(t.x)); val y = px(sy(t.y))
            if (x < -300 || y < -100 || x > width + 300 || y > height + 100) continue
            if (t.kind == "street") {
                pen.typeface = medium; pen.textSize = px(12.0)
                c.save(); c.rotate(t.angle, x, y); write(c, t.text, x, y, Color.parseColor(if (dark) "#c3c9c5" else "#55514a"), false); c.restore()
                continue
            }
            if (MapRules.underPin(t, shownPins, u)) continue
            val area = t.kind == "place"
            if (!area) dot(c, x, y, 4.0, Color.parseColor(if (t.what == "station") (if (dark) "#7fb2e6" else "#2f6fae") else if (dark) "#d9a35b" else "#a8641a"), 1.0)
            pen.typeface = medium; pen.textSize = px(if (area) (if (t.rank < 2) 18.0 else 15.0) else 12.0)
            write(c, t.text, x, if (area) y else y + px(14.0), Color.parseColor(if (dark) "#f1efe8" else "#2b2a26"), false)
        }
        for (p in shownPhotos.asReversed()) {
            val x = px(sx(p.x)); val y = px(sy(p.y))
            flat.color = Color.WHITE
            c.save(); c.rotate(45f, x, y - px(6.0)); c.drawRect(x - px(5.0), y - px(11.0), x + px(5.0), y - px(1.0), flat); c.restore()
            where.set(x - px(22.0), y - px(50.0), x + px(22.0), y - px(6.0)); c.drawRoundRect(where, px(6.0), px(6.0), flat)
            where.inset(px(3.0), px(3.0))
            val b = thumbs[p.file]
            if (b != null) { val s = minOf(b.width, b.height); c.drawBitmap(b, android.graphics.Rect((b.width - s) / 2, (b.height - s) / 2, (b.width + s) / 2, (b.height + s) / 2), where, smooth) }
            else {
                flat.color = Color.parseColor("#3a3f3c"); c.drawRoundRect(where, px(4.0), px(4.0), flat)
                flat.color = Color.WHITE; c.drawRoundRect(x - px(11.0), y - px(34.0), x + px(11.0), y - px(19.0), px(3.0), px(3.0), flat)
                flat.color = Color.parseColor("#3a3f3c"); c.drawCircle(x, y - px(26.5), px(4.5), flat)
            }
        }
        for (p in shownPins.asReversed()) {
            val x = px(sx(p.x)); val y = px(sy(p.y)); val lit = p.name == chosen
            val ink = if (lit) Color.parseColor(if (dark) "#ffa24a" else "#b65500") else if (dark) Color.WHITE else Color.parseColor("#1b1a17")
            if (!p.area) dot(c, x, y, 5.0, if (lit) Color.parseColor("#F57A02") else ink, 2.0)
            pen.typeface = bold; pen.textSize = px(p.size.toDouble())
            write(c, p.text, x, if (p.area) y else y + px(17.0), ink, true)
        }
        spot?.let { dot(c, px(sx(it.first)), px(sy(it.second)), 10.0, Color.parseColor("#F57A02"), 4.0) }
        me?.let { flat.color = 0x332f7fe0; c.drawCircle(px(sx(it.first)), px(sy(it.second)), px(22.0), flat); dot(c, px(sx(it.first)), px(sy(it.second)), 8.0, Color.parseColor("#2f7fe0"), 3.0) }
    }
    private fun dot(c: Canvas, x: Float, y: Float, r: Double, color: Int, edge: Double) {
        flat.color = if (dark && r < 6) halo else Color.WHITE; c.drawCircle(x, y, px(r), flat)
        flat.color = color; c.drawCircle(x, y, px(r - edge), flat)
    }
}
