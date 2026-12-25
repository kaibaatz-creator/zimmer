package de.zimmerkamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.*

class MainActivity : Activity() {
    private lateinit var p: Prefs
    private lateinit var box: LinearLayout
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val update = object : Runnable {
        override fun run() { status.text = CamService.instance?.statusText() ?: "Aus"; handler.postDelayed(this, 1000) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        p = Prefs(this)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val d = dp(16); setPadding(d, d, d, dp(48)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(17, 22, 26)); fitsSystemWindows = true; addView(box) })
        if (p.running && has(Manifest.permission.CAMERA)) CamService.start(this)
    }

    override fun onStart() { super.onStart(); visible = true }
    override fun onStop() { visible = false; super.onStop() }
    override fun onResume() { super.onResume(); build(); handler.post(update) }
    override fun onPause() { handler.removeCallbacks(update); super.onPause() }

    private fun has(x: String) = checkSelfPermission(x) == PackageManager.PERMISSION_GRANTED
    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    // ---------- Oberfläche ----------
    private fun build() {
        box.removeAllViews()
        text("Zimmerkamera", 26f)
        status = text("", 16f, Color.rgb(111, 211, 181))
        button(if (p.running) "Kamera beenden" else "Kamera starten") { if (p.running) stop() else begin() }

        head("Zuschauen")
        text("Code für die Webseite", 14f, DIM)
        text(p.code.chunked(4).joinToString("-"), 24f).setTextIsSelectable(true)
        button("Link teilen") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$SITE#c=${p.code}"), "Link teilen"))
        }
        button("Neuer Code") {
            AlertDialog.Builder(this).setMessage("Neuen Code erzeugen? Der alte gilt dann nicht mehr.")
                .setPositiveButton("Neuer Code") { _, _ -> p.code = Crypto.newCode(); CamService.instance?.connect(); build() }
                .setNegativeButton("Abbrechen", null).show()
        }
        text("Wer Code oder Link hat, kann zuschauen und mithören.", 14f, DIM)

        head("Aufnahmezeiten")
        val plans = p.plans
        if (plans.isEmpty()) text("Noch keine. Ohne Aufnahmezeit wird nichts gespeichert.", 14f, DIM)
        plans.forEachIndexed { i, e -> button(e.text()) { edit(i) } }
        button("Aufnahmezeit hinzufügen") { edit(-1) }
        button("Gespeicherte Videos (${Recorder.clips(this).size})") { startActivity(Intent(this, ClipsActivity::class.java)) }

        head("Einstellungen")
        val q = listOf("high", "mid", "low")
        choice("Bildqualität", listOf("Full HD", "HD", "Datensparend"), q.indexOf(p.quality)) { p.quality = q[it] }
        choice("Bewegung erkennen", listOf("wenig empfindlich", "normal", "sehr empfindlich"), p.sensitivity) { p.sensitivity = it }
        val gb = listOf(5, 10, 20, 30)
        choice("Speicher für Videos (älteste werden gelöscht)", gb.map { "$it GB" }, gb.indexOf(p.maxGb).coerceAtLeast(0)) { p.maxGb = gb[it] }
        toggle("Nachtmodus (heller, Bewegungen verwischen mehr)", p.night) { p.night = it }
        choice("Bildschirm ohne Ton", listOf("aus", "Uhrzeit", "eigener Text"), p.idle) { p.idle = it; if (it == 2) askText(); checkOverlay(it > 0) }

        head("Ton-Hinweis")
        text("Solange das Mikrofon läuft, steht auf dem Bildschirm „🎤 Ton“. Ohne sichtbaren Hinweis bleibt das Mikrofon aus. Sag allen im Raum vorher Bescheid.", 14f, DIM)
        choice("Farbe", listOf("Weiß", "Orange", "Grün"), p.hintColor) { p.hintColor = it }
        choice("Größe", listOf("klein", "mittel", "groß"), p.hintSize) { p.hintSize = it }
        choice("Position", listOf("oben", "Mitte", "unten"), p.hintPlace) { p.hintPlace = it }

        head("Damit alles zuverlässig läuft")
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) button("Akku-Optimierung ausschalten") { battery() }
        else text("✓ Akku-Optimierung ist aus", 15f)
        if (has(Manifest.permission.RECORD_AUDIO) && Settings.canDrawOverlays(this)) text("✓ Ton ist möglich", 15f)
        else button("Ton erlauben (Mikrofon und Hinweis)") { allowSound() }
        text("Version ${packageManager.getPackageInfo(packageName, 0).versionName}", 14f, DIM)
    }

    private fun text(s: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); setPadding(0, dp(4), 0, dp(4)); box.addView(this)
    }
    private fun head(s: String) { text(s, 19f).setPadding(0, dp(24), 0, dp(4)) }
    private fun button(s: String, f: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; minHeight = dp(48); setOnClickListener { f() }
        box.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private fun toggle(s: String, on: Boolean, f: (Boolean) -> Unit) = Switch(this).apply {
        text = s; textSize = 16f; isChecked = on; minHeight = dp(48)
        setOnCheckedChangeListener { _, v -> f(v); CamService.instance?.settingsChanged() }
        box.addView(this)
    }
    private fun choice(title: String, items: List<String>, now: Int, f: (Int) -> Unit) {
        text(title, 14f, DIM)
        val s = Spinner(this)
        s.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        s.setSelection(now)
        s.contentDescription = title
        var last = now
        s.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(a: AdapterView<*>?, v: View?, i: Int, id: Long) { if (i != last) { last = i; f(i); CamService.instance?.settingsChanged() } }
            override fun onNothingSelected(a: AdapterView<*>?) {}
        }
        box.addView(s, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
    }

    private fun askText() {
        val e = EditText(this).apply { setText(p.idleText) }
        AlertDialog.Builder(this).setTitle("Eigener Text").setView(e).setPositiveButton("Speichern") { _, _ -> p.idleText = e.text.toString() }.show()
    }

    private fun edit(i: Int) {
        val old = p.plans.getOrNull(i) ?: Plan(127, 8 * 60, 16 * 60, false, false)
        var from = old.from; var to = old.to
        val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val d = dp(20); setPadding(d, d, d, 0) }
        val days = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag").mapIndexed { n, s ->
            CheckBox(this).apply { text = s; isChecked = old.days shr n and 1 == 1; v.addView(this) }
        }
        fun time(name: String, get: () -> Int, set: (Int) -> Unit) = Button(this).apply {
            isAllCaps = false; text = "$name ${Plan.clock(get())}"
            setOnClickListener { TimePickerDialog(this@MainActivity, { _, h, m -> set(h * 60 + m); text = "$name ${Plan.clock(get())}" }, get() / 60, get() % 60, true).show() }
            v.addView(this)
        }
        time("Von", { from }) { from = it }
        time("Bis", { to }) { to = it }
        val always = Switch(this).apply { text = "Durchgehend statt nur bei Bewegung"; isChecked = old.always; minHeight = dp(48); v.addView(this) }
        val sound = Switch(this).apply { text = "Mit Ton (Bildschirm zeigt „🎤 Ton“)"; isChecked = old.sound; minHeight = dp(48); v.addView(this) }
        v.addView(TextView(this).apply { text = "Mit Ton nur, wenn alle im Raum Bescheid wissen und einverstanden sind. Heimliche Tonaufnahmen sind strafbar." })
        val d = AlertDialog.Builder(this).setTitle("Aufnahmezeit").setView(ScrollView(this).apply { addView(v) })
            .setPositiveButton("Speichern") { _, _ ->
                val mask = days.foldIndexed(0) { n, a, c -> if (c.isChecked) a or (1 shl n) else a }
                if (mask == 0 || from == to) { Toast.makeText(this, "Bitte mindestens einen Tag und zwei verschiedene Uhrzeiten wählen.", Toast.LENGTH_LONG).show(); return@setPositiveButton }
                val e = Plan(mask, from, to, sound.isChecked, always.isChecked)
                p.plans = p.plans.toMutableList().apply { if (i in indices) set(i, e) else add(e) }
                build()
                if (e.sound) allowSound()
                if (!p.running) Toast.makeText(this, "Gespeichert. Starte jetzt noch die Kamera.", Toast.LENGTH_LONG).show()
            }.setNegativeButton("Abbrechen", null)
        if (i >= 0) d.setNeutralButton("Löschen") { _, _ -> p.plans = p.plans.filterIndexed { n, _ -> n != i }; build() }
        d.show()
    }

    // ---------- Starten und Rechte ----------
    private fun begin() {
        val need = arrayListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        if (has(Manifest.permission.CAMERA)) { p.running = true; CamService.start(this); build() }
        else requestPermissions(need.toTypedArray(), 1)
    }
    private fun stop() { p.running = false; stopService(Intent(this, CamService::class.java)); build() }

    override fun onRequestPermissionsResult(code: Int, x: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, x, r)
        if (code == 1) {
            if (has(Manifest.permission.CAMERA)) begin()
            else Toast.makeText(this, "Ohne Kamera-Erlaubnis geht es nicht. Du findest sie in den Einstellungen unter Apps.", Toast.LENGTH_LONG).show()
        }
        if (code == 2 && has(Manifest.permission.RECORD_AUDIO)) {
            if (CamService.instance != null) CamService.start(this)      // Dienst kennt jetzt auch das Mikrofon
            checkOverlay(true)
        }
    }
    private fun allowSound() {
        if (!has(Manifest.permission.RECORD_AUDIO)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2) else checkOverlay(true)
    }
    private fun checkOverlay(need: Boolean) {
        if (!need || Settings.canDrawOverlays(this)) return
        AlertDialog.Builder(this).setMessage("Damit der Bildschirm im Sperrzustand etwas anzeigen darf, erlaube im nächsten Fenster „Über anderen Apps einblenden“ für Zimmerkamera.")
            .setPositiveButton("Weiter") { _, _ -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            .setNegativeButton("Abbrechen", null).show()
    }
    @SuppressLint("BatteryLife")
    private fun battery() = startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))

    companion object {
        @Volatile var visible = false; private set
        private const val SITE = "https://kaibaatz-creator.github.io/zimmer/"
        private val DIM = Color.rgb(163, 177, 186)
    }
}
