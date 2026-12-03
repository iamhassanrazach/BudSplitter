package io.github.iamhassanrazach.babyaware

/**
 * What the monitor is doing right now. MonitorService writes it, MainActivity
 * reads it to draw the screen. Only ever touched from the main thread.
 */
object MonitorState {

    enum class Phase {
        IDLE,       // not monitoring
        ARMING,     // countdown so the parent can leave the room
        LISTENING,  // monitoring, room is quiet
        ALERT       // sound detected, nursery is playing in the earbuds
    }

    var phase: Phase = Phase.IDLE
    /** Which mode this session runs in (fixed from Start to Stop). See Prefs.earbudsInNursery. */
    var earbudsInNursery: Boolean = false

    /**
     * Phone-in-nursery mode: the earbuds you wear are connected.
     * Earbuds-in-nursery mode: the earbuds lying next to the baby are connected.
     */
    var earbudsConnected: Boolean = true
    var inCall: Boolean = false
    var manualListen: Boolean = false
    var levelDb: Float = -100f

    /** SystemClock.elapsedRealtime() at which the countdown ends. */
    var armAtElapsed: Long = 0L

    /** SystemClock.elapsedRealtime() at which a free session stops, or 0 for no limit. */
    var sessionEndsAtElapsed: Long = 0L

    /** The screen registers here to be told when something changed. */
    var listener: (() -> Unit)? = null

    val isRunning: Boolean get() = phase != Phase.IDLE

    fun notifyChanged() {
        listener?.invoke()
    }

    fun reset() {
        phase = Phase.IDLE
        inCall = false
        manualListen = false
        levelDb = -100f
        armAtElapsed = 0L
        sessionEndsAtElapsed = 0L
    }
}
