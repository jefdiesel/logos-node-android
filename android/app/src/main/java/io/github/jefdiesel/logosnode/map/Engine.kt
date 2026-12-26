package io.github.jefdiesel.logosnode.map

import org.json.JSONObject
import java.io.File

/** The map's core (Rust, liblogosmap.so): draws tiles, reads LEZ and OpenStreetMap, keeps what it got. */
object Engine {
    init { System.loadLibrary("logosmap") }

    @JvmStatic private external fun call(method: String, args: Array<String>): String?

    class Problem(message: String) : Exception(message)

    /** The answer's value: a JSONObject, JSONArray, String or null. Never on the main thread. */
    fun ask(method: String, vararg args: Any): Any? {
        val r = JSONObject(call(method, Array(args.size) { args[it].toString() }) ?: throw Problem("The map gave no answer."))
        if (!r.optBoolean("success")) throw Problem(r.optString("error", "Something went wrong."))
        return r.opt("value").takeIf { it != JSONObject.NULL }
    }

    /** What is kept from the net stays under a size: the oldest squares go first, and come again when looked at. */
    fun trim(dir: File, most: Long) {
        val all = listOf("blocks", "osm").flatMap { File(dir, it).listFiles()?.toList() ?: listOf() }.filter { it.isFile }.map { Triple(it, it.length(), it.lastModified()) }
        var left = all.sumOf { it.second }
        if (left <= most) return
        for ((f, size, _) in all.sortedBy { it.third }) {
            if (left <= most * 8 / 10) break
            if (f.delete()) left -= size
        }
    }
}
