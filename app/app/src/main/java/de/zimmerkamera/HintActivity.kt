package de.zimmerkamera

import android.app.Activity
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dunkler Bildschirm, auch über der Sperre. Ist Ton gewünscht, steht hier "🎤 Ton".
 * Nur solange dieser Hinweis wirklich zu sehen ist, wird das Mikrofon freigegeben (micHint).
 */
class HintActivity : Activity(), SensorEventListener {
    private lateinit var label: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val move = object : Runnable {          // wandert, damit sich nichts ins Display einbrennt
        override fun run() { render(); handler.postDelayed(this, 30000) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        label = TextView(this)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        })
        bright(.2f)
    }

    override fun onStart() {
        super.onStart()
        current = this
        handler.post(move)
        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        render()
    }

    override fun onStop() {
        if (current === this) current = null
        micHint = false
        CamService.instance?.hintChanged()
        handler.removeCallbacks(move)
        getSystemService(SensorManager::class.java).unregisterListener(this)
        super.onStop()
    }

    private fun render() {
        if (current !== this) return
        val p = Prefs(this)
        val mic = CamService.micWanted
        if (!mic && (p.idle == 0 || CamService.instance == null)) {
            micHint = false; CamService.instance?.hintChanged(); finish(); return
        }
        label.text = when {
            mic -> "🎤 Ton"
            p.idle == 1 -> SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date())
            else -> p.idleText
        }
        label.setTextColor(COLORS[p.hintColor.coerceIn(0, 2)])
        label.textSize = SIZES[p.hintSize.coerceIn(0, 2)]
        val m = (resources.displayMetrics.density * 48).toInt()
        (label.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.CENTER_HORIZONTAL or when (p.hintPlace) { 0 -> Gravity.TOP; 2 -> Gravity.BOTTOM; else -> Gravity.CENTER_VERTICAL }
            setMargins(m, m, m, m)
        }
        label.translationX = ((Math.random() - .5) * m).toFloat()
        label.translationY = ((Math.random() - .5) * m).toFloat()
        label.requestLayout()
        if (micHint != mic) { micHint = mic; CamService.instance?.hintChanged() }
    }

    private fun bright(v: Float) { window.attributes = window.attributes.apply { screenBrightness = v } }
    override fun onSensorChanged(e: SensorEvent) {
        val v = when { e.values[0] < 5 -> .1f; e.values[0] < 60 -> .3f; else -> .7f }   // immer lesbar
        if (v != window.attributes.screenBrightness) bright(v)
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        val COLORS = intArrayOf(Color.WHITE, Color.rgb(255, 180, 84), Color.rgb(111, 211, 181))
        val SIZES = floatArrayOf(24f, 34f, 48f)
        private var current: HintActivity? = null
        val shown get() = current != null
        @Volatile var micHint = false; private set
        fun refresh() { current?.render() }
    }
}
