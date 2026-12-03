package io.github.iamhassanrazach.babyaware

import android.content.Context

/**
 * Kotlin's door into the C++ audio code (app/src/main/cpp).
 *
 * The `external` functions are implemented in native-lib.cpp. All of them are
 * safe to call at any time, even when monitoring is not running.
 */
object AudioEngine {

    const val CHIME_ARMED = 0
    const val CHIME_ALERT = 1
    const val CHIME_SESSION_END = 2
    const val CHIME_LINK_LOST = 3

    const val EAR_BOTH = 0
    const val EAR_LEFT = 1
    const val EAR_RIGHT = 2

    init {
        System.loadLibrary("babyaware")
    }

    /**
     * Opens the microphone and the output.
     * `micDeviceId` / `outDeviceId`: 0 means "let Android choose".
     * `voiceCommunication`: true when the microphone is a Bluetooth headset (call-mode audio path).
     */
    external fun nativeStart(micDeviceId: Int, outDeviceId: Int, voiceCommunication: Boolean): Boolean
    external fun nativeStop()

    /** True when Android closed our audio streams (earbuds connected or disconnected). */
    external fun nativeNeedsRestart(): Boolean

    external fun nativeSetSensitivity(sensitivity01: Float)
    external fun nativeSetGain(gain: Float)
    external fun nativeSetEarMode(mode: Int)

    /** Armed = the detector is allowed to raise alerts. */
    external fun nativeSetArmed(armed: Boolean)
    external fun nativeSetManualListen(on: Boolean)
    external fun nativeSetOutputMuted(muted: Boolean)
    external fun nativePlayChime(kind: Int)

    external fun nativeIsAlertActive(): Boolean
    external fun nativeLevelDb(): Float
    external fun nativeFloorDb(): Float

    /** Pushes the saved settings into the audio code. */
    fun applySettings(context: Context) {
        nativeSetSensitivity(Prefs.sensitivity(context) / 100f)
        val v = Prefs.volume(context) / 100f
        nativeSetGain(1f + 9f * v * v)   // slider 0..100 -> amplification 1x..10x
        // In "earbuds in the nursery" mode the sound comes out of the phone, so ears don't apply.
        nativeSetEarMode(if (Prefs.earbudsInNursery(context)) EAR_BOTH else Prefs.earMode(context))
    }
}
