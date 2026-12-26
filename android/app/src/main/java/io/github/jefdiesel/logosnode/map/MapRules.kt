package io.github.jefdiesel.logosnode.map

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh

/** The map's rules, as in the Basecamp app's qml/lib/logic.mjs. Units: the world is 2^30 a side, y south; sizes in dp. */
object MapRules {
    const val WORLD = 1073741824.0
    const val MAX_ZOOM = 19.0

    class Pin(val name: String, val title: String, val kind: String, val x: Double, val y: Double, val by: String, val card: String) {
        val text get() = title.ifEmpty { name }
        val rank = ORDER[kind] ?: 3
        val area = kind in ORDER
        val size = if (rank == 3) 14 else if (rank > 4) 15 else if (rank == 4) 17 else 18
    }
    class Photo(val file: String, val by: String, val name: String, val x: Double, val y: Double, val at: Long, val caption: String, val trusted: Boolean) {
        val who get() = name.ifEmpty { by.take(4) + "…" + by.takeLast(4) }
    }
    class Word(val text: String, val x: Double, val y: Double, val kind: String, val rank: Int, val what: String, val address: String, val angle: Float)
    class Tile(val z: Int, val x: Int, val y: Int, val far: Double) { val key = "$z/$x/$y" }

    private val ORDER = mapOf("country" to 0, "capital" to 1, "city" to 2, "state" to 2, "borough" to 4, "area" to 5)
    private val SHOWS = mapOf("country" to (0.0 to 9.0), "capital" to (3.0 to 99.0), "city" to (3.5 to 99.0), "state" to (3.5 to 9.0), "borough" to (9.0 to 14.0), "area" to (11.0 to 99.0))
    private val KINDS = mapOf("country" to "Country", "capital" to "Capital city", "city" to "City", "state" to "State", "borough" to "Borough", "area" to "Neighborhood", "sight" to "Sight")

    fun unitAt(zoom: Double) = WORLD / 256 / 2.0.pow(zoom)
    fun toWorld(lat: Double, lon: Double): Pair<Double, Double> {
        val s = sin(lat.coerceIn(-85.05, 85.05) * PI / 180)
        return (lon + 180) / 360 * WORLD to (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * WORLD
    }
    fun toLatLon(x: Double, y: Double) = atan(sinh(PI * (1 - 2 * y / WORLD))) * 180 / PI to x / WORLD * 360 - 180

    /** The tiles of a zoom under a view of w by h dp, the middle first. */
    fun tilesIn(cx: Double, cy: Double, zoom: Double, w: Double, h: Double, z: Int): List<Tile> {
        val side = WORLD / 2.0.pow(z); val u = unitAt(zoom); val last = 2.0.pow(z).toInt() - 1
        fun at(v: Double) = floor(v / side).toInt().coerceIn(0, last)
        val out = ArrayList<Tile>()
        for (y in at(cy - h / 2 * u)..at(cy + h / 2 * u)) for (x in at(cx - w / 2 * u)..at(cx + w / 2 * u))
            out.add(Tile(z, x, y, ((x + 0.5) * side - cx).pow(2) + ((y + 0.5) * side - cy).pow(2)))
        return out.sortedBy { it.far }
    }

    private fun box(p: Pin, x: Double, y: Double): DoubleArray {
        val w = p.text.length * p.size * 0.6 / 2 + 8; val top = if (p.area) -15 else -8
        return doubleArrayOf(x - w, y + top, x + w, y + top + if (p.area) 30 else 38)
    }

    /** The names with room to show; `pins` come most important first. */
    fun pinsInView(pins: List<Pin>, chosen: String, cx: Double, cy: Double, zoom: Double, w: Double, h: Double): List<Pin> {
        val u = unitAt(zoom); val out = ArrayList<Pin>(); val taken = ArrayList<DoubleArray>()
        for (p in pins.sortedBy { it.name != chosen }) {
            if (out.size >= 150) break
            val span = SHOWS[p.kind] ?: (5.0 to 99.0)
            if (p.name != chosen && (zoom < span.first || zoom > span.second)) continue
            val x = (p.x - cx) / u; val y = (p.y - cy) / u
            if (abs(x) > w / 2 + 100 || abs(y) > h / 2 + 50) continue
            val b = box(p, x, y)
            if (p.name != chosen && taken.any { b[0] < it[2] && b[2] > it[0] && b[1] < it[3] && b[3] > it[1] }) continue
            taken.add(b); out.add(p)
        }
        return out
    }

    fun photosInView(photos: List<Photo>, cx: Double, cy: Double, zoom: Double, w: Double, h: Double): List<Photo> {
        if (zoom < 11) return listOf()
        val u = unitAt(zoom); val out = ArrayList<Photo>(); val taken = ArrayList<Pair<Double, Double>>()
        for (p in photos) {
            if (out.size >= 60) break
            val x = (p.x - cx) / u; val y = (p.y - cy) / u
            if (abs(x) > w / 2 + 40 || abs(y) > h / 2 + 60 || taken.any { abs(it.first - x) < 48 && abs(it.second - y) < 48 }) continue
            taken.add(x to y); out.add(p)
        }
        return out
    }

    /** Whether a word of the street map would stand under a name, or say the same beside it. */
    fun underPin(word: Word, pins: List<Pin>, u: Double): Boolean {
        val area = word.kind == "place"; val half = word.text.length * (if (area) 9.0 else 6.8) / 2
        val same = word.text.trim().lowercase(Locale.ROOT); val x = word.x / u; val y = word.y / u
        return pins.any { p ->
            if (area && abs(p.x / u - x) < 260 && abs(p.y / u - y) < 160) {
                val t = p.text.lowercase(Locale.ROOT)
                if (t == same || t == "$same city" || same == "$t city") return true
            }
            val b = box(p, p.x / u, p.y / u)
            b[0] < x + half && b[2] > x - half && b[1] < y + (if (area) 12 else 24) && b[3] > y - (if (area) 12 else 6)
        }
    }

    /** How near to go to a place of a kind, as in Basecamp (logic.mjs zoomFor). */
    fun zoomFor(kind: String, other: Double = 16.0) = when (kind) { "country" -> 5.0; "state" -> 6.0; "capital", "city", "borough" -> 13.3; "area" -> 14.0; else -> other }

    private val TERRITORIES = setOf("yt", "yukon", "nt", "northwestterritories", "nu", "nunavut")
    fun under(p: Pin): String {
        val k = if (p.kind == "state" && p.name.endsWith("-ca")) (if (p.name.removeSuffix("-ca") in TERRITORIES) "Territory" else "Province") else KINDS[p.kind] ?: p.kind.replaceFirstChar { it.titlecase(Locale.ROOT) }
        return if (k.isEmpty()) p.name else "${p.name} · $k"
    }

    private fun clean(s: String) = s.filter { !it.isISOControl() || it == '\n' }.trim()
    fun text(o: JSONObject, k: String) = if (o.isNull(k)) "" else clean(o.optString(k))
    private fun inWorld(x: Double, y: Double) = x >= 0 && x < WORLD && y >= 0 && y < WORLD
    private inline fun each(a: JSONArray?, f: (JSONObject) -> Unit) { for (i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let(f) }

    fun readPins(a: JSONArray?): List<Pin> {
        val out = ArrayList<Pin>()
        each(a) { val x = it.optDouble("x", -1.0); val y = it.optDouble("y", -1.0)
            if (inWorld(x, y) && NAME.matches(it.optString("name"))) out.add(Pin(it.optString("name"), text(it, "title").take(64), text(it, "kind"), x, y, it.optString("by"), it.optString("card"))) }
        return out.sortedWith(compareBy({ it.rank }, { it.name }))
    }
    fun readPhotos(a: JSONArray?): List<Photo> {
        val out = ArrayList<Photo>()
        each(a) { val x = it.optDouble("x", -1.0); val y = it.optDouble("y", -1.0)
            if (inWorld(x, y) && HASH.matches(it.optString("file"))) out.add(Photo(it.optString("file"), it.optString("by"), text(it, "name"), x, y, it.optLong("at"), text(it, "caption").take(300), it.optBoolean("trusted"))) }
        return out.sortedByDescending { it.at }
    }
    fun readWords(a: JSONArray?): List<Word> {
        val out = ArrayList<Word>()
        each(a) { out.add(Word(text(it, "t"), it.optDouble("x"), it.optDouble("y"), it.optString("k"), it.optInt("r", 9), text(it, "d"), text(it, "s"), it.optDouble("a", 0.0).toFloat())) }
        return out
    }
    private val NAME = Regex("[a-z0-9-]{1,64}")
    private val HASH = Regex("[0-9a-f]{64}")

    fun grouped(n: Double): String = String.format(Locale.US, "%,.0f", n)
    /** The facts to list from a place's card. */
    fun facts(card: JSONObject?): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (card == null) return out
        val people = card.optDouble("population", 0.0); val km = card.optDouble("area_km2", 0.0); val year = text(card, "population_year")
        if (people > 0) out.add("Population" to grouped(people) + if (Regex("\\d{4}").matches(year)) " ($year)" else "")
        if (km > 0) out.add("Area" to (if (km < 100) "$km" else grouped(km)) + " km²")
        for ((k, t) in listOf("capital" to "Capital", "currency" to "Currency", "languages" to "Languages")) text(card, k).take(120).let { if (it.isNotEmpty()) out.add(t to it) }
        val rest = card.optJSONArray("facts")
        for (i in 0 until (rest?.length() ?: 0)) {
            val f = rest!!.optJSONArray(i) ?: continue
            val k = clean(f.optString(0)).take(40); val v = clean(f.optString(1)).take(240)
            if (out.size < 40 && k.isNotEmpty() && v.isNotEmpty()) out.add(k to v)
        }
        return out
    }
    private val WEB = Regex("https://[A-Za-z0-9.-]+(/[A-Za-z0-9\\-._~:/?#&=%+,]*)?")
    /** The web page of a place. The core passes it on for our own cards only. */
    fun webPage(card: JSONObject?): String? = card?.let { text(it, "link") }?.takeIf { it.length <= 300 && WEB.matches(it) }
    /** The parts of a place's article that its card carries. */
    fun sections(card: JSONObject?): List<Pair<String, String>> {
        val a = card?.optJSONArray("sections") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONArray(it) }.map { clean(it.optString(0)).take(60) to clean(it.optString(1)).take(1200) }.filter { it.first.isNotEmpty() && it.second.isNotEmpty() }.take(8)
    }
    /** The pictures of a card by role: the data after "base64,". */
    fun pictures(card: JSONObject?, role: String): List<String> {
        val out = ArrayList<String>(); val pics = card?.optJSONArray("pics")
        for (i in 0 until minOf(8, pics?.length() ?: 0)) {
            val p = pics!!.optJSONObject(i) ?: continue
            if (p.optString("role") == role) PIC.matchAt(p.optString("src"), 0)?.let { out.add(p.optString("src").substring(it.value.length)) }
        }
        return out
    }
    val PIC = Regex("data:image/(png|jpeg);base64,")
}
