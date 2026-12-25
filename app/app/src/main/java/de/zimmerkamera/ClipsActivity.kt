package de.zimmerkamera

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

class ClipsActivity : Activity() {
    private lateinit var list: ListView
    private var files = emptyList<File>()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        list = ListView(this).apply { setBackgroundColor(Color.rgb(17, 22, 26)); fitsSystemWindows = true }
        list.addHeaderView(TextView(this).apply {
            text = "Videos\nTippen: ansehen. Lange drücken: teilen oder löschen."; textSize = 18f; setTextColor(Color.WHITE); setPadding(32, 48, 32, 32)
        }, null, false)
        setContentView(list)
        list.setOnItemClickListener { _, _, i, _ -> files.getOrNull(i - 1)?.let { open(it, Intent.ACTION_VIEW) } }
        list.setOnItemLongClickListener { _, _, i, _ ->
            val f = files.getOrNull(i - 1) ?: return@setOnItemLongClickListener true
            AlertDialog.Builder(this).setTitle(f.name).setItems(arrayOf("Teilen", "Löschen")) { _, n ->
                if (n == 0) open(f, Intent.ACTION_SEND)
                else AlertDialog.Builder(this).setMessage("Dieses Video endgültig löschen?")
                    .setPositiveButton("Löschen") { _, _ -> f.delete(); load() }.setNegativeButton("Abbrechen", null).show()
            }.show(); true
        }
    }
    override fun onResume() { super.onResume(); load() }

    private fun load() {
        files = Recorder.clips(this).reversed()
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, files.map {
            val n = it.name.removeSuffix(".mp4").split("_")
            val d = n[0].split("-").reversed().joinToString(".")
            "$d, ${n.getOrElse(1) { "" }.replace("-", ":")}${if (n.size > 2) "  🎤" else ""}   ${"%.1f".format(it.length() / 1e6)} MB"
        })
    }
    private fun open(f: File, action: String) {
        val uri = FileProvider.getUriForFile(this, "de.zimmerkamera.files", f)
        val i = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (action == Intent.ACTION_VIEW) i.setDataAndType(uri, "video/mp4") else i.setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
        try { startActivity(Intent.createChooser(i, null)) } catch (_: Exception) { Toast.makeText(this, "Keine passende App gefunden.", Toast.LENGTH_LONG).show() }
    }
}
