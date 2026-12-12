package org.silbato.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
import org.silbato.core.MatchLog
import org.silbato.core.SpreadsheetReader
import org.silbato.core.Table
import org.silbato.core.Watchlist
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home screen: load a spreadsheet, confirm which column holds plates, adjust settings,
 * start scanning, send pending matches to a verifier, or wipe everything.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var store: Store
    private lateinit var status: TextView
    private lateinit var pendingBtn: Button
    private lateinit var startBtn: Button
    private lateinit var exportBtn: Button
    private lateinit var listsBox: LinearLayout

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@registerForActivityResult
        val table = runCatching { SpreadsheetReader.read(bytes, uri.lastPathSegment ?: "") }.getOrElse {
            toast("Couldn't read that file: ${it.message}"); return@registerForActivityResult
        }
        confirmMapping(bytes, table, ColumnDetector.detect(table), displayName(uri))
    }

    /** File name without its extension, used as the suggested list name. */
    private fun displayName(uri: android.net.Uri): String {
        val raw = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "List"
        return raw.substringBeforeLast('.').ifBlank { "List" }
    }

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        scanPhotos(uris)
    }

    /**
     * Checks a batch of photos against the turned-on lists. Same fixed rule as live scanning: a plate that
     * is not on the list is read, counted, and forgotten. Photos are never copied or kept; matches go to the
     * pending queue as text (no location, since photos carry none here) for a human to verify.
     */
    private fun scanPhotos(uris: List<android.net.Uri>) {
        val list = store.loadWatchlist()
        val dialog = AlertDialog.Builder(this).setTitle("Checking photos")
            .setMessage("Loading plate models...").setCancelable(false).create()
        dialog.show()
        Thread {
            var photos = 0; var unreadable = 0; var platesRead = 0
            val matched = LinkedHashMap<String, Store.PendingMatch>()
            val summary: String = try {
                val reader = OnnxPlateReader(this).also { it.boost = settings.boost }
                val matcher = list?.let { org.silbato.core.PlateMatcher(it, settings.nearMatching) }
                reader.use { r ->
                    for ((i, uri) in uris.withIndex()) {
                        runOnUiThread { dialog.setMessage("Photo ${i + 1} of ${uris.size}") }
                        val bmp = decodePhoto(uri)
                        if (bmp == null) { unreadable++; continue }
                        photos++
                        try {
                            for (box in r.detectBoxes(bmp)) {
                                val read = r.readBox(bmp, box)
                                if (read.text.isEmpty() || read.confidence < 0.7f) continue
                                platesRead++
                                // Non-matching reads end here. Nothing about them is kept.
                                val m = matcher?.match(read.text) ?: continue
                                if (m.entry.plate in matched) continue
                                val now = System.currentTimeMillis()
                                val report = "Source: uploaded photo\n" + org.silbato.core.MatchReport.text(m, now, LocationPolicy.NONE, null, null)
                                matched[m.entry.plate] = Store.PendingMatch(now, m.entry.plate, report, m.entry.listName,
                                    m.entry.rawPlate, m.strength.name, "", m.entry.describe(), m.entry.confirmed ?: "")
                            }
                        } finally { bmp.recycle() }
                    }
                }
                matched.values.forEach { store.addMatch(it) }
                val where = if (list == null) "\nNo list is turned on, so nothing could be matched." else
                    "\n${matched.size} on the list. ${if (matched.isEmpty()) "" else "Waiting to export or send to your verifier."}"
                "$photos photo(s) checked${if (unreadable > 0) " ($unreadable could not be opened)" else ""}.\n$platesRead plate(s) read.$where"
            } catch (t: Throwable) {
                "Stopped: ${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread {
                dialog.dismiss()
                AlertDialog.Builder(this).setTitle("Photo check done").setMessage(summary)
                    .setPositiveButton("OK", null).show()
                refresh()
            }
        }.start()
    }

    /** Opens a photo upright and no larger than about 3200 px on its long side. */
    private fun decodePhoto(uri: android.net.Uri): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3200) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return@runCatching null
        val rotation = contentResolver.openInputStream(uri)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        if (rotation == 0f) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation) }, true).also { raw.recycle() }
    }.getOrNull()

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

        col.addView(button("Add a list (CSV or Excel)") {
            pickFile.launch(arrayOf("text/*", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream"))
        })
        startBtn = button("Start scanning") {
            val perms = mutableListOf(Manifest.permission.CAMERA)
            if (settings.locationPolicy != LocationPolicy.NONE) perms += Manifest.permission.ACCESS_FINE_LOCATION
            permissions.launch(perms.toTypedArray())
        }
        col.addView(startBtn)
        col.addView(button("Check photos against the list") {
            pickPhotos.launch(arrayOf("image/*"))
        })
        pendingBtn = button("") { sendPending() }
        col.addView(pendingBtn)
        exportBtn = button("") { exportPending() }
        col.addView(exportBtn)

        col.addView(section("Lists"))
        listsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listsBox)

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
            AlertDialog.Builder(this).setMessage("Delete every list, every saved version, and all pending matches?")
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
        val lists = store.lists()
        val active = lists.filter { it.active }
        val merged = runCatching { store.loadWatchlist() }.getOrNull()
        status.text = when {
            lists.isEmpty() -> "No list loaded. You can run a test scan, which counts plates but can't match anything. To scan for real, add a spreadsheet."
            merged == null -> "${lists.size} list(s), none turned on. Test scan only until you turn one on."
            else -> "${merged.size()} plates active from ${active.size} of ${lists.size} list(s)."
        }
        startBtn.text = if (merged == null) "Test scan (no list loaded)" else "Start scanning"
        val pending = store.pendingMatches(settings.retentionHours)
        pendingBtn.text = "Send ${pending.size} pending match(es) to verifier"
        pendingBtn.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
        exportBtn.text = "Export ${pending.size} match(es) as CSV"
        exportBtn.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE

        listsBox.removeAllViews()
        if (lists.isEmpty()) listsBox.addView(TextView(this).apply { text = "None yet." })
        val date = SimpleDateFormat("MMM d", Locale.getDefault())
        for (info in lists) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(CheckBox(this).apply {
                text = "${info.name}\nv${info.current} · ${info.currentCount} plates · " +
                        date.format(Date(info.versions.first { it.n == info.current }.at))
                isChecked = info.active
                setOnCheckedChangeListener { _, c -> store.setActive(info.id, c); refresh() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply { text = "Manage"; setOnClickListener { manage(info) } })
            listsBox.addView(row)
        }
    }

    /** Roll back to an older version, or delete the list. */
    private fun manage(info: Store.ListInfo) {
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        val older = info.versions.filter { it.n != info.current }.sortedByDescending { it.n }
        val labels = older.map { "Go back to v${it.n} (${fmt.format(Date(it.at))}, ${it.count} plates)" } + "Delete this list"
        AlertDialog.Builder(this).setTitle("${info.name}  ·  now v${info.current}")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < older.size) {
                    store.rollback(info.id, older[which].n); toast("${info.name} is now v${older[which].n}"); refresh()
                } else {
                    AlertDialog.Builder(this).setMessage("Delete \"${info.name}\" and all its saved versions?")
                        .setPositiveButton("Delete") { _, _ -> store.deleteList(info.id); refresh() }
                        .setNegativeButton("Cancel", null).show()
                }
            }
            .setNegativeButton("Close", null).show()
    }

    /** Shows the detector's guess and lets the user change the plate column before saving. */
    private fun confirmMapping(bytes: ByteArray, table: Table, guess: ColumnMapping, defaultName: String) {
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
        box.addView(label("List name (reuse a name to add a new version of that list)"))
        val nameEdit = EditText(this).apply { setText(defaultName); inputType = InputType.TYPE_CLASS_TEXT; setSingleLine() }
        box.addView(nameEdit)

        AlertDialog.Builder(this).setTitle("Confirm plate column").setView(box)
            .setPositiveButton("Import") { _, _ ->
                val mapping = guess.withPlate(plateSpin.selectedItemPosition).withHeader(headerBox.isChecked)
                val r = store.importList(nameEdit.text.toString(), bytes, mapping, table)
                val skipped = if (r.skipped > 0) ", skipped ${r.skipped} blank or unreadable rows" else ""
                toast(if (r.newVersionOfExisting)
                    "\"${r.info.name}\" is now v${r.info.current}: ${r.added} added, ${r.removed} removed, ${r.total} plates$skipped"
                else "Added \"${r.info.name}\": ${r.total} plates$skipped")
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

    /** CSV of confirmed matches only (never non-matching plates). Offers to clear them from the phone afterwards. */
    /**
     * Review step before export. A list can hold suspected vehicles as well as confirmed ones, so each match
     * shows what the list says about it, and the verifier ticks the ones where agents were actually observed.
     * Ticks are saved on the phone, and go into the CSV as "agents_observed".
     */
    private fun exportPending() {
        val pending = store.pendingMatches(settings.retentionHours)
        if (pending.isEmpty()) return
        val clock = SimpleDateFormat("MMM d HH:mm", Locale.getDefault())
        val items = pending.map {
            val status = it.listing.ifBlank { "status not on list" }
            "${clock.format(Date(it.timeMillis))} · ${it.listedPlate} · $status" +
                (if (it.vehicle.isNotBlank()) "\n${it.vehicle}" else "")
        }.toTypedArray()
        val checked = BooleanArray(pending.size) { pending[it].observed }
        AlertDialog.Builder(this)
            .setTitle("Tick the ones where agents were observed")
            .setMultiChoiceItems(items, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("Export") { _, _ ->
                store.setObserved(pending.indices.filter { checked[it] }.map { pending[it].key }.toSet())
                doExport()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun doExport() {
        val pending = store.pendingMatches(settings.retentionHours)
        if (pending.isEmpty()) return
        val csv = MatchLog.csv(pending.map {
            MatchLog.Row(it.timeMillis, it.list, it.listedPlate, it.matchType, it.area, it.vehicle, it.listing, it.observed)
        })
        Alerts(this).shareToVerifier(csv, settings.verifierPackage)
        AlertDialog.Builder(this).setMessage("Exported ${pending.size} match(es). Clear them from the phone now?")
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
