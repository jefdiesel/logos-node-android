package io.github.jefdiesel.logosnode.map

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Maps: names on LEZ over the streets shared there, or from OpenStreetMap when the person said yes. View only. */
class MapActivity : Activity(), MapView.Listener, LocationListener {
    private lateinit var map: MapView
    private lateinit var search: EditText
    private lateinit var sheet: LinearLayout
    private lateinit var sheetScroll: ScrollView
    private lateinit var credit: TextView
    private val net = Executors.newFixedThreadPool(3)
    private var dark = true
    private var osm = false; private var osmAsked = true; private var local = false
    private var showing = ""   // what the sheet shows; an answer for something else is dropped
    private val d get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val ink get() = Color.parseColor(if (dark) "#f1efe8" else "#1b1a17")
    private val dim get() = Color.parseColor(if (dark) "#b7bdb9" else "#55514a")
    private val card get() = Color.parseColor(if (dark) "#1d211f" else "#fbf9f4")
    private val line get() = Color.parseColor(if (dark) "#4a504c" else "#c9c4b8")
    private val strong get() = Color.parseColor(if (dark) "#ffbf33" else "#8f4300")

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        dark = MapHost.dark(this)
        val root = FrameLayout(this)
        map = MapView(this, dark).also { it.listener = this; it.contentDescription = "Map" }
        search = EditText(this).apply {
            hint = "Search places or LNS names"; setTextColor(ink); setHintTextColor(dim); textSize = 16f; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = box(card, line, 24); setPadding(dp(18), 0, dp(18), 0); elevation = dp(3).toFloat()
            setOnEditorActionListener { _, _, _ -> find(text.toString()); true }
        }
        sheet = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(20)) }
        sheetScroll = MostScroll().apply { addView(sheet); background = box(card, line, 18); elevation = dp(6).toFloat(); visibility = View.GONE }
        credit = TextView(this).apply { textSize = 11f; setTextColor(dim); setBackgroundColor(card); setPadding(dp(6), dp(2), dp(6), dp(2)); text = "© OpenStreetMap contributors" }
        val here = round("◎", "Show where I am") { whereAmI() }
        val more = round("⋮", "Map settings") { settings() }
        root.addView(map, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val bar = View(this).apply { setBackgroundColor(card); alpha = 0.82f } // the clock stays readable over the map
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, 0, Gravity.TOP))
        root.addView(credit, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        root.addView(here, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(16), dp(40)) })
        val leave = if (isTaskRoot) null else round("✕", "Back to wallet") { finish() }
        leave?.let { root.addView(it, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(8), 0, 0) }) }
        root.addView(search, FrameLayout.LayoutParams(MATCH_PARENT, dp(48), Gravity.TOP).apply { setMargins(dp(if (leave == null) 12 else 72), dp(8), dp(72), 0) })
        root.addView(more, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(12), 0) })
        root.addView(sheetScroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        root.setOnApplyWindowInsetsListener { _, i ->
            // the map runs under the bars; what is pressed or read stays clear of them
            val (top, bottom) = if (android.os.Build.VERSION.SDK_INT >= 30) i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()).let { it.top to it.bottom }
                else @Suppress("DEPRECATION") (i.systemWindowInsetTop to i.systemWindowInsetBottom)
            bar.layoutParams.height = top
            for (v in listOfNotNull(search, more, leave)) (v.layoutParams as FrameLayout.LayoutParams).topMargin = top + dp(8)
            (here.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + dp(40)
            (credit.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom
            (sheetScroll.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + dp(8)
            root.requestLayout(); i
        }
        setContentView(root)
        if (android.os.Build.VERSION.SDK_INT >= 30) { window.setDecorFitsSystemWindows(false)
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else 24, 24) }
        window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = Color.TRANSPARENT
        val dir = File(filesDir, "map")
        net.execute {
            Engine.trim(dir, 500L shl 20)
            try { dir.mkdirs(); Engine.ask("open", dir.path) } catch (e: Engine.Problem) { runOnUiThread { note(e.message ?: "") } }
            runOnUiThread { map.redraw(); ready = true
                // made anew (light or dark was switched): the same place as before
                val was = saved?.getDoubleArray("view")
                if (was?.size == 3) { map.goTo(was[0], was[1], was[2]); if (allowed()) follow() }
                else { start(intent); if (!intent.hasExtra("at") && !intent.hasExtra("name")) openHere() }
            }
        }
    }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); if (ready) out.putDoubleArray("view", doubleArrayOf(map.cx, map.cy, map.zoom)) }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); start(i) }
    /** `at` = "lat,lon[,zoom]", `name` = an LNS name. */
    private fun start(i: Intent) {
        if (i.getBooleanExtra("awake", false)) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // for tests
        i.getStringExtra("at")?.split(",")?.mapNotNull { it.trim().toDoubleOrNull() }?.takeIf { it.size >= 2 }?.let { val p = MapRules.toWorld(it[0], it[1]); map.goTo(p.first, p.second, it.getOrElse(2) { 15.0 }) }
        i.getStringExtra("name")?.let { openName(it) }
    }
    override fun onResume() { super.onResume(); map.post { map.wake() }; if (ready && allowed()) follow() }
    override fun onPause() { super.onPause(); (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this); Log.i("LogosMap", "drew ${map.drawn} tiles, ${if (map.drawn > 0) map.drawnMs / map.drawn else 0} ms each") }
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); if (level >= TRIM_MEMORY_UI_HIDDEN) map.rest() }
    override fun onDestroy() { net.shutdownNow(); super.onDestroy() }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (sheetScroll.visibility == View.VISIBLE) close() else @Suppress("DEPRECATION") super.onBackPressed() }

    // ── the parts ──
    private inner class MostScroll : ScrollView(this@MapActivity) {
        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels * 0.55).toInt(), View.MeasureSpec.AT_MOST))
    }
    private fun box(fill: Int, edge: Int, r: Int) = GradientDrawable().apply { setColor(fill); setStroke(dp(1), edge); cornerRadius = dp(r).toFloat() }
    private fun round(t: String, says: String, go: () -> Unit) = TextView(this).apply {
        text = t; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ink); background = box(card, line, 26); contentDescription = says; elevation = dp(3).toFloat(); isClickable = true; isFocusable = true; clipToOutline = true
        setOnClickListener { go() }
    }
    private fun words(t: String, size: Float = 15f, color: Int = dim, bold: Boolean = false, above: Int = 6) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(above), 0, 0); setLineSpacing(0f, 1.15f)
        sheet.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private fun button(t: String, main: Boolean, into: LinearLayout = sheet, go: () -> Unit) = TextView(this).apply {
        text = t; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(18), 0, dp(18), 0); isClickable = true; isFocusable = true
        setTextColor(if (!main) ink else if (dark) Color.parseColor("#1b1a17") else Color.WHITE); background = box(if (main) strong else card, if (main) strong else line, 12)
        setOnClickListener { go() }
        into.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
    }
    private fun open(what: String, title: String) { showing = what; sheet.removeAllViews(); sheetScroll.scrollTo(0, 0); words(title, 21f, ink, true, 0); sheetScroll.visibility = View.VISIBLE }
    private fun close() { showing = ""; map.chosen = ""; map.spot = null; sheetScroll.visibility = View.GONE; hideKeys() }
    private fun note(t: String) { open("note", "Maps"); words(t) }
    private fun hideKeys() { search.clearFocus(); (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0) }
    /** Asks the core away from the screen; the answer comes back only while the sheet still shows the same thing. */
    private fun <T> ask(what: String, get: () -> T, done: (T) -> Unit) {
        net.execute { try { val v = get(); runOnUiThread { if (showing == what) done(v) } } catch (e: Engine.Problem) { runOnUiThread { if (showing == what) words(e.message ?: "") } } }
    }

    // ── what the map says ──
    override fun onLook(v: JSONObject) {
        osm = v.optBoolean("osm"); osmAsked = v.optBoolean("osm_asked", true); local = v.optBoolean("local")
        credit.text = if (map.zoom < 9) "Natural Earth" else if ((v.optJSONArray("unchecked")?.length() ?: 0) > 0) "Some streets here are not checked · © OpenStreetMap contributors" else "© OpenStreetMap contributors"
        if (!osmAsked && map.zoom >= 9 && sheetScroll.visibility != View.VISIBLE) question()
    }
    private fun question() {
        open("osm", "Get missing streets from OpenStreetMap?")
        words("Its server will see your IP address and the areas you look at. Without it, you see only the streets shared on LEZ. The LEZ server sees your IP address and the areas you look at either way, and the map opens where you are if you allow location. You can change this in the map settings.")
        button("Get streets", true) { useOsm(true); close() }
        button("Use LEZ only", false) { useOsm(false); close() }
    }
    private fun useOsm(on: Boolean) { osm = on; osmAsked = true; net.execute { try { Engine.ask("use_osm", if (on) "1" else "0") } catch (_: Engine.Problem) { }; runOnUiThread { map.askLook() } } }
    private fun settings() {
        open("settings", "Map settings")
        toggle("Streets from OpenStreetMap", "Its server sees your IP address and the areas you look at. Off: only the streets shared on LEZ, whose server sees the same.", osm) { useOsm(it) }
        toggle("Names in English", "OpenStreetMap streets and places without an English name keep their local one. Off: as on the signs there.", !local) { on ->
            local = !on; net.execute { try { Engine.ask("use_local_names", if (on) "0" else "1") } catch (_: Engine.Problem) { }; runOnUiThread { map.askLook() } } }
        words("What you have seen is kept on this phone, up to 500 MB.", 14f, above = 14)
        button("Close", false) { close() }
    }
    private fun toggle(title: String, says: String, on: Boolean, flip: (Boolean) -> Unit) {
        sheet.addView(Switch(this).apply { text = title; textSize = 17f; setTextColor(ink); isChecked = on; minHeight = dp(48); setOnCheckedChangeListener { _, v -> flip(v) } }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        words(says, 14f, above = 0)
    }

    override fun onEmpty() = close()
    override fun onSpot(w: MapRules.Word) {
        open("spot", w.text); map.spot = w.x to w.y
        val under = listOf(w.what, w.address).filter { it.isNotEmpty() }.joinToString(" · "); if (under.isNotEmpty()) words(under, above = 2)
        val (lat, lon) = MapRules.toLatLon(w.x, w.y); words("%.5f, %.5f".format(java.util.Locale.US, lat, lon), 14f)
    }
    override fun onPhoto(p: MapRules.Photo) {
        val what = "photo ${p.file}"
        open(what, "Photo by ${p.who}")
        if (p.caption.isNotEmpty()) words(p.caption, color = ink)
        if (!p.trusted) words("From someone the map doesn't know. Nobody checked it.", 14f)
        fun show() { val wait = words("Loading the photo…"); ask(what, { map.photo(p.file) }) { b -> sheet.removeView(wait); if (b == null) words("The photo couldn't be loaded.") else picture(b) } }
        // a stranger's photo waits for a press
        if (p.trusted) show() else { var b: View? = null; b = button("Show the photo", true) { sheet.removeView(b); show() } }
    }
    private fun picture(b: android.graphics.Bitmap) = sheet.addView(ImageView(this).apply { setImageBitmap(b); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; maxHeight = dp(360) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
    override fun onPin(p: MapRules.Pin) {
        val what = "pin ${p.name} ${p.by}"
        open(what, p.text); map.spot = null; map.chosen = p.name
        words(MapRules.under(p), above = 2)
        // the buttons come once it is known that something is behind them
        val links = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; sheet.addView(links, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        ask(what, { MapHost.hasSite(applicationContext, p.name) }) { if (it != false) button("Open lns://${p.name}", true, links) { site(p.name) } }
        if (p.card.isEmpty()) return
        val wait = words("Loading the facts from LEZ…")
        ask(what, {
            val c = Engine.ask("nub_card", p.name, p.by) as? JSONObject
            c to MapRules.pictures(c, "photo").take(4).mapNotNull { val raw = Base64.decode(it, Base64.DEFAULT); BitmapFactory.decodeByteArray(raw, 0, raw.size) }
        }) { (c, pics) ->
            sheet.removeView(wait)
            MapRules.webPage(c)?.let { u -> button(if (p.kind == "event") "Event page" else "Web page", false, links) { web(u) } }
            pics.firstOrNull()?.let { picture(it) }
            c?.let { MapRules.text(it, "text") }?.takeIf { it.isNotEmpty() }?.let { words(it.take(900), color = ink, above = 12) }
            for ((k, v) in MapRules.facts(c)) { words(k, 13f, above = 10); words(v, 16f, ink, above = 0) }
            for ((k, v) in MapRules.sections(c)) { words(k, 17f, ink, true, above = 16); words(v, color = ink, above = 2) }
            pics.drop(1).forEach { picture(it) }
            if (pics.isNotEmpty()) words("Pictures from Wikimedia Commons: " + credits(c), 12f, above = 10)
        }
    }
    private fun credits(c: JSONObject?): String { val a = c?.optJSONArray("pics"); return (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }.filter { it.optString("role") == "photo" }.take(4)
        .joinToString("; ") { listOf(MapRules.text(it, "by").take(80), MapRules.text(it, "license").take(40)).filter(String::isNotEmpty).joinToString(", ") } }
    /** The name's site, in the LNS browser of the same app. */
    private fun site(name: String) { if (!MapHost.site(this, name, SITE)) words("No app here opens lns:// links yet. Look for $name in the Browser tab of Names Wallet.", 14f) }
    /** An https page, in the phone's own browser. */
    private fun web(u: String) { try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addCategory(Intent.CATEGORY_BROWSABLE)) } catch (_: android.content.ActivityNotFoundException) { words("No web browser on this phone. The address is $u", 14f) } }
    /** The Browser's "All settings": Settings are the wallet page's, so this screen steps aside and hands it on. */
    @Deprecated("Deprecated in Java") override fun onActivityResult(q: Int, r: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(q, r, data)
        if (q == SITE && r == RESULT_OK && data != null) { setResult(r, data); finish() }
    }
    private companion object { const val SITE = 2 }

    // ── in the app: the wallet isn't "left" while the map shows (MapHost says so to its lock) ──
    private val hands = Handler(Looper.getMainLooper())
    private var lastUse = 0L
    private val inApp = object : Runnable { override fun run() { tell("visible"); hands.postDelayed(this, MapHost.EVERY_MS) } }
    private fun tell(what: String) { try { net.execute { MapHost.tell(applicationContext, what) } } catch (_: java.util.concurrent.RejectedExecutionException) {} }
    override fun onStart() { super.onStart(); hands.removeCallbacks(inApp); hands.post(inApp) }
    override fun onStop() { hands.removeCallbacks(inApp); if (!isFinishing) tell("hidden"); super.onStop() }
    override fun onUserInteraction() { super.onUserInteraction(); val t = android.os.SystemClock.elapsedRealtime(); if (t - lastUse >= MapHost.EVERY_MS) { lastUse = t; tell("browsing") } }

    // ── search ──
    private fun find(text: String) {
        val q = text.trim(); hideKeys(); if (q.isEmpty()) return close()
        Regex("^(-?\\d+(?:\\.\\d+)?)[,\\s]+(-?\\d+(?:\\.\\d+)?)$").find(q)?.let { m ->
            val p = MapRules.toWorld(m.groupValues[1].toDouble(), m.groupValues[2].toDouble()); map.goTo(p.first, p.second, 15.0); close(); map.spot = p; return }
        open("find $q", "Results")
        val wait = words("Searching…")
        val (x, y) = map.cx.toLong() to map.cy.toLong()
        ask("find $q", {
            val name = q.lowercase().removePrefix("lns://").trimEnd('/')
            val names = MapRules.readPins(Engine.ask("find_names", q) as? JSONArray)
            // one that isn't among those seen yet is looked up on LEZ
            val more = if (names.none { it.name == name } && Regex("[a-z0-9-]{2,64}").matches(name)) (try { pinOf(Engine.ask("place", name) as? JSONObject) } catch (_: Engine.Problem) { null }) else null
            val places = Engine.ask("search", "world", q, x, y) as? JSONArray ?: JSONArray()
            Pair(listOfNotNull(more) + names, (0 until places.length()).mapNotNull { places.optJSONObject(it) }.distinctBy { listOf(MapRules.text(it, "t"), MapRules.text(it, "d"), MapRules.text(it, "s")) }.take(15))
        }) { (names, places) ->
            sheet.removeView(wait)
            if (names.isEmpty() && places.isEmpty()) words("Nothing found. Streets are found only where you have looked at the map before.")
            for (p in names) row(p.text, MapRules.under(p)) { map.goTo(p.x, p.y, MapRules.zoomFor(p.kind)); onPin(p) }
            for (o in places) { val w = MapRules.Word(MapRules.text(o, "t"), o.optDouble("x"), o.optDouble("y"), "spot", 9, MapRules.text(o, "d"), MapRules.text(o, "s"), 0f)
                row(w.text, listOf(w.what, w.address).filter { it.isNotEmpty() }.joinToString(" · ")) { map.goTo(w.x, w.y, MapRules.zoomFor(w.what, 16.5)); onSpot(w) } }
        }
    }
    private fun pinOf(v: JSONObject?) = v?.let { MapRules.readPins(JSONArray().put(it.apply { put("card", if (optJSONObject("card") != null) "yes" else "") })).firstOrNull() }
    private fun openName(n: String) { open("name $n", n); val wait = words("Looking for it on LEZ…")
        ask("name $n", { pinOf(Engine.ask("place", n) as? JSONObject) }) { p -> sheet.removeView(wait); if (p == null) words("This name isn't on the map.") else { map.goTo(p.x, p.y, MapRules.zoomFor(p.kind)); onPin(p) } } }
    private fun row(t: String, under: String, go: () -> Unit) = sheet.addView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; minimumHeight = dp(52); gravity = Gravity.CENTER_VERTICAL; isClickable = true; isFocusable = true; setOnClickListener { go() }
        addView(TextView(context).apply { text = t; textSize = 17f; setTextColor(ink) }); if (under.isNotEmpty()) addView(TextView(context).apply { text = under; textSize = 13f; setTextColor(dim) })
    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })

    // ── where I am: used on this phone only; the map's servers see only the area that is looked at ──
    private var ready = false
    private var center = false           // the next good fix moves the map there
    private var from: Pair<Double, Double>? = null // where the map was then: once the person moved it, it stays
    private var pressed = false
    private fun allowed() = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun askFor() = requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), 1)
    /** The map opens where the person is. The phone's question comes by itself once; later only on the button. */
    private fun openHere() {
        val kept = getPreferences(MODE_PRIVATE)
        if (allowed()) { goHere(); follow() } else if (!kept.getBoolean("asked", false)) { kept.edit().putBoolean("asked", true).apply(); askFor() }
    }
    private fun whereAmI() {
        pressed = true
        if (!allowed()) return askFor()
        goHere()
        if (!follow()) note("Location is off on this phone. Turn it on in the phone's settings, then press the button again.")
    }
    private fun goHere() { center = true; from = null; map.me?.let { map.goTo(it.first, it.second, 15.0) }; from = map.cx to map.cy }
    /** False: location is off on this phone. */
    private fun follow(): Boolean {
        val m = getSystemService(LOCATION_SERVICE) as LocationManager
        val ways = m.getProviders(true).filter { it != LocationManager.PASSIVE_PROVIDER }
        try {
            m.removeUpdates(this)
            // the last place known shows at once; a new fix corrects it
            ways.mapNotNull { m.getLastKnownLocation(it) }.maxByOrNull { it.time }?.takeIf { System.currentTimeMillis() - it.time < 86_400_000 }?.let { put(it, System.currentTimeMillis() - it.time < 60_000) }
            for (p in ways) m.requestLocationUpdates(p, 3000L, 5f, this)
        } catch (_: SecurityException) { return false }
        return ways.isNotEmpty()
    }
    private fun put(l: Location, fresh: Boolean) {
        val p = MapRules.toWorld(l.latitude, l.longitude); map.me = p; map.invalidate()
        if (!center) return
        if (from != null && from != map.cx to map.cy) { center = false; return }
        map.goTo(p.first, p.second, 15.0); from = map.cx to map.cy
        if (fresh) center = false
    }
    override fun onLocationChanged(l: Location) = put(l, true)
    override fun onRequestPermissionsResult(code: Int, p: Array<String>, r: IntArray) {
        if (allowed()) { goHere(); follow() } else if (pressed) note("Without the location the map can't show where you are. Everything else works.")
    }
    override fun onProviderDisabled(p: String) {}
    override fun onProviderEnabled(p: String) {}
    @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
}
