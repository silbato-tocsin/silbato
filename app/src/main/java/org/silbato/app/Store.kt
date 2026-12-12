package org.silbato.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.silbato.core.ColumnMapping
import org.silbato.core.SpreadsheetReader
import org.silbato.core.Table
import org.silbato.core.Watchlist
import java.io.File

/**
 * App-private storage. Only two things are ever written:
 *   1. the imported watchlist (the network's own file plus the confirmed column mapping)
 *   2. confirmed matches waiting to go to a verifier, auto-deleted after the retention window
 *
 * Non-matching plates are never written. There is no code path that receives them.
 */
class Store(private val context: Context) {

    private val dir = File(context.filesDir, "silbato").apply { mkdirs() }
    private val listFile = File(dir, "watchlist.src")
    private val mappingFile = File(dir, "mapping.json")
    private val matchesFile = File(dir, "pending_matches.json")

    // ---------- watchlist ----------

    fun saveWatchlist(sourceBytes: ByteArray, mapping: ColumnMapping) {
        listFile.writeBytes(sourceBytes)
        mappingFile.writeText(JSONObject().apply {
            put("plate", mapping.plate); put("make", mapping.make); put("model", mapping.model)
            put("color", mapping.color); put("state", mapping.state); put("notes", mapping.notes)
            put("confirmed", mapping.confirmed); put("header", mapping.hasHeader)
        }.toString())
    }

    fun loadWatchlist(): Watchlist? {
        if (!listFile.exists() || !mappingFile.exists()) return null
        val table: Table = SpreadsheetReader.read(listFile.readBytes(), listFile.name)
        val j = JSONObject(mappingFile.readText())
        val m = ColumnMapping(
            j.getInt("plate"), j.getInt("make"), j.getInt("model"), j.getInt("color"),
            j.getInt("state"), j.getInt("notes"), j.getInt("confirmed"), j.getBoolean("header"), 1.0
        )
        return Watchlist.from(table, m)
    }

    // ---------- confirmed matches ----------

    data class PendingMatch(val timeMillis: Long, val plate: String, val report: String)

    fun addMatch(m: PendingMatch) {
        val arr = readMatches()
        arr.put(JSONObject().put("t", m.timeMillis).put("plate", m.plate).put("report", m.report))
        matchesFile.writeText(arr.toString())
    }

    fun pendingMatches(retentionHours: Int): List<PendingMatch> {
        purgeOld(retentionHours)
        val arr = readMatches()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            PendingMatch(o.getLong("t"), o.getString("plate"), o.getString("report"))
        }
    }

    fun clearMatches() { secureDelete(matchesFile) }

    private fun purgeOld(retentionHours: Int) {
        val cutoff = System.currentTimeMillis() - retentionHours * 3_600_000L
        val arr = readMatches()
        val kept = JSONArray()
        for (i in 0 until arr.length()) if (arr.getJSONObject(i).getLong("t") >= cutoff) kept.put(arr.getJSONObject(i))
        if (kept.length() != arr.length()) matchesFile.writeText(kept.toString())
    }

    private fun readMatches(): JSONArray =
        if (matchesFile.exists()) runCatching { JSONArray(matchesFile.readText()) }.getOrDefault(JSONArray()) else JSONArray()

    // ---------- wipe ----------

    /** One-tap wipe: watchlist, mapping, and all pending matches. */
    fun wipeAll() {
        secureDelete(listFile); secureDelete(mappingFile); secureDelete(matchesFile)
    }

    /** Overwrite before deleting. Flash storage limits how much this guarantees; device encryption does the rest. */
    private fun secureDelete(f: File) {
        if (!f.exists()) return
        runCatching { f.writeBytes(ByteArray(f.length().toInt())) }
        f.delete()
    }
}
