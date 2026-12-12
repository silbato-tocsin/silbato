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
 *   1. imported watchlists, as named lists with a few kept versions each
 *   2. confirmed matches waiting to be sent or exported, auto-deleted after the retention window
 *
 * Non-matching plates are never written. There is no code path that receives them.
 *
 * Layout under files/silbato/lists/<id>/ :
 *   meta.json        name, active flag, current version, version history
 *   v<N>.src         the spreadsheet exactly as imported
 *   v<N>.map         the confirmed column mapping for that file
 */
class Store(private val context: Context) {

    private val dir = File(context.filesDir, "silbato").apply { mkdirs() }
    private val listsDir = File(dir, "lists").apply { mkdirs() }
    private val matchesFile = File(dir, "pending_matches.json")

    init { migrateSingleList() }

    // ---------- lists ----------

    data class Version(val n: Int, val at: Long, val count: Int)
    data class ListInfo(val id: String, val name: String, val active: Boolean, val current: Int, val versions: List<Version>) {
        val currentCount: Int get() = versions.firstOrNull { it.n == current }?.count ?: 0
    }
    data class ImportResult(val info: ListInfo, val newVersionOfExisting: Boolean, val total: Int,
                            val added: Int, val removed: Int, val skipped: Int)

    /** How many older versions are kept besides the current one. */
    private val keepOlder = 3

    fun lists(): List<ListInfo> =
        (listsDir.listFiles() ?: emptyArray()).filter { it.isDirectory }
            .mapNotNull { readInfo(it) }.sortedBy { it.name.lowercase() }

    fun importList(rawName: String, sourceBytes: ByteArray, mapping: ColumnMapping, table: Table): ImportResult {
        val name = rawName.trim().ifEmpty { "Untitled list" }
        val fresh = Watchlist.from(table, mapping, name)
        val existing = lists().firstOrNull { it.name.equals(name, ignoreCase = true) }

        if (existing == null) {
            val id = "l" + System.currentTimeMillis()
            val d = File(listsDir, id).apply { mkdirs() }
            File(d, "v1.src").writeBytes(sourceBytes)
            File(d, "v1.map").writeText(mappingToJson(mapping))
            val info = ListInfo(id, name, true, 1, listOf(Version(1, System.currentTimeMillis(), fresh.size())))
            writeInfo(d, info)
            return ImportResult(info, false, fresh.size(), fresh.size(), 0, fresh.skipped)
        }

        val d = File(listsDir, existing.id)
        val previous = loadVersion(existing, existing.current)
        val n = (existing.versions.maxOfOrNull { it.n } ?: 0) + 1
        File(d, "v$n.src").writeBytes(sourceBytes)
        File(d, "v$n.map").writeText(mappingToJson(mapping))
        var versions = existing.versions + Version(n, System.currentTimeMillis(), fresh.size())
        // keep the newest (keepOlder + 1) versions; the new one is always among them
        val keep = versions.sortedByDescending { it.n }.take(keepOlder + 1).map { it.n }.toSet()
        for (v in versions.filter { it.n !in keep }) { secureDelete(File(d, "v${v.n}.src")); secureDelete(File(d, "v${v.n}.map")) }
        versions = versions.filter { it.n in keep }
        val info = existing.copy(current = n, versions = versions)
        writeInfo(d, info)
        val diff = if (previous != null) Watchlist.diff(previous, fresh) else intArrayOf(fresh.size(), 0)
        return ImportResult(info, true, fresh.size(), diff[0], diff[1], fresh.skipped)
    }

    fun setActive(id: String, active: Boolean) {
        val d = File(listsDir, id); val info = readInfo(d) ?: return
        writeInfo(d, info.copy(active = active))
    }

    fun rollback(id: String, version: Int) {
        val d = File(listsDir, id); val info = readInfo(d) ?: return
        if (info.versions.any { it.n == version }) writeInfo(d, info.copy(current = version))
    }

    fun deleteList(id: String) {
        val d = File(listsDir, id)
        d.listFiles()?.forEach { secureDelete(it) }
        d.delete()
    }

    /** All active lists merged into one for matching, or null when nothing is active. */
    fun loadWatchlist(): Watchlist? {
        val loaded = lists().filter { it.active }.mapNotNull { runCatching { loadVersion(it, it.current) }.getOrNull() }
        return if (loaded.isEmpty()) null else Watchlist.combine(loaded)
    }

    private fun loadVersion(info: ListInfo, n: Int): Watchlist? {
        val d = File(listsDir, info.id)
        val src = File(d, "v$n.src"); val map = File(d, "v$n.map")
        if (!src.exists() || !map.exists()) return null
        val table = SpreadsheetReader.read(src.readBytes(), src.name)
        return Watchlist.from(table, mappingFromJson(map.readText()), info.name)
    }

    private fun readInfo(d: File): ListInfo? {
        val f = File(d, "meta.json")
        if (!f.exists()) return null
        return runCatching {
            val j = JSONObject(f.readText())
            val vs = j.getJSONArray("versions")
            ListInfo(d.name, j.getString("name"), j.getBoolean("active"), j.getInt("current"),
                (0 until vs.length()).map { i -> vs.getJSONObject(i).let { Version(it.getInt("n"), it.getLong("at"), it.getInt("count")) } })
        }.getOrNull()
    }

    private fun writeInfo(d: File, info: ListInfo) {
        File(d, "meta.json").writeText(JSONObject().apply {
            put("name", info.name); put("active", info.active); put("current", info.current)
            put("versions", JSONArray().also { arr ->
                info.versions.forEach { arr.put(JSONObject().put("n", it.n).put("at", it.at).put("count", it.count)) }
            })
        }.toString())
    }

    private fun mappingToJson(m: ColumnMapping) = JSONObject().apply {
        put("plate", m.plate); put("make", m.make); put("model", m.model); put("color", m.color)
        put("state", m.state); put("notes", m.notes); put("confirmed", m.confirmed); put("header", m.hasHeader)
    }.toString()

    private fun mappingFromJson(text: String): ColumnMapping {
        val j = JSONObject(text)
        return ColumnMapping(j.getInt("plate"), j.getInt("make"), j.getInt("model"), j.getInt("color"),
            j.getInt("state"), j.getInt("notes"), j.getInt("confirmed"), j.getBoolean("header"), 1.0)
    }

    /** Older builds stored one list in two files. Move it in as a list named "Imported list". */
    private fun migrateSingleList() {
        val oldSrc = File(dir, "watchlist.src"); val oldMap = File(dir, "mapping.json")
        if (!oldSrc.exists() || !oldMap.exists() || lists().isNotEmpty()) return
        val id = "l" + System.currentTimeMillis()
        val d = File(listsDir, id).apply { mkdirs() }
        File(d, "v1.src").writeBytes(oldSrc.readBytes()); File(d, "v1.map").writeText(oldMap.readText())
        val count = runCatching { loadVersion(ListInfo(id, "Imported list", true, 1, emptyList()), 1)?.size() ?: 0 }.getOrDefault(0)
        writeInfo(d, ListInfo(id, "Imported list", true, 1, listOf(Version(1, System.currentTimeMillis(), count))))
        secureDelete(oldSrc); secureDelete(oldMap)
    }

    // ---------- confirmed matches ----------

    data class PendingMatch(
        val timeMillis: Long, val plate: String, val report: String,
        val list: String = "", val listedPlate: String = "", val matchType: String = "",
        val area: String = "", val vehicle: String = "",
        val listing: String = "", val observed: Boolean = false
    ) {
        /** Identifies one match for later edits. */
        val key: String get() = "$timeMillis|$plate"
    }

    fun addMatch(m: PendingMatch) {
        val arr = readMatches()
        arr.put(JSONObject().put("t", m.timeMillis).put("plate", m.plate).put("report", m.report)
            .put("list", m.list).put("lp", m.listedPlate).put("mt", m.matchType)
            .put("area", m.area).put("veh", m.vehicle).put("ls", m.listing).put("obs", m.observed))
        matchesFile.writeText(arr.toString())
    }

    fun pendingMatches(retentionHours: Int): List<PendingMatch> {
        purgeOld(retentionHours)
        val arr = readMatches()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            PendingMatch(o.getLong("t"), o.getString("plate"), o.getString("report"),
                o.optString("list"), o.optString("lp"), o.optString("mt"), o.optString("area"), o.optString("veh"),
                o.optString("ls"), o.optBoolean("obs", false))
        }
    }

    /** Records which pending matches the verifier noted agents with; every other pending match is set to not noted. */
    fun setObserved(observedKeys: Set<String>) {
        val arr = readMatches()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            o.put("obs", "${o.getLong("t")}|${o.getString("plate")}" in observedKeys)
        }
        matchesFile.writeText(arr.toString())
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

    /** One-tap wipe: every list, every version, and all pending matches. */
    fun wipeAll() {
        lists().forEach { deleteList(it.id) }
        secureDelete(matchesFile)
    }

    /** Overwrite before deleting. Flash storage limits how much this guarantees; device encryption does the rest. */
    private fun secureDelete(f: File) {
        if (!f.exists()) return
        runCatching { f.writeBytes(ByteArray(f.length().toInt())) }
        f.delete()
    }
}
