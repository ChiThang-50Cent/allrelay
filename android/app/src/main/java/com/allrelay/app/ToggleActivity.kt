package com.allrelay.app

import android.app.Activity
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

class ToggleActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private var isTransitioning = false
    private var isRunning = false

    // Kept until the next action, because the periodic refresh only knows whether the daemon answers
    private var failure: Failure? = null

    private lateinit var homePanel: View
    private lateinit var settingsPanel: View
    private lateinit var logPanel: View
    private lateinit var powerButton: ImageButton
    private lateinit var progress: View
    private lateinit var stateText: TextView
    private lateinit var stateDetail: TextView
    private lateinit var addressText: TextView
    private lateinit var cameraSwitch: MaterialSwitch
    private lateinit var micSwitch: MaterialSwitch
    private lateinit var adbSwitch: MaterialSwitch
    private lateinit var restartButton: TextView
    private lateinit var settingsError: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView

    private class Failure(val title: Int, val detail: String)

    private val rootFreeStatusRefresh = object : Runnable {
        override fun run() {
            updateAddress()
            refreshStatusWithoutRoot()
            mainHandler.postDelayed(this, 2_500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AllRelayService.ensureRunning(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_toggle)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        homePanel = findViewById(R.id.homePanel)
        settingsPanel = findViewById(R.id.settingsPanel)
        logPanel = findViewById(R.id.logPanel)
        powerButton = findViewById(R.id.powerButton)
        progress = findViewById(R.id.progress)
        stateText = findViewById(R.id.stateText)
        stateDetail = findViewById(R.id.stateDetail)
        addressText = findViewById(R.id.addressText)
        cameraSwitch = findViewById(R.id.cameraSwitch)
        micSwitch = findViewById(R.id.micSwitch)
        adbSwitch = findViewById(R.id.adbSwitch)
        restartButton = findViewById(R.id.restartButton)
        settingsError = findViewById(R.id.settingsError)
        logScroll = findViewById(R.id.logScroll)
        logText = findViewById(R.id.logText)

        powerButton.setOnClickListener { if (isRunning) stopDaemon() else startDaemon() }
        findViewById<View>(R.id.settingsButton).setOnClickListener { openSettings() }
        cameraSwitch.isChecked = prefs.getBoolean(PREF_ALLOW_CAMERA, true)
        micSwitch.isChecked = prefs.getBoolean(PREF_ALLOW_MIC, true)
        cameraSwitch.setOnClickListener { onPermissionChanged() }
        micSwitch.setOnClickListener { onPermissionChanged() }
        adbSwitch.setOnClickListener { setAdbEnabled(adbSwitch.isChecked) }
        restartButton.setOnClickListener { restartDaemon() }
        findViewById<View>(R.id.logButton).setOnClickListener { openLog() }
    }

    override fun onResume() {
        super.onResume()
        mainHandler.post(rootFreeStatusRefresh)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(rootFreeStatusRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
        mainHandler.removeCallbacks(rootFreeStatusRefresh)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            logPanel.visibility == View.VISIBLE -> showPanel(settingsPanel)
            settingsPanel.visibility == View.VISIBLE -> showPanel(homePanel)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    @Suppress("UNUSED_PARAMETER", "DEPRECATION")
    fun onBackClick(view: View) = onBackPressed()

    private fun showPanel(panel: View) {
        for (other in listOf(homePanel, settingsPanel, logPanel)) {
            other.visibility = if (other === panel) View.VISIBLE else View.GONE
        }
    }

    private fun openSettings() {
        settingsError.text = ""
        // Read the state known by the service: asking the system would request root.
        adbSwitch.isChecked = AllRelayService.isAdbEnabled(this)
        showPanel(settingsPanel)
    }

    private fun openLog() {
        showPanel(logPanel)
        logText.setText(R.string.log_loading)
        executor.execute {
            val log = RootDaemonManager.status().logTail
            mainHandler.post {
                logText.text = log.ifBlank { getString(R.string.log_empty) }
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun currentConfig() = RootDaemonManager.Config(
        screen = true,
        camera = cameraSwitch.isChecked,
        mic = micSwitch.isChecked,
        speaker = true,
    )

    private fun startDaemon() {
        val config = currentConfig()
        runAction(R.string.state_starting, R.string.state_start_failed) {
            RootDaemonManager.start(this, config).also { requireStarted(config, it) }
        }
    }

    private fun restartDaemon() {
        val config = currentConfig()
        restartButton.setText(R.string.restarting)
        runAction(R.string.restarting, R.string.state_start_failed) {
            RootDaemonManager.restart(this, config).also { requireStarted(config, it) }
        }
    }

    private fun stopDaemon() {
        runAction(R.string.state_stopping, R.string.state_stop_failed) {
            RootDaemonManager.stop().also { check(!it.running) { it.message } }
        }
    }

    private fun onPermissionChanged() {
        prefs.edit()
            .putBoolean(PREF_ALLOW_CAMERA, cameraSwitch.isChecked)
            .putBoolean(PREF_ALLOW_MIC, micSwitch.isChecked)
            .apply()
        if (isRunning) {
            restartDaemon()
        }
    }

    private fun requireStarted(config: RootDaemonManager.Config, status: RootDaemonManager.Status) {
        check(status.running && status.streams.containsAll(config.expectedStreams())) { status.message }
    }

    private fun runAction(busyText: Int, failureTitle: Int, action: () -> Unit) {
        if (isTransitioning) {
            return
        }
        isTransitioning = true
        failure = null
        stateText.setText(busyText)
        stateDetail.text = ""
        settingsError.text = ""
        updateControls()
        executor.execute {
            val result = try {
                check(RootDaemonManager.hasRoot()) { getString(R.string.root_needed) }
                action()
                null
            } catch (e: Exception) {
                Failure(failureTitle, e.message ?: e.javaClass.simpleName)
            }
            val running = RootDaemonManager.statusWithoutRoot().running
            mainHandler.post {
                isTransitioning = false
                failure = result
                settingsError.text = result?.detail.orEmpty()
                restartButton.setText(R.string.restart)
                renderState(running)
            }
        }
    }

    private fun refreshStatusWithoutRoot() {
        if (isTransitioning) {
            return
        }
        executor.execute {
            val running = RootDaemonManager.statusWithoutRoot().running
            mainHandler.post {
                if (!isTransitioning) {
                    renderState(running)
                }
            }
        }
    }

    private fun renderState(running: Boolean) {
        isRunning = running
        val failure = failure
        when {
            failure != null -> {
                stateText.setText(failure.title)
                stateDetail.text = failure.detail
            }
            running -> {
                stateText.setText(R.string.state_on)
                stateDetail.setText(R.string.state_on_detail)
            }
            else -> {
                stateText.setText(R.string.state_off)
                stateDetail.setText(R.string.state_off_detail)
            }
        }
        updateControls()
    }

    private fun updateControls() {
        powerButton.isActivated = isRunning && !isTransitioning
        powerButton.isEnabled = !isTransitioning
        powerButton.contentDescription = getString(if (isRunning) R.string.turn_off else R.string.turn_on)
        progress.visibility = if (isTransitioning) View.VISIBLE else View.GONE
        for (view in listOf(cameraSwitch, micSwitch, adbSwitch, restartButton)) {
            view.isEnabled = !isTransitioning
        }
    }

    private fun setAdbEnabled(enabled: Boolean) {
        adbSwitch.isEnabled = false
        settingsError.text = ""
        executor.execute {
            val status = if (enabled) RootDaemonManager.enableWirelessAdb() else RootDaemonManager.disableWirelessAdb()
            AllRelayService.syncAdbStatus(this, status)
            mainHandler.post {
                adbSwitch.isEnabled = !isTransitioning
                adbSwitch.isChecked = status.enabled
                if (status.enabled != enabled) {
                    settingsError.text = getString(R.string.adb_failed, status.message)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun updateAddress() {
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val ip = wifiManager.connectionInfo.ipAddress
        addressText.text = if (ip == 0) {
            getString(R.string.no_wifi)
        } else {
            "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
        }
    }

    companion object {
        private const val PREFS_NAME = "allrelay_ui"
        private const val PREF_ALLOW_CAMERA = "allow_camera"
        private const val PREF_ALLOW_MIC = "allow_mic"
    }
}
