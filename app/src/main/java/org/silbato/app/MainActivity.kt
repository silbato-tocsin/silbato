package org.silbato.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.silbato.core.ColumnDetector
import org.silbato.core.ColumnMapping
import org.silbato.core.LocationPolicy
import org.silbato.core.SpreadsheetReader
import org.silbato.core.Table
import org.silbato.core.Watchlist

/**
 * Home screen: load a spreadsheet, confirm which column holds plates, adjust settings,
 * start scanning, send pending matches to a verifier, or wipe everything.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var store: Store
    private lateinit var status: TextView
    private lateinit var pendingBtn: Button

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@registerForActivityResult
        val table = runCatching { SpreadsheetReader.read(bytes, uri.lastPathSegment ?: "") }.getOrElse {
            toast("Couldn't read that file: ${it.message}"); return@registerForActivityResult
        }
        confirmMapping(bytes, table, ColumnDetector.detect(table))
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startActivity(Intent(this, ScanActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this); store = Store(this)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 32, 48, 48) }
        col.addView(TextView(this).apply { text = "Silbato"; textSize = 30f })
        status = TextView(this).apply { setPadding(0, 16, 0, 24) }
        col.addView(status)

        col.addView(button("Load spreadsheet (CSV or Excel)") {
            pickFile.launch(arrayOf("text/*", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream"))
        })
        col.addView(button("Start scanning") {
            if (store.loadWatchlist() == null) { toast("Load a spreadsheet first"); return@button }
            val perms = mutableListOf(Manifest.permission.CAMERA)
            if (settings.locationPolicy != LocationPolicy.NONE) perms += Manifest.permission.ACCESS_FINE_LOCATION
            permissions.launch(perms.toTypedArray())
        })
        pendingBtn = button("") { sendPending() }
        col.addView(pendingBtn)

        col.addView(section("Settings"))
        col.addView(label("Location attached to a match"))
        col.addView(spinner(listOf("None", "Approximate area (~1 km)", "Exact"),
            settings.locationPolicy.ordinal) { settings.locationPolicy = LocationPolicy.values()[it] })
        col.addView(label("Who gets alerted"))
        col.addView(spinner(listOf("Driver only (sound + banner)", "Verifier only", "Driver and verifier"),
            settings.destination.ordinal) { settings.destination = AlertDestination.values()[it] })
        col.addView(label("Delete pending matches after"))
        val hours = listOf(1, 6, 24, 72)
        col.addView(spinner(hours.map { "$it hours" }, hours.indexOf(settings.retentionHours).coerceAtLeast(0)) {
            settings.retentionHours = hours[it]
        })
        col.addView(CheckBox(this).apply {
            text = "Allow \"one character off\" matches"; isChecked = settings.nearMatching
            setOnCheckedChangeListener { _, c -> settings.nearMatching = c }
        })
        col.addView(TextView(this).apply {
            text = "Fixed: plates that don't match the list are never saved, logged, or sent."
            setPadding(0, 16, 0, 16)
        })

        col.addView(section("Danger zone"))
        col.addView(button("Wipe everything now") {
            AlertDialog.Builder(this).setMessage("Delete the watchlist and all pending matches?")
                .setPositiveButton("Wipe") { _, _ -> store.wipeAll(); refresh(); toast("Wiped") }
                .setNegativeButton("Cancel", null).show()
        })

        setContentView(ScrollView(this).apply {
            addView(col)
            // Keep the title and buttons clear of the status bar, camera cutout and nav bar.
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                insets
            }
        })
        refresh()
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val list = runCatching { store.loadWatchlist() }.getOrNull()
        status.text = if (list == null) "No list loaded." else "${list.size()} plates loaded."
        val pending = store.pendingMatches(settings.retentionHours)
        pendingBtn.text = "Send ${pending.size} pending match(es) to verifier"
        pendingBtn.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Shows the detector's guess and lets the user change the plate column before saving. */
    private fun confirmMapping(bytes: ByteArray, table: Table, guess: ColumnMapping) {
        val cols = table.columnCount()
        val names = (0 until cols).map { c ->
            val head = if (guess.hasHeader) table.cell(0, c) else "Column ${c + 1}"
            val sample = table.cell(if (guess.hasHeader) 1 else 0, c)
            "$head  (e.g. $sample)"
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 0) }
        box.addView(TextView(this).apply {
            text = if (guess.usable()) "Plates look like they're in this column. Change it if that's wrong:"
                   else "Couldn't tell which column holds plates. Pick it:"
        })
        val plateSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
            setSelection(guess.plate.coerceAtLeast(0))
        }
        box.addView(plateSpin)
        val headerBox = CheckBox(this).apply { text = "First row is a header"; isChecked = guess.hasHeader }
        box.addView(headerBox)

        AlertDialog.Builder(this).setTitle("Confirm plate column").setView(box)
            .setPositiveButton("Import") { _, _ ->
                val mapping = guess.withPlate(plateSpin.selectedItemPosition).withHeader(headerBox.isChecked)
                val list = Watchlist.from(table, mapping)
                store.saveWatchlist(bytes, mapping)
                toast("Imported ${list.size()} plates" + if (list.skipped > 0) ", skipped ${list.skipped} blank or unreadable rows" else "")
                refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun sendPending() {
        val pending = store.pendingMatches(settings.retentionHours)
        if (pending.isEmpty()) return
        val text = pending.joinToString("\n---\n") { it.report }
        Alerts(this).shareToVerifier(text, settings.verifierPackage)
        AlertDialog.Builder(this).setMessage("Did the message go out? Clear these matches from the phone?")
            .setPositiveButton("Clear") { _, _ -> store.clearMatches(); refresh() }
            .setNegativeButton("Keep", null).show()
    }

    // ---- small UI helpers ----
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; setOnClickListener { onClick() } }
    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 20, 0, 4) }
    private fun section(t: String) = TextView(this).apply { text = t; textSize = 20f; setPadding(0, 40, 0, 8) }
    private fun spinner(items: List<String>, selected: Int, onPick: (Int) -> Unit) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected)
        onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = onPick(pos)
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
