package org.silbato.app

import android.content.Context
import org.silbato.core.LocationPolicy

/** Where an alert goes. */
enum class AlertDestination { DRIVER, VERIFIER, BOTH }

/**
 * The adjustable settings each network can change.
 *
 * Not here on purpose: any switch to keep non-matching plates. That rule is fixed in code
 * (see SightingTracker and ScanActivity.onPlateRead) and cannot be turned off.
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("silbato_settings", Context.MODE_PRIVATE)

    var locationPolicy: LocationPolicy
        get() = LocationPolicy.valueOf(prefs.getString("location", LocationPolicy.AREA.name)!!)
        set(v) = prefs.edit().putString("location", v.name).apply()

    var destination: AlertDestination
        get() = AlertDestination.valueOf(prefs.getString("destination", AlertDestination.BOTH.name)!!)
        set(v) = prefs.edit().putString("destination", v.name).apply()

    /** Fuzzy "one character off" matching. On by default; networks with large lists may want it off. */
    var nearMatching: Boolean
        get() = prefs.getBoolean("near", true)
        set(v) = prefs.edit().putBoolean("near", v).apply()

    /** Contrast boost for dim, shaded or hazy scenes. On by default. */
    var boost: Boolean
        get() = prefs.getBoolean("boost", true)
        set(v) = prefs.edit().putBoolean("boost", v).apply()

    /** Show a simplified black-and-white copy of the analyzed frame instead of the live camera image. */
    var simpleView: Boolean
        get() = prefs.getBoolean("simple_view", false)
        set(v) = prefs.edit().putBoolean("simple_view", v).apply()

    /** Confirmed matches are deleted after this many hours. */
    var retentionHours: Int
        get() = prefs.getInt("retention_hours", 24)
        set(v) = prefs.edit().putInt("retention_hours", v).apply()

    /** Package to hand verifier messages to. Defaults to Signal; blank means the system share sheet. */
    var verifierPackage: String
        get() = prefs.getString("verifier_pkg", "org.thoughtcrime.securesms")!!
        set(v) = prefs.edit().putString("verifier_pkg", v).apply()
}
