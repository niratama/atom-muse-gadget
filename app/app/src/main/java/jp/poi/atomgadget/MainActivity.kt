package jp.poi.atomgadget

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * UI only (0.6.0-m4): status/log display, SDK token entry, permission
 * requests, service start/stop, battery-optimization exemption. The
 * gadget runtime itself lives in GadgetService/GadgetRuntime so it
 * survives this Activity. See 22-M4-RESIDENT.md.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var confirmButton: Button
    private lateinit var tokenStateView: TextView
    private lateinit var micStateView: TextView
    private lateinit var batteryStateView: TextView
    private lateinit var wifiStateView: TextView
    private lateinit var pttStateView: TextView
    private lateinit var replyView: TextView
    private lateinit var tokenInput: EditText

    private var runtime: GadgetRuntime? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val rt = (service as GadgetService.LocalBinder).runtime
            runtime = rt
            bound = true
            rt.uiListener = uiListener
            // Paint the current state (the runtime kept it while no
            // Activity existed).
            statusView.text = rt.statusText
            logView.text = rt.logText()
            tokenStateView.text = rt.tokenStateText
            micStateView.text = rt.micStateText
            wifiStateView.text = rt.wifiStateText
            pttStateView.text = rt.pttStateText
            replyView.text = rt.lastReplyText
            setConfirmEnabled(rt.confirmEnabled)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            runtime?.uiListener = null
            runtime = null
            bound = false
        }
    }

    private val uiListener = object : GadgetRuntime.UiListener {
        override fun onLog(text: String) = runOnUiThread { logView.text = text }
        override fun onStatus(text: String) = runOnUiThread { statusView.text = text }
        override fun onTokenState(text: String) = runOnUiThread { tokenStateView.text = text }
        override fun onMicState(text: String) = runOnUiThread { micStateView.text = text }
        override fun onConfirmEnabled(enabled: Boolean) =
            runOnUiThread { setConfirmEnabled(enabled) }
        override fun onBluetoothOff() = runOnUiThread {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
        }
        override fun onWifiState(text: String) = runOnUiThread { wifiStateView.text = text }
        override fun onReply(text: String) = runOnUiThread { replyView.text = text }
        override fun onPttState(text: String) = runOnUiThread { pttStateView.text = text }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep-screen-on is now only a convenience while this screen is
        // up; the gadget no longer depends on it.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()

        // Location (BLE scan results on Android 9) and microphone (PTT
        // voice) are both runtime permissions at targetSdk 28; ask for
        // whichever are missing in one dialog, then start the service
        // either way (without the mic, PTT degrades to signalling).
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (missing.isEmpty()) {
            startGadgetService()
        } else {
            requestPermissions(missing.toTypedArray(), REQ_LOCATION)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryState()
        runtime?.refreshMicState()
        runtime?.refreshPttState()
    }

    override fun onDestroy() {
        runtime?.uiListener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) startGadgetService()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT && resultCode == RESULT_OK) {
            runtime?.retryBle()
        }
    }

    private fun startGadgetService() {
        val intent = Intent(this, GadgetService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun stopGadgetService() {
        runtime?.uiListener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        runtime = null
        stopService(Intent(this, GadgetService::class.java))
        statusView.text = "service stopped"
    }

    /** Confirm button only occupies the main view while armed. */
    private fun setConfirmEnabled(enabled: Boolean) {
        confirmButton.isEnabled = enabled
        confirmButton.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    /**
     * 240x432 layout (0.9.1): main view is name, compact connection
     * state, battery, and a large always-visible reply area. Log,
     * token entry and secondary buttons live behind the 詳細 toggle.
     */
    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Atom Gadget ${GadgetRuntime.VERSION}"
            textSize = 18f
        }
        statusView = TextView(this).apply { textSize = 13f }
        wifiStateView = TextView(this).apply {
            textSize = 13f
            maxLines = 1
        }
        batteryStateView = TextView(this).apply {
            textSize = 13f
            maxLines = 1
        }
        // W4: last PTT broadcast seen / rollback warning. The
        // Unihertz PTT-key setting cannot be read from the app,
        // so absence since boot is the indicator (31-PHASE2-W4.md).
        pttStateView = TextView(this).apply {
            textSize = 13f
            maxLines = 2
        }
        confirmButton = Button(this).apply {
            text = "ペアリングを承認（PTTの代替）"
            isEnabled = false
            visibility = View.GONE
            setOnClickListener { runtime?.confirmFromUi() }
        }
        val replyLabel = TextView(this).apply {
            text = "返信"
            textSize = 13f
        }
        replyView = TextView(this).apply { textSize = 16f }
        val replyScroll = ScrollView(this)
        replyScroll.addView(replyView)

        // Detail view: everything not needed at a glance.
        val detail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        tokenStateView = TextView(this).apply { textSize = 13f }
        micStateView = TextView(this).apply { textSize = 13f }
        detail.addView(tokenStateView)
        detail.addView(micStateView)
        detail.addView(Button(this).apply {
            text = "電池最適化の除外をリクエスト"
            setOnClickListener {
                // Doze/app-standby exemption: without it the system may
                // still defer our threads screen-off even as a
                // foreground service on some builds.
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        })
        val serviceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        serviceRow.addView(Button(this).apply {
            text = "サービス開始"
            setOnClickListener { startGadgetService() }
        })
        serviceRow.addView(Button(this).apply {
            text = "サービス停止"
            setOnClickListener { stopGadgetService() }
        })
        detail.addView(serviceRow)
        detail.addView(Button(this).apply {
            text = "Wi-Fiセッション開始（Noise）"
            setOnClickListener { runtime?.startWifiSession("manual button") }
        })
        tokenInput = EditText(this).apply {
            hint = "SDK token (mgst_...)"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        detail.addView(tokenInput)
        detail.addView(Button(this).apply {
            text = "SDKトークンを保存"
            setOnClickListener {
                val value = tokenInput.text.toString().trim()
                if (value.isNotEmpty()) {
                    runtime?.storeSdkToken(value, "manual entry")
                    tokenInput.text.clear()
                }
            }
        })
        logView = TextView(this).apply { textSize = 12f }
        val logScroll = ScrollView(this)
        logScroll.addView(logView)
        detail.addView(
            logScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        main.addView(title)
        main.addView(statusView)
        main.addView(wifiStateView)
        main.addView(batteryStateView)
        main.addView(pttStateView)
        main.addView(confirmButton)
        main.addView(replyLabel)
        main.addView(
            replyScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        root.addView(
            main,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        root.addView(
            detail,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        root.addView(Button(this).apply {
            text = "詳細"
            setOnClickListener {
                val showDetail = detail.visibility != View.VISIBLE
                detail.visibility = if (showDetail) View.VISIBLE else View.GONE
                main.visibility = if (showDetail) View.GONE else View.VISIBLE
                text = if (showDetail) "戻る" else "詳細"
            }
        })
        setContentView(root)
        statusView.text = "starting"
        refreshBatteryState()
    }

    private fun refreshBatteryState() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        val sticky = registerReceiver(
            null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        batteryStateView.text =
            "電池: ${if (pct >= 0) "$pct%" else "?"} / " +
                if (exempt) "最適化除外済み" else "最適化未除外"
    }

    companion object {
        private const val REQ_LOCATION = 1
        private const val REQ_ENABLE_BT = 2
    }
}
