package com.pmwatch.iosbridge.notification

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Drives repeating call vibration on the watch while an iOS incoming call is ringing,
 * automatically stopping on answer, decline, iOS cancellation, or after [MAX_RING_MS].
 */
object CallRingerController {
    private const val MAX_RING_MS = 45_000L
    private val RING_PATTERN = longArrayOf(0L, 550L, 450L)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCallUid: Int? = null
    private var activeVibrator: Vibrator? = null
    private val stopTimeoutRunnable = Runnable { stopRinging() }

    @Synchronized
    fun startRinging(context: Context, uid: Int) {
        stopLocked()

        val vibrator = resolveVibrator(context.applicationContext) ?: return
        if (!vibrator.hasVibrator()) return

        activeCallUid = uid
        activeVibrator = vibrator
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val effect = VibrationEffect.createWaveform(RING_PATTERN, 0)
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, attrs)
        }
        mainHandler.postDelayed(stopTimeoutRunnable, MAX_RING_MS)
    }

    @Synchronized
    fun stopRinging(uid: Int? = null) {
        if (uid != null && activeCallUid != null && activeCallUid != uid) return
        stopLocked()
    }

    private fun stopLocked() {
        mainHandler.removeCallbacks(stopTimeoutRunnable)
        runCatching { activeVibrator?.cancel() }
        activeVibrator = null
        activeCallUid = null
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
    }
}
