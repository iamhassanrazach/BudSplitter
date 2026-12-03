package io.github.iamhassanrazach.babyaware

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

/**
 * Keeps monitoring while the screen is off.
 *
 * Android only lets an app use the microphone in the background if it runs a
 * "foreground service" and shows a permanent notification. This is that
 * service. It owns the audio engine and decides, four times a second, what
 * should be happening: countdown, listening, alert, earbuds lost, session over.
 *
 * It runs in one of two modes (chosen on the main screen, fixed until Stop):
 *  - Phone in the nursery: the phone's microphone listens, you hear the room
 *    in the earbuds you are wearing.
 *  - Earbuds in the nursery: the earbuds' microphone listens, the phone stays
 *    with you, alerts pop up on the phone and the room plays on its speaker.
 */
class MonitorService : Service() {

    companion object {
        const val ACTION_START = "io.github.iamhassanrazach.babyaware.START"
        const val ACTION_STOP = "io.github.iamhassanrazach.babyaware.STOP"
        const val ACTION_TOGGLE_LISTEN = "io.github.iamhassanrazach.babyaware.TOGGLE_LISTEN"

        private const val TAG = "BabyAware"
        private const val CHANNEL_ID = "monitoring"
        private const val ALERT_CHANNEL_ID = "alerts"
        private const val NOTIFICATION_ID = 1
        private const val SESSION_ENDED_NOTIFICATION_ID = 2
        private const val ALERT_NOTIFICATION_ID = 3

        private const val TICK_MS = 250L
        private const val ARM_DELAY_MS = 10_000L                 // time to leave the room
        private const val FREE_SESSION_MS = 30L * 60L * 1000L    // free version: 30 minutes
        private const val ALERT_HOLD_SECONDS = 10L               // must match kHoldMs in monitor_core.h
        private const val WAKE_LOCK_MS = 14L * 60L * 60L * 1000L
        private const val LINK_LOST_REPEAT_MS = 60_000L          // repeat the "lost earbuds" beeps every minute

        /** True when earbuds or headphones (Bluetooth or wired) are connected for listening. */
        fun hasPrivateOutput(context: Context): Boolean {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                when (device.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> true
                    else -> false
                }
            }
        }

        private fun isBluetoothHeadset(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

        /** True when Bluetooth earbuds with a microphone (hands-free) are connected. */
        fun hasBluetoothHeadsetMic(context: Context): Boolean {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return audioManager.getDevices(AudioManager.GET_DEVICES_ALL).any { isBluetoothHeadset(it.type) }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private var running = false
    private var engineUp = false
    private var lastEngineStartAt = 0L
    private var ending = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null

    private var alertStartedElapsed = 0L
    private var alertStartedWallClock = 0L
    private var lastNotificationKey = ""

    // Earbuds-in-nursery mode only.
    private var nurseryLinkUp = false
    private var wasInCall = false
    private var linkLostBeepAt = 0L
    private var savedAudioMode = AudioManager.MODE_NORMAL

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            onTick()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
    }

    // ------------------------------------------------------------------
    // Service lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(
            // IMPORTANCE_LOW = silent. In phone-in-nursery mode this phone sits next to a sleeping baby.
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        notificationManager.createNotificationChannel(
            // Pop-up alerts for earbuds-in-nursery mode, when the phone is with you.
            // No sound of its own: the app plays its chime and the room itself.
            NotificationChannel(ALERT_CHANNEL_ID, getString(R.string.alert_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 400L, 200L, 400L)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) begin()
            ACTION_STOP -> finish(sessionEnded = false)
            ACTION_TOGGLE_LISTEN -> if (running) {
                MonitorState.manualListen = !MonitorState.manualListen
                AudioEngine.nativeSetManualListen(MonitorState.manualListen)
                MonitorState.notifyChanged()
            }
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (running) cleanUp()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Start / stop
    // ------------------------------------------------------------------

    private fun begin() {
        val now = SystemClock.elapsedRealtime()
        MonitorState.reset()
        MonitorState.earbudsInNursery = Prefs.earbudsInNursery(this)
        MonitorState.phase = MonitorState.Phase.ARMING
        MonitorState.armAtElapsed = now + ARM_DELAY_MS
        MonitorState.sessionEndsAtElapsed = if (Prefs.isPremium(this)) 0L else now + FREE_SESSION_MS
        MonitorState.earbudsConnected = earbudsPresent()

        // Android requires the notification to be up within a few seconds of
        // startForegroundService(), so this comes before anything else.
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: RuntimeException) {
            // For example: microphone permission was revoked a moment ago.
            Log.e(TAG, "Could not start the foreground service", e)
            MonitorState.reset()
            MonitorState.notifyChanged()
            stopSelf()
            return
        }

        running = true
        ending = false
        wasInCall = false
        linkLostBeepAt = 0L
        notificationManager.cancel(SESSION_ENDED_NOTIFICATION_ID)
        notificationManager.cancel(ALERT_NOTIFICATION_ID)

        if (MonitorState.earbudsInNursery) {
            savedAudioMode = audioManager.mode
            openNurseryLink()
        }

        AudioEngine.nativeSetArmed(false)
        AudioEngine.nativeSetManualListen(false)
        engineUp = startEngine()
        if (!engineUp) {
            Toast.makeText(this, R.string.engine_failed, Toast.LENGTH_LONG).show()
            finish(sessionEnded = false)
            return
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "babyaware:monitor").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_MS)
        }
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)

        handler.post(tick)
        MonitorState.notifyChanged()
    }

    private fun finish(sessionEnded: Boolean) {
        if (running) cleanUp()
        if (sessionEnded) {
            notificationManager.notify(
                SESSION_ENDED_NOTIFICATION_ID,
                Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_monitor)
                    .setContentTitle(getString(R.string.session_ended_title))
                    .setContentText(getString(R.string.session_ended_text))
                    .setContentIntent(openAppIntent())
                    .setAutoCancel(true)
                    .build()
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanUp() {
        val earbudsMode = MonitorState.earbudsInNursery
        running = false
        handler.removeCallbacksAndMessages(null)
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: RuntimeException) {
        }
        setFocusHeld(false)
        AudioEngine.nativeSetArmed(false)
        AudioEngine.nativeSetManualListen(false)
        AudioEngine.nativeStop()
        engineUp = false
        if (earbudsMode) closeNurseryLink()
        notificationManager.cancel(ALERT_NOTIFICATION_ID)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        MonitorState.reset()
        MonitorState.notifyChanged()
    }

    /** The earbuds this session depends on are connected (worn by you, or lying in the nursery). */
    private fun earbudsPresent(): Boolean =
        if (MonitorState.earbudsInNursery) hasBluetoothHeadsetMic(this) else hasPrivateOutput(this)

    private fun startEngine(): Boolean {
        lastEngineStartAt = SystemClock.elapsedRealtime()
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)

        if (!MonitorState.earbudsInNursery) {
            // Phone in the nursery: always the phone's own microphone, never the headset's.
            val phoneMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            var ok = AudioEngine.nativeStart(phoneMic?.id ?: 0, 0, false)
            if (!ok && phoneMic != null) {
                ok = AudioEngine.nativeStart(0, 0, false)
            }
            AudioEngine.applySettings(this)
            AudioEngine.nativeSetOutputMuted(!MonitorState.earbudsConnected)
            return ok
        }

        // Earbuds in the nursery: microphone = the Bluetooth earbuds,
        // output = wired headphones if you plugged some in, otherwise the phone's speaker.
        val headsetMic = inputs.firstOrNull { isBluetoothHeadset(it.type) }
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val parentOutput = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        } ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

        var ok = AudioEngine.nativeStart(headsetMic?.id ?: 0, parentOutput?.id ?: 0, true)
        if (!ok) {
            ok = AudioEngine.nativeStart(0, parentOutput?.id ?: 0, true)
        }
        AudioEngine.applySettings(this)
        AudioEngine.nativeSetOutputMuted(false)
        return ok
    }

    // ------------------------------------------------------------------
    // Earbuds-in-nursery mode: open the earbuds' microphone
    // ------------------------------------------------------------------

    /**
     * Android only lets apps use a Bluetooth earbud's microphone through the
     * "hands-free" (phone call) link, so we switch the audio system into call
     * mode and pick the earbuds as the call device.
     */
    private fun openNurseryLink() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audioManager.availableCommunicationDevices.firstOrNull { isBluetoothHeadset(it.type) }
            nurseryLinkUp = device != null && audioManager.setCommunicationDevice(device)
        } else {
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true
            nurseryLinkUp = true
        }
        Log.i(TAG, "Nursery link opened: $nurseryLinkUp")
    }

    private fun closeNurseryLink() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        }
        if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
            audioManager.mode = savedAudioMode
        }
        nurseryLinkUp = false
    }

    // ------------------------------------------------------------------
    // The 4-times-a-second heartbeat
    // ------------------------------------------------------------------

    private fun onTick() {
        val now = SystemClock.elapsedRealtime()
        val state = MonitorState

        // Phone calls.
        val mode = audioManager.mode
        state.inCall = if (state.earbudsInNursery) {
            // We put the phone in MODE_IN_COMMUNICATION ourselves, so only a real call counts.
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
        } else {
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        }
        if (state.earbudsInNursery && wasInCall && !state.inCall && state.earbudsConnected) {
            // The call took over the earbuds' microphone; take it back.
            openNurseryLink()
            engineUp = false
        }
        wasInCall = state.inCall

        // Android closes audio streams whenever earbuds connect or disconnect.
        if ((!engineUp || AudioEngine.nativeNeedsRestart()) && now - lastEngineStartAt > 1000L && !state.inCall) {
            engineUp = startEngine()
        }

        state.levelDb = AudioEngine.nativeLevelDb()

        if (state.phase == MonitorState.Phase.ARMING && now >= state.armAtElapsed && !ending) {
            AudioEngine.nativeSetArmed(true)
            AudioEngine.nativePlayChime(AudioEngine.CHIME_ARMED)
            state.phase = MonitorState.Phase.LISTENING
        }

        val alert = state.phase != MonitorState.Phase.ARMING && AudioEngine.nativeIsAlertActive()
        if (alert && state.phase == MonitorState.Phase.LISTENING) {
            state.phase = MonitorState.Phase.ALERT
            alertStartedElapsed = now
            alertStartedWallClock = System.currentTimeMillis()
            if (state.earbudsInNursery) showAlertNotification(linkLost = false)
        } else if (!alert && state.phase == MonitorState.Phase.ALERT) {
            state.phase = MonitorState.Phase.LISTENING
            writeLogLine(now)
            if (state.earbudsInNursery && state.earbudsConnected) notificationManager.cancel(ALERT_NOTIFICATION_ID)
        }

        // Earbuds in the nursery went out of range or ran out of battery: keep warning you.
        if (state.earbudsInNursery && !state.earbudsConnected && !ending && now >= linkLostBeepAt) {
            linkLostBeepAt = now + LINK_LOST_REPEAT_MS
            AudioEngine.nativePlayChime(AudioEngine.CHIME_LINK_LOST)
            showAlertNotification(linkLost = true)
        }

        // Turn other audio down (or pause it) exactly while the nursery is audible.
        val canHear = state.earbudsInNursery || state.earbudsConnected
        setFocusHeld((alert || state.manualListen) && canHear)

        // Free version: stop after 30 minutes, but never in the middle of an alert.
        if (state.sessionEndsAtElapsed != 0L && Prefs.isPremium(this)) {
            state.sessionEndsAtElapsed = 0L
        }
        if (state.sessionEndsAtElapsed != 0L && now >= state.sessionEndsAtElapsed && !alert && !ending) {
            ending = true
            AudioEngine.nativeSetArmed(false)
            AudioEngine.nativePlayChime(AudioEngine.CHIME_SESSION_END)
            handler.postDelayed({ finish(sessionEnded = true) }, 1500L)
        }

        updateNotificationIfNeeded()
        state.notifyChanged()
    }

    private fun onDevicesChanged() {
        if (!running) return
        val state = MonitorState
        val connected = earbudsPresent()
        val wasConnected = state.earbudsConnected
        state.earbudsConnected = connected

        if (state.earbudsInNursery) {
            if (connected && !wasConnected) {
                // The nursery earbuds came back: reopen their microphone.
                linkLostBeepAt = 0L
                notificationManager.cancel(ALERT_NOTIFICATION_ID)
                openNurseryLink()
                engineUp = false
            }
            // The phone's speaker is fine to use: the phone is with you.
            AudioEngine.nativeSetOutputMuted(false)
        } else {
            // Never let the nursery (or a chime) come out of the phone's own speaker.
            AudioEngine.nativeSetOutputMuted(!connected)
        }
        updateNotificationIfNeeded()
        state.notifyChanged()
    }

    private fun writeLogLine(now: Long) {
        // The alert stays on for 10 quiet seconds; leave those out of the duration.
        val seconds = ((now - alertStartedElapsed) / 1000L - ALERT_HOLD_SECONDS).coerceAtLeast(1L).toInt()
        val duration = if (seconds < 60) {
            getString(R.string.duration_seconds, seconds)
        } else {
            getString(R.string.duration_minutes, seconds / 60, seconds % 60)
        }
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(alertStartedWallClock))
        Prefs.addLogLine(this, getString(R.string.log_entry, time, duration))
    }

    // ------------------------------------------------------------------
    // Lowering the music ("audio focus")
    // ------------------------------------------------------------------

    private fun setFocusHeld(held: Boolean) {
        if (held == (focusRequest != null)) return
        if (held) {
            // MAY_DUCK asks other apps to play quietly; plain TRANSIENT asks them to pause.
            val kind = if (Prefs.pauseMusic(this)) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            } else {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            }
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(kind)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener({ }, handler)
                .build()
            audioManager.requestAudioFocus(request)
            focusRequest = request
        } else {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        }
    }

    // ------------------------------------------------------------------
    // Notifications
    // ------------------------------------------------------------------

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun serviceAction(requestCode: Int, action: String, label: Int): Notification.Action {
        val intent = PendingIntent.getService(
            this, requestCode, Intent(this, MonitorService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_monitor), getString(label), intent
        ).build()
    }

    /** Pop-up on the phone you carry (earbuds-in-nursery mode). */
    private fun showAlertNotification(linkLost: Boolean) {
        val builder = Notification.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_monitor)
            .setContentTitle(getString(if (linkLost) R.string.status_link_lost else R.string.status_alert))
            .setContentText(getString(if (linkLost) R.string.status_link_lost_sub else R.string.alert_notification_text))
            .setContentIntent(openAppIntent())
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
        if (!linkLost) {
            builder.addAction(serviceAction(2, ACTION_TOGGLE_LISTEN, R.string.listen_toggle))
        }
        notificationManager.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    private fun notificationTexts(): Pair<String, String> {
        val state = MonitorState
        val now = SystemClock.elapsedRealtime()
        val nursery = state.earbudsInNursery
        val title = when {
            !state.earbudsConnected -> getString(if (nursery) R.string.status_link_lost else R.string.status_no_earbuds)
            state.inCall -> getString(R.string.status_in_call)
            state.phase == MonitorState.Phase.ALERT -> getString(R.string.status_alert)
            else -> getString(R.string.status_listening)
        }
        val text = when {
            !state.earbudsConnected -> getString(if (nursery) R.string.status_link_lost_sub else R.string.status_no_earbuds_sub)
            state.inCall -> getString(R.string.status_in_call_sub)
            state.sessionEndsAtElapsed != 0L -> {
                val minutes = ((state.sessionEndsAtElapsed - now + 59_999L) / 60_000L).coerceAtLeast(0L).toInt()
                getString(R.string.free_session_left, minutes)
            }
            state.phase == MonitorState.Phase.ALERT ->
                getString(if (nursery) R.string.status_alert_sub_phone else R.string.status_alert_sub)
            else -> getString(if (nursery) R.string.status_listening_sub_phone else R.string.status_listening_sub)
        }
        return Pair(title, text)
    }

    private fun buildNotification(): Notification {
        val (title, text) = notificationTexts()
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_monitor)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (MonitorState.earbudsInNursery) {
            builder.addAction(serviceAction(3, ACTION_TOGGLE_LISTEN, R.string.listen_toggle))
        }
        builder.addAction(serviceAction(1, ACTION_STOP, R.string.stop))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun updateNotificationIfNeeded() {
        val (title, text) = notificationTexts()
        val key = "$title|$text"
        if (key != lastNotificationKey) {
            lastNotificationKey = key
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }
}
