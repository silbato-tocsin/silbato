package org.silbato.app

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Sound + vibration for the driver, and the hand-off of a match report to the verifier. */
class Alerts(private val context: Context) {

    private val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)

    /** Distinct three-pulse pattern so it is recognisable without looking. */
    fun driverAlert() {
        tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
        val v = if (Build.VERSION.SDK_INT >= 31)
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 120, 200, 120, 200), -1))
    }

    /**
     * Opens Signal (or the share sheet) with the report filled in. Android does not let an app send a
     * Signal message silently, so this needs one tap: done when parked, or by a passenger.
     */
    fun shareToVerifier(text: String, packageName: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (packageName.isNotBlank()) {
            send.setPackage(packageName)
            if (send.resolveActivity(context.packageManager) != null) { context.startActivity(send); return }
            send.setPackage(null)
        }
        context.startActivity(Intent.createChooser(send, "Send to verifier").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun release() = tone.release()
}
