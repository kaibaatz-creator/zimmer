package de.zimmerkamera

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Ein Aufnahmeplan. Tage: Bit 0 = Montag. Geht "bis" über Mitternacht, zählt der Starttag. */
data class Plan(val days: Int, val from: Int, val to: Int, val sound: Boolean, val always: Boolean) {
    fun active(c: Calendar): Boolean {
        val day = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val min = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val today = days shr day and 1 == 1
        val yesterday = days shr ((day + 6) % 7) and 1 == 1
        return if (from < to) today && min in from until to else (today && min >= from) || (yesterday && min < to)
    }
    fun json(): JSONObject = JSONObject().put("days", days).put("from", from).put("to", to).put("sound", sound).put("always", always)
    fun text(): String {
        val names = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So").filterIndexed { i, _ -> days shr i and 1 == 1 }
        val d = if (names.size == 7) "Jeden Tag" else names.joinToString(", ")
        return "$d, ${clock(from)} bis ${clock(to)}\n${if (always) "durchgehend" else "bei Bewegung"}, ${if (sound) "mit Ton" else "ohne Ton"}"
    }
    companion object { fun clock(m: Int) = "%02d:%02d".format(m / 60, m % 60) }
}

class Prefs(c: Context) {
    private val p = c.getSharedPreferences("zk", Context.MODE_PRIVATE)
    private fun put(k: String, v: Any?) = p.edit().apply {
        when (v) { is String? -> putString(k, v); is Boolean -> putBoolean(k, v); is Int -> putInt(k, v) }
    }.apply()

    var code: String
        get() = p.getString("code", null) ?: Crypto.newCode().also { code = it }
        set(v) = put("code", v)
    var running: Boolean get() = p.getBoolean("running", false); set(v) = put("running", v)
    var camera: String get() = p.getString("camera", "")!!; set(v) = put("camera", v)
    var quality: String get() = p.getString("quality", "mid")!!.let { if (it in QUALITY) it else "mid" }; set(v) = put("quality", v)
    var night: Boolean get() = p.getBoolean("night", false); set(v) = put("night", v)
    var sensitivity: Int get() = p.getInt("sensitivity", 1); set(v) = put("sensitivity", v)
    var maxGb: Int get() = p.getInt("maxGb", 10); set(v) = put("maxGb", v)
    var clipSec: Int get() = p.getInt("clipSec", 600); set(v) = put("clipSec", v)
    /** Bildschirm ohne Ton: 0 aus, 1 Uhrzeit, 2 eigener Text */
    var idle: Int get() = p.getInt("idle", 0); set(v) = put("idle", v)
    var idleText: String get() = p.getString("idleText", "")!!; set(v) = put("idleText", v)
    var hintColor: Int get() = p.getInt("hintColor", 0); set(v) = put("hintColor", v)
    var hintSize: Int get() = p.getInt("hintSize", 1); set(v) = put("hintSize", v)
    var hintPlace: Int get() = p.getInt("hintPlace", 1); set(v) = put("hintPlace", v)
    var plans: List<Plan>
        get() = try {
            val a = JSONArray(p.getString("plans", "[]"))
            (0 until a.length()).map { a.getJSONObject(it) }.map { Plan(it.getInt("days"), it.getInt("from"), it.getInt("to"), it.getBoolean("sound"), it.getBoolean("always")) }
        } catch (_: Exception) { emptyList() }
        set(v) = put("plans", JSONArray(v.map { it.json() }).toString())
}
