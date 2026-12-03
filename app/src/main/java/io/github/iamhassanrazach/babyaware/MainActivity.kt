package io.github.iamhassanrazach.babyaware

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** The one screen of the app. It only shows state and forwards taps; the work happens in MonitorService. */
class MainActivity : Activity() {

    private companion object {
        const val REQUEST_PERMISSIONS = 1
    }

    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var levelMeter: ProgressBar
    private lateinit var sessionText: TextView
    private lateinit var startStopButton: Button
    private lateinit var listenSwitch: Switch
    private lateinit var testButton: Button
    private lateinit var sensitivitySeek: SeekBar
    private lateinit var volumeSeek: SeekBar
    private lateinit var earGroup: RadioGroup
    private lateinit var earTitle: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeHint: TextView
    private lateinit var pauseMusicSwitch: Switch
    private lateinit var premiumBody: TextView
    private lateinit var buyButton: Button
    private lateinit var debugPremiumCheck: CheckBox
    private lateinit var logText: TextView

    private lateinit var billing: PremiumBilling
    private var askedForNotifications = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusTitle = findViewById(R.id.statusTitle)
        statusSub = findViewById(R.id.statusSub)
        levelMeter = findViewById(R.id.levelMeter)
        sessionText = findViewById(R.id.sessionText)
        startStopButton = findViewById(R.id.startStopButton)
        listenSwitch = findViewById(R.id.listenSwitch)
        testButton = findViewById(R.id.testButton)
        sensitivitySeek = findViewById(R.id.sensitivitySeek)
        volumeSeek = findViewById(R.id.volumeSeek)
        earGroup = findViewById(R.id.earGroup)
        earTitle = findViewById(R.id.earTitle)
        modeGroup = findViewById(R.id.modeGroup)
        modeHint = findViewById(R.id.modeHint)
        pauseMusicSwitch = findViewById(R.id.pauseMusicSwitch)
        premiumBody = findViewById(R.id.premiumBody)
        buyButton = findViewById(R.id.buyButton)
        debugPremiumCheck = findViewById(R.id.debugPremiumCheck)
        logText = findViewById(R.id.logText)

        // ---- show the saved settings ----
        sensitivitySeek.progress = Prefs.sensitivity(this)
        volumeSeek.progress = Prefs.volume(this)
        earGroup.check(
            when (Prefs.earMode(this)) {
                AudioEngine.EAR_LEFT -> R.id.earLeft
                AudioEngine.EAR_RIGHT -> R.id.earRight
                else -> R.id.earBoth
            }
        )
        pauseMusicSwitch.isChecked = Prefs.pauseMusic(this)
        modeGroup.check(if (Prefs.earbudsInNursery(this)) R.id.modeEarbuds else R.id.modePhone)

        // ---- react to taps ----
        startStopButton.setOnClickListener {
            if (MonitorState.isRunning) {
                startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
            } else {
                tryStart()
            }
        }

        listenSwitch.setOnCheckedChangeListener { _, isChecked ->
            MonitorState.manualListen = isChecked
            AudioEngine.nativeSetManualListen(isChecked)
        }

        testButton.setOnClickListener { AudioEngine.nativePlayChime(AudioEngine.CHIME_ALERT) }

        sensitivitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                Prefs.setSensitivity(this@MainActivity, progress)
                AudioEngine.applySettings(this@MainActivity)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                Prefs.setVolume(this@MainActivity, progress)
                AudioEngine.applySettings(this@MainActivity)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        earGroup.setOnCheckedChangeListener { _, checkedId ->
            Prefs.setEarMode(
                this,
                when (checkedId) {
                    R.id.earLeft -> AudioEngine.EAR_LEFT
                    R.id.earRight -> AudioEngine.EAR_RIGHT
                    else -> AudioEngine.EAR_BOTH
                }
            )
            AudioEngine.applySettings(this)
        }

        pauseMusicSwitch.setOnCheckedChangeListener { _, isChecked -> Prefs.setPauseMusic(this, isChecked) }

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            Prefs.setEarbudsInNursery(this, checkedId == R.id.modeEarbuds)
            AudioEngine.applySettings(this)
            render()
        }

        buyButton.setOnClickListener {
            if (!billing.buy(this)) {
                Toast.makeText(this, R.string.premium_unavailable, Toast.LENGTH_LONG).show()
            }
        }

        if (Prefs.isDebugBuild(this)) {
            debugPremiumCheck.visibility = View.VISIBLE
            debugPremiumCheck.isChecked = Prefs.debugPremium(this)
            debugPremiumCheck.setOnCheckedChangeListener { _, isChecked ->
                Prefs.setDebugPremium(this, isChecked)
                render()
            }
        }

        billing = PremiumBilling(applicationContext) { runOnUiThread { render() } }
        billing.connect()
    }

    override fun onStart() {
        super.onStart()
        MonitorState.listener = { render() }
        render()
    }

    override fun onResume() {
        super.onResume()
        billing.refreshPurchases()
    }

    override fun onStop() {
        MonitorState.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        billing.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Starting: disclaimer -> permissions -> earbuds check -> service
    // ------------------------------------------------------------------

    private fun tryStart() {
        if (!Prefs.disclaimerAccepted(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.disclaimer_title)
                .setMessage(R.string.safety_note)
                .setPositiveButton(R.string.i_understand) { _, _ ->
                    Prefs.setDisclaimerAccepted(this)
                    tryStart()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }

        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedForNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            askedForNotifications = true
            requestPermissions(needed.toTypedArray(), REQUEST_PERMISSIONS)
            return
        }

        val earbudsInNursery = Prefs.earbudsInNursery(this)
        val ready = if (earbudsInNursery) {
            MonitorService.hasBluetoothHeadsetMic(this)
        } else {
            MonitorService.hasPrivateOutput(this)
        }
        if (!ready) {
            AlertDialog.Builder(this)
                .setTitle(R.string.earbuds_title)
                .setMessage(if (earbudsInNursery) R.string.earbuds_text_nursery else R.string.earbuds_text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        startForegroundService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_START))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            tryStart()
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.mic_title)
                .setMessage(R.string.mic_text)
                .setPositiveButton(R.string.open_settings) { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    // ------------------------------------------------------------------
    // Drawing the screen from MonitorState
    // ------------------------------------------------------------------

    private fun render() {
        val state = MonitorState
        val running = state.isRunning
        val now = SystemClock.elapsedRealtime()

        // While running, the session's own mode counts; otherwise the chosen one.
        val nursery = if (running) state.earbudsInNursery else Prefs.earbudsInNursery(this)

        var warning = false
        when {
            !running -> {
                statusTitle.setText(R.string.status_idle)
                statusSub.setText(if (nursery) R.string.status_idle_sub_phone else R.string.status_idle_sub)
            }
            !state.earbudsConnected -> {
                warning = true
                statusTitle.setText(if (nursery) R.string.status_link_lost else R.string.status_no_earbuds)
                statusSub.setText(if (nursery) R.string.status_link_lost_sub else R.string.status_no_earbuds_sub)
            }
            state.inCall -> {
                warning = true
                statusTitle.setText(R.string.status_in_call)
                statusSub.setText(R.string.status_in_call_sub)
            }
            state.phase == MonitorState.Phase.ARMING -> {
                val seconds = ((state.armAtElapsed - now + 999L) / 1000L).coerceAtLeast(0L).toInt()
                statusTitle.text = getString(R.string.status_arming, seconds)
                statusSub.setText(if (nursery) R.string.status_arming_sub_phone else R.string.status_arming_sub)
            }
            state.phase == MonitorState.Phase.ALERT -> {
                warning = true
                statusTitle.setText(R.string.status_alert)
                statusSub.setText(if (nursery) R.string.status_alert_sub_phone else R.string.status_alert_sub)
            }
            else -> {
                statusTitle.setText(R.string.status_listening)
                statusSub.setText(if (nursery) R.string.status_listening_sub_phone else R.string.status_listening_sub)
            }
        }
        statusTitle.setTextColor(getColor(if (warning) R.color.alert else R.color.text))

        // Map -70 dB .. -10 dB onto the 0..100 meter.
        levelMeter.progress = if (running) (((state.levelDb + 70f) / 60f) * 100f).toInt().coerceIn(0, 100) else 0

        if (running && state.sessionEndsAtElapsed != 0L) {
            val minutes = ((state.sessionEndsAtElapsed - now + 59_999L) / 60_000L).coerceAtLeast(0L).toInt()
            sessionText.text = getString(R.string.free_session_left, minutes)
            sessionText.visibility = View.VISIBLE
        } else {
            sessionText.visibility = View.GONE
        }

        startStopButton.setText(if (running) R.string.btn_stop else R.string.btn_start)
        startStopButton.setBackgroundResource(if (running) R.drawable.bg_button_stop else R.drawable.bg_button_start)

        listenSwitch.isEnabled = running
        if (listenSwitch.isChecked != state.manualListen) listenSwitch.isChecked = state.manualListen
        testButton.isEnabled = running && (nursery || state.earbudsConnected)

        // Mode can only be changed while stopped. Ear choice only matters when you wear the earbuds.
        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = !running
        modeHint.setText(if (nursery) R.string.mode_earbuds_hint else R.string.mode_phone_hint)
        val earVisibility = if (nursery) View.GONE else View.VISIBLE
        earTitle.visibility = earVisibility
        earGroup.visibility = earVisibility

        if (Prefs.isPremium(this)) {
            premiumBody.setText(R.string.premium_owned)
            buyButton.visibility = View.GONE
        } else {
            premiumBody.setText(R.string.premium_body)
            buyButton.visibility = View.VISIBLE
            val price = billing.priceText
            buyButton.text = if (price != null) getString(R.string.premium_buy_price, price) else getString(R.string.premium_buy)
        }

        val log = Prefs.log(this)
        logText.text = if (log.isEmpty()) getString(R.string.log_empty) else log.take(8).joinToString("\n")
    }
}
