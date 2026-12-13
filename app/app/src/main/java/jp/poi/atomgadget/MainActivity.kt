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
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.widget.FrameLayout
import android.widget.Button
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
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
    private lateinit var headsetStateView: TextView
    private lateinit var headsetClaimButton: Button
    private lateinit var accessibilityStateView: TextView
    private lateinit var a11yPromptView: TextView
    private lateinit var a11yPromptButton: Button
    private lateinit var replyView: TextView
    private lateinit var recordingView: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var tokenInput: EditText
    private lateinit var avatarView: ImageView
    private lateinit var avatarBorderView: View
    private val avatarBitmaps = mutableMapOf<String, Bitmap?>()
    private var avatarState: AvatarState = AvatarState.DARK
    // Avatar motion (0.12.3): ticker runs only while resumed.
    private val motionHandler = Handler(Looper.getMainLooper())
    private var motionRunning = false
    private var lastLevelFraction = 0f
    private var smoothedNodDeg = 0f
    private var idleVariantAsset: String? = null
    private var idleVariantUntilMs = 0L
    private var nextIdleSwapMs = 0L
    private var lastVariantIndex = -1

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
            headsetStateView.text = rt.headsetStateText
            if (rt.headsetDetailText.isNotEmpty()) {
                accessibilityStateView.text = rt.headsetDetailText
            }
            setA11yPrompt(rt.headsetA11yPrompt)
            updateHeadsetClaimButton()
            replyView.text = rt.lastReplyText
            setAvatar(rt.avatarState)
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
        override fun onHeadsetState(text: String) =
            runOnUiThread { headsetStateView.text = text }
        override fun onHeadsetDetail(text: String) =
            runOnUiThread { accessibilityStateView.text = text }
        override fun onHeadsetA11yPrompt(show: Boolean) =
            runOnUiThread { setA11yPrompt(show) }
        override fun onAvatarState(state: AvatarState) =
            runOnUiThread { setAvatar(state) }
        override fun onRecordingLevel(
            active: Boolean, fraction: Float, elapsedMs: Long
        ) = runOnUiThread {
            val vis = if (active) View.VISIBLE else View.GONE
            recordingView.visibility = vis
            levelBar.visibility = vis
            if (active) {
                recordingView.text =
                    "● 録音中 ${elapsedMs / 1000}.${(elapsedMs % 1000) / 100}s"
                levelBar.progress = (fraction * 100).toInt()
                // Level pulse (0.12.2): subtle extra lean-in with
                // voice level, smoothed over the meter interval.
                // Nod target + border glow follow the level too
                // (0.12.3); the motion ticker smooths the nod.
                lastLevelFraction = fraction
                if (::avatarBorderView.isInitialized) {
                    avatarBorderView.alpha =
                        0.55f + 0.45f * fraction.coerceIn(0f, 1f)
                }
                if (::avatarView.isInitialized &&
                    avatarState == AvatarState.RECORDING
                ) {
                    animateAvatarScale(
                        AvatarZoom.scaleForLevel(fraction),
                        AvatarZoom.PULSE_DURATION_MS
                    )
                }
            }
        }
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
        startAvatarMotion()
        refreshBatteryState()
        runtime?.refreshMicState()
        runtime?.refreshPttState()
        // Re-check plug + accessibility (user may have just
        // toggled either in Settings) and the wake lock.
        runtime?.refreshHeadsetState()
        refreshAccessibilityState()
    }

    override fun onPause() {
        // Pause avatar animation (0.12.3): screen off / covered
        // costs no ticker wakeups.
        stopAvatarMotion()
        super.onPause()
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

    /** Accessibility-off prompt (0.11.4): main-screen notice. */
    private fun setA11yPrompt(show: Boolean) {
        if (!::a11yPromptView.isInitialized) return
        val vis = if (show) View.VISIBLE else View.GONE
        a11yPromptView.visibility = vis
        a11yPromptButton.visibility = vis
    }

    /** Avatar display (0.12.0): bitmaps from assets, cached. */
    private fun setAvatarAsset(asset: String) {
        val bmp = avatarBitmaps.getOrPut(asset) {
            try {
                assets.open(asset).use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }
        }
        if (bmp != null) avatarView.setImageBitmap(bmp)
    }

    private fun setAvatar(state: AvatarState) {
        if (!::avatarView.isInitialized) return
        // Any state change ends an idle variant swap; entering
        // idle schedules the next casual swap (0.12.3).
        idleVariantAsset = null
        if (state == AvatarState.IDLE) {
            nextIdleSwapMs = SystemClock.uptimeMillis() +
                AvatarMotion.swapDelayMs(kotlin.random.Random.nextFloat())
        }
        setAvatarAsset(state.asset)
        avatarView.contentDescription = "ごま（${state.label}）"
        // Framing (0.12.3): recording = upper-body zoom with
        // upper pivot; idle/waiting/speaking/dark = full-body.
        avatarState = state
        if (::avatarBorderView.isInitialized) {
            avatarBorderView.visibility =
                if (state == AvatarState.RECORDING) View.VISIBLE
                else View.GONE
        }
        if (state == AvatarState.DARK) {
            avatarView.translationY = 0f
            avatarView.rotation = 0f
        }
        animateAvatarScale(
            AvatarZoom.targetScale(state), AvatarZoom.ZOOM_DURATION_MS
        )
    }

    // --- Avatar motion ticker (0.12.3) ---
    // Idle: full-body bob + tilt sway + occasional variant swap.
    // Recording: level-driven nod (zoom/pulse/border elsewhere).
    // Waiting/speaking: mild bob. Dark: static. Runs only while
    // the Activity is resumed (battery).
    private val motionTick = object : Runnable {
        override fun run() {
            if (!motionRunning) return
            if (::avatarView.isInitialized) {
                val now = SystemClock.uptimeMillis()
                val density = resources.displayMetrics.density
                when (avatarState) {
                    AvatarState.IDLE -> {
                        avatarView.translationY =
                            AvatarMotion.bobDp(avatarState, now) * density
                        avatarView.rotation =
                            AvatarMotion.swayDeg(avatarState, now)
                        updateIdleVariant(now)
                    }
                    AvatarState.WAITING, AvatarState.SPEAKING -> {
                        avatarView.translationY =
                            AvatarMotion.bobDp(avatarState, now) * density
                        avatarView.rotation = 0f
                    }
                    AvatarState.RECORDING -> {
                        avatarView.translationY = 0f
                        val target = AvatarMotion.nodDeg(lastLevelFraction)
                        smoothedNodDeg += (target - smoothedNodDeg) * 0.35f
                        avatarView.rotation = smoothedNodDeg
                    }
                    AvatarState.DARK -> {
                        avatarView.translationY = 0f
                        avatarView.rotation = 0f
                    }
                }
            }
            motionHandler.postDelayed(this, AvatarMotion.TICK_MS)
        }
    }

    private fun updateIdleVariant(nowMs: Long) {
        val current = idleVariantAsset
        if (current != null) {
            if (nowMs >= idleVariantUntilMs) {
                idleVariantAsset = null
                setAvatarAsset(AvatarState.IDLE.asset)
                nextIdleSwapMs = nowMs +
                    AvatarMotion.swapDelayMs(
                        kotlin.random.Random.nextFloat()
                    )
            }
        } else if (nextIdleSwapMs in 1..nowMs) {
            val idx = AvatarMotion.variantIndex(
                kotlin.random.Random.nextFloat(), lastVariantIndex
            )
            lastVariantIndex = idx
            val asset = AvatarMotion.IDLE_VARIANT_ASSETS[idx]
            idleVariantAsset = asset
            idleVariantUntilMs = nowMs + AvatarMotion.SWAP_DURATION_MS
            setAvatarAsset(asset)
            Log.i("AtomGadget", "avatar: idle variant=$asset")
        }
    }

    private fun startAvatarMotion() {
        if (motionRunning) return
        motionRunning = true
        // Fresh swap schedule on resume: no swap debt accrues
        // while paused/screen-off.
        if (avatarState == AvatarState.IDLE && idleVariantAsset == null) {
            nextIdleSwapMs = SystemClock.uptimeMillis() +
                AvatarMotion.swapDelayMs(kotlin.random.Random.nextFloat())
        }
        motionHandler.post(motionTick)
    }

    private fun stopAvatarMotion() {
        motionRunning = false
        motionHandler.removeCallbacks(motionTick)
    }

    private fun animateAvatarScale(scale: Float, durationMs: Long) {
        if (avatarView.width > 0) {
            avatarView.pivotX = avatarView.width / 2f
            avatarView.pivotY = avatarView.height *
                AvatarZoom.pivotYFraction(avatarState)
        }
        avatarView.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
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
            textSize = 13f
            maxLines = 1
        }
        statusView = TextView(this).apply { textSize = 11f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        wifiStateView = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        batteryStateView = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // W4: last PTT broadcast seen / rollback warning. The
        // Unihertz PTT-key setting cannot be read from the app,
        // so absence since boot is the indicator (31-PHASE2-W4.md).
        pttStateView = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // Headset spike (0.10.2): last media-button event, one
        // replace-style line under the PTT line.
        headsetStateView = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            text = "イヤホンボタン: 未受信"
        }
        // Recording meter (0.11.1): visible only while
        // recording, so the main view stays uncluttered.
        recordingView = TextView(this).apply {
            textSize = 15f
            visibility = View.GONE
        }
        levelBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            visibility = View.GONE
        }
        // Accessibility-off prompt (0.11.4): the setting turns
        // OFF on app update; while a headset is plugged in and
        // it is off, say so on the main screen, not just in
        // the detail view.
        a11yPromptView = TextView(this).apply {
            text = "イヤホンボタンを使うにはユーザー補助をONに"
            textSize = 15f
            visibility = View.GONE
        }
        a11yPromptButton = Button(this).apply {
            text = "ユーザー補助設定を開く"
            visibility = View.GONE
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) { /* no settings app: ignore */ }
            }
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
        replyView = TextView(this).apply { textSize = 15f }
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
        // Headset spike 2 (0.10.3): A/B the MediaSession claim
        // (PLAYING+audio focus vs PAUSED) without reinstalling.
        headsetClaimButton = Button(this).apply {
            setOnClickListener {
                val rt = runtime ?: return@setOnClickListener
                rt.setHeadsetPlayingClaim(!rt.headsetPlayingClaim)
                updateHeadsetClaimButton()
            }
        }
        updateHeadsetClaimButton()
        detail.addView(headsetClaimButton)
        // Headset spike 3 (0.10.4): AccessibilityService key
        // capture. The user enables it manually in system
        // settings; show state and link there.
        accessibilityStateView = TextView(this).apply { textSize = 13f }
        detail.addView(accessibilityStateView)
        detail.addView(Button(this).apply {
            text = "ユーザー補助設定を開く（イヤホンボタン）"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) { /* no settings app: ignore */ }
            }
        })
        refreshAccessibilityState()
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

        // Avatar (0.12.1): 52% of screen height, CENTER_CROP
        // full width (face fills width, sides cropped) — user
        // found 140dp FIT_CENTER too small to read expressions.
        // Title/status compacted to 11-13sp single lines; reply
        // scroll (weight 1) keeps the remaining ~35%.
        avatarView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            adjustViewBounds = false
        }
        // Recording border glow (0.12.3): StopWatch-style ring,
        // rectangular here; alpha follows mic level.
        avatarBorderView = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(
                    (4 * resources.displayMetrics.density).toInt(),
                    Color.rgb(255, 64, 64)
                )
                cornerRadius = 12 * resources.displayMetrics.density
            }
            visibility = View.GONE
            isClickable = false
        }
        val avatarFrame = FrameLayout(this)
        avatarFrame.addView(
            avatarView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        avatarFrame.addView(
            avatarBorderView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setAvatar(AvatarState.DARK)
        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        main.addView(title)
        main.addView(
            avatarFrame,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).toInt()
            )
        )
        // 0.12.1 tidy: main = avatar, one connection+battery
        // line, reply, meter, a11y prompt. BLE status / PTT
        // last-seen / headset last-event move to detail.
        val connRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        connRow.addView(
            wifiStateView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        connRow.addView(batteryStateView)
        main.addView(connRow)
        detail.addView(statusView, 0)
        detail.addView(pttStateView, 1)
        detail.addView(headsetStateView, 2)
        main.addView(a11yPromptView)
        main.addView(a11yPromptButton)
        main.addView(recordingView)
        main.addView(levelBar)
        main.addView(confirmButton)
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


    private fun updateHeadsetClaimButton() {
        val playing = runtime?.headsetPlayingClaim ?: false
        headsetClaimButton.text =
            "イヤホン申告: " + if (playing) "PLAYING+focus（タップでPAUSED）"
            else "PAUSED（タップでPLAYING+focus）"
    }

    private fun refreshAccessibilityState() {
        if (!::accessibilityStateView.isInitialized) return
        // Runtime detail (plug / accessibility / wake lock)
        // wins when available; local check covers pre-bind.
        val detail = runtime?.headsetDetailText
        if (!detail.isNullOrEmpty()) {
            accessibilityStateView.text = detail
            return
        }
        val enabled = AccessibilityState.isEnabled(
            Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ),
            packageName,
            ".HeadsetKeyService"
        )
        accessibilityStateView.text =
            "イヤホンボタン（ユーザー補助）: " +
                if (enabled) "有効" else "無効（設定でONにしてください）"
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
