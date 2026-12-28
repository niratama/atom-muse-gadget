package jp.poi.atomgadget

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.input.InputManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.AudioTrack
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.KeyEvent
import com.musegadgets.lc3.Lc3
import com.musegadgets.lc3.Lc3Encoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECPrivateKeySpec
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * M1: advertise as a Muse Gadget (Link setup), expose the Muse Link setup
 * GATT service, and run the community pairing v5 handshake (Pairing.kt):
 * pairing_client_hello -> pairing_ready, encrypted pairing_client_finished,
 * a physical PTT-key press (or screen tap) as the confirmation, encrypted
 * pairing_confirmed, then provision_v2 -> auth_ok (token-only until 0.6.1; W0 spike
 * 0.7.0 declares wifi "optional" and accepts SSID provisioning).
 *
 * M2 (front half): once set up, advertise the musegadgets service and
 * serve it (Control / Data + Battery + Device Information + Nordic
 * UART), with the token proof and the sealed device session's credential
 * handover (MgProtocol.kt). The Link setup service stays in the GATT table
 * after setup, as Gadget setup v2 requires.
 *
 * M2 address fix (0.3.3): the legacy advertiser let the stack pick the
 * advertising address, and this MediaTek stack rotates a resolvable
 * private address (observed on air: 49:5C:..., then 44:1A:...; neither is
 * the adapter identity FE:13:C6:EB:DD:FE). The Muse app's setup flow
 * (CDM association) connects back to the address it recorded at pairing
 * time, so once the RPA rotated, no connection ever reached this device
 * again. Advertising now uses the AdvertisingSet API instead of the
 * legacy advertiser: the public SDK offers NO own-address-type selection
 * (verified against android.jar: AdvertisingSetParameters has neither
 * OWN_ADDRESS_* constants nor setOwnAddressType), so the address remains
 * the stack's choice on either path — but stacks commonly assign a
 * per-set random address that stays fixed while the set lives, unlike
 * the legacy path's rotating RPA. Whether that holds on this stack is
 * an empirical question, judged by external scans over time; see
 * 007-M2-ADDR.md.
 *
 * M2 fast run (0.3.4): the empirical answer came back negative — the
 * AdvertisingSet path ALSO rotates on a ~15-minute timer (observed
 * 7B:FB:... -> 7E:47:... while the set kept running). No app-side
 * setting can stop the rotation, so the strategy is speed plus never
 * making it worse: complete delete -> re-add -> pairing -> setup
 * (CDM reconnect + token proof) inside one RPA window, and NEVER
 * stop/start an advertising set mid-run. In particular the instant
 * provisioning flips setUp false->true used to trigger a full
 * advertising restart (refreshAdvertising), which could hand the
 * stack a fresh RPA right when the phone was about to reconnect to
 * the address it had just recorded. Now that flip leaves the running
 * Link set completely untouched (its payload keeps the 0x02 byte for
 * the rest of the run; the 0x03 switch happens at the next app start,
 * which re-reads isSetUp()). See 009-M2-FAST.md.
 *
 * M2 advertising freeze (0.3.6): even ADDING the musegadgets set as an
 * additional AdvertisingSet at the flip (the 0.3.4/0.3.5 behaviour)
 * coincided with the phone's CDM reconnect timing out (20:31 run,
 * TIMED_OUT, nothing reached the Atom) — on this MediaTek stack any
 * change to the advertising configuration seems to re-roll the RPAs of
 * the sets already running. So 0.3.6 freezes the advertising
 * configuration completely at app start: a run that starts not-set-up
 * advertises the Link set alone for its whole life, even after
 * provisioning flips setUp; the musegadgets set and the 0x03 payload
 * only appear at the next app start, which begins with the full
 * Link(0x03) + musegadgets configuration and likewise never changes
 * it during that run. See 011-M2-FREEZE.md.
 *
 * M2 Link-over-MG tunnel (0.3.5): the current Muse app no longer speaks
 * the Link setup protocol on the Link service. Observed on air
 * (2026-12-11 20:21 run): it connects, negotiates MTU 517, subscribes the
 * musegadgets **Data** CCCD only, and writes 28 bytes starting with '{'
 * to **Control** — byte-for-byte {"action":"get_device_info"}. So the
 * app tunnels the Link setup JSON over the musegadgets service: requests
 * land on Control, responses are expected as Data notifications (the
 * MG Control/Data pair taking the Link RX/TX roles). This build routes
 * any Control write that starts a JSON object into the existing Link
 * dispatch (framing reassembly and raw-JSON accumulation both supported)
 * and remembers the conversation's transport per connection: Link-service
 * conversations keep answering on Link TX (always chunk-framed, as
 * before); MG conversations answer on Data — the raw JSON in a single
 * notification when it fits, [0xFE] chunk framing only as a fallback.
 * Binary mg commands on Control are untouched. See 010-M2-TUNNEL.md.
 *
 * M4 residency (0.6.0): this runtime is owned by GadgetService (a
 * foreground service), not the Activity, so the connection survives
 * screen-off and Activity death. MainActivity is UI only. See
 * 022-M4-RESIDENT.md.
 *
 * W4 practicality (0.10.0): boot auto-start (BootReceiver), Bluetooth
 * adapter-state recovery (an adapter restart is a new advertising
 * run — nothing live remains for the freeze rule to protect),
 * prompt capture abort when the BLE connection dies mid-turn,
 * Wi-Fi network-follow reconnect for the Noise session, and a
 * last-PTT-seen indicator for the Unihertz PTT-setting rollback.
 * Decision logic lives in Resilience.kt (W4Policy). See
 * 031-PHASE2-W4.md.
 *
 * M2 back half (0.4.0): the VM session payload runs end to end
 * (MgProtocol.kt: POST /link-control + link.register on state open,
 * link.invoke answered with link.result), the PTT key opens a session
 * and signals its turn ([gesture] + change_data_type; the SBC audio
 * frames themselves are not encoded yet — no SBC encoder is available
 * to this build, see 014-M2-SESSION.md), and all per-connection state
 * (subscriptions, MTU, the mg session object, the tunnel latch and
 * reassemblers) now lives in a ConnState keyed by device address. In
 * the 22:02 run the setup connection's late DISCONNECTED callback
 * landed after the operational connection's CONNECTED and wiped the
 * single global state, so the app's "Enable push-to-talk" and
 * "Device session hello" Control writes died with "no connection
 * state"; a disconnect now removes only its own connection's state,
 * and a write for a device whose CONNECTED callback was missed still
 * gets a state on demand instead of being dropped. See 014-M2-SESSION.md.
 *
 * M2 sequential GATT add (0.3.7): in the 20:53 run the phone connected,
 * discovered all seven services, then failed to subscribe the MG Control
 * CCCD — its driver log shows "Could not subscribe to mg control" after
 * a 5 s wait, and the Atom's system log shows the framework dropping the
 * write before it ever reached this app: "BluetoothGattServer:
 * onDescriptorWriteRequest() no desc for handle 49". The Data CCCD
 * write, by contrast, has been delivered reliably in every run. The
 * prime suspect is the old init path, which fired all five addService
 * calls back to back without waiting for onServiceAdded — a classic way
 * to end up with an inconsistent handle table on vendor stacks. 0.3.7
 * adds the services strictly one at a time, chained from onServiceAdded,
 * and starts advertising only once the whole table is in. Service order
 * and contents are unchanged. See 012-M2-GATT.md.
 *
 * M2 advertising fix (0.3.1): the ESP32 reference (ble_server.c) advertises
 * ONE 128-bit UUID per turn from a single advertiser and, when both are
 * wanted, takes turns between the Link setup payload and the musegadgets
 * payload every ADV_TURN_MS (1500 ms). Set up, it may keep Link setup in
 * rotation with the manufacturer flags byte 0x03 (set up | BLE gadget).
 * The 0.3.0 build advertised musegadgets only after setup, so a phone
 * re-running setup (which scans for the Link signature) never found the
 * device. Now: before setup, Link only (0x02), as before; after setup,
 * Link (0x03) and musegadgets take turns (or run simultaneously when the
 * adapter supports multiple advertisements). The musegadgets turn matches
 * the ESP32 companion turn exactly: flags + MG UUID only, name in the
 * scan response (the Battery UUID no longer rides in the adv data).
 *
 * Protocol facts are from the official muse-gadget-sdk (protocols/README.md,
 * "Gadget setup over Muse Link" / "Gadget setup v2", and esp32/main/ble_server.c):
 *  - Setup service 7fdd3d1c-38ea-46cf-8b46-314ecf5f240c
 *    RX 4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01 (write), TX d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c (read/notify)
 *  - Chunk framing both ways: [0xFE, index, total, ...payload]
 *  - Advertisement: flags + setup service UUID + manufacturer data FF FF <flags byte>;
 *    before setup the flags byte is 0x02 (BLE Muse Gadget, not set up).
 *    The scan response carries the name MuseGadget-XXXXXX (last 3 BD-address bytes, uppercase hex).
 *  - Messages are JSON with an "action" field; get_device_info is answered in plaintext.
 */
class GadgetRuntime(private val appContext: Context) {

    companion object {
        private const val TAG = "AtomGadget"
        private val SVC_UUID: UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
        private val RX_UUID: UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
        private val TX_UUID: UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        // musegadgets (protocols/mgcommands.h) and the standard services.
        private val MG_SVC_UUID: UUID = UUID.fromString("65e6635d-174a-4af0-805e-d1eded7c2a63")
        private val MG_CONTROL_UUID: UUID = UUID.fromString("732ce4ab-9f36-4f11-9147-0bac4fce97c4")
        private val MG_DATA_UUID: UUID = UUID.fromString("5b84afdf-3b31-4fef-89e6-514a4a97abb3")
        private val BAS_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val BAS_LEVEL_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private val DIS_UUID: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val DIS_MANUFACTURER_UUID: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
        private val DIS_MODEL_UUID: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        private val DIS_FIRMWARE_UUID: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        private val DIS_SOFTWARE_UUID: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")
        private val NUS_SVC_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private const val CHUNK_MAGIC = 0xFE
        private const val CHUNK_HEADER_BYTES = 3
        private const val MAX_NOTIFY_CHUNK = 160
        const val VERSION = "0.20.45"
        // Badge LED notification (0.20.21): own channel /
        // id / request code, distinct from the resident
        // service notification (id 1, request code 2).
        // Channel id bumped in 0.20.22 (blue) and again
        // in 0.20.44: the LOW-importance ongoing blue
        // channel never lit the LED screen-off, so the
        // badge moved to a fresh DEFAULT-importance
        // silent channel, non-ongoing, green (the only
        // distinct colour the Atom LED renders; see
        // LedCommand, record 149 follow-up).
        private const val BADGE_CHANNEL_ID =
            LedCommand.BADGE_CHANNEL_ID
        private const val BADGE_NOTIFICATION_ID = 4
        private const val BADGE_REQUEST_CODE = 4
        // device.led test notification (0.20.41):
        // own id / request code so switching the
        // test LED off never cancels the badge
        // notification above.
        private const val LED_NOTIFICATION_ID = 5
        private const val LED_REQUEST_CODE = 5
        // Green since 0.20.44: blue rendered as red
        // on the Atom LED (measured, record 149).
        private const val BADGE_LED_COLOR =
            LedCommand.BADGE_COLOR_ARGB
        const val SIDE_CHAT_LIST_WAIT_MS = 180_000L
        // Linux network.py CURRENT_CONNECTION_LABEL: the dummy
        // wifi_scan entry offered when already online.
        private const val WIFI_CURRENT_CONNECTION_LABEL = "Use current connection"
        // ESP32 ble_server.c ADV_TURN_MS: how long each advertising payload
        // stays on air before the other payload's turn.
        private const val ADV_TURN_MS = 1500L
        private val SENSITIVE_ACTIONS = setOf(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota",
            "unpair", "set_wifi", "set_auth"
        )
        // Statuses the reference may send as a raw plaintext string when no
        // encrypted session exists (linux pairing/ble_setup PLAINTEXT_STATUSES).
        private val PLAINTEXT_STATUSES = setOf(
            "error_encryption_required", "error_pairing_invalid_hello",
            "error_pairing_unavailable", "error_pairing_decrypt"
        )
        private const val REQ_LOCATION = 1
        // 0.11.4 accessibility-off prompt (service uses id 1).
        private const val A11Y_PROMPT_NOTIFICATION_ID = 2
        private const val REQ_ENABLE_BT = 2
        // PTT voice capture (0.5.0): 16 kHz mono, LC3 10 ms frames.
        // Frame size is the shared LC3_FRAME_BYTES (20 B = 16 kb/s
        // since 0.6.1-m4; was 40 B / 32 kb/s, which exceeded the
        // measured ~3,280 B/s link ceiling and backlogged — Gemini
        // proposal 1, 027-gemini-audio-speedup-proposal-0.6.0-m4.md §2).
        private const val CAPTURE_RATE_HZ = 16000
        private const val CAPTURE_FRAME_SAMPLES = 160
        private const val CAPTURE_FRAME_BYTES = LC3_FRAME_BYTES
        // Cap one audio notification at 244 B so a batch fits a
        // single DLE PDU (251 B PDU - 4 B L2CAP - 3 B ATT): 12 x
        // 20 B = 240 B. Byte throughput is the same as a 2-PDU
        // batch, but per-notification latency halves (~73 ms vs
        // ~147 ms measured) and an air loss costs half as much
        // audio (0.6.1-m4).
        private const val AUDIO_MAX_NOTIFY_BYTES = 244
        // Bounded audio queue (400 frames = 4 s of headroom, raised
        // from 200 in 0.5.3): if the BLE link drains slower than
        // real time, the oldest frames drop so latency stays
        // bounded. Since 0.6.1-m4 the 16 kb/s stream needs
        // 2,000 B/s against the ~3,280 B/s ceiling, so the queue
        // should stay near-empty and this is a safety net for ack
        // stalls; the PTT-up flush stays patient (30 s cap since
        // 0.5.5) so a stall never truncates the turn's tail.
        private const val CAPTURE_QUEUE_FRAMES = 400
        // How long the sender may wait to fill a batch while
        // capturing (0.5.3 full batches): a full batch is 12 frames
        // at MTU 517, which accumulates in 120 ms at 100 frames/s,
        // so waiting up to 110 ms from the batch's first frame
        // yields full (or near-full) batches without a backlog.
        // Eager small batches (0.5.2: maxBatch=4) wasted the scarce
        // notification rate. A backlog never waits; while draining
        // after PTT up, partial batches flush at queue-empty.
        private const val CAPTURE_BATCH_FILL_MS = 110L
        // Pause between retries when the stack's notification queue
        // is full (notify returned false).
        private const val AUDIO_RETRY_SLEEP_MS = 10L
        // 0.5.5 strict ack pacing: the audio sender fires one batch
        // and waits for its onNotificationSent before firing the
        // next — one notification in flight, ever. The 0.5.3
        // outstanding window (6) still let the stack's internal
        // queue overflow and silently drop accepted notifications
        // (598 frames fired, 300 reached the phone), and its 3 s
        // stall-reset fired yet more into the wedged queue. The
        // only version that delivered ~90% was 0.5.1's latch
        // pacing; with full 12-frame batches the measured ack rate
        // carried ~78 frames/s at 40 B frames (0.5.5), and since
        // 0.6.1-m4 the 20 B / 1-PDU batches ack at ~13.7/s for
        // ~164 frames/s against 100 captured. This bound is how
        // long one ack may take before the batch is counted lost
        // and the counter healed. 10 s in 0.5.5; cut to 4 s in
        // 0.6.0-m4: on device
        // the timeouts were genuine stack drops (sent - lost matched
        // the phone's receipt exactly), so waiting longer only added
        // stall latency, while firing past a live batch is what lost
        // audio — 4 s stays well above the ~1.1 s burst cadence.
        private const val AUDIO_ACK_TIMEOUT_MS = 4_000L
        // PTT-up flush budget (patient flush since 0.5.3, cap
        // raised to 30 s in 0.5.5): drain until the queue is empty
        // AND outstanding == 0, up to this cap, before
        // button_up/stop_mic. The old 2 s cap expired with 41
        // notifications still outstanding, and button_up reached
        // the phone ~8 s late behind them. Worst-case backlog
        // (400 queued + 12 in flight) is ~35 batches, ~2.6 s at
        // the 0.6.1-m4 ~13.7 acks/s (was ~5.4 s at ~6.5 acks/s);
        // 30 s keeps the whole turn
        // deliverable even if the ack cadence is several times
        // slower than measured. Slow but complete beats fast with
        // the tail missing: the phone keeps recording until
        // stop_mic.
        private const val CAPTURE_FLUSH_CAP_MS = 30_000L
    }

    /**
     * UI observation (0.6.0-m4): the Activity renders this state when
     * it exists; the runtime keeps the latest values so a recreated
     * Activity paints correctly on bind. Callbacks arrive on runtime
     * threads; the Activity posts to its UI thread.
     */
    interface UiListener {
        fun onLog(text: String)
        fun onStatus(text: String)
        fun onTokenState(text: String)
        fun onMicState(text: String)
        fun onConfirmEnabled(enabled: Boolean)
        fun onBluetoothOff()
        fun onWifiState(text: String)
        fun onReply(text: String)
        /**
         * Own-turn transcript captured (early display):
         * arrives during the turn, before onReply; also
         * re-sent from presentReply when capture was late.
         * Cleared together with the reply bubble
         * (onReplyCleared).
         */
        fun onTranscript(text: String)
        /** Reply bubble cleared (0.16.2): voice start / chat switch. */
        fun onReplyCleared()
        fun onPttState(text: String)
        fun onHeadsetState(text: String)
        fun onHeadsetDetail(text: String)
        /** Accessibility-off prompt (0.11.4): main-screen notice. */
        fun onHeadsetA11yPrompt(show: Boolean)
        /** Recording meter (0.11.1): active, 0..1 level, elapsed. */
        fun onRecordingLevel(active: Boolean, fraction: Float, elapsedMs: Long)
        /** Avatar display (0.12.0): state-driven face. */
        fun onAvatarState(state: AvatarState)
        /** Server activity label changed (record 93). */
        fun onActivityLabel(label: String?)
        /** Headset plug state (0.13.0): top-left icon. */
        fun onHeadsetPlugged(plugged: Boolean)
        /** Chat history store changed (0.13.2 fetch). */
        fun onHistoryUpdated()
        /** Side-chat list imported (0.14.4). */
        fun onSideChatListUpdated()
        /** Queued sends waiting behind a turn (0.15.4). */
        fun onSendQueueChanged(count: Int)
        /** Alarm list changed (0.18.13): refresh summary/list. */
        fun onAlarmsChanged()
        /** Geofence list changed (0.18.17 invoke): refresh. */
        fun onGeofencesChanged()
        /** Alarm ringing started (entry) / stopped (null). */
        fun onAlarmRinging(entry: Alarm.Entry?)
        /** Chat badge set changed (0.20.21, stage 3). */
        fun onBadgesChanged()
        /** display.map invoke (0.20.36): open the map. */
        fun onDisplayMap(request: OsmMap.DisplayRequest)
        /** Pin armed for next voice memo (0.20.40). */
        fun onPinAttachChanged(armed: Boolean)
    }

    @Volatile var uiListener: UiListener? = null
    /** Fired on connection up/down (the service's notification text). */
    @Volatile var onConnectionChanged: ((Boolean) -> Unit)? = null
    @Volatile var statusText: String = "starting"
        private set
    @Volatile var tokenStateText: String = ""
        private set
    @Volatile var micStateText: String = ""
        private set
    @Volatile var confirmEnabled: Boolean = false
        private set
    @Volatile var wifiStateText: String = "未開始"
        private set
    /** Main-screen avatar label for the Wi-Fi state
     *  (record 83 #6); null while connected. */
    @Volatile var wifiMainLabelText: String? = null
        private set
    @Volatile var lastReplyText: String = ""
        private set
    /** Latest own-turn transcript for early display;
     *  bind-time copy, cleared with the reply bubble. */
    @Volatile var lastTranscriptText: String = ""
        private set
    @Volatile var pttStateText: String = ""
        private set
    @Volatile var headsetStateText: String = "イヤホンボタン: 未受信"
        private set
    /** Detail-view headset lines: plug / accessibility / wake lock. */
    @Volatile var headsetDetailText: String = ""
        private set
    /** 0.11.4: plugged in but accessibility off -> prompt. */
    @Volatile var headsetA11yPrompt: Boolean = false
        private set
    private val a11yPromptNotifier = AccessibilityPromptNotifier()
    /** Avatar display (0.12.0): inputs + current face. */
    /** Server activity label (record 93); null = none. */
    @Volatile var activityLabel: String? = null
        private set
    @Volatile var avatarState: AvatarState = AvatarState.DARK
        private set
    @Volatile private var avatarWifiUp = false
    /**
     * Record 83 #6: true only while a connect attempt is
     * actually in flight (WifiLinkState.Connecting). The
     * backoff wait (Reconnecting) and network-lost are
     * NOT connecting, so the face is dark instead of
     * WORKING "接続中…" for up to ~17 minutes.
     */
    @Volatile private var avatarWifiConnecting = false
    @Volatile private var avatarRecording = false
    @Volatile private var avatarSpeaking = false
    private val avatarHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Recompute + publish the avatar face; logs transitions. */
    private fun refreshAvatar() {
        val next = AvatarResolver.resolve(
            wifiUp = avatarWifiUp,
            recording = avatarRecording,
            waiting = memoTurnInFlight,
            speaking = avatarSpeaking,
            wifiConnecting = avatarWifiConnecting
        )
        if (next != avatarState) {
            avatarState = next
            log("avatar: state=${next.label}")
            uiListener?.onAvatarState(next)
        }
    }

    /**
     * Speaking face follows the TTS queue (0.13.7): on while an
     * utterance is active, off when the queue drains or is
     * flushed. The old estimated-duration timer under-counted
     * queued replies and cut the face mid-speech.
     */
    private fun updateSpeakingFace() {
        val speaking = speechQueue.activeId() != null
        if (speaking != avatarSpeaking) {
            avatarSpeaking = speaking
            refreshAvatar()
        }
    }

    fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var pairing: PairingSession
    @Volatile private var plaintextBlocked = false

    // BLE lifecycle lock (0.16.3, Gemini review 33 low item deferred
    // in 34): startBle / GATT table build / advertising start-stop-
    // flip / adapter-off teardown all mutate the fields below from
    // different threads (service start, worker, binder callbacks,
    // advScheduler, adapter-state receiver). They now serialize on
    // this lock; teardown stays synchronous on the receiver thread
    // (abortCapture first, never queued behind a worker flush) but
    // can no longer interleave with a half-built GATT table or a
    // half-started advertising run. Send paths only snapshot the
    // @Volatile refs and never take this lock while waiting, so a
    // paced send cannot delay teardown. Lock order: lifecycle ->
    // conns / pairing; nothing takes those and then this.
    //
    // Record 83 #12: the lock alone was not enough — checks of
    // started / server-open happened outside it (or not at all),
    // so a queued retryBle/REOPEN could re-open the GATT server
    // after stop(), and a queued write task could re-insert a
    // ConnState after teardown cleared the map (zombie connection,
    // wake lock never released). The started/serverOpen/generation
    // state now lives in BleLifecycleGate (Resilience.kt, unit
    // tested): every check-and-act below runs under its lock,
    // stop() closes the gate before anything else, and work queued
    // from a binder callback carries the generation it was queued
    // in. UI/status/wake-lock side effects stay outside the lock
    // (record 52) and re-validate where ordering matters.
    private val bleGate = BleLifecycleGate()
    private val bleLifecycleLock = bleGate.lock
    @Volatile private var bluetoothManager: BluetoothManager? = null
    @Volatile private var adapter: BluetoothAdapter? = null
    @Volatile private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile private var gattServer: BluetoothGattServer? = null
    // Sequential GATT table build (0.3.7): services are queued here in
    // order and added one at a time, chained from onServiceAdded; the
    // table is final (and advertising may start) only when the queue
    // drains. See 012-M2-GATT.md.
    @Volatile private var gattServiceQueue: List<Pair<String, BluetoothGattService>> = emptyList()
    @Volatile private var gattServiceIndex = 0
    @Volatile private var gattTableReady = false
    @Volatile private var txChar: BluetoothGattCharacteristic? = null
    @Volatile private var controlChar: BluetoothGattCharacteristic? = null
    @Volatile private var dataChar: BluetoothGattCharacteristic? = null
    @Volatile private var batteryChar: BluetoothGattCharacteristic? = null
    @Volatile private var nusTxChar: BluetoothGattCharacteristic? = null

    /**
     * Everything that belongs to ONE connection (0.4.0). The phone's
     * address is a fresh RPA per connection, and Android delivers the
     * callbacks of two connections interleaved — the setup connection's
     * DISCONNECTED can land after the operational connection's
     * CONNECTED. Up to 0.3.8 all of this lived in single globals, so
     * that late disconnect wiped the live connection's state and its
     * Control writes ("Enable push-to-talk", "Device session hello")
     * died with "no connection state". Now a disconnect removes only
     * its own address's state, and [connFor] creates state on demand so
     * a write whose CONNECTED callback was missed is still served.
     */
    private inner class ConnState(val device: BluetoothDevice) {
        val address: String get() = device.address
        @Volatile var subscribed = false
        @Volatile var controlSubscribed = false
        @Volatile var dataSubscribed = false
        @Volatile var nusSubscribed = false
        @Volatile var mtu = 23
        /**
         * Notifications fired on this connection whose
         * onNotificationSent has not arrived yet (0.5.2). Counted
         * per connection so a disconnect takes its pending count
         * with it instead of wedging a global counter; floored at
         * zero against late/duplicate callbacks.
         */
        val notifyOutstanding = AtomicInteger(0)
        /** The musegadgets protocol state for this connection. */
        val mg: MgConnection by lazy { newMgConnection(this) }
        /**
         * Which bearer this connection's Link-protocol conversation
         * runs on (0.3.5 tunnel). Latched by its first Link message and
         * never mixed afterwards: Link-service conversations answer on
         * Link TX (always chunk-framed); MG conversations answer on
         * Data — raw JSON in one notification when it fits, [0xFE]
         * chunk framing only as a fallback. Null until then.
         */
        @Volatile var linkTransport: LinkTransport? = null
        /** True once any Link-protocol message arrived on this connection. */
        @Volatile var hadLinkTraffic = false
        // RX chunk reassembly, one per bearer (sequences never interleave).
        val linkRx = ChunkReassembler("RX")
        val mgRx = ChunkReassembler("MG RX")
        /**
         * Raw-JSON accumulation for the MG tunnel: a tunneled message
         * over one write (provision_v2's envelope can be) may arrive as
         * bare JSON split across writes with no framing; bytes collect
         * here until a complete JSON object is present.
         */
        val mgJsonBuf = ByteArrayOutputStream()
    }

    private enum class LinkTransport { LINK, MG }

    /** Live connections by device address. */
    private val conns = LinkedHashMap<String, ConnState>()
    /** The most recently connected connection (PTT and the log mirror go here). */
    @Volatile private var activeConn: ConnState? = null
    /** The connection carrying the Link pairing conversation, if any. */
    @Volatile private var pairingConn: ConnState? = null

    /**
     * The state for [device], created on demand (see ConnState) —
     * but only while the BLE run that asked is still live
     * (record 83 #12). The insertion runs under the lifecycle
     * lock via [BleLifecycleGate.register], atomically against
     * the teardown/stop destroy that clears [conns] under the
     * same lock, so a task queued before teardown (stamped with
     * [expectedGeneration] at binder-callback time) can never
     * resurrect a zombie connection afterwards — not even after
     * a re-open, where serverOpen is true again. Null = refused;
     * the caller drops the callback/task.
     */
    private fun connFor(
        device: BluetoothDevice,
        expectedGeneration: Long? = null
    ): ConnState? = bleGate.register(expectedGeneration) {
        val addr = device.address
        synchronized(conns) {
            conns[addr] ?: ConnState(device).also { conns[addr] = it }
        }
    }

    /**
     * Is [conn] still the registered connection of the live
     * [generation]? Re-validation for side effects that must
     * stay outside the lifecycle lock (record 52): the
     * STATE_CONNECTED wake-lock acquire / status update.
     */
    private fun isConnLive(conn: ConnState, generation: Long): Boolean =
        bleGate.isGenerationLive(generation) &&
            synchronized(conns) { conns[conn.address] === conn }

    // Which advertisement payload is currently running (true = musegadgets).
    @Volatile private var advModeSetUp: Boolean? = null
    // Advertising rotation state (set-up devices alternate the Link setup
    // payload and the musegadgets payload on the single advertiser, like
    // the ESP32 reference; simultaneous when multiple advertisement is
    // supported). advGeneration invalidates stale scheduled flips.
    @Volatile private var multiAdvSupported: Boolean = false
    @Volatile private var advGeneration: Int = 0
    @Volatile private var advTurnLink: Boolean = true
    private val advScheduler = Executors.newSingleThreadScheduledExecutor()

    /**
     * Schedule on [advScheduler], tolerating a stop()
     * that shut it down first (record 83 low): the
     * advertising flip / Link timer call sites raced
     * service teardown and threw
     * RejectedExecutionException into binder/scheduler
     * threads. Returns null when dropped.
     */
    private fun scheduleAdv(
        delay: Long, unit: TimeUnit, task: () -> Unit
    ): ScheduledFuture<*>? = try {
        advScheduler.schedule(task, delay, unit)
    } catch (e: RejectedExecutionException) {
        log("advScheduler: task dropped (executor shut down)")
        null
    }

    // Live-set bookkeeping for the 0.3.4 fast-run rule: the code that
    // reacts to the setUp flip must know whether the Link set is on air
    // (leave it alone) and whether the musegadgets set already runs
    // (do not start it twice). Maintained by the set callbacks.
    @Volatile private var linkSetRunning: Boolean = false
    @Volatile private var mgSetRunning: Boolean = false

    // (0.3.3 removed an own-address-type selection block that was written
    // against AdvertisingSetParameters.OWN_ADDRESS_PUBLIC/RANDOM: those
    // constants and Builder.setOwnAddressType do not exist in the public
    // Android SDK at any API level — the advertising address type is
    // chosen by the Bluetooth stack, not by apps. See 007-M2-ADDR.md.)

    // TX flow control: sendChunked waits for onNotificationSent per chunk so
    // a fast burst cannot silently overrun the stack's notification queue
    // (a dropped middle chunk makes the peer's reassembly hang forever,
    // which is indistinguishable from a validation abort on its side).
    @Volatile private var notifyLatch: java.util.concurrent.CountDownLatch? = null
    // The connection the latch above belongs to: onNotificationSent
    // carries the device, so a callback for another connection must
    // not release this latch.
    @Volatile private var notifyLatchAddress: String? = null
    @Volatile private var lastNotifyStatus: Int = -1
    // Serializes notifyOne across its callers (the worker: Control,
    // setup TX, NUS mirror). The audio sender thread does not take
    // this lock; it paces itself on the outstanding counter (strict
    // ack pacing since 0.5.5, see captureSenderLoop) and pauses
    // while controlWaiting is raised. notifyOne waits for the
    // per-connection outstanding counters to drain before sending,
    // which keeps its latch release unambiguous (the 0.4.2
    // mirrorToNus lesson, generalized).
    private val notifyLock = Any()
    // Makes "set ch.value + fire notify" atomic across senders: the
    // stack reads the characteristic's value at notify time, and the
    // audio thread and the worker can both send on Data (audio vs
    // the MG-tunnel Link conversation), so an interleaved value swap
    // would put the wrong bytes on air.
    private val notifyFireLock = Any()
    // True while a notifyOne caller is draining/sending/waiting: the
    // audio sender pauses before its next batch so the outstanding
    // count can actually reach zero. Set under notifyLock (at most
    // one control sender raises it) and, since 0.5.5, also under
    // notifyFireLock, so an audio fire that checks it inside
    // fireNotify cannot slip a batch in between the raise and
    // notifyOne's drain check.
    @Volatile private var controlWaiting = false
    // Wait/notify for the ack waits (0.16.3, proposal 27 §3):
    // signalled after every state change a waiter checks —
    // onNotificationSent decrement, controlWaiting transitions,
    // capture abort, counter heals, teardown/disconnect. Waiters
    // re-check their condition inside the signal monitor, so no
    // wakeup can be lost between check and wait (NotifySignal).
    private val notifySignal = NotifySignal()

    private lateinit var suffix: String          // 6 uppercase hex, stable per install
    val deviceName: String get() = "MuseGadget-$suffix"
    val nodeId: String get() = "gadget-" + suffix.lowercase(Locale.US)

    // Synthetic persistent MAC, in the spirit of the Linux client's generated
    // identity (identity.py generates and stores a MAC). Android 9 will not
    // reveal the real Bluetooth address to apps. The format must match the
    // references exactly: lowercase hex, colon-separated (identity.py
    // validates its stored MAC against [0-9a-f]{2}(:[0-9a-f]{2}){5} and
    // esp32 identity.c formats s_mac with %02x). An earlier build used
    // uppercase ("02:00:5A:F1:11:26"), which no reference ever emits; the
    // Muse app plausibly rejects it when validating pairing_ready
    // (see 003-M1-DEBUG2.md). The last three bytes are the identity suffix, so
    // mac-without-colons ends with the six hex digits of node_id, digit for
    // digit including case, as the apps expect (linux/AGENTS.md, "Pairing").
    private val macAddress: String
        get() = "02:00:5a:" + suffix.lowercase(Locale.US).chunked(2).joinToString(":")
    private val deviceId: String get() = "hatch-link:$macAddress"

    private val worker = Executors.newSingleThreadExecutor()

    /**
     * Queue work on the worker, tolerating a stop() that shut
     * it down first (0.13.10): binder/receiver/UI entry points
     * racing service stop must drop the task, not throw
     * RejectedExecutionException into the caller.
     */
    private fun executeWorker(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (e: RejectedExecutionException) {
            log("worker: task dropped (executor shut down)")
        }
    }

    // ------------------------------------------------------------------ lifecycle (0.6.0-m4)
    //
    // The runtime lives in the foreground service (GadgetService), not
    // the Activity: screen-off and Activity death must not take the
    // BLE connection with them. start() is idempotent within a process
    // (the service may receive repeated start commands); a process
    // restart is a fresh run, with the same advertising-freeze
    // semantics an Activity restart had before.

    fun start() {
        // Record 83 #12: started lives in the BLE lifecycle
        // gate, flipped under the lifecycle lock, so stop()
        // and a racing startBle check it atomically.
        if (!bleGate.markStarted()) return
        suffix = loadOrCreateSuffix()
        pairing = PairingSession(
            nodeId = nodeId,
            deviceId = deviceId,
            mac = macAddress,
            firmwareVersion = VERSION,
            sdkTokenProvider = {
                pairingPrefs().getString("sdk_token", null)?.takeIf { it.isNotEmpty() }
            },
            log = { msg -> log(msg) }
        )
        // Registered on the service context: the Unihertz PTT broadcasts
        // must land with the screen off and no Activity alive.
        appContext.registerReceiver(pttReceiver, IntentFilter().apply {
            addAction("android.intent.action.PTT.down")
            addAction("android.intent.action.PTT.up")
        })
        // W4: an adapter restart (off/on in Settings, stack crash)
        // destroys the GATT server, connections and advertising
        // sets; without this receiver the app held the dead objects
        // and never re-advertised (2026-12-13 16:26).
        appContext.registerReceiver(
            adapterStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        )
        // W4: follow Wi-Fi availability so the Noise session
        // reconnects promptly when the network returns instead of
        // sleeping out its backoff, and is marked down at once
        // when the network goes away.
        registerNetworkCallback()
        // Issue #1: follow preferred-TTS-engine switches
        // for the whole service lifetime, not just while
        // the Activity is resumed: replies can be spoken
        // screen-off, and a switch then must rebind too.
        registerTtsSynthObserver()
        startHeadset()
        startBtShutter()
        // Badge LED (0.20.21): re-post / clear the LED
        // notification from the persisted badge set so a
        // restart neither loses nor strands it.
        syncBadgeNotification()
        log(AecProbe.availabilityLog(aecAvailability()))
        log("app started; identity suffix=$suffix name=$deviceName node=$nodeId")
        log("device identity: device_id=$deviceId mac=$macAddress")
        log("device_info payload: ${buildDeviceInfo()}")
        // 0.13.0: last reply survives restart via chat history.
        lastReplyText = chatHistory().lastOrNull()?.reply ?: ""
        refreshTokenState()
        refreshMicState()
        refreshPttState()
        log("PTT receiver registered (PTT.down confirms a pairing prompt)")
        executeWorker {
            cryptoSelfTest()
            // lc3-kotlin: warm the encoder's JIT/tables off the audio
            // path (no baseline profile in the manual build), so the
            // first PTT frame is not the slow one.
            val t0 = System.currentTimeMillis()
            try {
                Lc3.warmUp()
                log("lc3 warmUp done in ${System.currentTimeMillis() - t0} ms")
            } catch (e: Exception) {
                log("lc3 warmUp failed: ${e.message}")
            }
        }
        // W3 residency: bring the Wi-Fi session up with the service
        // when already provisioned and on a network; the supervisor
        // keeps it up from there. Provisioning later also starts it
        // (handleProvision), as does the manual button.
        if (isSetUp() && isOnWifiNetwork()) {
            wifiSession.start("service start")
            refreshWifiDisplay()
        }
        // Warm Android's scan cache so a later wifi_scan can
        // answer with real SSIDs (0.10.1); throttling-safe, the
        // result is only ever read from cache.
        triggerWifiScan("service start")
        // Geofence reminders (0.18.12): resume monitoring
        // enabled areas (boot / sticky restart included;
        // BootReceiver starts this service, state is in
        // ui prefs). No enabled area = no subscription.
        // start() also clears the record 83 #7 stopped
        // guards on both location paths.
        locationFetcher.start()
        geofenceMonitor.start()
        // REON Tag monitoring (0.18.15): resume only if
        // the owner enabled it in settings (default off).
        reonTagMonitor.refresh()
        // Alarms (0.18.13): re-arming stored alarms is
        // deliberately NOT done here (record 83 #14-1).
        // start() runs from GadgetService.onCreate, before
        // onStartCommand delivers a cold-start alarm fire:
        // rescheduling first would re-arm the firing id
        // (past time = immediate second fire) or prune it
        // as stale on a >15 min delay, silencing it. The
        // service calls rescheduleAlarms() from
        // onStartCommand, after onAlarmFired() has taken
        // the firing entry out of the registry.
        // Permission gating lives in the Activity (it owns the dialogs);
        // by the time the service starts they are granted, and on a
        // START_STICKY restart they persist. Advertising needs no
        // location permission on Android 9, and a missing mic only
        // degrades PTT to signalling, so BLE starts either way.
        startBle()
    }

    fun stop() {
        // Record 83 #12: close the lifecycle gate FIRST,
        // atomically under the lifecycle lock (started=false,
        // serverOpen=false, generation bumped). A retryBle /
        // adapter REOPEN / write task queued on the worker
        // that runs at any later point in this teardown is
        // refused by the gate instead of re-opening the GATT
        // server or resurrecting a connection after the
        // destroy below; one already holding the lock (mid
        // startBle) finishes first and is closed by the
        // destroy. The worker/advScheduler shutdown at the
        // end is then just executor cleanup, not the guard.
        if (!bleGate.markStopped()) return
        // Before the TTS shutdown below, so a synth-change
        // callback cannot rebind (recreate) an engine on a
        // stopping runtime (issue #1).
        unregisterTtsSynthObserver()
        stopCapture(flush = false)
        stopMemoCapture(send = false)
        // Drop queued sends and any pending single-shot
        // location fix (0.16.1 review #3/#5): nothing may
        // send or keep GPS alive after stop().
        val droppedSends = synchronized(sendQueueLock) {
            val dropped = sendQueue.clearItems()
            memoTurnInFlight = false
            dropped
        }
        notifySendQueue()
        // External input paths first (record 83 #7):
        // Wi-Fi session and BLE GATT/advertising close
        // before the location paths stop, so a geofence.set
        // / device.location invoke landing during teardown
        // cannot re-subscribe GPS/network after
        // locationFetcher/geofenceMonitor have stopped.
        // Their stopped guards cover invokes already in
        // flight past this point.
        wifiSession.stop()
        stopAllAdvertising()
        advScheduler.shutdownNow()
        // Same state destruction as adapter-off teardown
        // (record 83 #12): connections/active/pairing refs
        // are cleared too — stop() used to leave them, so
        // isConnected() stayed true on a stopped runtime.
        synchronized(bleLifecycleLock) { destroyBleStateLocked() }
        notifySignal.signal()
        locationFetcher.stop()
        geofenceMonitor.stop()
        // Queued geofence fires dropped by this stop
        // re-arm for the next start (#17); after
        // monitor stop so the save cannot re-subscribe.
        rearmDroppedGeofences(droppedSends, "service stop")
        reonTagMonitor.stop()
        // Scheduled alarms stay armed across stop() (they
        // revive the service via AlarmReceiver); only the
        // ringing itself ends with the service, queue
        // included (no advancing to a waiting alarm on a
        // stopping service, #14-2).
        stopAlarmRinging("service stop", advance = false)
        synchronized(ttsLock) {
            speechQueue.clear()
            speechWatchdog?.let { avatarHandler.removeCallbacks(it) }
            speechWatchdog = null
            cancelTtsInitWatchdogLocked()
            cancelTtsFallbackRecoveryLocked()
            ttsFallbackFor = null
            ttsPreferredStopped = null
            ttsManualPending = null
            ttsManualPrevVoices = null
            try { tts?.shutdown() } catch (e: Exception) { /* ignore */ }
            sanottsEngine?.stop()
            tts = null
            ttsReady = false
            jaVoiceNames = emptyList()
            jaVoicesKnown = false
            systemTtsEngineName = null
        }
        try { appContext.unregisterReceiver(pttReceiver) } catch (e: Exception) { /* ignore */ }
        try { appContext.unregisterReceiver(adapterStateReceiver) } catch (e: Exception) { /* ignore */ }
        unregisterNetworkCallback()
        stopBtShutter()
        stopHeadset()
        releaseWakeLock()
        worker.shutdownNow()
    }

    /** Screen-tap pairing confirmation (the PTT key is the other path). */
    fun confirmFromUi() {
        // doConfirm sends (sendChunked -> notifyOne waits on a latch
        // and sleeps between chunks); it must not run on the UI
        // thread, and it must not race the PTT path's use of the
        // shared notify latch — hence the worker, like the PTT path.
        executeWorker { doConfirm("screen tap") }
    }

    /** Re-check BLE after the user enabled Bluetooth from the Activity. */
    fun retryBle() {
        executeWorker { startBle() }
    }

    fun isConnected(): Boolean = synchronized(conns) { conns.isNotEmpty() }

    // Wake lock (0.6.0-m4): held while a connection is live so CPU
    // sleep cannot stall ack pacing or capture mid-turn. Released on
    // the last disconnect — advertising alone does not hold it, so an
    // idle, disconnected gadget still lets the Atom sleep. The BLE
    // controller keeps the link itself; this only keeps our threads
    // schedulable. Battery cost is bounded by connection time, which
    // is exactly when the gadget is in use.
    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AtomGadget:connection")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire()
                log("wake lock acquired (connection live)")
            }
        } catch (e: Exception) {
            log("wake lock acquire failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                log("wake lock released (no live connection)")
            }
        } catch (e: Exception) { /* ignore */ }
    }

    /**
     * Memo-path wake lock release (review #2): the lock is shared
     * with the BLE connection hold, so only release when nothing
     * else needs it — no live BLE connection, no memo recording,
     * no memo turn awaiting its reply. Checked at execution time,
     * not schedule time, so a turn/connection that started during
     * the delay is never cut off.
     */
    private fun releaseWakeLockIfIdle() {
        if (!isConnected() && memoCapture == null && !memoTurnInFlight && sendQueueCount() == 0) {
            releaseWakeLock()
        }
    }

    private fun scheduleWakeLockRelease() {
        if (scheduleAdv(30, TimeUnit.SECONDS) {
                releaseWakeLockIfIdle()
            } == null
        ) {
            releaseWakeLockIfIdle()
        }
    }


    // ------------------------------------------- adapter recovery (W4)
    //
    // An adapter restart destroys the GATT server, every
    // connection, and the advertising sets with their RPAs,
    // whether the app acts or not. Before W4 nothing listened, so
    // the runtime kept dead objects (gattServer != null blocked
    // startBle) and advertising never came back (2026-12-13
    // 16:26, during settings work). Now STATE_OFF tears our state
    // down to match reality and STATE_ON re-opens GATT +
    // advertising via the normal startBle path.
    //
    // Freeze-rule reasoning (011-M2-FREEZE.md): the freeze exists
    // because changing the advertising configuration mid-run
    // re-rolls the running sets' RPAs and breaks the phone's CDM
    // reconnect to the recorded address. After an adapter restart
    // there is no running set and no RPA left to protect — the
    // recorded address is dead regardless, and recovery is the
    // same delete -> re-add a process restart needs. Re-opening
    // is therefore a new run, exactly like an app restart:
    // startAdvertising re-reads isSetUp() and brings up the full
    // configuration for that state, frozen from then on.

    /** An OFF (or off-at-start) whose ON has not been handled yet. */
    @Volatile private var adapterWasOff = false

    private val adapterStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(
                BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
            )
            val bleRunning = gattServer != null || isConnected() ||
                linkSetRunning || mgSetRunning
            val action = W4Policy.adapterAction(state, bleRunning, adapterWasOff)
            log(
                "bluetooth adapter state=$state " +
                    "(${adapterStateName(state)}); action=$action " +
                    "bleRunning=$bleRunning"
            )
            // REON scan follows the adapter (record 83
            // #18): off ends the window at once instead
            // of leaving scanning=true to swallow kicks,
            // on resumes without waiting out the pause.
            when (state) {
                BluetoothAdapter.STATE_OFF,
                BluetoothAdapter.STATE_TURNING_OFF ->
                    reonTagMonitor.onBluetoothOff()
                BluetoothAdapter.STATE_ON ->
                    reonTagMonitor.onBluetoothOn()
            }
            when (action) {
                W4Policy.AdapterAction.TEARDOWN -> teardownBleForAdapterOff()
                W4Policy.AdapterAction.REOPEN -> {
                    adapterWasOff = false
                    // startBle on the worker, like retryBle; the
                    // sequential GATT chain then re-advertises.
                    try {
                        worker.execute {
                            // Record 83 #12: do NOT hold the
                            // lifecycle lock across teardown +
                            // reopen — teardown's UI/status/
                            // wake-lock side effects must run
                            // outside it (record 52). Atomicity
                            // against a racing startBle/teardown/
                            // stop comes from the gate guards
                            // inside each step instead: teardown
                            // destroys under the lock, startBle
                            // refuses when stopped / a server is
                            // already present / the adapter went
                            // off again in between.
                            log("bluetooth adapter on; re-opening GATT + advertising (new run)")
                            // STATE_OFF may have been missed: stale
                            // objects would make startBle() return
                            // at its guard and recovery would never
                            // happen (review #9). Tear down first.
                            val stale = synchronized(bleLifecycleLock) {
                                gattServer != null
                            }
                            if (stale) {
                                log("bluetooth adapter on; stale GATT server present; tearing down first")
                                teardownBleForAdapterOff()
                                adapterWasOff = false
                            }
                            startBle()
                        }
                    } catch (e: Exception) {
                        log("adapter recovery start failed: ${e.message}")
                    }
                }
                W4Policy.AdapterAction.NONE -> Unit
            }
        }
    }

    private fun adapterStateName(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "OFF"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
        BluetoothAdapter.STATE_ON -> "ON"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
        else -> "unknown"
    }

    /**
     * STATE_OFF cleanup, synchronous on the receiver thread so a
     * capture abort is not queued behind a worker flush: abort
     * any capture, drop every connection's state, forget the
     * (dead) GATT server / characteristics / advertising sets.
     * The state destruction itself runs under [bleLifecycleLock]
     * (0.16.3) so it cannot interleave with worker/binder/
     * scheduler lifecycle work. The next STATE_ON rebuilds from
     * startBle.
     */
    private fun teardownBleForAdapterOff() {
        adapterWasOff = true
        val dying = capture
        abortCapture(null, "bluetooth adapter off")
        // Cleanup joins + toggle reset on the worker, like the
        // BLE-disconnect path (0.13.10, review #5): without the
        // queued stop, capture stayed non-null forever (recorder
        // unreleased, avatar stuck RECORDING, later BLE capture
        // refused), and a toggle recording left headsetToggle
        // recording=true so the next click was swallowed as a
        // STOP. Reset only, no send: the connection is dead.
        executeWorker {
            resetToggleAfterBleLoss("bluetooth adapter off")
            if (dying != null) stopCaptureSession(dying, flush = false)
        }
        // State destruction under the lifecycle lock (0.16.3):
        // synchronous on the receiver thread so the abort above is
        // never queued behind a worker flush, but atomic against
        // startBle / GATT chain / advertising flips / connFor
        // registrations running on the worker, binder and
        // scheduler threads. UI/status/wake-lock side effects
        // stay outside the lock (record 52).
        val dropped = synchronized(bleLifecycleLock) {
            destroyBleStateLocked()
        }
        // Wake ack waiters: their link is gone (dataChar null,
        // counters dropped with the connections).
        notifySignal.signal()
        refreshConfirmUi()
        // Idle-checked: a Wi-Fi memo turn may still hold the lock.
        releaseWakeLockIfIdle()
        onConnectionChanged?.invoke(false)
        updateStatus("bluetooth off")
        log(
            "bluetooth adapter off: BLE state torn down " +
                "(connections dropped=$dropped); will re-open on STATE_ON"
        )
    }

    /**
     * Destroy every piece of BLE run state. Caller holds
     * [bleLifecycleLock]. Shared by adapter-off teardown and
     * stop() (record 83 #12) so the two cannot drift: the gate
     * closes and its generation bumps (queued binder work from
     * this run is refused from here on, even after a re-open),
     * connections and their active/pairing refs are dropped,
     * advertising bookkeeping is invalidated, and the GATT
     * server/characteristics are forgotten. Returns how many
     * connections were dropped. Side effects (UI/status/wake
     * lock) are the caller's, outside the lock.
     */
    private fun destroyBleStateLocked(): Int {
        bleGate.markServerClosed()
        val dropped = synchronized(conns) {
            val count = conns.size
            conns.clear()
            count
        }
        activeConn = null
        pairingConn = null
        advGeneration++ // invalidate rotation flips + adv callbacks
        advModeSetUp = null
        linkSetRunning = false
        mgSetRunning = false
        advLinkCallback = null
        advMgCallback = null
        advertiser = null
        gattTableReady = false
        gattServiceQueue = emptyList()
        gattServiceIndex = 0
        try { gattServer?.close() } catch (e: Exception) { /* ignore */ }
        gattServer = null
        txChar = null
        controlChar = null
        dataChar = null
        batteryChar = null
        nusTxChar = null
        // PairingSession methods are @Synchronized internally;
        // resetting here also orders it against a reopen.
        // (Guarded: stop() can reach here if start() died
        // before pairing was created.)
        if (::pairing.isInitialized) pairing.reset()
        plaintextBlocked = false
        return dropped
    }

    // ------------------------------------------- network follow (W4)
    //
    // ConnectivityManager callback for Wi-Fi transports. When the
    // last Wi-Fi network goes away the Noise session is marked
    // down at once (socket closed, not discovered at ping
    // timeout); when Wi-Fi (re)appears and the session is down,
    // the supervisor is woken out of its backoff or restarted if
    // it had given up. The backoff schedule itself is unchanged.
    // Transitions log screen/idle state so doze and screen-off
    // behaviour is observable in the log after the fact.

    private var connectivityManager: ConnectivityManager? = null
    /** Live Wi-Fi networks; a roam overlaps old and new. */
    private val wifiNetworks = mutableSetOf<Network>()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val first = synchronized(wifiNetworks) {
                wifiNetworks.add(network)
                wifiNetworks.size == 1
            }
            // A callback racing service stop must not
            // resurrect the session (record 83 #6).
            if (!bleGate.started) return
            val action = W4Policy.networkAction(
                available = true,
                setUp = isSetUp(),
                supervisorRunning = wifiSession.isRunning(),
                sessionUp = wifiSession.isUp(),
                // Auth / no-credentials exit: only a manual
                // start respawns (record 83 #6).
                manualRestartOnly =
                    wifiSession.isManualRestartOnly()
            )
            log(
                "net: Wi-Fi available (first=$first, ${powerStateText()}); " +
                    "session action=$action"
            )
            when (action) {
                W4Policy.NetworkAction.START ->
                    wifiSession.start("wifi available")
                W4Policy.NetworkAction.WAKE ->
                    if (!wifiSession.wake("wifi available") &&
                        // The supervisor may have exited on
                        // auth between the policy check and
                        // wake(); that exit is manual-restart
                        // only, so no fallback start.
                        !wifiSession.isManualRestartOnly()
                    ) {
                        wifiSession.start("wifi available")
                    }
                else -> Unit
            }
            // Record 83 #6: refresh the face + summaries on
            // network return even when the state itself did
            // not change (deduped publish, already up, or
            // manual-restart-only NONE) — previously the
            // avatar could sit dark until the first attempt
            // of the restarted supervisor finished.
            refreshWifiDisplay()
        }

        override fun onLost(network: Network) {
            val empty = synchronized(wifiNetworks) {
                wifiNetworks.remove(network)
                wifiNetworks.isEmpty()
            }
            log(
                "net: Wi-Fi lost (last=$empty, ${powerStateText()})"
            )
            if (empty) wifiSession.markNetworkLost()
        }
    }

    private fun powerStateText(): String = try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        "screen=${if (pm.isInteractive) "on" else "off"} " +
            "idleMode=${pm.isDeviceIdleMode}"
    } catch (e: Exception) {
        "power state unknown"
    }

    private fun registerNetworkCallback() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            connectivityManager = cm
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build(),
                networkCallback
            )
            log("net: Wi-Fi network callback registered")
        } catch (e: Exception) {
            log("net: network callback registration failed: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) { /* ignore */ }
        connectivityManager = null
        synchronized(wifiNetworks) { wifiNetworks.clear() }
    }

    private fun hasMicPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshMicState() {
        micStateText = if (hasMicPermission()) {
            "マイク権限: 許可済み（PTT音声 LC3）"
        } else {
            "マイク権限: 未許可（PTTはシグナリングのみ）"
        }
        uiListener?.onMicState(micStateText)
    }


    private fun pairingPrefs() = appContext.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    /**
     * One-shot on-device check of the JCA pieces Pairing.kt relies on
     * (P-256 keygen, ECDH normalization, HKDF, AES-GCM record roundtrip),
     * so a provider quirk on this Android 9 build shows up in the log at
     * startup instead of mid-handshake. Logs only ok/fail and lengths.
     */
    private fun cryptoSelfTest() {
        try {
            val a = PairingCrypto.generateKeyPair()
            val b = PairingCrypto.generateKeyPair()
            val pubA = PairingCrypto.publicPointBytes(a.public as java.security.interfaces.ECPublicKey)
            val pubB = PairingCrypto.publicPointBytes(b.public as java.security.interfaces.ECPublicKey)
            val secretA = PairingCrypto.ecdh(
                a.private as java.security.interfaces.ECPrivateKey,
                PairingCrypto.publicFromPointBytes(pubB)
            )
            val secretB = PairingCrypto.ecdh(
                b.private as java.security.interfaces.ECPrivateKey,
                PairingCrypto.publicFromPointBytes(pubA)
            )
            if (!secretA.contentEquals(secretB)) throw IllegalStateException("ECDH mismatch")
            val nonce = ByteArray(16) { it.toByte() }
            val th = PairingCrypto.sha256("self-test".toByteArray(Charsets.UTF_8))
            val keys = PairingCrypto.deriveSessionKeys(secretA, nonce, nonce, th)
            val plain = "{\"type\":\"status\",\"status\":\"self_test\"}"
            val (ct, tag) = PairingCrypto.gcmEncrypt(
                keys.txKey, plain.toByteArray(Charsets.UTF_8),
                PairingCrypto.DIR_FROM_DEVICE, 0, keys.sessionIdB64
            )
            val opened = PairingCrypto.gcmDecrypt(
                keys.txKey, ct, tag, PairingCrypto.DIR_FROM_DEVICE, 0, keys.sessionIdB64
            )
            if (String(opened, Charsets.UTF_8) != plain) throw IllegalStateException("GCM roundtrip mismatch")
            log("crypto self-test: OK (ecdh ${secretA.size} bytes, record roundtrip ok)")
        } catch (e: Exception) {
            log("crypto self-test: FAILED (${e.javaClass.simpleName}: ${e.message})")
        }
        vectorKat()
    }

    /**
     * Known-answer test: run the published community_v5 vector
     * (esp32/tests/vectors/link_pairing_v5.json) through PairingSession on
     * this device's JCA provider. The JVM vector test proves the code; this
     * proves Android 9's Conscrypt derives the same ECDH secret, transcript
     * hash and session_id for the published inputs. session_id is the one
     * pairing_ready value that cannot be verified from the wire, so if the
     * phone ever silently aborts after pairing_ready, this line is the
     * evidence that clears (or convicts) the on-device key schedule.
     */
    private fun vectorKat() {
        try {
            val devicePriv = KeyFactory.getInstance("EC").generatePrivate(
                ECPrivateKeySpec(
                    BigInteger(
                        "0000000000000000000000000000000000000000000000000000000000000002", 16
                    ),
                    PairingCrypto.ecParams
                )
            ) as ECPrivateKey
            val devicePub = PairingCrypto.publicFromPointBytes(
                B64Url.decode("BHzyexiNA09-ilI4AwS1GsPAiWnid_IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E")
            )
            val mobilePub = PairingCrypto.publicFromPointBytes(
                B64Url.decode("BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU")
            )
            val ecdh = PairingCrypto.ecdh(devicePriv, mobilePub)
            val ecdhHex = ecdh.joinToString("") { "%02x".format(it) }
            if (ecdhHex != "7cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978") {
                log("vector KAT: ECDH MISMATCH got $ecdhHex")
                return
            }
            val deviceNonce = B64Url.decode("EBESExQVFhcYGRobHB0eHw")
            val session = PairingSession(
                nodeId = "homelink-000001",
                deviceId = "hatch-link:02:00:00:00:00:01",
                mac = "02:00:00:00:00:01",
                firmwareVersion = "1.0.0",
                policy = PairingCrypto.POLICY_BUTTON,
                keyPairFactory = { KeyPair(devicePub, devicePriv) },
                randomBytes = { deviceNonce.copyOf() }
            )
            val hello = "{\"action\":\"pairing_client_hello\",\"version\":5," +
                "\"mobile_pub\":\"BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU\"," +
                "\"mobile_nonce\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"pairing_auth\":\"none\",\"pairing_policy\":\"confirm_press\"}"
            val ready = MiniJson.parseObject(session.handleClientHello(hello))
            val sidOk = ready["session_id"] == "9ZhHd6Rbkqedw5ffaHFDBA"
            val thOk = ready["transcript_hash"] == "4JPG41T-py33iUwUikEuwGB9fRWtuCVZ487wR9rmf_0"
            log(
                "vector KAT (community_v5): ecdh=ok" +
                    " session_id=${if (sidOk) "ok" else "MISMATCH " + ready["session_id"]}" +
                    " transcript_hash=${if (thOk) "ok" else "MISMATCH"}"
            )
        } catch (e: Exception) {
            log("vector KAT: FAILED (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    private fun refreshTokenState() {
        val token = pairingPrefs().getString("sdk_token", null)
        // Summary only (length, never the value), in the
        // same shape as the other settings rows (0.18.11).
        tokenStateText =
            ConnectionSettings.tokenSummary(token?.length)
        uiListener?.onTokenState(tokenStateText)
    }

    private fun refreshConfirmUi() {
        confirmEnabled = pairing.awaitingConfirmation
        uiListener?.onConfirmEnabled(confirmEnabled)
    }

    fun storeSdkToken(value: String, source: String) {
        // The token value is never logged; only the fact and its length.
        pairingPrefs().edit().putString("sdk_token", value).apply()
        log("sdk_token stored from $source (len=${value.length})")
        refreshTokenState()
    }

    // The Atom's side PTT key: Unihertz broadcasts PTT.down / PTT.up while the
    // "Use of PTT key" smart-assistant setting is on (verified in Phase 0).
    // While a pairing prompt waits, a press confirms it, like the reference
    // firmware's button. Once set up, the same key is the gadget's
    // push-to-talk: down asks for the VM session and signals the turn,
    // up ends it (MgConnection.pttDown / pttUp).
    private val pttReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "android.intent.action.PTT.down" -> {
                    log("PTT down broadcast received")
                    recordPttSeen()
                    onPttDown("PTT key")
                }
                "android.intent.action.PTT.up" -> {
                    log("PTT up broadcast received")
                    recordPttSeen()
                    onPttUp()
                }
            }
        }
    }

    // Turn ownership (0.11.2). The side PTT key is hold-to-talk;
    // the headset center button is click-to-toggle because
    // holding it mutes the headset mic (036-HEADSET-PTT.md).
    // All three fields are touched only on the worker thread,
    // serialized with turn start/stop (review #7 pattern).
    private val headsetToggle = HeadsetToggleMachine()
    /** Side-PTT hold turn in progress (down seen, up pending). */
    private var pttTurnActive = false
    /**
     * A side-PTT press that ended a toggle recording must not
     * also end a turn on its release: the matching PTT-up is
     * swallowed once.
     */
    private var suppressNextPttUp = false

    /**
     * The side-PTT-down path. While a pairing prompt waits, a
     * press confirms it. During a headset-toggle recording, a
     * PTT press ends+sends that recording (and its release is
     * swallowed, see [suppressNextPttUp]) — pressing the big
     * red key is the instinctive "stop" and must not start a
     * second turn over the toggle one. Otherwise it starts a
     * hold-to-talk turn. recordPttSeen stays broadcast-only: a
     * headset press must not mask a Unihertz PTT-setting
     * rollback.
     */
    private fun onPttDown(confirmSource: String) {
        if (ringingAlarm != null) {
            // PTT stops a ringing alarm (plan §2) and does
            // not also start a turn; swallow the release.
            executeWorker {
                stopAlarmRinging("PTT press")
                suppressNextPttUp = true
            }
            return
        }
        if (pairing.awaitingConfirmation) {
            executeWorker { doConfirm(confirmSource) }
            return
        }
        executeWorker {
            if (headsetToggle.recording) {
                endToggleTurn("side PTT press", beep = true)
                suppressNextPttUp = true
            } else {
                pttTurnActive = true
                startTurn("PTT key")
            }
        }
    }

    /** The side-PTT-up path; see [onPttDown]. Worker-serialized. */
    private fun onPttUp() {
        executeWorker {
            if (suppressNextPttUp) {
                suppressNextPttUp = false
                log("PTT up: swallowed (press ended a toggle recording)")
                return@executeWorker
            }
            val wasActive = pttTurnActive
            pttTurnActive = false
            // Only a down that started a turn ends one. An up
            // whose down was a pairing confirm (or that arrives
            // during a headset-toggle recording) must not stop
            // a turn it does not own.
            if (wasActive) endTurn()
        }
    }

    /**
     * Start one voice turn (worker thread): Wi-Fi voice memo
     * when the session is up, otherwise the BLE LC3 turn.
     * Returns whether a turn actually started, so the headset
     * toggle can roll back on failure. Pairing confirmation
     * is the callers' business, checked before this.
     */
    private fun startTurn(source: String): Boolean {
        // Pressing PTT interrupts queued speech (0.13.7): the
        // user is talking now, stale replies must not talk over
        // the recording or pile up behind it.
        flushSpeechQueue("PTT press")
        if (isSetUp() && wifiSession.isUp() && hasMicPermission()) {
            // W3 routing: Wi-Fi session up -> voice memo;
            // otherwise the BLE LC3 path below, unchanged.
            startMemoCapture()
            // Clear only once capture actually started
            // (0.16.2): a failed press keeps the last reply.
            if (memoCapture != null) clearReplyBubble("voice input")
            return memoCapture != null
        }
        if (isSetUp()) {
            val conn = activeConn
            if (conn == null) {
                log("$source: no live connection; the press is not signalled")
                return false
            }
            conn.mg.pttDown()
            clearReplyBubble("voice input")
            return true
        }
        log("$source: not set up; press ignored")
        return false
    }

    /** End the running turn and send it (worker thread). */
    private fun endTurn() {
        if (memoCapture != null) {
            stopMemoCapture(send = true)
        } else if (isSetUp()) {
            activeConn?.mg?.pttUp()
        }
    }

    // ------------------------------------------------- PTT setting rollback (W4)
    //
    // The Unihertz "Use of PTT key" setting (Settings > Smart
    // Assistant > Shortcut settings) has been observed reverting
    // to Zello, after which the PTT broadcasts simply stop. There
    // is no app-readable API for that vendor setting — no public
    // Settings key, and watching for a Zello launch would need
    // usage-stats access we should not request — so the setting
    // itself is not detectable from here. What IS detectable is
    // absence: the last broadcast seen, persisted as
    // elapsedRealtime (ms since boot) so "not seen since this
    // boot" survives process death and is distinguishable from a
    // previous boot's value (W4Policy.pttSeenThisBoot). The main
    // screen shows it, with a warning while set up but unseen.

    private fun currentBootCount(): Int = try {
        Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT)
    } catch (e: Exception) {
        -1
    }

    private fun recordPttSeen() {
        appContext.getSharedPreferences("ptt_state", Context.MODE_PRIVATE).edit()
            .putLong("last_ptt_elapsed_ms", SystemClock.elapsedRealtime())
            .putLong("last_ptt_wall_ms", System.currentTimeMillis())
            .putInt("last_ptt_boot_count", currentBootCount())
            .apply()
        refreshPttState()
    }

    /** Recompute the main-screen PTT line (Activity calls on resume). */
    fun refreshPttState() {
        val prefs = appContext.getSharedPreferences("ptt_state", Context.MODE_PRIVATE)
        val lastElapsed = prefs.getLong("last_ptt_elapsed_ms", 0L)
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastBoot = prefs.getInt("last_ptt_boot_count", -1)
        val nowBoot = currentBootCount()
        pttStateText = when {
            W4Policy.pttSeenThisBoot(lastElapsed, nowElapsed, lastBoot, nowBoot) -> {
                val wall = prefs.getLong("last_ptt_wall_ms", 0L)
                val at = synchronized(logLines) { timeFmt.format(Date(wall)) }
                "PTT: 最終受信 $at"
            }
            W4Policy.pttWarning(isSetUp(), lastElapsed, nowElapsed, lastBoot, nowBoot) ->
                "⚠ PTT未受信（起動後）: PTTキー設定を確認"
            else -> "PTT: 未受信（起動後）"
        }
        uiListener?.onPttState(pttStateText)
    }

    // ------------------------------------------------- headset button (0.10.2-0.11.0)
    //
    // Can a wired headset button replace the side PTT key? That
    // needs ACTION_DOWN/ACTION_UP to reach us. Spikes answered:
    // MediaSession routing is dead on this device (0.10.2 PAUSED
    // and 0.10.3 PLAYING+focus both received zero events; the
    // foreground window got KEYCODE_HEADSETHOOK and long-press
    // opened the system assist app-selection). The
    // AccessibilityService key filter (0.10.4, HeadsetKeyService)
    // captures clean DOWN/UP pairs screen-on and consumes them,
    // blocking assist. Screen-off delivered nothing: CPU asleep,
    // no wake lock held (5 presses, zero events).
    //
    // Production wiring (0.11.0): while a wired headset is
    // plugged in AND the accessibility service is enabled, hold
    // a dedicated PARTIAL_WAKE_LOCK so screen-off presses are
    // delivered. 0.11.0 routed center-button DOWN/UP through
    // the exact PTT path, but holding the button mutes the
    // headset mic (measured 0.11.1: silentChunks=98% held, side
    // PTT normal), so 0.11.2 makes it click-to-toggle instead:
    // a click (decided on UP, mic unmuted) starts the turn,
    // the next click ends+sends, with beeps for screen-off
    // use. The MediaSession claim route proved dead and was
    // removed in 0.13.0; the PTT gate still ignores every
    // non-accessibility source. See 035-HEADSET-SPIKE.md,
    // 036-HEADSET-PTT.md and 038-UI-REDESIGN.md.

    private val headsetTracker = HeadsetPressTracker()
    /** Serializes tracker + gate decision across event sources. */
    private val headsetKeyLock = Any()

    // Plug state + dedicated wake lock (0.11.0). Separate from
    // the connection/turn wakeLock above: that one is released
    // when idle, this one is held for exactly as long as a
    // headset is plugged in and the button can be captured.
    // Reference-counted=false with isHeld guards, like the
    // connection lock; all transitions under headsetPlugLock.
    private val headsetPlugLock = Any()
    /** Read by the UI for the top-left headset icon (0.13.0). */
    @Volatile var headsetPlugged = false
        private set
    @Volatile private var headsetMicPresent = false
    private var headsetWakeLock: PowerManager.WakeLock? = null

    /**
     * ACTION_HEADSET_PLUG is sticky: registering immediately
     * delivers the current state, and later plug/unplug events
     * follow. Extras: state 1=plugged/0=unplugged,
     * microphone 1=mic present.
     */
    private val headsetPlugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_HEADSET_PLUG) return
            val plugged = HeadsetPlug.pluggedFromPlugState(
                intent.getIntExtra("state", 0)
            )
            val mic = HeadsetPlug.micFromPlugExtra(
                intent.getIntExtra("microphone", 0)
            )
            onHeadsetPlugChanged(plugged, mic, "plug broadcast")
        }
    }

    /**
     * Plug state from the audio device list (0.11.0); null when
     * the check itself failed, so callers can tell "unplugged"
     * from "unknown" and not act on the latter (0.13.10).
     */
    private fun detectHeadsetPlugged(): Pair<Boolean, Boolean>? {
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE)
                as? AudioManager ?: return null
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val wired = devices.filter { HeadsetPlug.isWiredType(it.type) }
            val plugged = wired.isNotEmpty()
            val mic = wired.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            plugged to mic
        } catch (e: Exception) {
            log("headset: device check failed: ${e.message}")
            null
        }
    }

    private fun onHeadsetPlugChanged(
        plugged: Boolean,
        micPresent: Boolean,
        reason: String
    ) {
        synchronized(headsetPlugLock) {
            if (plugged == headsetPlugged && micPresent == headsetMicPresent) {
                // Sticky re-delivery / initial-check overlap:
                // still re-evaluate the lock, but don't log a
                // transition that didn't happen.
                updateHeadsetWakeLockLocked(reason)
                return
            }
            headsetPlugged = plugged
            headsetMicPresent = micPresent
            log(
                if (plugged) {
                    "headset: plugged (mic=${if (micPresent) "present" else "absent"})"
                } else {
                    "headset: unplugged"
                }
            )
            updateHeadsetWakeLockLocked(reason)
        }
        // Wired plug state gates the BT media diag session
        // (0.20.15, record 118): never shadow the wired path.
        updateBtMediaDiag("wired plug changed")
        refreshHeadsetDetail()
        if (!plugged) {
            // Unplug during a toggle recording ends+sends it:
            // the mic just vanished, and the speech so far is
            // worth keeping. No beep — the earphones are out.
            // Worker-serialized with click handling; a no-op
            // when no toggle recording is running.
            try {
                worker.execute { endToggleTurn("headset unplugged", beep = false) }
            } catch (e: Exception) { /* worker shut down (stop racing) */ }
        }
    }

    /**
     * Accessibility capture available? Enabled in settings is
     * the user-visible switch; connected means the service is
     * actually bound. Either counts: enabled-but-not-yet-bound
     * binds within moments, and holding the lock meanwhile
     * keeps screen-off presses from being lost in the gap.
     */
    private fun accessibilityEnabled(): Boolean =
        HeadsetSpikeState.accessibilityConnected ||
            AccessibilityState.isEnabled(
                Settings.Secure.getString(
                    appContext.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ),
                appContext.packageName,
                ".HeadsetKeyService"
            )

    /** Re-evaluate plug state + wake lock (Activity onResume). */
    fun refreshHeadsetState() {
        // The device list is live hardware state: reflect it as
        // is (0.13.10). The old "either source wins" merge
        // latched plugged=true forever if an unplug broadcast
        // was ever missed, holding the wake lock with it. A
        // failed check (null) changes nothing.
        val detected = detectHeadsetPlugged()
        if (detected != null) {
            onHeadsetPlugChanged(detected.first, detected.second, "refresh")
        }
        refreshHeadsetDetail()
    }

    /** Caller holds headsetPlugLock. */
    private fun updateHeadsetWakeLockLocked(reason: String) {
        val want = HeadsetWakePolicy.shouldHold(
            headsetPlugged, accessibilityEnabled()
        )
        try {
            if (want) {
                if (headsetWakeLock == null) {
                    val pm = appContext.getSystemService(Context.POWER_SERVICE)
                        as PowerManager
                    headsetWakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "AtomGadget:headset"
                    ).apply { setReferenceCounted(false) }
                }
                if (headsetWakeLock?.isHeld != true) {
                    headsetWakeLock?.acquire()
                    log(
                        "headset: wake lock acquired " +
                            "(plugged, accessibility on; $reason)"
                    )
                }
            } else if (headsetWakeLock?.isHeld == true) {
                headsetWakeLock?.release()
                log(
                    "headset: wake lock released " +
                        "(plugged=$headsetPlugged, " +
                        "accessibility=${accessibilityEnabled()}; $reason)"
                )
            }
        } catch (e: Exception) {
            log("headset: wake lock update failed: ${e.message}")
        }
    }

    private fun releaseHeadsetWakeLock(reason: String) {
        synchronized(headsetPlugLock) {
            try {
                if (headsetWakeLock?.isHeld == true) {
                    headsetWakeLock?.release()
                    log("headset: wake lock released ($reason)")
                }
            } catch (e: Exception) { /* ignore */ }
        }
    }

    /** Detail-view lines: plug / accessibility / wake lock. */
    private fun refreshHeadsetDetail() {
        val plugged = headsetPlugged
        val mic = headsetMicPresent
        val a11y = accessibilityEnabled()
        val held = synchronized(headsetPlugLock) {
            headsetWakeLock?.isHeld == true
        }
        headsetDetailText =
            "イヤホン: " +
                if (plugged) {
                    "接続中（マイク${if (mic) "あり" else "なし"}）"
                } else {
                    "未接続"
                } + "\n" +
                "イヤホンボタン（ユーザー補助）: " +
                (if (a11y) "有効" else "無効（設定でONにしてください）") + "\n" +
                "イヤホン wake lock: " + (if (held) "保持中" else "なし") + "\n" +
                "イヤホンボタン: クリックで録音開始／終了（トグル）"
        uiListener?.onHeadsetDetail(headsetDetailText)
        uiListener?.onHeadsetPlugged(plugged)
        updateA11yPrompt(plugged, a11y)
    }

    /**
     * 0.11.4: the accessibility setting turns OFF on app
     * update, silently killing the headset button. While a
     * headset is plugged in and accessibility is off, show a
     * prominent main-screen notice and fire one notification
     * per plug event (screen-off users see the notification;
     * tapping it opens Accessibility Settings). Clears on
     * enable or unplug. Re-evaluated wherever the detail text
     * refreshes: plug change, accessibility bind/unbind,
     * Activity resume, service start.
     */
    private fun updateA11yPrompt(plugged: Boolean, a11y: Boolean) {
        val show = AccessibilityPromptPolicy.shouldShow(plugged, a11y)
        if (show != headsetA11yPrompt) {
            headsetA11yPrompt = show
            log(
                "headset: accessibility prompt " +
                    if (show) "shown (plugged, accessibility off)" else "cleared"
            )
        }
        uiListener?.onHeadsetA11yPrompt(show)
        val mgr = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
            as? android.app.NotificationManager
        if (a11yPromptNotifier.onState(plugged, a11y)) {
            try {
                val open = android.app.PendingIntent.getActivity(
                    appContext, 1,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val notification =
                    android.app.Notification.Builder(appContext, GadgetService.CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_headset)
                        .setContentTitle("イヤホンボタンを使うにはユーザー補助をONに")
                        .setContentText(
                            "「Atom Gadget イヤホンボタン」を有効にしてください"
                        )
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build()
                mgr?.notify(A11Y_PROMPT_NOTIFICATION_ID, notification)
                log("headset: accessibility prompt notification fired")
            } catch (e: Exception) {
                log("headset: prompt notification failed: ${e.message}")
            }
        } else if (!show) {
            try {
                mgr?.cancel(A11Y_PROMPT_NOTIFICATION_ID)
            } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun startHeadset() {
        // Production wiring (0.11.0): key listener, plug
        // detection driving the headset wake lock (initial state
        // from the device list, then the sticky
        // ACTION_HEADSET_PLUG broadcast), and the accessibility
        // bind/unbind hook re-evaluating the lock.
        try {
            HeadsetSpikeState.listener = { keyCode, action, repeat, eventTime, source ->
                onHeadsetKey(keyCode, action, repeat, eventTime, source)
            }
            HeadsetSpikeState.onAccessibilityChanged = {
                synchronized(headsetPlugLock) {
                    updateHeadsetWakeLockLocked("accessibility changed")
                }
                updateBtWakeLock("accessibility changed")
                refreshHeadsetDetail()
            }
            val (plugged, mic) = detectHeadsetPlugged() ?: (false to false)
            onHeadsetPlugChanged(plugged, mic, "service start")
            appContext.registerReceiver(
                headsetPlugReceiver,
                IntentFilter(Intent.ACTION_HEADSET_PLUG)
            )
            // 0.20.15: BT earphone media-button diagnostic
            // session (record 118); follows BT audio presence
            // and wired plug state from here on.
            startBtMediaDiag()
            // SCO link state for the BT earphone mic
            // (0.20.23, record 126).
            appContext.registerReceiver(
                scoReceiver,
                IntentFilter(
                    AudioManager
                        .ACTION_SCO_AUDIO_STATE_UPDATED
                )
            )
            // HFP vendor AT diagnostic (0.20.26,
            // record 129); log-only.
            try {
                appContext.registerReceiver(
                    vendorHeadsetReceiver,
                    IntentFilter(
                        android.bluetooth.BluetoothHeadset
                            .ACTION_VENDOR_SPECIFIC_HEADSET_EVENT
                    )
                )
            } catch (e: Exception) {
                log("btvendor: register failed: ${e.message}")
            }
            refreshHeadsetDetail()
        } catch (e: Exception) {
            log("headset: plug detection start failed: ${e.message}")
        }
    }

    private fun stopHeadset() {
        cancelToggleAutoStop()
        HeadsetSpikeState.listener = null
        HeadsetSpikeState.onAccessibilityChanged = null
        try { appContext.unregisterReceiver(headsetPlugReceiver) }
        catch (e: Exception) { /* ignore */ }
        stopBtMediaDiag()
        try { appContext.unregisterReceiver(scoReceiver) }
        catch (e: Exception) { /* ignore */ }
        try {
            appContext.unregisterReceiver(vendorHeadsetReceiver)
        } catch (e: Exception) { /* ignore */ }
        stopBtSco("service stop")
        releaseHeadsetWakeLock("service stop")
    }

    // ------------------------------------- BT earphone media-button diag
    //
    // 0.20.15 (record 118): a BT earphone button press produced
    // nothing on the Atom and no log (2026-12-21). AVRCP/HFP
    // media buttons route to the most recent active
    // MediaSession; we had none. This diagnostic session only
    // logs onMediaButtonEvent as "btmedia:" and consumes it --
    // no assignment yet. Guards (BtMediaDiag): active ONLY
    // while BT audio (A2DP/SCO) is present and no wired
    // headset is plugged in, so the wired accessibility
    // toggle can never be shadowed; no audio-focus request
    // and a PAUSED playback state, so TTS and routing are
    // untouched. The shutter's HID VOLUME_UP never reaches a
    // media session, so its PTT path is unaffected.
    private val btMediaLock = Any()
    private var btMediaSession: MediaSession? = null
    private var btMediaActive = false
    private var btMediaDeviceCallback: AudioDeviceCallback? = null

    /** BT audio device present? Returns its (raw) product name. */
    private fun detectBtAudio(): Pair<Boolean, String?> {
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE)
                as? AudioManager ?: return false to null
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) +
                am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val bt = devices.firstOrNull { BtMediaDiag.isBtAudioType(it.type) }
            (bt != null) to bt?.productName?.toString()
        } catch (e: Exception) {
            log("btmedia: device check failed: ${e.message}")
            false to null
        }
    }

    private fun ensureBtMediaSessionLocked(): MediaSession? {
        btMediaSession?.let { return it }
        return try {
            val session = MediaSession(appContext, "AtomGadgetBtMediaDiag")
            session.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(
                    mediaButtonIntent: Intent
                ): Boolean {
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(
                        Intent.EXTRA_KEY_EVENT
                    )
                    if (event == null) {
                        log("btmedia: media button intent without key event")
                        return true
                    }
                    val dev = try {
                        android.view.InputDevice.getDevice(event.deviceId)
                    } catch (e: Exception) {
                        null
                    }
                    log(
                        BtMediaDiag.format(
                            event.keyCode, event.action,
                            event.repeatCount,
                            event.eventTime - event.downTime,
                            event.deviceId, dev?.name,
                            dev?.vendorId ?: 0, dev?.productId ?: 0,
                            event.source
                        )
                    )
                    // 0.20.16 assignment (record 119): act on
                    // DOWN once; the matching UP is only
                    // logged. Consume either way so no other
                    // app toggles playback.
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        event.repeatCount == 0
                    ) {
                        val keyCode = event.keyCode
                        executeWorker { onBtEarphoneButton(keyCode) }
                    }
                    return true
                }

                override fun onPlay() { log("btmedia: callback=play") }
                override fun onPause() { log("btmedia: callback=pause") }
                override fun onStop() { log("btmedia: callback=stop") }
                override fun onSkipToNext() {
                    log("btmedia: callback=next")
                }
                override fun onSkipToPrevious() {
                    log("btmedia: callback=previous")
                }
            }, Handler(Looper.getMainLooper()))
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(
                        MediaMetadata.METADATA_KEY_TITLE, "Atom Gadget"
                    )
                    .build()
            )
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(
                        PlaybackState.STATE_PAUSED, 0L, 0f,
                        SystemClock.elapsedRealtime()
                    )
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_STOP or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .build()
            )
            btMediaSession = session
            session
        } catch (e: Exception) {
            log("btmedia: session create failed: ${e.message}")
            null
        }
    }

    /** Re-evaluate diagnostic-session activation. Any thread. */
    private fun updateBtMediaDiag(reason: String) {
        val (btPresent, btName) = detectBtAudio()
        val want = BtMediaDiag.shouldActivate(btPresent, headsetPlugged)
        synchronized(btMediaLock) {
            if (want == btMediaActive) return
            if (want) {
                val session = ensureBtMediaSessionLocked() ?: return
                try {
                    session.isActive = true
                    btMediaActive = true
                    log(
                        "btmedia: session active " +
                            "(device=${BtKeyDiag.sanitizeName(btName)}; $reason)"
                    )
                } catch (e: Exception) {
                    log("btmedia: activate failed: ${e.message}")
                }
            } else {
                try { btMediaSession?.isActive = false }
                catch (e: Exception) { /* ignore */ }
                btMediaActive = false
                log(
                    "btmedia: session inactive " +
                        "(btAudio=$btPresent wired=$headsetPlugged; $reason)"
                )
            }
        }
    }

    private fun startBtMediaDiag() {
        try {
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(
                    addedDevices: Array<out AudioDeviceInfo>?
                ) {
                    updateBtMediaDiag("audio device added")
                }

                override fun onAudioDevicesRemoved(
                    removedDevices: Array<out AudioDeviceInfo>?
                ) {
                    updateBtMediaDiag("audio device removed")
                }
            }
            val am = appContext.getSystemService(Context.AUDIO_SERVICE)
                as? AudioManager
            am?.registerAudioDeviceCallback(
                callback, Handler(Looper.getMainLooper())
            )
            btMediaDeviceCallback = callback
        } catch (e: Exception) {
            log("btmedia: device callback register failed: ${e.message}")
        }
        updateBtMediaDiag("service start")
    }

    private fun stopBtMediaDiag() {
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE)
                as? AudioManager
            btMediaDeviceCallback?.let {
                am?.unregisterAudioDeviceCallback(it)
            }
        } catch (e: Exception) { /* ignore */ }
        btMediaDeviceCallback = null
        synchronized(btMediaLock) {
            try {
                btMediaSession?.isActive = false
                btMediaSession?.release()
            } catch (e: Exception) { /* ignore */ }
            btMediaSession = null
            btMediaActive = false
        }
    }

    /**
     * BT earphone button assignment (0.20.16, record 119).
     * Worker thread. PLAY reuses the wired click path
     * verbatim (alarm stop / pairing confirm / toggle
     * start-stop with beeps + 60 s cap); the mic route is
     * whatever startTurn already picks (builtin mic unless
     * a wired headset mic is preferred -- BT SCO mic is
     * out of scope, the route log line shows the truth).
     */
    private fun onBtEarphoneButton(keyCode: Int) {
        val otherRecording = memoCapture != null &&
            !headsetToggle.recording ||
            capture != null || pttTurnActive ||
            btPressState == BtPressState.PROVISIONAL
        val action = BtEarphone.decide(
            keyCode,
            alarmRinging = ringingAlarm != null,
            pairingAwaiting = pairing.awaitingConfirmation,
            toggleRecording = headsetToggle.recording,
            otherRecording = otherRecording,
            swapped = btEarphoneSwapped()
        )
        log("btmedia: assign key=${HeadsetKeys.name(keyCode)} " +
            "action=$action")
        when (action) {
            BtEarphone.Action.TOGGLE -> onHeadsetClick()
            BtEarphone.Action.CANCEL_RECORDING ->
                cancelRecordingFromBtEarphone()
            BtEarphone.Action.STOP_SPEECH -> {
                log("btmedia: next button stop speech")
                flushSpeechQueue("bt earphone next")
            }
            BtEarphone.Action.PHOTO -> {
                val handler =
                    HeadsetSpikeState.btEarphonePhotoHandler
                val accepted = handler?.invoke { ok ->
                    executeWorker {
                        log("btmedia: photo done ok=$ok")
                        beep(
                            if (ok) BeepTone.Kind.STOP
                            else BeepTone.Kind.NACK
                        )
                    }
                } == true
                log("btmedia: previous button photo " +
                    "accepted=$accepted")
                if (accepted) {
                    beep(BeepTone.Kind.START)
                } else {
                    beep(BeepTone.Kind.NACK)
                }
            }
            BtEarphone.Action.IGNORE -> {
                log("btmedia: button ignored (conflict)")
                beep(BeepTone.Kind.NACK)
            }
        }
    }

    /**
     * NEXT during a recording: discard it, whoever owns it
     * (toggle / side PTT / shutter provisional / BLE
     * capture). Memo PCM is dropped unsent; BLE frames
     * already streamed cannot be recalled, so the capture
     * is aborted and the queued tail discarded. Worker.
     */
    private fun cancelRecordingFromBtEarphone() {
        if (btPressState == BtPressState.PROVISIONAL) {
            btPressState = BtPressState.IDLE
            btGeneration++
            try { btStartBeep?.cancel(false) }
            catch (e: Exception) { /* ignore */ }
            try { btAutoStop?.cancel(false) }
            catch (e: Exception) { /* ignore */ }
            btStartBeep = null
            btAutoStop = null
        }
        if (headsetToggle.recording) {
            cancelToggleAutoStop()
            headsetToggle.onExternalEnd()
        }
        if (pttTurnActive) {
            pttTurnActive = false
            suppressNextPttUp = true
        }
        if (memoCapture != null) {
            stopMemoCapture(send = false)
        }
        if (capture != null) {
            abortCapture(null, "bt earphone cancel")
            stopCapture(flush = false)
        }
        log("btmedia: recording cancelled (next button)")
        updateStatus("録音をキャンセルしました")
        beep(BeepTone.Kind.NACK)
    }

    private fun onHeadsetKey(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        eventTimeMs: Long,
        source: String
    ) {
        // Tracker + gate decision atomically: callbacks can
        // land on different threads, and the gate reads
        // pre-event press state.
        // The two center keycodes are one logical button.
        val decision: HeadsetPttGate.Action
        val line: String
        synchronized(headsetKeyLock) {
            val alreadyPressed =
                headsetTracker.isPressed(HeadsetKeys.KEYCODE_HEADSETHOOK) ||
                    headsetTracker.isPressed(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE)
            decision = HeadsetPttGate.decide(
                keyCode, action, repeatCount, source, alreadyPressed
            )
            line = headsetTracker.onEvent(
                keyCode, action, repeatCount, eventTimeMs, source
            )
            if (decision == HeadsetPttGate.Action.UP) {
                // UP may carry the other center keycode; clear
                // both so no stale DOWN survives the press.
                headsetTracker.forget(HeadsetKeys.KEYCODE_HEADSETHOOK)
                headsetTracker.forget(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }
        log("headset: $line")
        headsetStateText = "イヤホンボタン: $line"
        uiListener?.onHeadsetState(headsetStateText)
        // Toggle wiring (0.11.2): act outside the lock. DOWN is
        // observation only — holding the button mutes the mic,
        // so nothing may start until the click completes. The
        // gate's UP (a completed click) toggles the turn.
        when (decision) {
            HeadsetPttGate.Action.UP ->
                executeWorker { onHeadsetClick() }
            HeadsetPttGate.Action.DOWN,
            HeadsetPttGate.Action.NONE -> { /* observation only */ }
        }
    }

    // ------------------------------------------------- headset toggle (0.11.2)
    //
    // Click-to-toggle recording on the center button, because
    // holding it mutes the headset mic. Both transitions fire
    // on the click's UP: start must wait for release (mic
    // unmuted), and ending on UP keeps the click's mute noise
    // out of the tail symmetrically. Beeps give screen-off
    // feedback through the earphones. Safety ends (60 s cap,
    // unplug, side-PTT press) all end+send via endToggleTurn.

    private var toggleAutoStop: ScheduledFuture<*>? = null
    /** Invalidates a cap task that fires after stop+restart. */
    private var toggleGeneration = 0

    /** One completed center-button click. Worker thread. */
    private fun onHeadsetClick() {
        if (ringingAlarm != null) {
            stopAlarmRinging("headset button")
            return
        }
        when (headsetToggle.onClick(pairing.awaitingConfirmation, pttTurnActive)) {
            HeadsetToggleMachine.ClickAction.CONFIRM ->
                doConfirm("headset button")
            HeadsetToggleMachine.ClickAction.START -> {
                if (startTurn("headset button")) {
                    log("headset: toggle recording started (click again to send)")
                    updateStatus("トグル録音中（イヤホンボタンで終了）")
                    beep(BeepTone.Kind.START)
                    scheduleToggleAutoStop()
                } else {
                    headsetToggle.onStartFailed()
                    log("headset: toggle start failed; not recording")
                    beep(BeepTone.Kind.NACK)
                }
            }
            HeadsetToggleMachine.ClickAction.STOP -> {
                cancelToggleAutoStop()
                log("headset: toggle recording stopped by click; sending")
                endTurn()
                beep(BeepTone.Kind.STOP)
            }
            HeadsetToggleMachine.ClickAction.IGNORE_PTT_ACTIVE ->
                log("headset: click ignored (side-PTT turn in progress)")
        }
    }

    /**
     * End a toggle recording from outside the click path
     * (60 s cap, unplug, side-PTT press): end+send, idempotent
     * via the machine. Worker thread.
     */
    private fun endToggleTurn(reason: String, beep: Boolean) {
        if (headsetToggle.onExternalEnd() ==
            HeadsetToggleMachine.EndAction.STOP_SEND
        ) {
            cancelToggleAutoStop()
            log("headset: toggle recording ended ($reason); sending")
            endTurn()
            if (beep) beep(BeepTone.Kind.STOP)
        }
    }

    /**
     * BLE link lost under a toggle recording (disconnect /
     * adapter off, 0.13.10 review #5): reset the toggle state
     * and its auto-stop without sending — there is no peer to
     * send to, and leaving recording=true swallows the next
     * click as a STOP. A Wi-Fi memo toggle turn is untouched:
     * BLE loss does not end it. Worker thread.
     */
    private fun resetToggleAfterBleLoss(reason: String) {
        if (memoCapture != null) return
        if (headsetToggle.onExternalEnd() ==
            HeadsetToggleMachine.EndAction.STOP_SEND
        ) {
            cancelToggleAutoStop()
            log("headset: toggle recording reset ($reason; not sent)")
        }
    }

    /**
     * Auto-stop at the memo cap (VoiceMemo.MAX_RECORD_MS,
     * 60 s) so a forgotten toggle cannot record forever; the
     * memo path already caps stored PCM there, and the BLE
     * path gets the same bound. Generation-guarded: a cap
     * task that was already firing when the user stopped and
     * restarted must not end the new recording.
     */
    private fun scheduleToggleAutoStop() {
        val gen = ++toggleGeneration
        toggleAutoStop = scheduleAdv(
            VoiceMemo.MAX_RECORD_MS, TimeUnit.MILLISECONDS
        ) {
            try {
                worker.execute {
                    if (gen == toggleGeneration) {
                        endToggleTurn("60s cap", beep = true)
                    }
                }
            } catch (e: Exception) { /* worker shut down */ }
        }
        if (toggleAutoStop == null) {
            log("headset: auto-stop schedule failed (shut down)")
        }
    }

    private fun cancelToggleAutoStop() {
        toggleGeneration++
        try { toggleAutoStop?.cancel(false) } catch (e: Exception) { /* ignore */ }
        toggleAutoStop = null
    }

    // ------------------------------------------------- BT remote shutter PTT (0.20.13)
    //
    // Record 116. Both shutter buttons send VOLUME_UP; the
    // iOS button delivers DOWN+UP together on release
    // (heldMs 37-38 measured), the Android button DOWN on
    // press / UP on release (fastest 111 ms). So DOWN starts
    // a provisional memo capture immediately (head not cut)
    // and UP classifies by heldMs (BtShutter.classify):
    // <80 ms = iOS button (discard capture; camera shutter
    // if the camera screen is open, else stop speech),
    // 80-299 ms = too short (discard + NACK), >=300 ms =
    // PTT hold (stop + send). The start beep waits 80 ms so
    // the iOS button never beeps; recording already runs
    // from DOWN. Memo path only: the BLE LC3 path streams
    // frames live and cannot un-send a provisional press,
    // so with Wi-Fi down the memo submit is refused at UP
    // (status + NACK) instead of falling back to BLE.
    //
    // Precedence mirrors side PTT / headset click: a
    // ringing alarm stops on DOWN (UP swallowed), a pairing
    // prompt confirms on UP (no capture under the prompt),
    // and a press during another recording (side PTT /
    // headset toggle / memo / BLE capture) is ignored
    // whole. 60 s cap auto-sends; the later UP is ignored.
    // All state is worker-thread only.

    private enum class BtPressState {
        IDLE, PROVISIONAL, NO_CAPTURE, IGNORED,
        ALARM_STOPPED, PAIRING, AUTO_SENT
    }

    private var btPressState = BtPressState.IDLE
    private var btGeneration = 0
    private var btStartBeep: ScheduledFuture<*>? = null
    private var btAutoStop: ScheduledFuture<*>? = null

    /** Accessibility-thread entry; always consumes. */
    private fun onBtShutterKey(
        action: Int, repeatCount: Int, heldMs: Long
    ): Boolean {
        when (action) {
            HeadsetKeys.ACTION_DOWN -> {
                if (repeatCount == 0) {
                    executeWorker { onBtShutterDown() }
                }
            }
            HeadsetKeys.ACTION_UP ->
                executeWorker { onBtShutterUp(heldMs) }
        }
        return true
    }

    private fun onBtShutterDown() {
        if (btPressState != BtPressState.IDLE) {
            log("btshutter: down ignored (state=$btPressState)")
            return
        }
        if (ringingAlarm != null) {
            stopAlarmRinging("bt shutter press")
            btPressState = BtPressState.ALARM_STOPPED
            return
        }
        if (pairing.awaitingConfirmation) {
            btPressState = BtPressState.PAIRING
            return
        }
        if (memoCapture != null || capture != null ||
            pttTurnActive || headsetToggle.recording
        ) {
            log("btshutter: down ignored (another recording active)")
            btPressState = BtPressState.IGNORED
            return
        }
        if (!isSetUp() || !hasMicPermission()) {
            // Still classify on UP: the iOS button's
            // stop-speech / camera action works without a
            // voice path; a PTT hold gets a NACK there.
            log("btshutter: provisional without capture " +
                "(setUp=${isSetUp()}, mic=${hasMicPermission()})")
            btPressState = BtPressState.NO_CAPTURE
            return
        }
        flushSpeechQueue("bt shutter press")
        startMemoCapture()
        if (memoCapture == null) {
            log("btshutter: capture failed to start")
            btPressState = BtPressState.NO_CAPTURE
            return
        }
        clearReplyBubble("voice input")
        btPressState = BtPressState.PROVISIONAL
        val gen = ++btGeneration
        btStartBeep = scheduleAdv(
            BtShutter.START_BEEP_DELAY_MS, TimeUnit.MILLISECONDS
        ) {
            try {
                worker.execute {
                    if (gen == btGeneration &&
                        btPressState == BtPressState.PROVISIONAL
                    ) {
                        beep(BeepTone.Kind.START)
                        updateStatus("録音中（リモコンPTT）")
                    }
                }
            } catch (e: Exception) { /* worker shut down */ }
        }
        btAutoStop = scheduleAdv(
            VoiceMemo.MAX_RECORD_MS, TimeUnit.MILLISECONDS
        ) {
            try {
                worker.execute {
                    if (gen == btGeneration &&
                        btPressState == BtPressState.PROVISIONAL
                    ) {
                        log("btshutter: 60s cap; sending")
                        btPressState = BtPressState.AUTO_SENT
                        stopMemoCapture(send = true)
                        beep(BeepTone.Kind.STOP)
                    }
                }
            } catch (e: Exception) { /* worker shut down */ }
        }
        log("btshutter: provisional recording started")
    }

    private fun onBtShutterUp(heldMs: Long) {
        val state = btPressState
        btPressState = BtPressState.IDLE
        btGeneration++
        try { btStartBeep?.cancel(false) } catch (e: Exception) { }
        try { btAutoStop?.cancel(false) } catch (e: Exception) { }
        btStartBeep = null
        btAutoStop = null
        when (state) {
            BtPressState.IDLE ->
                log("btshutter: up ignored (no down seen)")
            BtPressState.ALARM_STOPPED,
            BtPressState.IGNORED,
            BtPressState.AUTO_SENT ->
                log("btshutter: up swallowed (state=$state)")
            BtPressState.PAIRING -> {
                log("btshutter: pairing confirm (heldMs=$heldMs)")
                doConfirm("bt shutter")
            }
            BtPressState.PROVISIONAL,
            BtPressState.NO_CAPTURE -> {
                val press = BtShutter.classify(heldMs)
                log("btshutter: up heldMs=$heldMs press=$press")
                when (press) {
                    BtShutter.Press.IOS_BUTTON -> {
                        if (state == BtPressState.PROVISIONAL) {
                            stopMemoCapture(send = false)
                        }
                        val cameraOpen =
                            HeadsetSpikeState.cameraScreenOpen
                                ?.invoke() == true
                        when (BtShutter.iosAction(cameraOpen)) {
                            BtShutter.IosAction.CAMERA_SHUTTER -> {
                                val handled =
                                    HeadsetSpikeState
                                        .cameraShutterHandler
                                        ?.invoke() == true
                                log("btshutter: iOS button camera " +
                                    "shutter handled=$handled")
                                if (!handled) {
                                    flushSpeechQueue("bt shutter iOS")
                                }
                            }
                            BtShutter.IosAction.STOP_SPEECH -> {
                                log("btshutter: iOS button stop speech")
                                flushSpeechQueue("bt shutter iOS")
                            }
                        }
                    }
                    BtShutter.Press.TOO_SHORT -> {
                        if (state == BtPressState.PROVISIONAL) {
                            stopMemoCapture(send = false)
                        }
                        log("btshutter: press too short; discarded")
                        beep(BeepTone.Kind.NACK)
                    }
                    BtShutter.Press.PTT_HOLD -> {
                        if (state == BtPressState.PROVISIONAL) {
                            log("btshutter: PTT hold; sending")
                            stopMemoCapture(send = true)
                            beep(BeepTone.Kind.STOP)
                        } else {
                            log("btshutter: PTT hold without " +
                                "capture; not sent")
                            beep(BeepTone.Kind.NACK)
                        }
                    }
                }
            }
        }
    }

    // BT shutter standby wake lock (0.20.13): separate lock
    // + reason from the headset lock, same pattern. Mode in
    // ui prefs, default USB_ONLY. Power state from the
    // sticky battery intent + POWER_CONNECTED/DISCONNECTED;
    // shutter presence is tracked for the summary only and
    // never gates the lock (it sleeps out of the input
    // device list; gating would release the lock exactly
    // when a screen-off press needs to reconnect).
    private val btWakeLockGuard = Any()
    private var btWakeLock: PowerManager.WakeLock? = null
    @Volatile private var btPowerPlugged = false
    @Volatile private var btShutterPresent = false

    private val btPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED ->
                    onBtPowerChanged(true, "power connected")
                Intent.ACTION_POWER_DISCONNECTED ->
                    onBtPowerChanged(false, "power disconnected")
            }
        }
    }

    private val btInputListener =
        object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) =
                refreshBtShutterPresence("input added")
            override fun onInputDeviceRemoved(deviceId: Int) =
                refreshBtShutterPresence("input removed")
            override fun onInputDeviceChanged(deviceId: Int) =
                refreshBtShutterPresence("input changed")
        }

    fun btShutterWakeMode(): BtShutter.WakeMode =
        BtShutter.WakeMode.normalize(
            uiPrefs().getString("bt_shutter_wake_mode", null)
        )

    fun setBtShutterWakeMode(mode: BtShutter.WakeMode) {
        uiPrefs().edit()
            .putString("bt_shutter_wake_mode", mode.prefValue)
            .apply()
        log("btshutter: wake mode=${mode.prefValue}")
        updateBtWakeLock("setting changed")
    }

    /** Settings summary: mode + lock/plug/presence state. */
    fun btShutterSummary(): String {
        val held = synchronized(btWakeLockGuard) {
            btWakeLock?.isHeld == true
        }
        return "${btShutterWakeMode().labelJa}・" +
            (if (held) "待機中" else "待機なし") +
            "（給電${if (btPowerPlugged) "中" else "なし"}・" +
            "シャッター${if (btShutterPresent) "接続中" else "未接続"}）"
    }

    /** BT earphone double-tap left/right swap (record 119). */
    fun btEarphoneSwapped(): Boolean =
        uiPrefs().getBoolean("bt_earphone_swapped", false)

    fun setBtEarphoneSwapped(swapped: Boolean) {
        uiPrefs().edit()
            .putBoolean("bt_earphone_swapped", swapped)
            .apply()
        log("btmedia: earphone swapped=$swapped")
    }

    fun btEarphoneSwapSummary(): String =
        if (btEarphoneSwapped()) {
            "左右入れ替え（右2回=写真、左2回=停止/キャンセル）"
        } else {
            "通常（右2回=停止/キャンセル、左2回=写真）"
        }

    private fun detectBtPowerPlugged(): Boolean = try {
        val sticky = appContext.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val plugged = sticky?.getIntExtra(
            BatteryManager.EXTRA_PLUGGED, 0
        ) ?: 0
        plugged != 0
    } catch (e: Exception) {
        log("btshutter: power check failed: ${e.message}")
        false
    }

    private fun detectBtShutterPresent(): Boolean = try {
        val im = appContext.getSystemService(Context.INPUT_SERVICE)
            as? InputManager
        im?.inputDeviceIds?.any { id ->
            val dev = android.view.InputDevice.getDevice(id)
            dev != null && BtShutter.isShutter(
                HeadsetKeys.KEYCODE_VOLUME_UP, dev.name,
                dev.vendorId, dev.productId
            )
        } == true
    } catch (e: Exception) {
        log("btshutter: input device check failed: ${e.message}")
        false
    }

    private fun refreshBtShutterPresence(reason: String) {
        val present = detectBtShutterPresent()
        if (present != btShutterPresent) {
            btShutterPresent = present
            log("btshutter: shutter present=$present ($reason)")
        }
    }

    private fun onBtPowerChanged(plugged: Boolean, reason: String) {
        if (plugged != btPowerPlugged) {
            btPowerPlugged = plugged
            log("btshutter: power plugged=$plugged ($reason)")
        }
        updateBtWakeLock(reason)
    }

    private fun updateBtWakeLock(reason: String) {
        val mode = btShutterWakeMode()
        val want = BtShutter.shouldHoldWakeLock(
            mode, btPowerPlugged, accessibilityEnabled()
        )
        synchronized(btWakeLockGuard) {
            try {
                if (want) {
                    if (btWakeLock == null) {
                        val pm = appContext.getSystemService(
                            Context.POWER_SERVICE
                        ) as PowerManager
                        btWakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "AtomGadget:btshutter"
                        ).apply { setReferenceCounted(false) }
                    }
                    if (btWakeLock?.isHeld != true) {
                        btWakeLock?.acquire()
                        log("btshutter: wake lock acquired " +
                            "(mode=${mode.prefValue}, " +
                            "plugged=$btPowerPlugged; $reason)")
                    }
                } else if (btWakeLock?.isHeld == true) {
                    btWakeLock?.release()
                    log("btshutter: wake lock released " +
                        "(mode=${mode.prefValue}, " +
                        "plugged=$btPowerPlugged, " +
                        "accessibility=${accessibilityEnabled()}; " +
                        "$reason)")
                }
            } catch (e: Exception) {
                log("btshutter: wake lock update failed: ${e.message}")
            }
        }
    }

    private fun startBtShutter() {
        try {
            HeadsetSpikeState.btShutterListener =
                { action, repeat, heldMs ->
                    onBtShutterKey(action, repeat, heldMs)
                }
            btPowerPlugged = detectBtPowerPlugged()
            refreshBtShutterPresence("service start")
            appContext.registerReceiver(
                btPowerReceiver, IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
            )
            val im = appContext.getSystemService(
                Context.INPUT_SERVICE
            ) as? InputManager
            im?.registerInputDeviceListener(btInputListener, null)
            updateBtWakeLock("service start")
            log("btshutter: standby mode=" +
                "${btShutterWakeMode().prefValue} " +
                "plugged=$btPowerPlugged " +
                "present=$btShutterPresent")
        } catch (e: Exception) {
            log("btshutter: start failed: ${e.message}")
        }
    }

    private fun stopBtShutter() {
        HeadsetSpikeState.btShutterListener = null
        try { appContext.unregisterReceiver(btPowerReceiver) }
        catch (e: Exception) { /* ignore */ }
        try {
            val im = appContext.getSystemService(
                Context.INPUT_SERVICE
            ) as? InputManager
            im?.unregisterInputDeviceListener(btInputListener)
        } catch (e: Exception) { /* ignore */ }
        synchronized(btWakeLockGuard) {
            try {
                if (btWakeLock?.isHeld == true) {
                    btWakeLock?.release()
                    log("btshutter: wake lock released (service stop)")
                }
            } catch (e: Exception) { /* ignore */ }
        }
    }

    // --------------------------------- audio policy (0.20.23)
    //
    // Silent-mode (manner) handling + BT earphone
    // in/out routing (record 126). Decisions are the
    // pure AudioPolicy; this side reads the ringer
    // mode / device list and acts. Alarms always
    // sound; reply speech, beeps and badge sound
    // degrade to vibration in manner mode when the
    // setting follows the ringer (default).

    private fun audioManager(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager

    private fun ringerMode(): Int =
        audioManager()?.ringerMode
            ?: AudioPolicy.RINGER_NORMAL

    fun silentModeBehavior(): String =
        AudioPolicy.normalizeBehavior(
            uiPrefs().getString("silent_mode_behavior", null)
        )

    fun btEarphoneMicEnabled(): Boolean =
        uiPrefs().getBoolean("bt_earphone_mic", true)

    /**
     * Wired or BT earphone connected (0.20.33,
     * record 136): manner mode may still sound
     * then, because nothing reaches the room.
     */
    private fun earphoneConnected(): Boolean =
        headsetPlugged || outputDevices().any {
            AudioPolicy.isEarphoneOutputType(it.type)
        }

    private fun audioDecision(
        kind: AudioPolicy.SoundKind
    ): AudioPolicy.Decision = AudioPolicy.decide(
        kind, ringerMode(), silentModeBehavior(),
        earphoneConnected()
    )

    /** Short vibration instead of a sound (manner). */
    private fun vibratePattern(
        timings: LongArray, why: String
    ) {
        try {
            val vibrator = appContext.getSystemService(
                Context.VIBRATOR_SERVICE
            ) as? Vibrator ?: return
            vibrator.vibrate(
                VibrationEffect.createWaveform(timings, -1),
                AudioAttributes.Builder()
                    .setUsage(
                        AudioAttributes
                            .USAGE_ASSISTANCE_SONIFICATION
                    )
                    .setContentType(
                        AudioAttributes
                            .CONTENT_TYPE_SONIFICATION
                    )
                    .build()
            )
            log("audio: vibrate ($why, " +
                "ringer=${AudioPolicy.ringerLabelJa(ringerMode())})")
        } catch (e: Exception) {
            log("audio: vibrate failed: ${e.message}")
        }
    }

    /** Output devices by type, empty on failure. */
    private fun outputDevices(): List<AudioDeviceInfo> =
        try {
            audioManager()
                ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.toList() ?: emptyList()
        } catch (e: Exception) { emptyList() }

    private fun inputDevices(): List<AudioDeviceInfo> =
        try {
            audioManager()
                ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.toList() ?: emptyList()
        } catch (e: Exception) { emptyList() }

    /**
     * Pin our own AudioTracks to the BT earphone
     * (A2DP) when present and nothing wired is
     * plugged in (record 126): USAGE_MEDIA alone
     * left the 2026-12-23 case on the loudspeaker.
     * Returns the pinned type name for logging.
     */
    private fun pinOutputToBt(track: AudioTrack): String {
        val outs = outputDevices()
        val type = AudioPolicy.preferredOutputType(
            wiredPlugged = headsetPlugged,
            btA2dpPresent = outs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        ) ?: return "default"
        val dev = outs.firstOrNull { it.type == type }
            ?: return "default"
        val ok = try {
            track.setPreferredDevice(dev)
        } catch (e: Exception) { false }
        return "bt-a2dp(ok=$ok)"
    }

    /**
     * Pin a beep track: SCO device while the SCO
     * link is up (A2DP suspended then), else the
     * record-126 A2DP pin. Returns a log label.
     */
    private fun pinBeepOutput(
        track: AudioTrack, sco: Boolean
    ): String {
        if (!sco) return pinOutputToBt(track)
        val outs = outputDevices()
        val type = AudioPolicy.beepOutputType(
            wiredPlugged = headsetPlugged,
            btA2dpPresent = outs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            },
            scoConnected = true
        ) ?: return "default"
        val dev = outs.firstOrNull { it.type == type }
            ?: return "bt-sco(absent)"
        val ok = try {
            track.setPreferredDevice(dev)
        } catch (e: Exception) { false }
        return "bt-sco(ok=$ok)"
    }

    /** A2DP output device to pin tracks to, if any. */
    private fun btA2dpOutputDevice(): AudioDeviceInfo? {
        val outs = outputDevices()
        val type = AudioPolicy.preferredOutputType(
            wiredPlugged = headsetPlugged,
            btA2dpPresent = outs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        ) ?: return null
        return outs.firstOrNull { it.type == type }
    }

    /** One-line audio state for the debug settings row. */
    fun audioRouteSummary(): String {
        val outs = outputDevices()
        val btA2dp = outs.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
        val scoAvail = try {
            audioManager()?.isBluetoothScoAvailableOffCall
                ?: false
        } catch (e: Exception) { false }
        return "マナー=${AudioPolicy.ringerLabelJa(ringerMode())}" +
            "・有線=${if (headsetPlugged) "接続" else "なし"}" +
            "・BT出力=${if (btA2dp) "A2DP" else "なし"}" +
            "・SCO=${if (scoConnected) "接続中"
                else if (scoAvail) "利用可" else "不可"}" +
            "・BTマイク=${if (btEarphoneMicEnabled()) "ON" else "OFF"}"
    }

    // BT SCO mic link (0.20.23): brought up only for
    // the duration of a recording that chose it, so
    // A2DP playback quality / battery are untouched
    // the rest of the time. State changes arrive on
    // ACTION_SCO_AUDIO_STATE_UPDATED and are logged.
    // 0.20.24: the recorder waits for the link to
    // connect before starting (awaitBtSco) -- pinning
    // the SCO input before link-up captured digital
    // silence for the whole turn in the 2026-12-26
    // field test, and 0.20.23 also lacked the
    // MODIFY_AUDIO_SETTINGS permission, so the link
    // never came up at all.
    @Volatile private var scoConnected = false
    // SCO link-up budget before builtin fallback.
    private val SCO_CONNECT_TIMEOUT_MS = 2_500L
    @Volatile private var scoWanted = false
    // Audio focus held only while SCO is wanted
    // (0.20.28, record 131).
    private var scoFocusRequest: AudioFocusRequest? = null
    // Downlink silence keepalive (0.20.32,
    // record 135): held for the whole SCO
    // recording; see AudioPolicy constants.
    @Volatile private var scoKeepaliveStop = true
    private var scoKeepaliveTrack: AudioTrack? = null
    private var scoKeepaliveThread: Thread? = null
    @Volatile private var scoKeepaliveWrites = 0L
    private val scoFocusListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            log("audio: SCO focus change=$change " +
                "wanted=$scoWanted connected=$scoConnected")
        }
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(
            context: Context?, intent: Intent?
        ) {
            if (intent?.action !=
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED
            ) return
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR
            )
            scoConnected =
                state == AudioManager.SCO_AUDIO_STATE_CONNECTED
            // 0.20.25 (record 128): while SCO is up the
            // earphone 1-press arrives as an HFP hangup,
            // not MEDIA_PLAY (dumpsys EVENT_TYPE_HANGUP_
            // CALL 14:54:18 / 14:54:39 on 2026-12-26,
            // no btmedia line), so the link drop is the
            // toggle-stop click. NEXT/PREVIOUS still
            // arrive as AVRCP media keys during SCO.
            if (state ==
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
                AudioPolicy.scoHangupEndsToggle(
                    scoWanted, headsetToggle.recording)
            ) {
                log("audio: SCO dropped mid-toggle; " +
                    "treating as earphone 1-press stop")
                executeWorker {
                    endToggleTurn(
                        "bt earphone hangup (1-press)",
                        beep = true)
                }
            }
            log(
                "audio: SCO state=" + when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED ->
                        "connected"
                    AudioManager.SCO_AUDIO_STATE_CONNECTING ->
                        "connecting"
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED ->
                        "disconnected"
                    else -> "error($state)"
                } + " wanted=$scoWanted"
            )
        }
    }

    // HFP vendor-specific AT event diagnostic
    // (0.20.26, record 129): during SCO the earphone
    // 1-press arrives as AT+CHUP (HFP), consumed by
    // Telecom/HeadsetStateMachine, never as
    // MEDIA_PLAY (record 128). Some stacks surface
    // vendor AT commands (e.g. +IPHONEACCEV battery)
    // as ACTION_VENDOR_SPECIFIC_HEADSET_EVENT
    // broadcasts; log cmd/type/arg-count only (no
    // device address, no arg values) to learn
    // whether button presses are visible here at
    // all. Diagnostic only; the SCO-drop toggle
    // stop stays the working path.
    private val vendorHeadsetReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?, intent: Intent?
            ) {
                if (intent?.action !=
                    android.bluetooth.BluetoothHeadset
                        .ACTION_VENDOR_SPECIFIC_HEADSET_EVENT
                ) return
                val cmd = intent.getStringExtra(
                    android.bluetooth.BluetoothHeadset
                        .EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD
                )
                val type = intent.getIntExtra(
                    android.bluetooth.BluetoothHeadset
                        .EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD_TYPE,
                    -1
                )
                val args = intent.getSerializableExtra(
                    android.bluetooth.BluetoothHeadset
                        .EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS
                ) as? Array<*>
                log(
                    "btvendor: cmd=${cmd?.take(32)} " +
                        "type=$type args=${args?.size ?: -1} " +
                        "scoWanted=$scoWanted " +
                        "scoConnected=$scoConnected"
                )
            }
        }

    private fun startBtSco(tag: String): Boolean {
        val am = audioManager() ?: return false
        scoWanted = true
        scoConnected = false
        return try {
            // Next single variable (0.20.28, record
            // 131): request transient-exclusive focus
            // with voice-communication attributes
            // before bringing SCO up. A denial is
            // logged but does not block recording, so
            // the capture-stats ratio stays comparable.
            val focusRequest = AudioFocusRequest.Builder(
                AudioPolicy.SCO_FOCUS_GAIN
            ).setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        AudioAttributes
                            .USAGE_VOICE_COMMUNICATION)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            ).setOnAudioFocusChangeListener(
                scoFocusListener
            ).build()
            scoFocusRequest = focusRequest
            val focusResult =
                am.requestAudioFocus(focusRequest)
            log("$tag: SCO focus request result=" +
                "$focusResult gain=" +
                "${AudioPolicy.SCO_FOCUS_GAIN}")
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
            log("$tag: SCO start requested " +
                "(connected=$scoConnected)")
            true
        } catch (e: Exception) {
            // 0.20.24: a failed start (e.g. the missing
            // MODIFY_AUDIO_SETTINGS of 0.20.23) must not
            // leave scoWanted set -- the recorder would
            // pin the dead SCO input and capture silence
            // for the whole turn (2026-12-26 field test:
            // 9.4 s at peak 5/32767).
            scoWanted = false
            abandonScoFocus(am, tag)
            log("$tag: SCO start failed: ${e.message}")
            false
        }
    }

    private fun abandonScoFocus(
        am: AudioManager, tag: String
    ) {
        val request = scoFocusRequest ?: return
        scoFocusRequest = null
        try {
            val result = am.abandonAudioFocusRequest(request)
            log("$tag: SCO focus abandoned result=$result")
        } catch (e: Exception) {
            log("$tag: SCO focus abandon failed: " +
                "${e.message}")
        }
    }

    /**
     * Wait (worker thread, recorder not started yet)
     * for the SCO audio link to actually connect.
     * Pinning the SCO input before the link is up
     * fed digital silence on this stack, so the
     * recording only starts once connected; on
     * timeout the caller falls back to the builtin
     * mic instead of recording silence. The toggle
     * start beep fires after this returns, so the
     * user hears when to speak.
     */
    private fun awaitBtSco(tag: String): Boolean {
        val deadline = System.currentTimeMillis() +
            SCO_CONNECT_TIMEOUT_MS
        while (!scoConnected &&
            System.currentTimeMillis() < deadline
        ) {
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        log("$tag: SCO await connected=$scoConnected")
        return scoConnected
    }

    /**
     * Stream digital silence on the SCO downlink
     * for the whole recording (0.20.32, record
     * 135). Failure only logs: recording proceeds
     * exactly as before, so the capture-stats
     * ratio stays comparable either way.
     */
    private fun startScoKeepalive(tag: String) {
        if (scoKeepaliveThread?.isAlive == true) return
        scoKeepaliveStop = false
        scoKeepaliveWrites = 0L
        val rate = AudioPolicy.SCO_KEEPALIVE_RATE_HZ
        val chunk = ShortArray(
            AudioPolicy.SCO_KEEPALIVE_CHUNK_SAMPLES)
        val track = try {
            val minBuf = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes
                                .USAGE_VOICE_COMMUNICATION)
                        .setContentType(
                            AudioAttributes
                                .CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(
                            AudioFormat
                                .ENCODING_PCM_16BIT)
                        .setChannelMask(
                            AudioFormat
                                .CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(
                    maxOf(minBuf, chunk.size * 2 * 4))
                .setTransferMode(
                    AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            log("$tag: SCO keepalive start failed: " +
                "${e.message}")
            scoKeepaliveStop = true
            return
        }
        scoKeepaliveTrack = track
        val pinned = pinBeepOutput(track, true)
        try {
            track.play()
        } catch (e: Exception) {
            log("$tag: SCO keepalive play failed: " +
                "${e.message}")
            stopScoKeepalive(tag)
            return
        }
        log("$tag: SCO keepalive started rate=$rate " +
            "routed=" + (track.routedDevice?.let {
                audioDeviceTypeName(it.type)
            } ?: "null") + " pin=$pinned")
        scoKeepaliveThread = Thread({
            while (!scoKeepaliveStop) {
                val n = try {
                    track.write(chunk, 0, chunk.size)
                } catch (e: Exception) {
                    if (!scoKeepaliveStop) {
                        log("$tag: SCO keepalive " +
                            "write threw: ${e.message}")
                    }
                    break
                }
                if (n <= 0) {
                    if (!scoKeepaliveStop) {
                        log("$tag: SCO keepalive " +
                            "write error $n; stopping")
                    }
                    break
                }
                scoKeepaliveWrites++
            }
        }, "sco-keepalive").apply {
            isDaemon = true; start()
        }
    }

    private fun stopScoKeepalive(tag: String) {
        val track = scoKeepaliveTrack ?: return
        scoKeepaliveStop = true
        scoKeepaliveTrack = null
        try { track.pause() } catch (e: Exception) { }
        try { track.flush() } catch (e: Exception) { }
        try { track.stop() } catch (e: Exception) { }
        try { track.release() } catch (e: Exception) { }
        val thread = scoKeepaliveThread
        scoKeepaliveThread = null
        try { thread?.join(500) } catch (e: Exception) { }
        log("$tag: SCO keepalive stopped " +
            "writes=$scoKeepaliveWrites")
    }

    private fun stopBtSco(tag: String) {
        stopScoKeepalive(tag)
        if (!scoWanted && scoFocusRequest == null) return
        scoWanted = false
        val am = audioManager() ?: return
        try {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
            if (am.mode ==
                AudioManager.MODE_IN_COMMUNICATION
            ) {
                am.mode = AudioManager.MODE_NORMAL
            }
            log("$tag: SCO stopped")
        } catch (e: Exception) {
            log("$tag: SCO stop failed: ${e.message}")
        } finally {
            abandonScoFocus(am, tag)
        }
    }

    /**
     * Short earphone beep for screen-off feedback: 880 Hz on
     * start, 660 Hz double-beep on stop, 220 Hz NACK when a
     * start failed. Rendered sine PCM via AudioTrack
     * (USAGE_MEDIA, ~0.5 full scale) because ToneGenerator at
     * volume 40 was inaudible in the earphones on device
     * (0.11.3). Played on a short-lived thread so the worker
     * is not blocked; the track is released after playback.
     * The start beep overlaps the recording head — recording
     * starts immediately (no onset latency) and the 150 ms
     * beep leaking into the headset mic is minimal; speaking
     * after the beep is the natural rhythm anyway.
     */
    private fun beep(kind: BeepTone.Kind) {
        // Manner mode (0.20.23): vibrate the same
        // rhythm instead of sounding, unless the
        // setting says always sound.
        if (audioDecision(AudioPolicy.SoundKind.BEEP) ==
            AudioPolicy.Decision.VIBRATE
        ) {
            vibratePattern(
                when (kind) {
                    BeepTone.Kind.START ->
                        longArrayOf(0, 80)
                    BeepTone.Kind.STOP ->
                        longArrayOf(0, 70, 80, 70)
                    BeepTone.Kind.NACK ->
                        longArrayOf(0, 220)
                    BeepTone.Kind.BADGE ->
                        longArrayOf(0, 70, 90, 70)
                },
                "beep ${kind.label}"
            )
            return
        }
        // 0.20.27 (record 130): while SCO is up,
        // A2DP is suspended, so an A2DP-pinned
        // USAGE_MEDIA beep never reaches the
        // earphone (start beep inaudible,
        // 2026-12-26 16:40). Ride the SCO downlink
        // instead: voice-communication usage, SCO
        // device pin, 8 kHz rendering.
        val sco = scoConnected
        val rate = AudioPolicy.beepSampleRateHz(sco)
        log("headset: beep ${kind.label} sco=$sco")
        Thread {
            var track: AudioTrack? = null
            try {
                val pcm = BeepTone.render(kind, rate)
                val bytes = pcm.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(
                                if (sco) {
                                    AudioAttributes
                                        .USAGE_VOICE_COMMUNICATION
                                } else {
                                    AudioAttributes.USAGE_MEDIA
                                }
                            )
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                val pinned = pinBeepOutput(track, sco)
                track.play()
                log(
                    "headset: beep routed=" +
                        (track.routedDevice?.let {
                            audioDeviceTypeName(it.type)
                        } ?: "null") + " pin=$pinned"
                )
                // Static mode: wait out the buffer, then release.
                Thread.sleep(pcm.size * 1000L / rate + 100)
            } catch (e: Exception) {
                log("headset: beep failed: ${e.message}")
            } finally {
                try { track?.stop() } catch (e: Exception) { /* ignore */ }
                try { track?.release() } catch (e: Exception) { /* ignore */ }
            }
        }.apply { isDaemon = true; name = "beep-${kind.label}" }.start()
    }

    private fun doConfirm(source: String) {
        if (pairing.confirm()) {
            log("pairing: confirmed via $source; sending pairing_confirmed")
            updateStatus("confirmed; waiting for provision_v2")
            val conn = pairingConn ?: activeConn
            if (conn != null) {
                sendStatus(conn, "pairing_confirmed")
            } else {
                log("pairing: confirmed but no live connection to answer on")
            }
        } else {
            log("pairing: confirm via $source ignored (state=${pairing.state})")
        }
        refreshConfirmUi()
    }

    private fun updateStatus(text: String) {
        statusText = "name: $deviceName\nnode: $nodeId\nstatus: $text"
        uiListener?.onStatus(statusText)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        // SimpleDateFormat is not thread-safe and log() is called from
        // the UI, binder, worker and scheduler threads: the format runs
        // inside the logLines lock, serialized with the deque it feeds.
        val line = synchronized(logLines) {
            val l = "${timeFmt.format(Date())} $msg"
            logLines.addLast(l)
            while (logLines.size > 40) logLines.removeFirst()
            l
        }
        uiListener?.onLog(logText())
        mirrorToNus(msg)
    }

    /**
     * The Nordic UART TX is the gadget's debug console (mgcommands.h): the
     * log mirrors there, on a set-up device only for a connection whose
     * token proof matched. Best effort and silent: a failed mirror must
     * never recurse into the log.
     */
    private fun mirrorToNus(msg: String) {
        val tx = nusTxChar ?: return
        val conn = activeConn ?: return
        if (!conn.nusSubscribed) return
        if (isSetUp() && conn.mg.proofMatched != true) return
        val bytes = (msg + "\n").toByteArray(Charsets.UTF_8)
        val max = minOf(conn.mtu - 3, 512).coerceAtLeast(1)
        val part = if (bytes.size > max) bytes.copyOfRange(0, max) else bytes
        try {
            worker.execute {
                try {
                    // Through notifyOne, not a raw notify: onNotificationSent
                    // carries no characteristic, so this notification's late
                    // callback could otherwise release the latch a paced send
                    // (notifyOne) is waiting on and defeat its pacing. Paced
                    // like every other send, the mirror's own callback is
                    // consumed before the task ends and nothing of the
                    // mirror's is left outstanding.
                    notifyOne(conn, tx, part)
                } catch (e: Exception) {
                    // silent by design
                }
            }
        } catch (e: Exception) {
            // Worker already shut down (stop racing a log from a
            // receiver/binder thread): the mirror is best-effort.
        }
    }

    // ------------------------------------------------- musegadgets storage

    /** Set up = a provisioned token pair is stored (M1's commit marker). */
    private fun isSetUp(): Boolean {
        val prefs = pairingPrefs()
        return prefs.getBoolean("paired", false) &&
            !prefs.getString("access_token", null).isNullOrEmpty()
    }

    /**
     * The token proof key K. Derived once from the access token setup
     * provisioned (mgcommands.h: "K is derived once, at setup, and not
     * again at a credentials_update") and frozen in prefs; a later
     * credentials_update replaces the pair but never K. A fresh setup
     * (storeCredentials) re-derives and replaces it.
     */
    private fun frozenProofKey(): ByteArray? {
        val prefs = pairingPrefs()
        prefs.getString("proof_key_b64", null)?.let {
            try {
                return android.util.Base64.decode(it, android.util.Base64.NO_WRAP)
            } catch (e: Exception) {
                // fall through and derive
            }
        }
        val token = prefs.getString("access_token", null)?.takeIf { it.isNotEmpty() } ?: return null
        val k = MgCrypto.proofKey(token, nodeId)
        prefs.edit()
            .putString("proof_key_b64", android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP))
            .apply()
        log("mg: proof key K derived from the provisioned access token and frozen (len=${k.size})")
        return k
    }

    private fun storedMgCreds(): MgCreds? {
        val prefs = pairingPrefs()
        val access = prefs.getString("access_token", null)?.takeIf { it.isNotEmpty() } ?: return null
        val refresh = prefs.getString("refresh_token", null)?.takeIf { it.isNotEmpty() } ?: return null
        val expires = prefs.getLong("access_expires_at", -1L).takeIf { it > 0 }
        return MgCreds(access, refresh, expires)
    }

    /** credentials_update storage: the pair (+expiry) only; K stays frozen. */
    private fun storeMgCreds(c: MgCreds): Boolean {
        return try {
            val edit = pairingPrefs().edit()
            edit.putString("access_token", c.accessToken)
            edit.putString("refresh_token", c.refreshToken)
            if (c.expiresAt != null) edit.putLong("access_expires_at", c.expiresAt)
            else edit.remove("access_expires_at")
            edit.apply()
            true
        } catch (e: Exception) {
            log("mg: credentials_update store failed: ${e.message}")
            false
        }
    }

    private fun mgSettingGet(id: Int): Int? {
        if (id != MgConnection.SET_AUDIO_CODEC) return null
        val v = appContext.getSharedPreferences("mg_settings", Context.MODE_PRIVATE).getInt("audio_codec", -1)
        return if (v >= 0) v else null
    }

    private fun mgSettingSet(id: Int, value: Int) {
        if (id != MgConnection.SET_AUDIO_CODEC) return
        appContext.getSharedPreferences("mg_settings", Context.MODE_PRIVATE).edit()
            .putInt("audio_codec", value).apply()
    }

    /** device.location backend (0.16.0, LocationFetcher). */
    private val locationFetcher = LocationFetcher(appContext) { log(it) }

    /**
     * Geofence reminders (0.18.12, record 71): the monitor
     * subscribes only while an area is enabled, judges
     * fixes with Geofence.evaluate, and fires the canned
     * text through the send queue (pinned destination
     * chat when the entry has one, else the chat open
     * at fire time; queued behind an in-flight turn).
     * Coordinates stay in ui prefs on this device; logs
     * are band/accuracy only.
     */
    private val geofenceMonitor = GeofenceMonitor(
        appContext = appContext,
        log = { log(it) },
        loadEntries = {
            Geofence.parse(
                uiPrefs().getString("geofence_reminders", null)
            )
        },
        saveEntries = { entries ->
            uiPrefs().edit()
                .putString(
                    "geofence_reminders",
                    Geofence.serialize(entries)
                )
                .apply()
            uiListener?.onGeofencesChanged()
        },
        onFire = { entry, fired ->
            fireGeofenceReminder(entry, fired)
        }
    )

    /** Reconcile geofence monitoring after a UI edit. */
    fun refreshGeofence() {
        geofenceMonitor.refresh()
    }

    /**
     * Serialized registry edit for the settings UI
     * (record 83 #17): the transform runs under the
     * monitor lock, the same one fix evaluation and
     * geofence.set/cancel use, so a UI edit cannot
     * load-modify-save over a concurrent fire/invoke
     * update (or be overwritten by one). Returns the
     * stored registry.
     */
    fun updateGeofences(
        transform: (List<Geofence.Entry>) -> List<Geofence.Entry>
    ): List<Geofence.Entry> =
        geofenceMonitor.updateEntries { entries ->
            val updated = transform(entries)
            updated to updated
        }

    /**
     * geofence.set (0.18.17, record 77): Muse registers an
     * area reminder (centre it looked up) into the same
     * registry the settings UI edits; the monitor starts
     * watching at once when enabled. An explicit id
     * updates that entry (inside/candidate reset, like a
     * UI edit); no id mints one. chat_session_id pins
     * the destination chat (record 148); omitted means
     * unspecified, including on update. Coordinates
     * ride in the payload (record 143), never the log.
     */
    private fun geofenceSet(params: Map<String, Any?>): Any? {
        return when (val req = Geofence.parseSetParams(params)) {
            is Geofence.SetRequest.Err -> {
                log("geofence: set rejected (${req.error})")
                Geofence.errorPayload(req.error)
            }
            is Geofence.SetRequest.Ok ->
                geofenceMonitor.updateEntries { entries ->
                    val existing = req.id?.let { id ->
                        entries.firstOrNull { it.id == id }
                    }
                    if (req.id != null && existing == null) {
                        entries to Geofence.errorPayload(
                            "no geofence with id ${req.id}"
                        )
                    } else if (existing == null &&
                        entries.size >= Geofence.MAX_ENTRIES
                    ) {
                        entries to Geofence.errorPayload(
                            "too many geofences " +
                                "(max ${Geofence.MAX_ENTRIES})"
                        )
                    } else {
                        val entry = Geofence.validated(
                            id = existing?.id ?: ("g" +
                                java.util.UUID.randomUUID()
                                    .toString().replace("-", "")
                                    .substring(0, 12)),
                            name = req.name,
                            latitude = req.latitude,
                            longitude = req.longitude,
                            radiusM = req.radiusM,
                            message = req.message,
                            once = req.once,
                            enabled = req.enabled,
                            transition = req.transition,
                            targetChatId = req.targetChatId
                        )
                        if (entry == null) {
                            // parseSetParams already validated;
                            // unreachable in practice.
                            entries to Geofence.errorPayload(
                                "invalid geofence"
                            )
                        } else {
                            log(Geofence.logLine("set", entry))
                            updateStatus(
                                "エリアリマインダーを登録: " +
                                    entry.name
                            )
                            Geofence.upsert(entries, entry) to
                                Geofence.setPayload(entry)
                        }
                    }
                }
        }
    }

    private fun geofenceCancel(params: Map<String, Any?>): Any? {
        val id = Geofence.parseCancelParams(params)
            ?: return Geofence.errorPayload("id is required")
        return geofenceMonitor.updateEntries { entries ->
            val removed = entries.any { it.id == id }
            log("geofence: cancel id=$id removed=$removed")
            Geofence.remove(entries, id) to
                Geofence.cancelPayload(id, removed)
        }
    }

    /**
     * REON POCKET TAG monitoring (0.18.15, record 75):
     * duty-cycled background BLE scan, only while the
     * owner enabled it in settings (default off, battery
     * unobserved). reon.tag.read answers from the cache
     * with age_s and kicks a fresh window when stale,
     * mirroring device.location. The tag address never
     * leaves the device.
     */
    private val reonTagMonitor = ReonTagMonitor(
        appContext = appContext,
        log = { log(it) },
        isEnabled = { isReonMonitoringEnabled() },
        // Duty-cycle steady lines: logcat only, they
        // would flood the 40-line in-app ring (record
        // 83 low).
        debugLog = { Log.d(TAG, it) }
    )

    fun isReonMonitoringEnabled(): Boolean =
        uiPrefs().getBoolean("reon_tag_monitoring", false)

    /** Settings toggle: persist + reconcile the scan. */
    fun setReonMonitoringEnabled(enabled: Boolean) {
        uiPrefs().edit()
            .putBoolean("reon_tag_monitoring", enabled)
            .apply()
        log("reon: monitoring setting=$enabled")
        reonTagMonitor.refresh()
    }

    /** Settings-row summary (state + cached reading). */
    fun reonSummary(): String = ReonTag.summaryText(
        reonTagMonitor.latest,
        System.currentTimeMillis(),
        isReonMonitoringEnabled()
    )

    /** Diagnostic scan screen heard a packet: share it
     *  with the invoke cache (service-UUID-confirmed
     *  packets only, record 83 #9). */
    fun noteReonExternal(
        parsed: ReonTag.Parsed, rssi: Int,
        serviceUuidSeen: Boolean
    ) {
        reonTagMonitor.noteExternal(
            parsed, rssi, serviceUuidSeen
        )
    }

    private fun reonTagRead(): Any? {
        val now = System.currentTimeMillis()
        val fresh = reonTagMonitor.kickFreshScan(now)
        val payload = ReonTag.payload(
            reonTagMonitor.latest, now,
            isReonMonitoringEnabled(), fresh
        )
        log(
            "reon: read ok=${payload["ok"]} " +
                "age_s=${payload["age_s"]} " +
                "freshScan=$fresh"
        )
        return payload
    }

    private fun fireGeofenceReminder(
        entry: Geofence.Entry,
        fired: Geofence.Transition
    ): Boolean {
        // Record 83 #17: with the session down, refuse
        // here instead of queueing behind an in-flight
        // turn — the monitor then re-arms the entry
        // (once entries included) and a later fix
        // retries. Queueing accepted the fire, stored
        // once=false, and the queue discard on Wi-Fi
        // loss lost the reminder for good. A queued
        // item that is dropped later is re-armed by
        // rearmDroppedGeofences via its geofenceId.
        if (!wifiSession.isUp()) {
            log(
                Geofence.fireLogLine(entry, "refused-session-down")
            )
            return false
        }
        val time = SimpleDateFormat("HH:mm", Locale.JAPAN)
            .format(Date())
        // Destination resolved once, here at fire time
        // (record 148): the pinned chat when the entry
        // has one, else the chat open now. The queued
        // item carries it fixed, so a chat switch while
        // it waits behind a turn cannot move it — and
        // fixedChat items survive that switch in the
        // queue (SendQueue.removeOtherChatItems).
        val result = submitSend(
            SendQueue.Item(
                SendQueue.Kind.TEXT,
                text = Geofence.cannedText(entry, time, fired),
                sessionId = Geofence.resolveTargetChatId(
                    entry, sideChatId()
                ),
                geofenceId = entry.id,
                fixedChat = Geofence.hasPinnedTarget(entry)
            )
        )
        log(
            Geofence.fireLogLine(
                entry, result.name.lowercase(Locale.US)
            )
        )
        if (result != SubmitResult.REFUSED) {
            updateStatus("エリアリマインダー『${entry.name}』を送信")
        }
        return result != SubmitResult.REFUSED
    }

    // -------------------------------------------------- alarms (0.18.13)
    //
    // Plan §2: alarm.set/cancel/list over link.invoke
    // (params plumbing landed with this), AlarmManager
    // .setAlarmClock on the device so it rings offline
    // and through Doze, prefs persistence + boot
    // re-register, alarm sound + label TTS, stop/snooze
    // on screen and PTT/headset stop. A timer is the
    // same path with at_epoch_ms converted by Muse.

    /**
     * Serializes the registry AND the ringing state
     * (record 83 #4): start/stop/snooze arrive from the
     * main thread, the PTT/headset worker and the
     * link.invoke threads, and an unlocked stop landing
     * mid-start used to clear ringingAlarm before the
     * ringtone/vibration/WakeLock existed, leaving a
     * ring nothing could stop. Every ringing field
     * below is touched only under this lock (the speak
     * repeat re-checks under it too); ringingAlarm stays
     * @Volatile for lock-free readers (Activity paint,
     * PTT/headset routing). Lock order: alarmLock ->
     * ttsLock (alarm stop drops forced speech); nothing
     * takes alarmLock under ttsLock.
     */
    private val alarmLock = Any()

    /**
     * Ringing queue (record 83 #14-2): an alarm firing
     * while another rings waits instead of replacing
     * (and silently losing) the first. Touched only
     * under alarmLock.
     */
    private val alarmQueue = Alarm.RingQueue()

    /**
     * Currently ringing alarm (alarmQueue.current),
     * for the Activity + PTT.
     */
    @Volatile var ringingAlarm: Alarm.Entry? = null
        private set

    /** Alarms waiting behind the ringing one (#14-2). */
    fun alarmWaitingCount(): Int =
        synchronized(alarmLock) { alarmQueue.waitingCount }

    private var alarmRingtone: Ringtone? = null
    private var alarmWakeLock: PowerManager.WakeLock? = null
    private var alarmRingTimeout: Runnable? = null
    private var alarmSpeakRepeat: Runnable? = null

    private fun loadAlarms(): List<Alarm.Entry> =
        Alarm.parse(uiPrefs().getString("alarms", null))

    private fun saveAlarms(entries: List<Alarm.Entry>) {
        uiPrefs().edit()
            .putString("alarms", Alarm.serialize(entries))
            .apply()
        uiListener?.onAlarmsChanged()
    }

    /** Pending alarms for the settings list. */
    fun alarms(): List<Alarm.Entry> = loadAlarms()

    /**
     * Re-arm stored alarms: prune long-stale ones,
     * schedule the rest. A just-missed alarm fires
     * immediately. Called by GadgetService from
     * onStartCommand (after any cold-start fire is
     * handled, #14-1), never from start().
     */
    fun rescheduleAlarms(reason: String) {
        synchronized(alarmLock) {
            val now = System.currentTimeMillis()
            val stored = loadAlarms()
            val kept = Alarm.pruneStale(stored, now)
            if (kept.size != stored.size) {
                log(
                    "alarm: pruned ${stored.size - kept.size} " +
                        "stale alarm(s) ($reason)"
                )
                saveAlarms(kept)
            }
            AlarmScheduler.scheduleAll(appContext, kept)
            if (kept.isNotEmpty()) {
                log("alarm: ${kept.size} armed ($reason)")
            }
        }
    }

    private fun alarmSet(params: Map<String, Any?>): Any? {
        val now = System.currentTimeMillis()
        return when (val req = Alarm.parseSetParams(params, now)) {
            is Alarm.SetRequest.Err -> {
                log("alarm: set rejected (${req.error})")
                Alarm.errorPayload(req.error, now)
            }
            is Alarm.SetRequest.Ok -> synchronized(alarmLock) {
                val entries = loadAlarms()
                if (entries.size >= Alarm.MAX_ENTRIES) {
                    log("alarm: set rejected (list full)")
                    Alarm.errorPayload(
                        "too many alarms (max ${Alarm.MAX_ENTRIES})",
                        now
                    )
                } else {
                    val entry = Alarm.Entry(
                        id = "a" + java.util.UUID.randomUUID()
                            .toString().replace("-", "")
                            .substring(0, 12),
                        atMs = req.atMs,
                        label = req.label
                    )
                    saveAlarms(Alarm.upsert(entries, entry))
                    AlarmScheduler.schedule(appContext, entry)
                    log(Alarm.logLine("set", entry))
                    updateStatus(
                        "アラームを設定: " +
                            SimpleDateFormat(
                                "M/d HH:mm", Locale.JAPAN
                            ).format(Date(entry.atMs))
                    )
                    Alarm.setPayload(entry)
                }
            }
        }
    }

    private fun alarmCancel(params: Map<String, Any?>): Any? {
        val id = Alarm.parseCancelParams(params)
            ?: return Alarm.errorPayload(
                "id is required",
                System.currentTimeMillis()
            )
        return synchronized(alarmLock) {
            val entries = loadAlarms()
            var removed = entries.any { it.id == id }
            if (removed) {
                saveAlarms(Alarm.remove(entries, id))
                AlarmScheduler.cancel(appContext, id)
            }
            // Cancelling the ringing alarm stops it and
            // promotes the next waiting one; cancelling a
            // waiting alarm just dequeues it (#14-2).
            // Either counts as removed even though fired
            // entries already left the registry.
            when (val r = alarmQueue.cancel(id)) {
                is Alarm.RingQueue.CancelResult.Current -> {
                    removed = true
                    teardownRingLocked(r.entry, "alarm.cancel")
                    advanceRingQueueLocked()
                }
                Alarm.RingQueue.CancelResult.Waiting -> {
                    removed = true
                    // Refresh the overlay's waiting count.
                    uiListener?.onAlarmRinging(ringingAlarm)
                }
                Alarm.RingQueue.CancelResult.Unknown -> Unit
            }
            log("alarm: cancel id=$id removed=$removed")
            Alarm.cancelPayload(id, removed)
        }
    }

    /** Cancel from the settings list. */
    fun cancelAlarm(id: String) {
        alarmCancel(mapOf("id" to id))
    }

    /**
     * AlarmManager fired (via AlarmReceiver ->
     * GadgetService): drop the entry, ring until stopped,
     * snoozed, or the ring timeout. An id that is no
     * longer stored was cancelled in a race; stay quiet.
     */
    fun onAlarmFired(id: String) {
        // Registry removal + ring start atomic under
        // alarmLock (#4): a cancel landing between them
        // would see neither entry nor ringing alarm and
        // the ring would start anyway.
        synchronized(alarmLock) {
            val entries = loadAlarms()
            val entry = entries.firstOrNull { it.id == id }
            if (entry == null) {
                log("alarm: trigger for unknown id=$id; ignored")
                return
            }
            saveAlarms(Alarm.remove(entries, id))
            log(Alarm.logLine("fire", entry))
            // Same-minute alarms queue behind the
            // ringing one instead of replacing it
            // (#14-2); the first used to vanish here
            // with no notice after leaving the registry.
            if (alarmQueue.offer(entry)) {
                startAlarmRingingLocked(entry)
            } else {
                log(
                    Alarm.logLine("queued behind ringing", entry) +
                        " waiting=${alarmQueue.waitingCount}"
                )
                updateStatus(
                    "アラーム待機中（${alarmQueue.waitingCount}件）: " +
                        entry.label
                )
                // Refresh the overlay's waiting count.
                uiListener?.onAlarmRinging(ringingAlarm)
            }
        }
    }

    /**
     * Caller holds alarmLock (#4: whole start is
     * atomic) and [entry] is alarmQueue.current.
     */
    private fun startAlarmRingingLocked(entry: Alarm.Entry) {
        ringingAlarm = entry
        updateStatus("アラーム: ${entry.label}")
        uiListener?.onAlarmRinging(entry)
        // Partial wake lock for the ring duration so the
        // sound/TTS survive screen-off; released on stop.
        try {
            val pm = appContext.getSystemService(
                Context.POWER_SERVICE
            ) as PowerManager
            alarmWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "atomgadget:alarm"
            ).apply {
                setReferenceCounted(false)
                acquire(Alarm.RING_TIMEOUT_MS + 60_000L)
            }
        } catch (e: Exception) {
            log("alarm: wake lock failed: ${e.message}")
        }
        try {
            val uri = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_ALARM
            ) ?: RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            )
            if (uri != null) {
                alarmRingtone = RingtoneManager
                    .getRingtone(appContext, uri)?.apply {
                        audioAttributes = AudioAttributes.Builder()
                            .setUsage(
                                AudioAttributes.USAGE_ALARM
                            )
                            .setContentType(
                                AudioAttributes
                                    .CONTENT_TYPE_SONIFICATION
                            )
                            .build()
                        isLooping = true
                        play()
                    }
            }
        } catch (e: Exception) {
            log("alarm: ringtone failed: ${e.message}")
        }
        try {
            val vibrator = appContext.getSystemService(
                Context.VIBRATOR_SERVICE
            ) as? Vibrator
            // USAGE_ALARM (record 83 #15): without it
            // DND / manner mode could suppress the
            // vibration of an explicit alarm.
            vibrator?.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0, 500, 500), 0
                ),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SONIFICATION
                    )
                    .build()
            )
        } catch (e: Exception) {
            log("alarm: vibrate failed: ${e.message}")
        }
        // Label TTS over the ringtone, repeated while
        // ringing; force=true so a muted reply setting
        // does not silence an explicit alarm.
        val speak = object : Runnable {
            override fun run() {
                // Re-check + re-post under alarmLock (#4):
                // a stop between the check and the post
                // must not leave a repeat (or a forced
                // utterance) behind after ringing ended.
                synchronized(alarmLock) {
                    if (ringingAlarm?.id != entry.id) return
                    speakReply(
                        Alarm.spokenText(entry), force = true
                    )
                    alarmSpeakRepeat = this
                    avatarHandler.postDelayed(this, 60_000L)
                }
            }
        }
        alarmSpeakRepeat = speak
        avatarHandler.postDelayed(speak, 1_500L)
        val timeout = Runnable {
            stopAlarmRinging("ring timeout")
        }
        alarmRingTimeout = timeout
        avatarHandler.postDelayed(timeout, Alarm.RING_TIMEOUT_MS)
    }

    /**
     * Stop ringing (screen button / PTT / headset /
     * timeout). The next waiting alarm, if any, starts
     * at once (#14-2) — stopping one same-minute alarm
     * must not silence the other; press stop again for
     * it. [advance] is false only on service stop,
     * where the whole queue ends with the service.
     */
    fun stopAlarmRinging(reason: String, advance: Boolean = true) {
        synchronized(alarmLock) {
            stopAlarmRingingLocked(reason, advance)
        }
    }

    /** Caller holds alarmLock (#4). */
    private fun stopAlarmRingingLocked(
        reason: String, advance: Boolean = true
    ) {
        val was = ringingAlarm
        if (was == null) {
            if (!advance) alarmQueue.clear()
            return
        }
        teardownRingLocked(was, reason)
        if (!advance) {
            val dropped = alarmQueue.clear()
            ringingAlarm = null
            if (dropped > 1) {
                log(
                    "alarm: service stop dropped " +
                        "${dropped - 1} waiting alarm(s)"
                )
            }
            uiListener?.onAlarmRinging(null)
            return
        }
        advanceRingQueueLocked()
    }

    /**
     * Promote the next waiting alarm after the current
     * ring was torn down (caller holds alarmLock and
     * alarmQueue.current is the finished entry or
     * already cleared by cancel). Starts it, or clears
     * the overlay when nothing waits.
     */
    private fun advanceRingQueueLocked() {
        val next = alarmQueue.finish()
        ringingAlarm = next
        if (next != null) {
            log(Alarm.logLine("ring next queued", next))
            startAlarmRingingLocked(next)
        } else {
            uiListener?.onAlarmRinging(null)
        }
    }

    /**
     * Tear down the audible ring for [was] (timeout /
     * speak-repeat callbacks, ringtone, vibration,
     * wake lock, forced TTS). Caller holds alarmLock
     * and owns queue/ringingAlarm/UI transitions.
     */
    private fun teardownRingLocked(
        was: Alarm.Entry, reason: String
    ) {
        alarmRingTimeout?.let { avatarHandler.removeCallbacks(it) }
        alarmRingTimeout = null
        alarmSpeakRepeat?.let {
            avatarHandler.removeCallbacks(it)
        }
        alarmSpeakRepeat = null
        try { alarmRingtone?.stop() } catch (e: Exception) {
            // Already stopped; nothing to do.
        }
        alarmRingtone = null
        try {
            (appContext.getSystemService(
                Context.VIBRATOR_SERVICE
            ) as? Vibrator)?.cancel()
        } catch (e: Exception) {
            // Ignore: vibration ends on its own.
        }
        try {
            if (alarmWakeLock?.isHeld == true) {
                alarmWakeLock?.release()
            }
        } catch (e: Exception) {
            // Ignore: the acquire timeout releases it.
        }
        alarmWakeLock = null
        // The label utterance stops with the ring (#13-2):
        // drop forced speech only, queued replies stay.
        dropForcedSpeech("alarm stop ($reason)")
        log(Alarm.logLine("stop ($reason)", was))
    }

    /**
     * Snooze the ringing alarm by 5 minutes (plan). The
     * whole transition holds alarmLock (#4): registry
     * save, AlarmManager schedule and ring stop are
     * atomic against a racing alarm.cancel, so cancel
     * either lands first (ringing gone, snooze no-ops)
     * or after (it removes + cancels the snoozed entry)
     * — never a prefs-less ghost trigger.
     */
    fun snoozeAlarm() {
        synchronized(alarmLock) {
            val entry = ringingAlarm ?: return
            val snoozed = Alarm.snoozed(
                entry, System.currentTimeMillis()
            )
            // upsertForce (#14-2): at the 32-entry cap the
            // plain upsert silently kept the old registry
            // while the trigger below was still scheduled,
            // so the snooze woke the screen and was then
            // ignored as an unknown id.
            saveAlarms(Alarm.upsertForce(loadAlarms(), snoozed))
            AlarmScheduler.schedule(appContext, snoozed)
            log(Alarm.logLine("snooze", snoozed))
            updateStatus(
                "スヌーズ: " + SimpleDateFormat(
                    "HH:mm", Locale.JAPAN
                ).format(Date(snoozed.atMs)) + "に再鳴動"
            )
            stopAlarmRingingLocked("snooze")
        }
    }

    /**
     * The link.register document this Atom sends when a VM session
     * opens (BLE session and Wi-Fi Noise session share the vocabulary;
     * the Wi-Fi side passes a UUID id, as the Linux client does).
     */
    private fun mgRegisterMessage(id: String = "reg-1"): Map<String, Any?> = linkedMapOf(
        "type" to "req",
        "id" to id,
        "method" to "link.register",
        "params" to linkedMapOf(
            "node_id" to nodeId,
            "display_name" to deviceName,
            "platform" to "android",
            "version" to VERSION,
            "device_family" to "gadget",
            "model_id" to "atom",
            "metadata" to linkedMapOf("model_name" to "Atom"),
            "is_wakeup_supported" to true,
            "commands_v2" to linkedMapOf(
                "display.card" to linkedMapOf(
                    "description" to "Show a card on the home screen: a title and a body.",
                    "required" to linkedMapOf(
                        "title" to linkedMapOf(
                            "type" to "string", "description" to "Up to 40 characters"
                        ),
                        "body" to linkedMapOf(
                            "type" to "string", "description" to "Up to 200 characters"
                        )
                    ),
                    "optional" to emptyMap<String, Any?>(),
                    "timeout_ms" to 5000
                ),
                "device.health" to linkedMapOf(
                    "description" to "Battery and connection status.",
                    "required" to emptyMap<String, Any?>(),
                    "optional" to emptyMap<String, Any?>(),
                    "timeout_ms" to 5000
                ),
                DeviceGuide.COMMAND to DeviceGuide.spec(),
                DeviceGuide.HELP_COMMAND to DeviceGuide.helpSpec(),
                DeviceLocation.COMMAND to DeviceLocation.spec(),
                Alarm.SET_COMMAND to Alarm.setSpec(),
                Alarm.CANCEL_COMMAND to Alarm.cancelSpec(),
                Alarm.LIST_COMMAND to Alarm.listSpec(),
                Geofence.SET_COMMAND to Geofence.setSpec(),
                Geofence.CANCEL_COMMAND to Geofence.cancelSpec(),
                Geofence.LIST_COMMAND to Geofence.listSpec(),
                ReonTag.COMMAND to ReonTag.spec(),
                ChatBadges.COMMAND to ChatBadges.spec(),
                ChatListCommand.COMMAND to ChatListCommand.spec(),
                OsmMap.COMMAND to OsmMap.spec(),
                LedCommand.COMMAND to LedCommand.spec()
            )
        )
    )

    /**
     * Answers a link.invoke for the commands mgRegisterMessage
     * declares. Since 0.18.13 the handler also receives the
     * params object (both BLE and Wi-Fi paths; it used to be
     * dropped), which argument-taking commands need:
     * alarm.set/cancel/list (plan §2),
     * geofence.set/cancel/list (0.18.17) and display.card's
     * title/body (still acknowledged + length-logged only,
     * rendering is a separate item). device.health reports
     * the battery level; device.guide returns the Markdown
     * usage guide (DeviceGuide, protocols/DEVICE.md);
     * device.location answers with the last known location
     * and kicks a single-shot fix (never blocks).
     */
    private fun mgInvoke(
        name: String, params: Map<String, Any?>
    ): Any? = when (name) {
        "display.card" -> {
            val title = params["title"] as? String
            val body = params["body"] as? String
            log(
                "mg: display.card invoked " +
                    "(titleLen=${title?.length} " +
                    "bodyLen=${body?.length}; not rendered yet)"
            )
            updateStatus("display.card invoked")
            linkedMapOf("shown" to true)
        }
        "device.health" -> linkedMapOf(
            "battery" to currentBatteryLevel(), "overall" to "ok"
        )
        DeviceGuide.COMMAND -> DeviceGuide.payload()
        DeviceGuide.HELP_COMMAND ->
            DeviceGuide.helpPayload(params["topic"] as? String)
        DeviceLocation.COMMAND -> locationFetcher.current()
        Alarm.SET_COMMAND -> alarmSet(params)
        Alarm.CANCEL_COMMAND -> alarmCancel(params)
        Alarm.LIST_COMMAND -> Alarm.listPayload(
            loadAlarms(), System.currentTimeMillis()
        )
        Geofence.SET_COMMAND -> geofenceSet(params)
        Geofence.CANCEL_COMMAND -> geofenceCancel(params)
        Geofence.LIST_COMMAND -> Geofence.listPayload(
            Geofence.parse(
                uiPrefs().getString("geofence_reminders", null)
            )
        )
        ReonTag.COMMAND -> reonTagRead()
        ChatBadges.COMMAND -> displayBadge(params)
        ChatListCommand.COMMAND -> displayChats(params)
        OsmMap.COMMAND -> displayMap(params)
        LedCommand.COMMAND -> deviceLed(params)
        else -> null
    }

    // ------------------------------------------------------------------ Wi-Fi session (W1 0.8.0, W3 0.9.0)
    //
    // Noise session to the VM over Wi-Fi: link.register, link.invoke
    // answers, chat subscribe, and voice-memo turns. The supervisor
    // keeps it resident with backoff; PTT routes to the voice memo
    // while it is up and to BLE LC3 otherwise. Tokens refreshed on
    // this path land in wifi_* prefs keys only — BLE-provisioned
    // credentials are never overwritten here (reconciliation is W2).

    private val wifiSession: WifiSession = WifiSession(
        config = {
            val prefs = pairingPrefs()
            val access = prefs.getString("wifi_access_token", null)?.takeIf { it.isNotEmpty() }
                ?: prefs.getString("access_token", null)?.takeIf { it.isNotEmpty() }
            val refresh = prefs.getString("wifi_refresh_token", null)?.takeIf { it.isNotEmpty() }
                ?: prefs.getString("refresh_token", null)?.takeIf { it.isNotEmpty() }
            if (access == null || refresh == null) {
                null
            } else {
                WifiSession.Config(
                    nodeId = nodeId,
                    accessToken = access,
                    refreshToken = refresh,
                    sdkToken = prefs.getString("sdk_token", null)?.takeIf { it.isNotEmpty() },
                    apiUrlV2 = prefs.getString("api_url_v2", "") ?: "",
                    noiseHost = prefs.getString("noise_host", "") ?: "",
                    preferredVmId = prefs.getString("preferred_vm_id", "") ?: ""
                )
            }
        },
        registerMessage = { id -> mgRegisterMessage(id) },
        invokeHandler = { name, params -> mgInvoke(name, params) },
        storeWifiTokens = { access, refresh ->
            pairingPrefs().edit()
                .putString("wifi_access_token", access)
                .putString("wifi_refresh_token", refresh)
                .apply()
        },
        onState = { state ->
            applyWifiState(state, fetchHistory = true)
        },
        onReply = { text, userText, spokenText ->
            presentReply(text, userText, spokenText)
        },
        onEarlyReply = { text, spoken -> presentEarlyReply(text, spoken) },
        onTranscript = { text -> applyTranscript(text) },
        onActivity = { code, text -> applyActivity(code, text) },
        onTurnEnded = {
            // Every memo-turn ending lands here exactly once
            // (review #2); the delayed, re-checked release lets
            // TTS finish without leaking the lock on failures.
            // memoTurnInFlight is cleared inside
            // drainSendQueue under sendQueueLock (0.16.1
            // review #1): clearing it here let a racing
            // submitSend claim the turn, after which the
            // drain posted in parallel, failed, and dropped
            // the whole queue.
            // A list-request or fixed-destination turn
            // ran subscribed to another chat (0.20.20 /
            // record 148); restore the conversation
            // subscription before draining queued items
            // addressed to it (draining may immediately
            // retarget again for the next fixed item).
            restoreSubscriptionOverride("turn done")
            drainSendQueue()
            refreshAvatar()
            scheduleWakeLockRelease()
        },
        chatSessionId = { effectiveChatId() },
        speakAllReplies = { isSpeakAllRepliesEnabled() },
        log = { msg -> log(msg) }
    )

    /** True while the Wi-Fi Noise session is up (settings). */
    fun wifiSessionUp(): Boolean = wifiSession.isUp()

    /**
     * VM image fetch spike (record 97): fetch [path] via
     * GET /fs/raw on a worker thread; [onDone] runs on
     * that thread with the result (null on failure), so
     * the caller hops to the UI thread itself. Path rules
     * and caps are WifiSession/VmFileFetch's.
     */
    fun fetchVmFileAsync(
        path: String, onDone: (VmFileResult?) -> Unit
    ) {
        Thread({
            val result = try {
                wifiSession.fetchVmFile(path)
            } catch (e: Exception) {
                log(
                    "vm-file: fetch failed " +
                        "(${e.javaClass.simpleName}: ${e.message})"
                )
                null
            }
            onDone(result)
        }, "vm-file-fetch").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * Media tap fetch (record 98): stream [path] to the
     * temp cache file [dest] on a worker thread. Callbacks
     * run on that thread (progress too); the caller hops
     * to the UI thread and owns rename/delete of [dest].
     * [isCancelled] is the viewer's generation check.
     * Logs kind/status/bytes only (WifiSession's line).
     */
    fun fetchMediaAsync(
        kind: MediaKind,
        path: String,
        dest: java.io.File,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long?) -> Unit,
        onDone: (VmFetchOutcome) -> Unit
    ) {
        Thread({
            val result = try {
                wifiSession.fetchVmFileToFile(
                    kind, path, dest, isCancelled, onProgress
                )
            } catch (e: Exception) {
                log(
                    "media: fetch failed kind=$kind " +
                        "(${e.javaClass.simpleName})"
                )
                VmFetchOutcome(VmFetchStatus.IO_ERROR)
            }
            onDone(result)
        }, "media-fetch").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * Media playback start (record 98): stop reply TTS so
     * the clip and the voice do not overlap. Drops the
     * active + queued speech, like a user interrupt.
     */
    fun stopSpeechForMedia() {
        flushSpeechQueue("media playback")
    }

    /** Structured Wi-Fi state (settings choice list). */
    fun wifiLinkState(): WifiLinkState = wifiSession.state()

    /**
     * Apply a structured Wi-Fi state to the avatar face,
     * the settings summary, and the main-screen label
     * (record 83 #6). Label/text are set before
     * refreshAvatar() so the Activity's label paint reads
     * the new values.
     */
    // Serializes applyWifiState: publish callbacks arrive
    // under WifiSession's state lock, refreshes do not, and
    // a refresh must not paint a stale state over a newer
    // publish. refreshWifiDisplay reads the state inside
    // this lock; a publish sets its state before calling
    // back, so whichever order the two take, the newer
    // state is applied last.
    private val wifiDisplayLock = Any()

    /** Server activity -> state label (record 93). */
    private fun applyActivity(code: String?, text: String?) {
        val label = ActivityLabel.labelFor(code, text)
        if (label == activityLabel) return
        activityLabel = label
        log("activity: code=$code labelLen=${label?.length ?: -1}")
        uiListener?.onActivityLabel(label)
    }

    private fun clearActivity() {
        if (activityLabel == null) return
        activityLabel = null
        uiListener?.onActivityLabel(null)
    }

    private fun applyWifiState(
        state: WifiLinkState, fetchHistory: Boolean
    ) {
        synchronized(wifiDisplayLock) {
            avatarWifiUp = WifiLinkStates.isUp(state)
            avatarWifiConnecting =
                WifiLinkStates.isConnectingFace(state)
            wifiStateText = WifiLinkStates.summaryJa(state)
            wifiMainLabelText =
                WifiLinkStates.mainLabelJa(state)
            refreshAvatar()
            if (state !is WifiLinkState.Up) clearActivity()
            uiListener?.onWifiState(wifiStateText)
            if (fetchHistory && state is WifiLinkState.Up) {
                refreshChatHistory("session up")
            }
        }
    }

    /** Re-apply the current state (deduped publishes and
     *  network-return refresh, record 83 #6). */
    private fun refreshWifiDisplay() {
        synchronized(wifiDisplayLock) {
            applyWifiState(
                wifiSession.state(), fetchHistory = false
            )
        }
    }

    /**
     * Manual/UI trigger for the Wi-Fi Noise session.
     * Returns false when skipped (not on a Wi-Fi network)
     * so the settings screen can say so instead of
     * silently doing nothing (0.18.11).
     */
    fun startWifiSession(reason: String): Boolean {
        if (!isOnWifiNetwork()) {
            log("wifi-session: not on a Wi-Fi network; start skipped ($reason)")
            return false
        }
        wifiSession.start(reason)
        refreshWifiDisplay()
        return true
    }

    // ------------------------------------------------- recording meter (0.11.1)
    //
    // Level meter + route logging so an empty-audio memo is
    // diagnosable: the meter shows input while recording, and
    // every turn logs peak/rms/silent/clipped plus which input
    // device the recorder actually routed to. AudioSource.MIC
    // normally routes to the wired headset mic when plugged,
    // but that is policy, not a guarantee — so when a headset
    // mic is present we setPreferredDevice explicitly (API 28)
    // and log getRoutedDevice after start to verify.

    private fun notifyRecording(active: Boolean, fraction: Float, startedMs: Long) {
        if (avatarRecording != active) {
            avatarRecording = active
            refreshAvatar()
        }
        uiListener?.onRecordingLevel(
            active, fraction,
            if (active) System.currentTimeMillis() - startedMs else 0L
        )
    }

    /**
     * Choose and prefer the recording mic (0.20.23,
     * record 126): wired headset mic first (proven),
     * then the BT earphone mic over SCO when enabled
     * and a BT audio device is present, else builtin.
     * Returns the chosen route; BT_SCO also brings
     * the SCO link up (stopped by [stopBtSco] when
     * the recording ends). setPreferredDevice is a
     * preference, so a link that never connects
     * degrades to whatever the stack routes instead
     * of silence; the route logs show the truth.
     */
    /**
     * Route choice alone, before the recorder exists;
     * callers hand the route to [captureSource] and
     * [preferMic]. (0.20.24-0.20.26 used the
     * VOICE_COMMUNICATION source for SCO; 0.20.27
     * records SCO with plain MIC, record 130.)
     */
    private fun micRouteChoice(
        tag: String
    ): AudioPolicy.MicRoute {
        val am = audioManager()
        val btPresent = detectBtAudio().first
        val scoAvail = try {
            am?.isBluetoothScoAvailableOffCall ?: false
        } catch (e: Exception) { false }
        val route = AudioPolicy.micRoute(
            wiredMicPresent = headsetPlugged &&
                headsetMicPresent,
            btAudioPresent = btPresent,
            btMicEnabled = btEarphoneMicEnabled(),
            scoAvailableOffCall = scoAvail
        )
        log(
            "$tag: mic route choice=$route " +
                "wired=$headsetPlugged/$headsetMicPresent " +
                "bt=$btPresent scoAvail=$scoAvail " +
                "btMicSetting=${btEarphoneMicEnabled()}"
        )
        return route
    }

    /**
     * Route choice + SCO link-up, resolved BEFORE the
     * recorder exists (0.20.26, record 129): the
     * capture rate depends on the final route (SCO
     * records at 8 kHz, see AudioPolicy.captureRateHz),
     * so a failed SCO start must fall back to BUILTIN
     * before AudioRecord creation, not after.
     */
    private fun resolveMicRoute(
        tag: String
    ): AudioPolicy.MicRoute {
        val route = micRouteChoice(tag)
        if (route != AudioPolicy.MicRoute.BT_SCO) return route
        if (!startBtSco(tag) || !awaitBtSco(tag)) {
            // Never record a SCO input that is not
            // carrying audio: that records silence
            // for the whole turn.
            stopBtSco(tag)
            log("$tag: SCO unavailable; " +
                "falling back to builtin mic")
            return AudioPolicy.MicRoute.BUILTIN
        }
        // Link is up: hold the downlink open with
        // silence for the recording (record 135).
        startScoKeepalive(tag)
        return route
    }

    private fun captureSource(
        route: AudioPolicy.MicRoute
    ): Int =
        // 0.20.31 (record 134): SCO route records
        // with VOICE_RECOGNITION, the next single
        // variable. MIC (0.20.27-0.20.30) carried
        // the wearer's voice but read-starved at
        // ratio 0.31-0.45 through rate, focus,
        // buffer and priority changes, and the
        // 2026-12-26 17:34-17:36 test-audio turns
        // arrived at peak 94-156 / rms 7-12 and
        // were discarded by the silence guard.
        // VOICE_RECOGNITION is the source tuned
        // for ASR (no AGC/NS assumptions on some
        // HALs); other routes keep plain MIC.
        if (route == AudioPolicy.MicRoute.BT_SCO) {
            MediaRecorder.AudioSource
                .VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }

    private fun preferMic(
        recorder: AudioRecord, tag: String,
        route: AudioPolicy.MicRoute
    ): AudioPolicy.MicRoute {
        when (route) {
            AudioPolicy.MicRoute.WIRED -> {
                val dev = inputDevices().firstOrNull {
                    it.type ==
                        AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (dev == null) {
                    log("$tag: headset mic plugged but " +
                        "no wired input device listed")
                } else {
                    val ok = try {
                        recorder.setPreferredDevice(dev)
                    } catch (e: Exception) { false }
                    log("$tag: setPreferredDevice" +
                        "(wired headset mic)=$ok")
                }
            }
            AudioPolicy.MicRoute.BT_SCO -> {
                // Link already up (resolveMicRoute);
                // do NOT pin the SCO input with
                // setPreferredDevice (0.20.25, record
                // 128): setBluetoothScoOn already forces
                // FOR_RECORD/FOR_COMMUNICATION to BT_SCO
                // (dumpsys audio). Let the stack route;
                // the route log verifies.
                log("$tag: SCO input via stack routing " +
                    "(no preferred-device pin)")
            }
            AudioPolicy.MicRoute.BUILTIN -> Unit
        }
        return route
    }

    private fun logAudioRoute(recorder: AudioRecord, tag: String, route: AudioPolicy.MicRoute) {
        val routed = try {
            recorder.routedDevice?.let { audioDeviceTypeName(it.type) } ?: "null"
        } catch (e: Exception) {
            "error:${e.message}"
        }
        log(
            "$tag: route source=" +
                "${if (route == AudioPolicy.MicRoute.BT_SCO) "VOICE_RECOGNITION" else "MIC"}" +
                " routed=$routed " +
                "headsetPlugged=$headsetPlugged " +
                "headsetMic=$headsetMicPresent " +
                "scoWanted=$scoWanted scoConnected=$scoConnected"
        )
        // SCO connects ~1 s after the request; log
        // where the recorder actually sits then, so a
        // head-on-builtin / body-on-earphone split (or
        // a link that never came up) is visible.
        if (scoWanted) {
            avatarHandler.postDelayed({
                val late = try {
                    recorder.routedDevice?.let {
                        audioDeviceTypeName(it.type)
                    } ?: "null"
                } catch (e: Exception) { "released" }
                log(
                    "$tag: route recheck routed=$late " +
                        "scoConnected=$scoConnected"
                )
            }, 1_200L)
        }
    }

    // AEC availability probe (0.20.17, record 120): ahead
    // of a possible realtime voice call, settle whether
    // Android's platform AcousticEchoCanceler can attach
    // to our capture session at all. Availability is
    // logged at service start; the create probe runs once
    // per process on the first memo recording and releases
    // the effect immediately, so the recording path is
    // unchanged whether it succeeds or fails. This does
    // not prove echo actually cancels — that needs a
    // live call test.
    @Volatile private var aecCreateProbed = false

    fun aecAvailability(): AecProbe.Availability =
        AecProbe.Availability(
            aec = try {
                AcousticEchoCanceler.isAvailable()
            } catch (e: Exception) { false },
            noiseSuppressor = try {
                NoiseSuppressor.isAvailable()
            } catch (e: Exception) { false },
            gainControl = try {
                AutomaticGainControl.isAvailable()
            } catch (e: Exception) { false }
        )

    private fun probeAecCreate(recorder: AudioRecord) {
        if (aecCreateProbed) return
        aecCreateProbed = true
        var effect: AcousticEchoCanceler? = null
        try {
            effect = AcousticEchoCanceler.create(
                recorder.audioSessionId
            )
            if (effect == null) {
                log(AecProbe.createLog(
                    false, null, null, null, null,
                    "returned null"
                ))
                return
            }
            val setResult = try {
                effect.setEnabled(true)
            } catch (e: Exception) {
                log("aec: setEnabled threw: ${e.message}")
                null
            }
            val descriptor = try {
                effect.descriptor
            } catch (e: Exception) { null }
            log(AecProbe.createLog(
                created = true,
                enabledSet = setResult?.let {
                    it == android.media.audiofx.AudioEffect.SUCCESS
                },
                enabled = try { effect.enabled }
                    catch (e: Exception) { null },
                name = descriptor?.name,
                implementor = descriptor?.implementor,
                error = null
            ))
        } catch (e: Exception) {
            log(AecProbe.createLog(
                false, null, null, null, null,
                "threw: ${e.message}"
            ))
        } finally {
            try { effect?.release() } catch (e: Exception) { }
        }
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin-mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired-headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired-headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth-sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth-a2dp"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "builtin-speaker"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb-device"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb-headset"
        else -> "type$type"
    }

    // ------------------------------------------------- voice memo (W3, 0.9.0)
    //
    // PTT while the Wi-Fi session is up records 16 kHz mono PCM16
    // (the same AudioRecord shape as the BLE LC3 capture), wraps it
    // as WAV on release, and posts it as a voice note over the Noise
    // session. The reply comes back on /chat/subscribe and is shown
    // + spoken (Android TTS; server TTS is not relied on,
    // 025-REF-IOS-LINUX.md). Recording caps at VoiceMemo.MAX_RECORD_MS
    // so the WAV stays inside the 2 MiB voice-note limit.

    private inner class MemoSession {
        val pcm = ByteArrayOutputStream()
        @Volatile var stopRequested = false
        var recorder: AudioRecord? = null
        var thread: Thread? = null
        val startedMs = System.currentTimeMillis()
        val levels = LevelStats()
        // Final mic route / capture rate (0.20.26,
        // record 129): SCO records at 8 kHz and is
        // upsampled x2 into the 16 kHz PCM stream.
        var route = AudioPolicy.MicRoute.BUILTIN
        var rateHz = CAPTURE_RATE_HZ
        // Raw read statistics: the 2026-12-26 SCO
        // turns delivered far fewer samples than
        // wall time (0.7 s in a 7.7 s hold), so log
        // reads/samples/wall to see starvation
        // directly instead of inferring it.
        var reads = 0
        var readSamples = 0L
        var firstReadMs = 0L
        var lastReadMs = 0L
        var maxReadGapMs = 0L
        // Delivered-but-zero samples and long read
        // gaps (0.20.30, record 133): the 17:21 WAV
        // had real speech, then ~2 s of exact zeros,
        // so distinguish HAL-supplied silence from
        // samples that never arrived.
        var zeroSamples = 0L
        var longGaps = 0
    }

    @Volatile private var memoCapture: MemoSession? = null
    /** A posted memo turn awaiting its ending (wake lock hold). */
    @Volatile private var memoTurnInFlight = false
    /**
     * Serializes tts / ttsReady / speechWatchdog and the
     * pump-vs-flush critical sections (0.13.10, review #3):
     * speakReply arrives from the read loop and the turn
     * ticker, flush from the worker/UI, onInit/onDone from TTS
     * binder threads. Guarded fields below are only touched
     * under this lock.
     */
    private val ttsLock = Any()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /**
     * Preferred system-TTS engine tracking (issue #1):
     * [defaultSynthTracker] dedupes observer callbacks
     * and the lazy re-checks in speakReply /
     * ttsVoiceOptions; both only touch it under
     * [ttsLock]. The observer lives for the service
     * lifetime (registered in start(), removed first
     * thing in stop()).
     */
    private val defaultSynthTracker =
        SystemTtsPrefs.DefaultSynthTracker()
    private var ttsSynthObserverRegistered = false
    private val ttsSynthObserver =
        object : ContentObserver(avatarHandler) {
            override fun onChange(selfChange: Boolean) {
                synchronized(ttsLock) {
                    checkDefaultSynthChangedLocked("observer")
                }
            }
        }
    /**
     * Init watchdog + fallback state (record 110): a
     * force-stopped preferred engine never calls onInit,
     * so creation arms [ttsInitWatchdog]; on timeout the
     * queue is kept and another installed engine is bound
     * explicitly. [ttsFallbackFor] names the preferred
     * package we fell back from ("" when unset) so the
     * fallback is attempted once per preferred value and
     * a synth switch / rebind / stop retries preferred.
     * Guarded by ttsLock like the fields above.
     */
    private var ttsInitWatchdog: Runnable? = null
    private var ttsFallbackFor: String? = null
    /**
     * Last stopped-state check for the preferred package
     * while on fallback (record 145), and the periodic
     * recovery check that rebinds it once the owner has
     * launched its app again. Guarded by ttsLock.
     */
    private var ttsPreferredStopped: Boolean? = null
    private var ttsFallbackRecovery: Runnable? = null
    /**
     * Pending manual TTS maintenance result (record 121):
     * "reconnect" or "refresh_voices" plus the UI callback
     * to report to, set when the owner taps the settings
     * action and completed by onInit (success, possibly
     * via the record-110 fallback) or by the no-fallback
     * init failure. A second tap replaces the first.
     * Guarded by ttsLock; the callback only posts to the
     * UI thread, so invoking it under the lock is safe.
     */
    private var ttsManualPending: Pair<String, (String) -> Unit>? =
        null
    /** Voice list before a manual refresh, restored on failure. */
    private var ttsManualPrevVoices:
        Pair<List<String>, Boolean>? = null
    /** Sequential reply speech (0.13.7); see SpeechQueue. */
    private val speechQueue = SpeechQueue()
    private val speechSeq = java.util.concurrent.atomic.AtomicLong(0)
    private var speechWatchdog: Runnable? = null

    private fun startMemoCapture() {
        if (memoCapture != null) {
            log("memo: capture already running; ignoring PTT down")
            return
        }
        val session = MemoSession()
        memoCapture = session
        fun fail(reason: String) {
            stopBtSco("memo")
            log("memo: capture not started: $reason")
            if (memoCapture === session) memoCapture = null
            try { session.recorder?.release() } catch (e: Exception) { /* ignore */ }
            session.recorder = null
        }
        val micRoute = resolveMicRoute("memo")
        session.route = micRoute
        session.rateHz = AudioPolicy.captureRateHz(micRoute)
        val minBuf = AudioRecord.getMinBufferSize(
            session.rateHz, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = AudioPolicy.captureBufferBytes(
            micRoute, session.rateHz, minBuf)
        val recorder = try {
            AudioRecord(
                captureSource(micRoute), session.rateHz,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                bufBytes
            )
        } catch (e: Exception) {
            fail("AudioRecord constructor threw: ${e.message}")
            return
        }
        session.recorder = recorder
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            fail("AudioRecord not initialized (state=${recorder.state})")
            return
        }
        preferMic(recorder, "memo", micRoute)
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            fail("startRecording threw: ${e.message}")
            return
        }
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            fail("not recording after startRecording (state=${recorder.recordingState})")
            return
        }
        logAudioRoute(recorder, "memo", micRoute)
        probeAecCreate(recorder)
        acquireWakeLock()
        session.thread = Thread({ memoCaptureLoop(session) }, "memo-capture")
            .apply { isDaemon = true; start() }
        log("memo: recording started (${session.rateHz} Hz mono PCM16" +
            (if (session.rateHz != CAPTURE_RATE_HZ)
                " -> upsample x2 to $CAPTURE_RATE_HZ Hz" else "") +
            ", route=$micRoute, bufBytes=$bufBytes" +
            " minBuf=$minBuf, cap ${VoiceMemo.MAX_RECORD_MS / 1000}s)")
        updateStatus("録音中（Wi-Fiボイスメモ）")
        notifyRecording(true, 0f, session.startedMs)
    }

    private fun memoCaptureLoop(session: MemoSession) {
        val recorder = session.recorder ?: return
        if (session.route == AudioPolicy.MicRoute.BT_SCO) {
            // SCO delivery gaps run ~264 ms average
            // (record 133); keep the reader schedulable
            // so a late wakeup cannot add overflow
            // drops on top of the HAL's own pacing.
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process
                        .THREAD_PRIORITY_URGENT_AUDIO)
            } catch (e: Exception) { /* ignore */ }
        }
        val samples = ShortArray(session.rateHz / 10) // 100 ms
        val upsampled = ShortArray(samples.size * 2)
        val upsampler = Upsampler2x()
        val maxBytes = (VoiceMemo.MAX_RECORD_MS / 1000).toInt() * CAPTURE_RATE_HZ * 2
        while (!session.stopRequested) {
            val n = try {
                recorder.read(samples, 0, samples.size)
            } catch (e: Exception) {
                if (!session.stopRequested) log("memo: capture read threw: ${e.message}")
                break
            }
            if (n <= 0) {
                if (!session.stopRequested) log("memo: capture read error $n; stopping")
                break
            }
            val nowMs = System.currentTimeMillis()
            if (session.firstReadMs == 0L) {
                session.firstReadMs = nowMs
            } else {
                val gap = nowMs - session.lastReadMs
                if (gap > session.maxReadGapMs) {
                    session.maxReadGapMs = gap
                }
                if (gap > 200) session.longGaps++
            }
            session.lastReadMs = nowMs
            session.reads++
            session.readSamples += n
            for (i in 0 until n) {
                if (samples[i].toInt() == 0) {
                    session.zeroSamples++
                }
            }
            // SCO 8 kHz -> 16 kHz (0.20.26, record 129);
            // native routes pass through unchanged.
            val out: ShortArray
            val outCount: Int
            if (session.rateHz == CAPTURE_RATE_HZ) {
                out = samples
                outCount = n
            } else {
                out = upsampled
                outCount = upsampler.process(samples, n, upsampled)
            }
            val chunkPeak = session.levels.add(out, outCount)
            notifyRecording(
                true, LevelStats.meterFraction(chunkPeak), session.startedMs
            )
            synchronized(session.pcm) {
                if (session.pcm.size() < maxBytes) {
                    val le = ByteArray(outCount * 2)
                    for (i in 0 until outCount) {
                        le[i * 2] = (out[i].toInt() and 0xff).toByte()
                        le[i * 2 + 1] = ((out[i].toInt() ushr 8) and 0xff).toByte()
                    }
                    session.pcm.write(le, 0, minOf(le.size, maxBytes - session.pcm.size()))
                }
            }
        }
    }

    /** PTT up for the memo path: stop, wrap WAV, post. Worker thread. */
    private fun stopMemoCapture(send: Boolean) {
        val session = memoCapture ?: return
        memoCapture = null
        stopBtSco("memo")
        session.stopRequested = true
        try { session.recorder?.stop() } catch (e: Exception) { /* ignore */ }
        session.thread?.join(1000)
        try { session.recorder?.release() } catch (e: Exception) { /* ignore */ }
        session.recorder = null
        notifyRecording(false, 0f, session.startedMs)
        val pcm = synchronized(session.pcm) { session.pcm.toByteArray() }
        val seconds = pcm.size / 2.0 / CAPTURE_RATE_HZ
        // Read-starvation diagnostic (0.20.26, record
        // 129): samples delivered vs wall time at the
        // capture rate; ratio ~1.0 is realtime.
        val readWallMs = if (session.firstReadMs == 0L) 0L
            else session.lastReadMs - session.firstReadMs
        val expectedSamples =
            readWallMs * session.rateHz / 1000
        log(
            "memo: capture stats route=${session.route} " +
                "rate=${session.rateHz} reads=${session.reads} " +
                "samples=${session.readSamples} " +
                "expected~$expectedSamples wallMs=$readWallMs " +
                "maxReadGapMs=${session.maxReadGapMs} " +
                "longGaps=${session.longGaps} " +
                "zeroSamples=${session.zeroSamples}"
        )
        if (!send) {
            log("memo: recording discarded (${pcm.size}B PCM, ${session.levels.summary()})")
            releaseWakeLockIfIdle()
            return
        }
        if (AudioPolicy.isDigitalSilence(
                session.levels.peak, session.levels.rms)) {
            // Dead input path (record 128): do not post
            // silence and earn a hallucinated transcript.
            log("memo: recording is digital silence " +
                "(${pcm.size}B PCM, ${session.levels.summary()}); not posting")
            updateStatus("音が入っていませんでした")
            beep(BeepTone.Kind.NACK)
            releaseWakeLockIfIdle()
            return
        }
        if (pcm.size < CAPTURE_RATE_HZ / 2) { // under ~0.25 s: a tap, not speech
            log("memo: recording too short (${pcm.size}B PCM, ${session.levels.summary()}); not posting")
            updateStatus("録音が短すぎます")
            releaseWakeLockIfIdle()
            return
        }
        val wav = VoiceMemo.wrapWav(pcm, CAPTURE_RATE_HZ)
        // Armed map pin (0.20.40, record 146): its
        // location line rides in this memo. Peeked, not
        // consumed, until the submit is accepted — a
        // refused memo (queue full / session down) keeps
        // the arm for the retry; silence/too-short
        // discards above never reach here.
        val pinText = peekPinAttachText()
        val result = submitSend(
            SendQueue.Item(
                SendQueue.Kind.VOICE, bytes = wav,
                text = pinText,
                sessionId = sideChatId()
            )
        )
        if (pinText != null && result != SubmitResult.REFUSED) {
            consumePinAttach()
        }
        log(
            "memo: recorded ${"%.1f".format(seconds)}s, wav=${wav.size}B, " +
                "result=$result (held ${System.currentTimeMillis() - session.startedMs}ms, " +
                "${session.levels.summary()})"
        )
        if (result == SubmitResult.REFUSED) releaseWakeLockIfIdle()
    }

    // ------------------------------------------------- chat history + TTS toggle (0.13.0)
    //
    // History: last 16 turns with timestamps, persisted in
    // the "ui" prefs so it survives restart. Since 0.13.2 the
    // own-turn user utterance (message.user transcript) pairs
    // with the reply when it was captured; [to_atom] and
    // transcript-less turns stay reply-only. Recorded here,
    // not in the Activity, so replies that arrive screen-off
    // are kept too.
    private val historyLock = Any()

    private fun uiPrefs() =
        appContext.getSharedPreferences("ui", Context.MODE_PRIVATE)

    /** Persisted chat history, oldest first. */
    fun chatHistory(): List<ChatTurn> = synchronized(historyLock) {
        ChatHistory.decode(uiPrefs().getString("chat_history", null))
    }

    /**
     * Side-chat target (0.13.4): session_id persisted in ui
     * prefs; "" = main chat. No protocol chat-list endpoint,
     * so the id is entered manually in settings.
     */
    fun sideChatId(): String =
        uiPrefs().getString("side_chat_session_id", "") ?: ""

    /**
     * Apply a normalized side-chat id ("" = main). Clears the
     * local history (it belongs to the previous chat),
     * re-targets the live subscription, and refetches history
     * for the new chat. Log carries only the short prefix.
     */
    fun setSideChatId(id: String) {
        // Drop queued items addressed to the old chat
        // (record 83 low): the subscription retargets to
        // the new chat, so their replies could never
        // arrive and each would stall the queue for the
        // 120 s turn timeout. Geofence fires among them
        // re-arm instead of vanishing (#17). Pinned-
        // destination fires are exempt (record 148):
        // their chat does not move with the switch and
        // the subscription retargets for their turn at
        // drain time. A switch during an override turn
        // likewise leaves the subscription on the
        // turn's chat until it restores onto the new
        // open chat at turn end.
        val droppedQueued = synchronized(sendQueueLock) {
            sendQueue.removeOtherChatItems(id)
        }
        if (droppedQueued.isNotEmpty()) {
            rearmDroppedGeofences(droppedQueued, "chat switched")
            log(
                "queue: dropped ${droppedQueued.size} queued " +
                    "item(s) for the previous chat, chat switched"
            )
            updateStatus(
                "チャット切替で送信待ち" +
                    "${droppedQueued.size}件を破棄"
            )
            notifySendQueue()
        }
        uiPrefs().edit().putString("side_chat_session_id", id).apply()
        // Opening a chat clears its badge (0.20.21).
        clearBadgeOnOpen(id)
        synchronized(historyLock) {
            // Invalidate any in-flight history fetch: it belongs
            // to the previous chat and must not overwrite the
            // new chat's store when it lands (0.13.10, #4).
            historyGeneration++
            uiPrefs().edit().remove("chat_history").apply()
        }
        log(
            "chat: side chat " +
                if (id.isEmpty()) "cleared (main)"
                else "set (${id.take(8)}…, len=${id.length})"
        )
        // The bubble still shows the previous chat's reply
        // (0.16.2); history was just cleared, clear it too.
        // The refetched history fills the history screen;
        // the bubble waits for the next reply.
        clearReplyBubble("side chat switch")
        uiListener?.onHistoryUpdated()
        // Off the caller's thread (0.13.10, review #1): this is
        // called from the settings UI, and reconnectSubscribe
        // writes to the TLS socket — on the main thread that is
        // a NetworkOnMainThreadException after the Noise nonce
        // advanced, permanently desyncing the session.
        Thread({
            wifiSession.reconnectSubscribe("side chat changed")
            refreshChatHistory("side chat changed")
        }, "side-chat-switch").also {
            it.isDaemon = true
            it.start()
        }
    }

    /** Imported side-chat list (0.14.4), ui prefs JSON. */
    fun sideChatList(): List<SideChatEntry> {
        val marker = markerChatId()
        return SideChatList.decodeStored(
            uiPrefs().getString("side_chat_list_json", null)
        ).filter { it.id != marker }
    }

    /**
     * Marker chat id (0.20.35, record 138): learned from
     * display.chats marker_chat_id and persisted in ui
     * prefs; null until Muse does the setup (device.help
     * topic setup). Replaces the compiled-in constant,
     * which only worked for its creator.
     */
    fun markerChatId(): String? =
        SideChatList.normalizeMarkerId(
            uiPrefs().getString(
                SideChatList.MARKER_CHAT_PREF, null
            )
        )

    // ------------------------------------------------- chat badges (0.20.21)
    //
    // Stage 3 of the UI reorganization (record 123/125):
    // display.badge marks a chat as having moved since
    // the owner last looked (point only). The set lives
    // in ui prefs; the LED rides a dedicated low-
    // importance notification (lights on, no sound) so
    // it works screen-off without touching the resident
    // service notification. Vibrate/sound per the
    // badge-alert setting (0.20.23). Logs carry the
    // short id prefix and the
    // badge count only, never chat names.
    private val badgeLock = Any()

    /** Current badge set ("" = main chat). */
    fun chatBadges(): Set<String> = synchronized(badgeLock) {
        ChatBadges.decodeStored(
            uiPrefs().getString("chat_badges", null)
        )
    }

    private fun saveBadges(badges: Set<String>) {
        uiPrefs().edit()
            .putString("chat_badges", ChatBadges.encode(badges))
            .apply()
    }

    /** display.badge invoke handler. */
    private fun displayBadge(
        params: Map<String, Any?>
    ): Map<String, Any?> {
        val request = ChatBadges.parseRequest(params)
            ?: return linkedMapOf(
                "ok" to false, "error" to "invalid_params"
            )
        var newlyBadged = false
        val next = synchronized(badgeLock) {
            val before = ChatBadges.decodeStored(
                uiPrefs().getString("chat_badges", null)
            )
            val applied = ChatBadges.apply(
                before, request, sideChatId()
            )
            newlyBadged = !request.clear &&
                request.chatId !in before &&
                request.chatId in applied
            saveBadges(applied)
            applied
        }
        log(
            "mg: display.badge " +
                (if (request.clear) "clear" else "set") +
                " chat=" +
                (if (request.chatId.isEmpty()) "main"
                 else request.chatId.take(8) + "…") +
                " badges=${next.size}"
        )
        syncBadgeNotification()
        if (newlyBadged) badgeAlert()
        uiListener?.onBadgesChanged()
        return linkedMapOf(
            "ok" to true, "badges" to next.size,
            "badged" to (request.chatId in next)
        )
    }

/**
     * display.chats invoke handler (0.20.34, record
     * 137): replaces the stored side-chat list with the
     * pushed one and additively applies its badge flags
     * (ChatBadges.applyList). One alert per invoke when
     * at least one badge is newly set, however many
     * chats moved. Counts only in the log, never names.
     */
    private fun displayChats(
        params: Map<String, Any?>
    ): Map<String, Any?> {
        val request = ChatListCommand.parseRequest(
            params, markerChatId()
        )
            ?: return linkedMapOf(
                "ok" to false, "error" to "invalid_params"
            )
        var newlyBadged = 0
        val next = synchronized(badgeLock) {
            val before = ChatBadges.decodeStored(
                uiPrefs().getString("chat_badges", null)
            )
            val applied = ChatBadges.applyList(
                before, request, sideChatId()
            )
            newlyBadged = applied.count { it !in before }
            saveBadges(applied)
            applied
        }
        val edit = uiPrefs().edit()
            .putString(
                "side_chat_list_json",
                SideChatList.encode(request.entries)
            )
        if (request.markerChatId != null) {
            edit.putString(
                SideChatList.MARKER_CHAT_PREF,
                request.markerChatId
            )
        }
        edit.apply()
        if (sideChatListPendingUntilMs > 0L) {
            listInvokeReceived = true
        }
        log(
            "mg: display.chats entries=${request.entries.size} " +
                "badges=${next.size} newly=$newlyBadged " +
                "marker=" +
                if (request.markerChatId != null) "set"
                else if (markerChatId() != null) "kept"
                else "unset"
        )
        syncBadgeNotification()
        if (newlyBadged > 0) badgeAlert()
        uiListener?.onSideChatListUpdated()
        uiListener?.onBadgesChanged()
        updateStatus(
            "サイドチャット一覧を更新しました" +
                "（${request.entries.size}件）"
        )
        return linkedMapOf(
            "ok" to true,
            "entries" to request.entries.size,
            "badges" to next.size,
            "newly_badged" to newlyBadged,
            "marker_configured" to (markerChatId() != null)
        )
    }

    /**
     * display.map request that arrived with no Activity
     * bound (0.20.36, record 142): held in memory only
     * (coordinates never persist) and handed to the
     * Activity on bind/resume via [consumePendingMap].
     * A newer request replaces an older held one.
     */
    @Volatile private var pendingMapRequest:
        OsmMap.DisplayRequest? = null

    /** Take the held display.map request, if any. */
    fun consumePendingMap(): OsmMap.DisplayRequest? {
        val request = pendingMapRequest
        pendingMapRequest = null
        return request
    }

    /**
     * display.map invoke handler (0.20.36, record 142):
     * Muse looked a destination up and asks the device
     * to show it on the OSM map screen. Delivered to
     * the Activity when bound; otherwise held for the
     * next bind/resume and reported queued. The log
     * carries name length / radius / zoom only --
     * coordinates stay on the device (OsmMap.logLine).
     */
    private fun displayMap(
        params: Map<String, Any?>
    ): Map<String, Any?> {
        val request = when (
            val parsed = OsmMap.parseDisplayParams(params)
        ) {
            is OsmMap.ParseResult.Err ->
                return OsmMap.errorPayload(parsed.error)
            is OsmMap.ParseResult.Ok -> parsed.request
        }
        val listener = uiListener
        return if (listener != null) {
            log("mg: " + OsmMap.logLine(request, "shown"))
            listener.onDisplayMap(request)
            OsmMap.payload(shown = true, queued = false)
        } else {
            pendingMapRequest = request
            log("mg: " + OsmMap.logLine(request, "queued"))
            OsmMap.payload(shown = false, queued = true)
        }
    }

    /** Opening a chat clears its badge (setSideChatId). */
    private fun clearBadgeOnOpen(chatId: String) {
        val changed = synchronized(badgeLock) {
            val current = ChatBadges.decodeStored(
                uiPrefs().getString("chat_badges", null)
            )
            val next = ChatBadges.clearedOnOpen(current, chatId)
            if (next != current) {
                saveBadges(next)
                true
            } else false
        }
        if (changed) {
            log(
                "mg: badge cleared on open chat=" +
                    (if (chatId.isEmpty()) "main"
                     else chatId.take(8) + "…")
            )
            syncBadgeNotification()
            uiListener?.onBadgesChanged()
        }
    }

    /**
     * Badge vibrate/sound (0.20.23, record 126; the
     * setting was a stored dummy in 0.20.21). Fires
     * once per newly badged chat, not on re-set or
     * clear. Sound degrades to vibration in manner
     * mode when following the ringer; LED-only mode
     * stays silent even then.
     */
    private fun badgeAlert() {
        val mode = BadgeAlertMode.normalize(
            uiPrefs().getString("badge_alert_mode", null)
        )
        when (mode) {
            BadgeAlertMode.LED_VIBRATE ->
                vibratePattern(
                    longArrayOf(0, 70, 90, 70), "badge"
                )
            BadgeAlertMode.LED_SOUND -> {
                if (audioDecision(
                        AudioPolicy.SoundKind.BADGE
                    ) == AudioPolicy.Decision.VIBRATE
                ) {
                    vibratePattern(
                        longArrayOf(0, 70, 90, 70),
                        "badge (manner)"
                    )
                } else {
                    playBadgeSound()
                }
            }
            else -> log("mg: badge alert LED only")
        }
    }

    /**
     * Badge sound (0.20.45, record 149 follow-up):
     * the system default notification sound, fetched
     * fresh each time so a changed default is
     * followed. Played by us (MediaPlayer) under the
     * badgeAlert manner/earphone decision, not as
     * channel sound: the LED channel stays silent,
     * so notification re-posts never ring and the
     * earphone-connected manner rule still sounds.
     * Usage/routing mirror the old badge beep (media
     * usage + A2DP pin, SCO downlink while SCO is
     * up; AudioPolicy.badgeSoundUsage/OutputType).
     * No default sound, or a playback failure, falls
     * back to the old rising two-tone beep so a new
     * badge is never silent by accident.
     */
    private fun playBadgeSound() {
        val uri = try {
            RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            )
        } catch (e: Exception) { null }
        if (uri == null) {
            log("mg: badge sound no default, beep fallback")
            beep(BeepTone.Kind.BADGE)
            return
        }
        val sco = scoConnected
        Thread {
            var player: MediaPlayer? = null
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(
                                AudioPolicy
                                    .badgeSoundUsage(sco)
                            )
                            .setContentType(
                                AudioAttributes
                                    .CONTENT_TYPE_SONIFICATION
                            )
                            .build()
                    )
                    setDataSource(appContext, uri)
                }
                val outs = outputDevices()
                val type = AudioPolicy
                    .badgeSoundOutputType(
                        wiredPlugged = headsetPlugged,
                        btA2dpPresent = outs.any {
                            it.type == AudioDeviceInfo
                                .TYPE_BLUETOOTH_A2DP
                        },
                        scoConnected = sco
                    )
                val dev = type?.let { t ->
                    outs.firstOrNull { it.type == t }
                }
                val pinned = if (dev != null) {
                    val ok = try {
                        player.setPreferredDevice(dev)
                    } catch (e: Exception) { false }
                    "${audioDeviceTypeName(dev.type)}" +
                        "(ok=$ok)"
                } else "default"
                player.prepare()
                player.start()
                log(
                    "mg: badge sound system default " +
                        "sco=$sco pin=$pinned routed=" +
                        (player.routedDevice?.let {
                            audioDeviceTypeName(it.type)
                        } ?: "null")
                )
                // Notification sounds are short; wait
                // for completion with a hard cap so a
                // long custom default cannot ring on.
                val deadline = SystemClock
                    .elapsedRealtime() + 10_000L
                while (player.isPlaying &&
                    SystemClock.elapsedRealtime() <
                        deadline
                ) {
                    Thread.sleep(100)
                }
            } catch (e: Exception) {
                log(
                    "mg: badge sound failed, " +
                        "beep fallback: ${e.message}"
                )
                beep(BeepTone.Kind.BADGE)
            } finally {
                try { player?.stop() }
                catch (e: Exception) { /* ignore */ }
                try { player?.release() }
                catch (e: Exception) { /* ignore */ }
            }
        }.apply {
            isDaemon = true; name = "badge-sound"
        }.start()
    }

    /**
     * LED notification sync: posted while any badge is
     * set, cancelled when the set empties. Shape
     * mirrors the device.led test notification that
     * actually blinked screen-off (DEFAULT importance,
     * silent channel, non-ongoing, green setLights);
     * the old LOW/ongoing/blue shape never lit
     * (record 149 follow-up, 0.20.44). Non-ongoing
     * means the owner can swipe it away while badges
     * remain; the next badge change or service start
     * re-posts it. The badge alert sound/vibration is
     * separate (badgeAlert/playBadgeSound), so
     * DEFAULT importance here stays silent.
     */
    private fun syncBadgeNotification() {
        try {
            val mgr = appContext.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager
            if (chatBadges().isEmpty()) {
                mgr.cancel(BADGE_NOTIFICATION_ID)
                return
            }
            ensureBadgeChannel(mgr)
            val open = PendingIntent.getActivity(
                appContext, BADGE_REQUEST_CODE,
                Intent(appContext, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(
                appContext, BADGE_CHANNEL_ID
            )
                .setSmallIcon(
                    android.R.drawable.stat_notify_chat
                )
                .setContentTitle("チャットに新着があります")
                .setContentText(
                    "左フリックの一覧で点の付いた" +
                        "チャットを開くと消えます"
                )
                .setContentIntent(open)
                .setOngoing(LedCommand.BADGE_ONGOING)
                .setLights(BADGE_LED_COLOR, 1000, 2000)
                .build().apply {
                    // Explicit, though setLights sets it:
                    // some vendor LED paths key off the
                    // flag alone (record 149 follow-up).
                    flags = flags or
                        Notification.FLAG_SHOW_LIGHTS
                }
            mgr.notify(BADGE_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            log("mg: badge LED sync failed: ${e.message}")
        }
    }

    /**
     * Badge LED channel (0.20.44 shape; see
     * LedCommand). Shared by the badge notification
     * and the device.led test command so the test
     * exercises the exact channel the badge LED
     * uses. Note a channel's importance/lights/colour
     * are fixed at creation and user-editable
     * afterwards, so read-backs (deviceLed) are the
     * truth. The pre-0.20.44 channel is deleted so
     * the settings list does not keep a dead entry.
     */
    private fun ensureBadgeChannel(
        mgr: NotificationManager
    ) {
        mgr.deleteNotificationChannel(
            LedCommand.OLD_BADGE_CHANNEL_ID
        )
        if (mgr.getNotificationChannel(
                BADGE_CHANNEL_ID
            ) == null
        ) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    BADGE_CHANNEL_ID,
                    "チャットの新着",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description =
                        "サイドチャットの新着バッジ（LED）"
                    enableLights(true)
                    lightColor = BADGE_LED_COLOR
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
    }

    /**
     * device.led invoke handler (0.20.41, record
     * 147): light/clear the notification LED on
     * demand to check the badge LED path. Own
     * notification id; off cancels only the test
     * notification. The result reads the channel
     * back from the system (importance, lights
     * enabled, light colour) plus the current badge
     * count, so "channel lights switched off",
     * "low importance" and "no badge was set" are
     * distinguishable from the result alone.
     */
    private fun deviceLed(
        params: Map<String, Any?>
    ): Map<String, Any?> {
        val request = LedCommand.parseRequest(params)
            ?: return linkedMapOf(
                "ok" to false, "error" to "invalid_params"
            )
        log(LedCommand.logLine(request))
        return try {
            val mgr = appContext.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager
            val channelId =
                if (request.channel ==
                    LedCommand.CHANNEL_TEST
                ) {
                    LedCommand.testChannelId(request)
                } else {
                    BADGE_CHANNEL_ID
                }
            if (!request.on) {
                mgr.cancel(LED_NOTIFICATION_ID)
            } else {
                if (request.channel ==
                    LedCommand.CHANNEL_TEST
                ) {
                    if (mgr.getNotificationChannel(
                            channelId
                        ) == null
                    ) {
                        mgr.createNotificationChannel(
                            NotificationChannel(
                                channelId,
                                "LEDテスト",
                                NotificationManager
                                    .IMPORTANCE_DEFAULT
                            ).apply {
                                description =
                                    "device.led の動作確認用"
                                enableLights(true)
                                lightColor =
                                    request.colorArgb
                                setSound(null, null)
                                enableVibration(false)
                                setShowBadge(false)
                            }
                        )
                    }
                } else {
                    ensureBadgeChannel(mgr)
                }
                val open = PendingIntent.getActivity(
                    appContext, LED_REQUEST_CODE,
                    Intent(
                        appContext, MainActivity::class.java
                    ),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                val notification = Notification.Builder(
                    appContext, channelId
                )
                    .setSmallIcon(
                        android.R.drawable.stat_notify_chat
                    )
                    .setContentTitle("LEDテスト")
                    .setContentText(
                        "device.led " +
                            LedCommand.colorHex(
                                request.colorArgb
                            ) +
                            " ${request.onMs}/" +
                            "${request.offMs}ms" +
                            if (request.ongoing) {
                                " ongoing"
                            } else ""
                    )
                    .setContentIntent(open)
                    .setOngoing(request.ongoing)
                    .setLights(
                        request.colorArgb,
                        request.onMs, request.offMs
                    )
                    .build().apply {
                        flags = flags or
                            Notification.FLAG_SHOW_LIGHTS
                    }
                mgr.notify(LED_NOTIFICATION_ID, notification)
            }
            val channel =
                mgr.getNotificationChannel(channelId)
            linkedMapOf(
                "ok" to true,
                "on" to request.on,
                "channel" to request.channel,
                "channel_id" to channelId,
                "color" to LedCommand.colorHex(
                    request.colorArgb
                ),
                "on_ms" to request.onMs,
                "off_ms" to request.offMs,
                "ongoing" to request.ongoing,
                "channel_importance" to
                    channel?.importance,
                "channel_lights" to
                    channel?.shouldShowLights(),
                "channel_light_color" to channel?.let {
                    LedCommand.colorHex(it.lightColor)
                },
                "badges" to chatBadges().size,
                // 0.20.43 (record 149): the Atom LED
                // only shows with the screen off (and
                // USB charging takes it over), so report
                // the state that decides visibility
                // instead of leaving "did not light"
                // ambiguous.
                "screen_interactive" to
                    (appContext.getSystemService(
                        Context.POWER_SERVICE
                    ) as PowerManager).isInteractive,
                "notifications_enabled" to
                    mgr.areNotificationsEnabled(),
                "interruption_filter" to
                    mgr.currentInterruptionFilter
            )
        } catch (e: Exception) {
            log("mg: device.led failed: ${e.message}")
            linkedMapOf(
                "ok" to false,
                "error" to (e.message ?: "failed")
            )
        }
    }

    // Deadline for the pending list-request reply (0.14.4);
    // 0 = none. The next presented reply inside the window
    // is parsed as the list instead of shown/spoken raw.
    @Volatile private var sideChatListPendingUntilMs = 0L

    /**
     * Subscription override chat while a turn runs in
     * a chat other than the open one (null = subscribed
     * to the open chat): the dedicated list chat during
     * a list-request turn (0.20.20, so its reply neither
     * pollutes the conversation chat nor needs
     * showing/speaking), or a reminder's pinned
     * destination chat during its fire turn (record
     * 148, so the reply is captured, shown and read
     * aloud instead of stalling the queue unseen).
     * Only the subscription moves — the persisted open
     * chat is untouched, so a chat switch mid-turn
     * lands on the new chat when the override restores
     * at turn end, before the queue drains.
     */
    @Volatile private var subscriptionOverrideChatId:
        String? = null

    /**
     * A display.chats invoke landed inside the refresh
     * window (0.20.34): the turn's reply is then just an
     * acknowledgement, suppressed without the failure
     * status the old JSON import needed.
     */
    @Volatile private var listInvokeReceived = false

    /** Subscription target: override chat, else open chat. */
    private fun effectiveChatId(): String =
        subscriptionOverrideChatId ?: sideChatId()

    /**
     * True while the running turn belongs to a chat
     * other than the open one (record 148): its reply
     * is shown/spoken, but it is not this chat's
     * history and its canned text is not a transcript.
     * The list window has its own suppression and is
     * checked first wherever both could apply.
     */
    private fun isOtherChatTurn(): Boolean {
        val override = subscriptionOverrideChatId
        return override != null && override != sideChatId()
    }

    private fun restoreSubscriptionOverride(reason: String) {
        if (subscriptionOverrideChatId == null) return
        subscriptionOverrideChatId = null
        log("chat: subscription override restored ($reason)")
        wifiSession.reconnectSubscribe(reason)
    }

    // ------------------------------------------------- send queue (0.15.4)
    //
    // While a turn is in flight, voice/photo/video/text sends
    // queue FIFO (cap SendQueue.MAX) instead of being refused;
    // onTurnEnded drains one at a time. A send attempted while
    // idle but with the session down is refused as before
    // (queueing behind a dead session would strand it).
    private val sendQueueLock = Any()
    private val sendQueue = SendQueue()

    fun sendQueueCount(): Int = synchronized(sendQueueLock) { sendQueue.size }

    private fun notifySendQueue() {
        uiListener?.onSendQueueChanged(sendQueueCount())
    }

    private fun submitSend(item: SendQueue.Item): SubmitResult {
        // Hold the CPU for the send + reply wait on every
        // media path, not just voice memos (0.16.1 review
        // #7); onTurnEnded schedules the idle release.
        acquireWakeLock()
        synchronized(sendQueueLock) {
            if (memoTurnInFlight) {
                if (!sendQueue.offer(item)) {
                    log("queue: full (${SendQueue.MAX}); ${item.kind} refused size=${item.sizeBytes}")
                    updateStatus("送信待ちがいっぱいです（${SendQueue.MAX}件）")
                    return SubmitResult.REFUSED
                }
                log("queue: ${item.kind} queued size=${item.sizeBytes} depth=${sendQueue.size}")
                updateStatus("${item.kind.labelJa}を送信待ちに追加（${sendQueue.size}件）")
                notifySendQueue()
                return SubmitResult.QUEUED
            }
            memoTurnInFlight = true
        }
        val sent = sendNow(item)
        if (!sent) {
            // No turn will end to schedule the release.
            scheduleWakeLockRelease()
        }
        return if (sent) SubmitResult.SENT else SubmitResult.REFUSED
    }

    /** Post one item now; memoTurnInFlight already claimed. */
    private fun sendNow(item: SendQueue.Item): Boolean {
        // Fixed-destination turn (record 148): the item
        // is addressed to a chat other than the open
        // one, so point the subscription there first or
        // its reply never arrives and the queue stalls
        // behind the turn timeout. Restored at turn end
        // (onTurnEnded) or below when the post fails.
        // The list request sets its override before
        // submitting, so it is already in place here.
        if (item.sessionId != sideChatId() &&
            subscriptionOverrideChatId == null
        ) {
            subscriptionOverrideChatId = item.sessionId
            log(
                "chat: subscription override for " +
                    "fixed-destination turn"
            )
            wifiSession.reconnectSubscribe(
                "fixed destination turn"
            )
        }
        if (item.sideChatListRequest) {
            listInvokeReceived = false
            sideChatListPendingUntilMs =
                System.currentTimeMillis() + SIDE_CHAT_LIST_WAIT_MS
        }
        refreshAvatar()
        val posted = when (item.kind) {
            SendQueue.Kind.VOICE ->
                wifiSession.postVoiceMemo(
                    item.bytes!!, item.sessionId,
                    item.text ?: ""
                )
            SendQueue.Kind.TEXT ->
                wifiSession.postTextMessage(item.text!!, item.sessionId)
            SendQueue.Kind.PHOTO ->
                wifiSession.postPhoto(item.bytes!!, item.sessionId)
            SendQueue.Kind.VIDEO ->
                wifiSession.postVideo(item.bytes!!, item.sessionId)
        }
        if (!posted) {
            if (item.sideChatListRequest) sideChatListPendingUntilMs = 0L
            // No turn will end to restore the override.
            restoreSubscriptionOverride("post failed")
            synchronized(sendQueueLock) { memoTurnInFlight = false }
            refreshAvatar()
            log("queue: ${item.kind} not posted (session down, size=${item.sizeBytes})")
            updateStatus("Wi-Fiセッション切断で${item.kind.labelJa}を送信不可")
        } else {
            log("queue: ${item.kind} posted size=${item.sizeBytes} depth=${sendQueueCount()}")
            updateStatus("${item.kind.labelJa}送信中…" +
                if (sendQueueCount() > 0) "（送信待ち${sendQueueCount()}件）" else "")
        }
        return posted
    }

    /**
     * Re-arm geofence entries whose queued fire was
     * dropped before posting (record 83 #17), under
     * the monitor lock like every registry edit. Only
     * entries still in the fired once state move
     * (Geofence.rearmDropped).
     */
    private fun rearmDroppedGeofences(
        dropped: List<SendQueue.Item>, reason: String
    ) {
        val ids = dropped.mapNotNull { it.geofenceId }
        if (ids.isEmpty()) return
        val rearmed = geofenceMonitor.updateEntries { entries ->
            Geofence.rearmDropped(entries, ids)
        }
        if (rearmed > 0) {
            log(
                "geofence: re-armed $rearmed dropped " +
                    "reminder(s) ($reason)"
            )
        }
    }

    /** Turn ended: send the next queued item, if any. */
    private fun drainSendQueue() {
        // Atomic claim (0.16.1 review #1): the turn slot is
        // released only when the queue is empty, under the
        // same lock submitSend claims it with, so a racing
        // submit either queues behind the drained item or
        // claims a genuinely idle slot.
        val next = synchronized(sendQueueLock) {
            val item = sendQueue.poll()
            if (item == null) {
                memoTurnInFlight = false
                return
            }
            memoTurnInFlight = true
            item
        }
        notifySendQueue()
        if (!sendNow(next)) {
            // Session died between turns: the rest would strand
            // too, so drop them with a notice rather than
            // holding stale media indefinitely. Geofence
            // fires among them (next included) re-arm
            // instead of vanishing (#17).
            val dropped = synchronized(sendQueueLock) {
                sendQueue.clearItems()
            }
            rearmDroppedGeofences(
                listOf(next) + dropped, "queue dropped"
            )
            if (dropped.isNotEmpty()) {
                log(
                    "queue: dropped ${dropped.size} queued " +
                        "item(s), session down"
                )
                updateStatus(
                    "Wi-Fiセッション切断で送信待ち" +
                        "${dropped.size + 1}件を破棄"
                )
                notifySendQueue()
            }
        }
    }

    /**
     * Ask Muse to push the side-chat list (0.14.4;
     * dedicated list chat since 0.20.20, record 124;
     * display.chats invoke since 0.20.34, record 137):
     * posts the list-refresh prompt as a text turn in
     * the marker chat (current chat until setup), temporarily retargeting the
     * subscription there so the acknowledgement reply
     * is suppressed; restored at turn end. Only while
     * idle — retargeting mid-turn would
     * lose the running turn's reply, and queueing behind
     * it would hold the override across other chats'
     * turns. False when busy / already requesting /
     * session down. Socket writes run on a worker thread
     * (the caller is the settings/chats UI).
     */
    fun requestSideChatList(): Boolean {
        if (subscriptionOverrideChatId != null ||
            memoTurnInFlight ||
            sendQueueCount() > 0 || !wifiSession.isUp()
        ) {
            return false
        }
        subscriptionOverrideChatId =
            markerChatId() ?: sideChatId()
        Thread({
            wifiSession.reconnectSubscribe("list request")
            val result = submitSend(
                SendQueue.Item(
                    SendQueue.Kind.TEXT,
                    text = SideChatList.prompt(
                        markerChatId() != null
                    ),
                    sideChatListRequest = true,
                    sessionId = markerChatId() ?: sideChatId()
                )
            )
            if (result == SubmitResult.SENT) {
                log(
                    "chat: side chat list requested (" +
                        if (markerChatId() != null) {
                            "marker chat)"
                        } else "setup, current chat)"
                )
                updateStatus("サイドチャット一覧を依頼中…")
            } else {
                // No turn will end to restore the override
                // (sendNow already restored on post
                // failure; this covers a refused submit).
                sideChatListPendingUntilMs = 0L
                restoreSubscriptionOverride(
                    "list request not sent"
                )
            }
        }, "side-chat-list-request").also {
            it.isDaemon = true
            it.start()
        }
        return true
    }

    /**
     * Send one camera photo (0.15.0) as a chat turn in the
     * current chat; queued behind an in-flight turn
     * (0.15.4). No BLE fallback. Logs size only.
     */
    fun sendPhoto(jpeg: ByteArray): SubmitResult = submitSend(
        SendQueue.Item(
            SendQueue.Kind.PHOTO, bytes = jpeg,
            sessionId = sideChatId()
        )
    )

    /**
     * Send an NFC tag canned text (0.18.8, record 67) as a
     * text turn in the current chat via the send queue
     * (queued behind an in-flight turn). The text carries
     * the owner-chosen tag name + time only, never the UID.
     */
    fun sendNfcTagText(text: String): SubmitResult = submitSend(
        SendQueue.Item(
            SendQueue.Kind.TEXT, text = text,
            sessionId = sideChatId()
        )
    )

    /**
     * Send a map-pin ask (0.20.38, record 144) as a text
     * turn in the current chat via the send queue. The
     * text carries the pin coordinates because the owner
     * explicitly asked about that place; the log line
     * from submitSend carries kind/size only.
     */
    fun sendMapPinText(text: String): SubmitResult = submitSend(
        SendQueue.Item(
            SendQueue.Kind.TEXT, text = text,
            sessionId = sideChatId()
        )
    )

    // --------------------------------- pin -> next voice (0.20.40)
    //
    // "次の音声に位置をつける" (record 146): the pin
    // is held in memory only (never persisted, never
    // logged with coordinates), consumed by the first
    // voice memo actually submitted, cancellable from
    // the pin dialog, and dropped after
    // OsmMap.PIN_ATTACH_TTL_MS so a forgotten arm does
    // not attach a stale place later. BLE-fallback
    // voice cannot carry the line, so it does not
    // consume the arm either.
    private val pinAttachLock = Any()
    private var pendingPin: OsmMap.PendingPin? = null

    /** Arm (or replace) the pin for the next memo. */
    fun armPinAttach(
        latitude: Double, longitude: Double,
        contextName: String?
    ) {
        synchronized(pinAttachLock) {
            pendingPin = OsmMap.pendingPin(
                latitude, longitude, contextName,
                System.currentTimeMillis()
            )
        }
        log(OsmMap.pinLogLine("attach-arm"))
        uiListener?.onPinAttachChanged(true)
    }

    /** Cancel the armed pin, if any. */
    fun cancelPinAttach() {
        val had = synchronized(pinAttachLock) {
            val h = pendingPin != null
            pendingPin = null
            h
        }
        if (had) {
            log(OsmMap.pinLogLine("attach-cancel"))
            uiListener?.onPinAttachChanged(false)
        }
    }

    /**
     * True while a pin is armed and unexpired; an
     * expired arm is dropped here (lazy expiry, also
     * driven by the Activity ticker for the label).
     */
    fun pinAttachArmed(): Boolean {
        var expired = false
        val armed = synchronized(pinAttachLock) {
            val pin = pendingPin
            when {
                pin == null -> false
                pin.isExpired(System.currentTimeMillis()) -> {
                    pendingPin = null
                    expired = true
                    false
                }
                else -> true
            }
        }
        if (expired) {
            log(OsmMap.pinLogLine("attach-expired"))
            uiListener?.onPinAttachChanged(false)
        }
        return armed
    }

    /** Location line for the next memo, if armed. */
    private fun peekPinAttachText(): String? {
        if (!pinAttachArmed()) return null
        return synchronized(pinAttachLock) {
            pendingPin?.voiceText()
        }
    }

    private fun consumePinAttach() {
        synchronized(pinAttachLock) { pendingPin = null }
        log(OsmMap.pinLogLine("attach-consumed"))
        uiListener?.onPinAttachChanged(false)
    }

    /** Local-only announcement (NFC LOCAL tag); respects TTS on/off. */
    fun speakLocalAnnouncement(text: String) = speakReply(text)

    /** True while a voice memo capture is running (NFC discard gate). */
    fun isRecordingActive(): Boolean = avatarRecording

    /** Send one camera video (0.15.2); mirrors [sendPhoto]. */
    fun sendVideo(mp4: ByteArray): SubmitResult = submitSend(
        SendQueue.Item(
            SendQueue.Kind.VIDEO, bytes = mp4,
            sessionId = sideChatId()
        )
    )

    // All guarded by historyLock (0.13.10, review #4).
    private var historyFetchInFlight = false
    /** Bumped on every side-chat change. */
    private var historyGeneration = 0L
    /** Generation the in-flight fetch belongs to. */
    private var historyFetchGeneration = -1L
    /** A fetch for a newer generation is owed when this one ends. */
    private var historyFetchPending = false

    /**
     * Fetch recent turns from GET /chat/history (0.13.2) on a
     * worker thread and replace the local store, so history
     * shows user utterances + replies even for turns this
     * device missed. Triggered on session up and when the
     * history screen opens. Failure / empty result keeps the
     * local history (fallback). Counts only in the log.
     */
    fun refreshChatHistory(reason: String) {
        // During an override turn the fetch would read
        // the other chat's history into the current
        // chat's store (0.20.20; record 148).
        if (subscriptionOverrideChatId != null) return
        val targetChatId: String
        val generation: Long
        synchronized(historyLock) {
            if (historyFetchInFlight) {
                // A fetch for an older chat is running: owe a
                // fresh one for the current chat when it ends,
                // instead of silently skipping the new chat's
                // history (0.13.10, review #4).
                if (historyFetchGeneration != historyGeneration) {
                    historyFetchPending = true
                }
                return
            }
            historyFetchInFlight = true
            historyFetchGeneration = historyGeneration
            generation = historyGeneration
            targetChatId = sideChatId()
        }
        Thread({
            try {
                val turns = wifiSession.fetchChatHistory()
                if (turns.isNullOrEmpty()) {
                    log(
                        "history: fetch kept local " +
                            "(reason=$reason, fetched=${turns?.size ?: -1})"
                    )
                    return@Thread
                }
                val saved = synchronized(historyLock) {
                    if (generation == historyGeneration &&
                        targetChatId == sideChatId()
                    ) {
                        uiPrefs().edit()
                            .putString(
                                "chat_history",
                                ChatHistory.encode(turns)
                            )
                            .apply()
                        true
                    } else {
                        false
                    }
                }
                if (!saved) {
                    log(
                        "history: fetch discarded " +
                            "(chat changed during fetch, reason=$reason)"
                    )
                    return@Thread
                }
                log(
                    "history: refreshed turns=${turns.size} " +
                        "withUser=${turns.count { it.userText != null }} " +
                        "(reason=$reason)"
                )
                uiListener?.onHistoryUpdated()
            } catch (e: Exception) {
                log(
                    "history: fetch failed " +
                        "(${e.javaClass.simpleName}: ${e.message})"
                )
            } finally {
                val refetch = synchronized(historyLock) {
                    historyFetchInFlight = false
                    val owed = historyFetchPending
                    historyFetchPending = false
                    owed
                }
                if (refetch) {
                    refreshChatHistory("chat changed during fetch")
                }
            }
        }, "chat-history-fetch").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun recordHistory(text: String, userText: String? = null) {
        synchronized(historyLock) {
            val existing = ChatHistory.decode(
                uiPrefs().getString("chat_history", null))
            // Updated row re-presentation (record 112): the
            // same reply arriving again with media refs the
            // shown version lacked replaces the last turn
            // instead of duplicating it in local history.
            val last = existing.lastOrNull()
            val lastParsed = last?.let { MediaRefs.parse(it.reply) }
            val newParsed = MediaRefs.parse(text)
            // Markdown links leave their label in the prose,
            // so prose equality allows label-only additions.
            val labels = newParsed.refs
                .flatMap { listOfNotNull(it.label, it.basename) }
                .toSet()
            val proseMatches = lastParsed != null &&
                newParsed.text.trim().removePrefix(
                    lastParsed.text.trim())
                    .lines().map { it.trim() }
                    .all { it.isEmpty() || it in labels } &&
                newParsed.text.trim().startsWith(
                    lastParsed.text.trim())
            val isMediaUpdate = last != null &&
                lastParsed != null &&
                userText.isNullOrEmpty() &&
                proseMatches &&
                newParsed.refs.map { it.path }.toSet()
                    .containsAll(
                        lastParsed.refs.map { it.path }.toSet()) &&
                newParsed.refs.size > lastParsed.refs.size
            val turns = if (isMediaUpdate && last != null) {
                existing.dropLast(1) + last.copy(reply = text)
            } else {
                ChatHistory.append(
                    existing,
                    ChatTurn(
                        System.currentTimeMillis(), text,
                        userText?.takeIf { it.isNotEmpty() }
                    )
                )
            }
            uiPrefs().edit()
                .putString("chat_history", ChatHistory.encode(turns))
                .apply()
        }
    }

    /** TTS on/off (0.13.0), persisted; default on. */
    fun isTtsEnabled(): Boolean =
        uiPrefs().getBoolean("tts_enabled", true)

    fun setTtsEnabled(enabled: Boolean) {
        uiPrefs().edit().putBoolean("tts_enabled", enabled).apply()
        log("memo: TTS ${if (enabled) "enabled" else "disabled"} (ui toggle)")
        if (!enabled) {
            // Stop reply speech in flight + queued and
            // drop the speaking face; reply text stays
            // on screen. Forced alarm speech survives
            // (#13-2): the toggle mutes replies, not an
            // explicitly set alarm.
            dropNonForcedSpeech("TTS off")
        }
    }

    /** TTS engine (sanotts spike): "system" | "sanotts". */
    fun ttsEngine(): String = SanottsPrefs.normalizeEngine(
        uiPrefs().getString("tts_engine", SanottsPrefs.ENGINE_SYSTEM)
    )

    fun setTtsEngine(engine: String) {
        uiPrefs().edit()
            .putString("tts_engine", SanottsPrefs.normalizeEngine(engine))
            .apply()
        log("memo: TTS engine=${ttsEngine()}")
        flushSpeechQueue("TTS engine switch")
        if (ttsEngine() == SanottsPrefs.ENGINE_SYSTEM) {
            synchronized(ttsLock) {
                maybeRecoverTtsFallbackLocked(
                    "engine switch", allowWaiting = true
                )
            }
        }
    }

    /**
     * System (Google) TTS tuning (0.17.1, record 55): voice
     * among the engine's Japanese voices + pitch/rate presets,
     * persisted in ui prefs. Applied on engine init and before
     * every utterance, so changes take effect on the next
     * reply without an app restart. Empty voice name = engine
     * default. [jaVoiceNames] is cached at init for the
     * settings UI (empty until the engine first initializes).
     */
    @Volatile private var jaVoiceNames: List<String> = emptyList()
    // Distinguishes "engine reported zero Japanese
    // voices" from "not known yet" (record 83 low):
    // without it, a zero-voice engine left the voice
    // settings screen loading forever.
    @Volatile private var jaVoicesKnown = false
    @Volatile private var systemTtsEngineName: String? = null

    fun ttsVoiceName(): String? =
        uiPrefs().getString("tts_voice_name", null)
            ?.takeIf { it.isNotEmpty() }

    fun ttsPitch(): Float = SystemTtsPrefs.normalizePitch(
        uiPrefs().getFloat("tts_pitch", SystemTtsPrefs.DEFAULT_PITCH)
    )

    fun ttsRate(): Float = SystemTtsPrefs.normalizeRate(
        uiPrefs().getFloat("tts_rate", SystemTtsPrefs.DEFAULT_RATE)
    )

    /** Settings summary, e.g. "jac-lstm-embedded". */
    fun ttsVoiceLabel(): String =
        SystemTtsPrefs.voiceLabel(ttsVoiceName())

    /**
     * Japanese voice names for the settings selection list
     * (0.18.10), or null when the engine has not reported
     * them yet; creating it is kicked off so reopening (or
     * the init log) has the list.
     */
    fun ttsVoiceOptions(): List<String>? {
        // Lazy synth-change check (issue #1): if the
        // observer registration failed or a callback was
        // missed, opening the voice list still rebinds
        // instead of showing the old engine's voices.
        synchronized(ttsLock) {
            checkDefaultSynthChangedLocked("voice options")
            // Record 145: do not present the fallback
            // engine's voices as the preferred engine's
            // once the preferred app is launchable again.
            maybeRecoverTtsFallbackLocked(
                "voice options", allowWaiting = false
            )
        }
        if (!jaVoicesKnown) {
            log("memo: TTS voice list: voices not known yet, " +
                "initializing system engine")
            synchronized(ttsLock) { ensureSystemTtsLocked() }
            return null
        }
        // Known, possibly empty (zero Japanese voices):
        // the UI offers 「既定」 alone (record 83 low).
        return jaVoiceNames
    }

    /** Settings summary for TTS maintenance (record 121). */
    fun ttsMaintenanceSummary(): String = synchronized(ttsLock) {
        if (ttsFallbackFor != null) {
            ttsPreferredStopped =
                isPackageStopped(ttsFallbackFor)
        }
        SystemTtsPrefs.maintenanceSummary(
            systemTtsEngineName, ttsReady,
            jaVoiceNames.size, jaVoicesKnown,
            fallbackFor = ttsFallbackFor,
            preferredStopped = ttsPreferredStopped
        )
    }

    /**
     * Manual system-TTS reconnect (record 121): the owner
     * can now add voice models to chibi-tts casually and
     * wants to pick them up without restarting the
     * service. Tears the bound engine down and binds the
     * current preferred engine fresh (forceCreate, so it
     * also works while sanoTTS is selected — the system
     * voice list still refreshes), reusing the issue-#1
     * rebind: an active system utterance restarts from
     * the beginning, waiting speech is kept, and a
     * force-stopped preferred engine still falls back via
     * the record-110 init watchdog. [onResult] gets one
     * human-readable line on init success/failure.
     */
    fun reconnectSystemTtsManually(onResult: (String) -> Unit) {
        synchronized(ttsLock) {
            log(
                "memo: TTS manual reconnect requested " +
                    "(engine=${systemTtsEngineName ?: "none"}, " +
                    "ready=$ttsReady, " +
                    "waiting=${speechQueue.waitingCount()})"
            )
            ttsManualPending = "reconnect" to onResult
            ttsManualPrevVoices = null
            // The rebind binds whatever is preferred now;
            // refresh the tracker baseline so the observer
            // does not immediately rebind a second time.
            defaultSynthTracker.observe(readDefaultSynth())
            rebindSystemTtsLocked(
                "manual reconnect",
                restartActive = true, forceCreate = true
            )
        }
    }

    /**
     * Manual voice-list refresh (record 121): re-query
     * the bound engine's voices so a voice model added
     * to chibi-tts shows up in the settings voice list
     * (and can be auditioned there) without a reconnect.
     * When no engine is ready yet, initialization is
     * kicked off and the result reports from onInit. A
     * failed query keeps the previous list.
     */
    fun refreshTtsVoicesManually(onResult: (String) -> Unit) {
        synchronized(ttsLock) {
            // Record 145: a refresh while on fallback
            // used to return the fallback voice list under
            // the preferred engine's name. If the
            // preferred app is launchable again and no
            // utterance is active, recover first; onInit
            // completes this pending refresh with the
            // preferred engine's list.
            if (ttsFallbackFor != null &&
                speechQueue.activeId() == null
            ) {
                ttsManualPending = "refresh_voices" to onResult
                ttsManualPrevVoices =
                    jaVoiceNames to jaVoicesKnown
                if (maybeRecoverTtsFallbackLocked(
                        "manual voice refresh",
                        allowWaiting = true
                    )
                ) {
                    return
                }
                ttsManualPending = null
                ttsManualPrevVoices = null
            }
            val engine = tts
            if (engine == null || !ttsReady) {
                log(
                    "memo: TTS manual voice refresh: engine " +
                        "not ready, initializing"
                )
                ttsManualPending = "refresh_voices" to onResult
                ttsManualPrevVoices = jaVoiceNames to jaVoicesKnown
                defaultSynthTracker.observe(readDefaultSynth())
                if (engine == null) {
                    ensureSystemTtsLocked()
                }
                // Init already in flight: onInit completes
                // the pending result (watchdog/fallback
                // included).
                return
            }
            val fetched = try {
                engine.voices?.let { voices ->
                    SystemTtsPrefs.jaVoiceNames(
                        voices.map {
                            it.name to it.locale?.language
                        }
                    )
                }
            } catch (e: Exception) {
                log("memo: TTS voices query failed: ${e.message}")
                null
            }
            val outcome = SystemTtsPrefs.voiceRefreshOutcome(
                fetched, jaVoiceNames, jaVoicesKnown
            )
            jaVoiceNames = outcome.names
            jaVoicesKnown = outcome.known
            if (outcome.success) {
                // Re-apply tuning so a stored voice that
                // just appeared (or vanished) takes effect.
                applySystemTtsTuningLocked(engine)
            }
            val msg = SystemTtsPrefs.voiceRefreshMessage(
                outcome, systemTtsEngineName,
                fallback = ttsFallbackFor != null,
                preferredStopped = ttsPreferredStopped
            )
            log(
                "memo: TTS manual voice refresh " +
                    "success=${outcome.success} " +
                    "engine=${systemTtsEngineName ?: "?"} " +
                    "jaVoices=${outcome.names.size}"
            )
            onResult(msg)
        }
    }

    /**
     * Complete a pending manual maintenance result
     * (record 121). Caller holds ttsLock. [fallback]
     * marks init success on a non-preferred engine.
     */
    private fun completeTtsManualLocked(
        success: Boolean, fallback: Boolean
    ) {
        val pending = ttsManualPending ?: return
        ttsManualPending = null
        val prev = ttsManualPrevVoices
        ttsManualPrevVoices = null
        if (!success && pending.first == "refresh_voices" &&
            prev != null
        ) {
            // Init failure cleared the cache; a failed
            // refresh keeps the previous list (record 121).
            jaVoiceNames = prev.first
            jaVoicesKnown = prev.second
        }
        val msg = when {
            !success && pending.first == "reconnect" ->
                SystemTtsPrefs.reconnectFailureMessage()
            !success -> SystemTtsPrefs.voiceRefreshMessage(
                SystemTtsPrefs.voiceRefreshOutcome(
                    null, jaVoiceNames, jaVoicesKnown
                ),
                systemTtsEngineName
            )
            pending.first == "reconnect" ->
                SystemTtsPrefs.reconnectMessage(
                    systemTtsEngineName, jaVoiceNames.size,
                    fallback,
                    preferredStopped = ttsPreferredStopped
                )
            else -> SystemTtsPrefs.voiceRefreshMessage(
                SystemTtsPrefs.VoiceRefreshOutcome(
                    jaVoiceNames, known = true, success = true
                ),
                systemTtsEngineName,
                fallback = fallback,
                preferredStopped = ttsPreferredStopped
            )
        }
        log(
            "memo: TTS manual ${pending.first} " +
                "success=$success fallback=$fallback " +
                "engine=${systemTtsEngineName ?: "none"} " +
                "jaVoices=${jaVoiceNames.size}"
        )
        pending.second(msg)
    }

    /** Select a system voice (null = engine default). */
    fun setTtsVoice(name: String?) {
        uiPrefs().edit().putString("tts_voice_name", name ?: "").apply()
        log("memo: TTS voice=${name ?: "(default)"} " +
            "engine=${systemTtsEngineName ?: "?"} " +
            "jaVoices=${jaVoiceNames.size}")
        previewSystemTts()
    }

    fun setTtsPitch(value: Float) {
        val pitch = SystemTtsPrefs.normalizePitch(value)
        uiPrefs().edit().putFloat("tts_pitch", pitch).apply()
        log("memo: TTS pitch=${SystemTtsPrefs.labelFor(pitch)}")
        previewSystemTts()
    }

    fun setTtsRate(value: Float) {
        val rate = SystemTtsPrefs.normalizeRate(value)
        uiPrefs().edit().putFloat("tts_rate", rate).apply()
        log("memo: TTS rate=${SystemTtsPrefs.labelFor(rate)}")
        previewSystemTts()
    }

    /** Short sample so tuning is audible immediately. */
    private fun previewSystemTts() {
        if (!isTtsEnabled() ||
            ttsEngine() != SanottsPrefs.ENGINE_SYSTEM
        ) return
        flushSpeechQueue("TTS tuning preview")
        speakReply(
            "こんにちは、ごまです。声の調整をしています。",
            userInitiated = true
        )
    }

    /**
     * Apply voice/pitch/rate to [engine]. Caller holds
     * ttsLock. A stored voice the engine no longer offers
     * falls back to its default (logged once per call site
     * via the returned description).
     */
    private fun applySystemTtsTuningLocked(
        engine: TextToSpeech
    ): String {
        val wanted = ttsVoiceName()
        var appliedVoice: String? = null
        // Record 83 #13-1: 「既定」 (wanted == null) or a
        // stored voice the engine no longer offers must
        // actively restore the default voice/language;
        // skipping setVoice left the previously chosen
        // voice installed until service restart.
        val voices = try {
            engine.voices
        } catch (e: Exception) {
            null
        }
        val jaNames = voices?.let {
            SystemTtsPrefs.jaVoiceNames(
                it.map { v -> v.name to v.locale?.language }
            )
        } ?: emptyList()
        when (SystemTtsPrefs.voiceAction(wanted, jaNames)) {
            SystemTtsPrefs.VoiceAction.NAMED -> {
                val voice = voices?.firstOrNull {
                    it.name == wanted
                }
                if (voice != null) {
                    val r = engine.setVoice(voice)
                    if (r == TextToSpeech.SUCCESS) {
                        appliedVoice = wanted
                    }
                }
            }
            SystemTtsPrefs.VoiceAction.DEFAULT -> {
                val default = try {
                    engine.defaultVoice
                } catch (e: Exception) {
                    null
                }
                val restored = default?.let {
                    engine.setVoice(it) == TextToSpeech.SUCCESS
                } ?: false
                if (!restored) {
                    engine.setLanguage(Locale.JAPANESE)
                }
            }
        }
        val pitch = ttsPitch()
        val rate = ttsRate()
        engine.setPitch(pitch)
        engine.setSpeechRate(rate)
        val current = try {
            engine.voice?.name
        } catch (e: Exception) {
            null
        }
        return "voice=${current ?: appliedVoice ?: "(default)"} " +
            "wanted=${wanted ?: "(default)"} " +
            "pitch=${SystemTtsPrefs.labelFor(pitch)} " +
            "rate=${SystemTtsPrefs.labelFor(rate)}"
    }

    @Volatile private var sanottsEngine: SanottsEngine? = null
    private val sanottsEngineLock = Any()

    /**
     * The one sanoTTS engine, created once (record 83 #1:
     * unsynchronized creation could build two engines and
     * run nativeInit twice). Double-checked under
     * [sanottsEngineLock]; never called with that lock held
     * elsewhere, and creation itself takes no other lock.
     */
    private fun sanotts(): SanottsEngine =
        sanottsEngine ?: synchronized(sanottsEngineLock) {
            sanottsEngine ?: SanottsEngine(appContext) { log(it) }
                .also { sanottsEngine = it }
        }

    /**
     * sanoTTS utterances run on this single thread
     * (record 83 #1): the native core's static state is
     * not thread-safe, so a flushed utterance must finish
     * unwinding before the next one starts — a fresh
     * Thread per utterance let them overlap and corrupt
     * each other. A task whose generation token went
     * stale while queued aborts immediately in speak(),
     * so the queue never speaks flushed text late.
     * Daemon + never shut down: runtime stop/start reuses
     * it, and stop() interrupts via the generation token.
     */
    private val sanottsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sanotts-tts").apply { isDaemon = true }
    }

    /**
     * Speak-all-replies (0.13.6), persisted; default off. When
     * on, out-of-turn assistant messages in the subscribed chat
     * are presented and spoken too, not only [to_atom]-marked
     * ones. Read live by WifiSession's tracker.
     */
    fun isSpeakAllRepliesEnabled(): Boolean =
        uiPrefs().getBoolean("speak_all_replies", false)

    fun setSpeakAllRepliesEnabled(enabled: Boolean) {
        uiPrefs().edit().putBoolean("speak_all_replies", enabled).apply()
        log(
            "chat: speak-all-replies " +
                if (enabled) "enabled" else "disabled"
        )
    }

    /**
     * Clear the main-screen reply bubble (0.16.2): voice
     * input starting and side-chat switches must not leave
     * the previous reply on screen. History is untouched;
     * only the bubble (and its bind-time copy) resets to
     * the placeholder. No-op notification-wise when already
     * empty, so repeated presses stay quiet.
     */
    private fun clearReplyBubble(reason: String) {
        // The transcript clears with the bubble, even when
        // no reply has landed yet (early display only).
        if (lastReplyText.isEmpty() &&
            lastTranscriptText.isEmpty()
        ) return
        lastReplyText = ""
        lastTranscriptText = ""
        log("ui: reply bubble cleared ($reason)")
        uiListener?.onReplyCleared()
    }

    /**
     * Store + publish the own-turn transcript (early
     * display). Deduped: the in-turn capture and the
     * presentReply late cover carry the same text.
     * Length-only log, never the content.
     */
    private fun applyTranscript(text: String) {
        // List-request prompt is machinery (0.20.20).
        if (sideChatListPendingUntilMs > 0L &&
            System.currentTimeMillis() <= sideChatListPendingUntilMs
        ) return
        // A fixed-destination reminder's canned text is
        // not the owner's utterance in this chat
        // (record 148); the reply still shows/speaks.
        if (isOtherChatTurn()) return
        if (text.isEmpty() || text == lastTranscriptText) return
        lastTranscriptText = text
        log("ui: transcript updated (len=${text.length})")
        uiListener?.onTranscript(text)
    }

    /**
     * Intermediate reply early presentation (records
     * 91/95): bubble + TTS at once. [text] is the
     * cumulative bubble text; [spokenText] is only the
     * newly claimed intermediate(s), read aloud now
     * instead of at turn end (display-only until then
     * read as a TTS delay, owner report 2026-12-19).
     * History still waits for the final presentation,
     * which speaks only the remaining diff. The
     * side-chat list window suppresses both: that
     * reply is JSON machinery and must not flash on
     * screen or be read before the import summary
     * replaces it.
     */
    private fun presentEarlyReply(text: String, spokenText: String) {
        if (sideChatListPendingUntilMs > 0L &&
            System.currentTimeMillis() <= sideChatListPendingUntilMs
        ) {
            log(
                "chat: intermediate reply early presentation " +
                    "suppressed in list window (len=${text.length})"
            )
            return
        }
        val display = SpokenText.displayText(text)
        if (display.isNotEmpty() && display != lastReplyText) {
            lastReplyText = display
            log("ui: intermediate reply displayed (len=${display.length})")
            uiListener?.onReply(display)
            wakeScreenBriefly()
        }
        // Speak even when the bubble deduped (same text
        // re-claimed after a replacement) or shaped to
        // nothing displayable; embed tokens shape away.
        val toSpeak = SpokenText.displayText(spokenText)
        if (toSpeak.isNotEmpty()) speakReply(toSpeak)
    }

    /**
     * Reply presentation: bounded screen text + Android
     * TTS. [spokenText] is the final-presentation speech
     * diff (record 91): null speaks the full display
     * text (out-of-turn), otherwise only the diff is
     * spoken while the bubble and history keep the full
     * turn text.
     */
    private fun presentReply(
        text: String, userText: String? = null,
        spokenText: String? = null
    ) {
        // Late-capture cover: if the transcript only became
        // known with the reply (no in-turn onTranscript),
        // publish it now, ahead of the reply. Deduped in
        // applyTranscript when it already arrived early.
        // UiListener.onReply keeps its single-text signature.
        userText?.let { applyTranscript(it) }
        // Side-chat list refresh window (0.14.4;
        // dedicated chat 0.20.20; display.chats 0.20.34):
        // the reply is machinery, not conversation —
        // skip history, bubble and TTS entirely. A JSON
        // array reply is still imported as a fallback;
        // otherwise the display.chats invoke is the
        // import and this reply only acknowledges it.
        if (sideChatListPendingUntilMs > 0L &&
            System.currentTimeMillis() <= sideChatListPendingUntilMs
        ) {
            val entries = SideChatList.parseReply(text)
            if (entries.isNotEmpty()) {
                // Close the window only on a successful
                // import (0.16.1 review #6): an unrelated
                // out-of-turn reply arriving first must not
                // consume it and let the real JSON list be
                // shown/spoken raw.
                sideChatListPendingUntilMs = 0L
                uiPrefs().edit()
                    .putString(
                        "side_chat_list_json",
                        SideChatList.encode(entries)
                    )
                    .apply()
                log("chat: side chat list imported entries=${entries.size}")
                // Import only (0.20.20): no bubble, no TTS;
                // the chats page rebuilds in place.
                uiListener?.onSideChatListUpdated()
                updateStatus(
                    "サイドチャット一覧を更新しました（${entries.size}件）"
                )
                return
            }
            if (listInvokeReceived) {
                // The list already arrived by display.chats
                // (0.20.34); this reply is only the
                // acknowledgement. Suppress it and close
                // the window without a failure status.
                sideChatListPendingUntilMs = 0L
                listInvokeReceived = false
                log(
                    "chat: list acknowledgement suppressed " +
                        "(len=${text.length})"
                )
                return
            }
            // Unparseable machinery reply: suppress rather
            // than show/speak raw JSON (0.20.20).
            log(
                "chat: reply inside list window unparseable " +
                    "(len=${text.length}); suppressed"
            )
            updateStatus("サイドチャット一覧の取得に失敗しました")
            return
        }
        // Embed tokens ([[hatch_widget:...]]) are chat-UI
        // machinery: never shown or spoken (0.13.6). A reply
        // that was only a token presents nothing.
        val display = SpokenText.displayText(text)
        if (display.isEmpty()) {
            log("memo: reply was embed-token only; not presented")
            return
        }
        lastReplyText = display
        // A fixed-destination turn's reply (record 148)
        // shows and speaks here, but belongs to that
        // chat's history, not the open chat's store.
        if (!isOtherChatTurn()) {
            recordHistory(display, userText)
        }
        uiListener?.onReply(display)
        updateStatus("返信受信")
        wakeScreenBriefly()
        // TTS only the final diff (records 91/95):
        // intermediates were spoken when claimed early.
        // A diff that
        // shapes to nothing (embed token only) is silent.
        val toSpeak = spokenText
            ?.let { SpokenText.displayText(it) } ?: display
        if (toSpeak.isEmpty()) {
            log("memo: final spoken diff empty; reply shown only")
        } else {
            speakReply(toSpeak)
        }
        // Wake lock release is owned by WifiSession.onTurnEnded
        // (fires right after this on the turn path, re-checked
        // against live connection/capture/turn state). Scheduling
        // here too could release mid-next-turn (review #2).
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly() {
        try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "AtomGadget:reply"
            ).acquire(10_000)
        } catch (e: Exception) {
            log("memo: screen wake failed: ${e.message}")
        }
    }

    /**
     * Queue a reply for sequential TTS (0.13.7). QUEUE_FLUSH
     * used to skip the reply being spoken when the next one
     * arrived; now waiting replies sit in [speechQueue] (cap
     * [SpeechQueue.MAX_WAITING], oldest dropped beyond it) and
     * are submitted one at a time with QUEUE_ADD as each
     * utterance finishes. PTT/recording start flushes the
     * queue (user interrupt).
     */
    private fun speakReply(
        text: String, force: Boolean = false,
        userInitiated: Boolean = false
    ) {
        if (!force && !isTtsEnabled()) {
            log("memo: TTS off; reply shown only (len=${text.length})")
            return
        }
        // Manner mode (0.20.23, record 126): replies
        // are shown only and the device vibrates once,
        // unless the setting always sounds. Alarms
        // (force) and explicit previews the owner just
        // tapped (userInitiated) still speak.
        if (!force && !userInitiated &&
            audioDecision(AudioPolicy.SoundKind.SPEECH) ==
                AudioPolicy.Decision.VIBRATE
        ) {
            log(
                "memo: manner mode; reply shown only " +
                    "(len=${text.length}, " +
                    "ringer=${AudioPolicy.ringerLabelJa(ringerMode())})"
            )
            vibratePattern(longArrayOf(0, 90), "reply")
            return
        }
        // Plain-speech shaping (0.13.6): Markdown/URLs dropped,
        // capped at 500 chars + "以下省略". Display keeps full.
        val spoken = SpokenText.format(text)
        if (spoken.isEmpty()) {
            log("memo: nothing speakable after shaping (len=${text.length})")
            return
        }
        val id = "atom-reply-${speechSeq.incrementAndGet()}"
        // Enqueue, engine creation, init callback, pump and
        // flush are serialized under ttsLock (0.13.10, review
        // #3): two speakReply threads must not create two
        // engines, an onInit racing the tts assignment must not
        // pump a null engine or leave a shut-down one installed,
        // and a flush must not slip between enqueue/next() and
        // speak() (which would resurrect interrupted speech).
        synchronized(ttsLock) {
            val dropped = speechQueue.enqueue(
                SpeechQueue.Item(id, spoken, forced = force)
            )
            if (dropped != null) {
                log(
                    "memo: TTS queue full; dropped oldest waiting " +
                        "(len=${dropped.text.length})"
                )
            }
            log(
                "memo: TTS queued (len=${spoken.length}, " +
                    "waiting=${speechQueue.waitingCount()})"
            )
            // Lazy synth-change check (issue #1), same
            // reason as in ttsVoiceOptions. Runs after the
            // enqueue so a rebind that initializes
            // synchronously pumps this item too; the pump
            // below is then a no-op. With sanoTTS selected
            // this only drops a stale bound system engine
            // (the active sano utterance is untouched).
            checkDefaultSynthChangedLocked("speak")
            // Record 145: if the preferred engine became
            // launchable again while Google was bound as
            // fallback, switch before this utterance when
            // nothing is actively speaking. Waiting items
            // stay queued and pump on the preferred init.
            if (!force &&
                ttsEngine() == SanottsPrefs.ENGINE_SYSTEM &&
                maybeRecoverTtsFallbackLocked(
                    "speak", allowWaiting = true
                )
            ) {
                return
            }
            if (ttsEngine() == SanottsPrefs.ENGINE_SANOTTS || tts != null) {
                // Ready: pump now. Still initializing: onInit
                // pumps, so early replies are not shown-only.
                pumpSpeechQueueLocked()
                return
            }
            ensureSystemTtsLocked()
        }
    }

    // --------------------------------- system TTS rebind (issue #1)
    //
    // The bound TextToSpeech instance used to live until
    // service stop: switching the Android preferred
    // engine (Google TTS <-> chibi-tts) kept speaking
    // with the old engine and its cached voice list, and
    // an engine app updated in place (adb install -r)
    // left a dead Binder that stayed silent until the
    // service was restarted. Two recovery paths now:
    // (1) a ContentObserver on tts_default_synth (plus a
    // lazy re-check on speak / voice-list open in case
    // registration failed) shuts the old engine down and
    // re-initializes, re-acquiring jaVoiceNames and
    // restarting the active utterance on the new
    // engine; (2) speak() returning ERROR or an
    // utterance onError rebinds once and retries that
    // utterance (SpeechQueue.Item.retried caps it at
    // one retry, so a persistently failing engine drops
    // the utterance instead of looping).

    /** Current preferred-engine package, null when unset. */
    private fun readDefaultSynth(): String? = try {
        Settings.Secure.getString(
            appContext.contentResolver, "tts_default_synth"
        )?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        log("memo: TTS default synth read failed: ${e.message}")
        null
    }

    /** Register the synth observer; baseline first. */
    private fun registerTtsSynthObserver() {
        synchronized(ttsLock) {
            // Baseline only: an engine created later binds
            // whatever is preferred at that point, so the
            // value at service start is not a "change".
            defaultSynthTracker.observe(readDefaultSynth())
            if (ttsSynthObserverRegistered) return
            try {
                appContext.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor("tts_default_synth"),
                    false, ttsSynthObserver
                )
                ttsSynthObserverRegistered = true
                log("memo: TTS default synth observer registered")
            } catch (e: Exception) {
                // The lazy checks in speakReply /
                // ttsVoiceOptions still catch a switch.
                log(
                    "memo: TTS default synth observer failed: " +
                        "${e.message}; lazy check only"
                )
            }
        }
    }

    private fun unregisterTtsSynthObserver() {
        synchronized(ttsLock) {
            if (ttsSynthObserverRegistered) {
                try {
                    appContext.contentResolver
                        .unregisterContentObserver(ttsSynthObserver)
                } catch (e: Exception) { /* ignore */ }
                ttsSynthObserverRegistered = false
            }
            defaultSynthTracker.reset()
        }
    }

    /**
     * Rebind when the preferred engine changed since the
     * last observation. Caller holds ttsLock. Duplicate
     * callbacks and unchanged lazy checks are no-ops;
     * a stopped runtime never recreates an engine here
     * (stop() unregisters first, and this re-checks
     * under the same lock stop() shuts TTS down under).
     */
    private fun checkDefaultSynthChangedLocked(source: String) {
        if (!bleGate.started) return
        val current = readDefaultSynth()
        if (!defaultSynthTracker.observe(current)) return
        log(
            "memo: TTS default synth changed to " +
                "${current ?: "(unset)"} ($source); " +
                "rebinding system engine"
        )
        rebindSystemTtsLocked(
            "default synth changed", restartActive = true
        )
    }

    /**
     * Shut the bound system engine down and, when it is
     * the selected engine and there is speech bound for
     * it (or it was bound at all, so the voice list
     * refreshes), initialize a fresh one against the
     * current preferred engine. Caller holds ttsLock.
     *
     * [restartActive] requeues the active utterance at
     * the head (engine switch: it restarts from the
     * beginning on the new engine, retry budget reset).
     * The failure paths pass false because they already
     * requeued the failed item with its retry spent.
     * With sanoTTS selected the active utterance is
     * sano's: it is never requeued or watchdog-cancelled
     * here, the stale system engine is just dropped and
     * no new one is created until system TTS is used.
     * With no engine bound and nothing waiting, creation
     * is deferred to the next speak / voice-list open,
     * which binds the new preferred engine then.
     */
    private fun rebindSystemTtsLocked(
        reason: String, restartActive: Boolean,
        forceCreate: Boolean = false
    ) {
        val old = tts
        val systemSelected =
            ttsEngine() == SanottsPrefs.ENGINE_SYSTEM
        var requeued: SpeechQueue.Item? = null
        if (restartActive && systemSelected) {
            speechQueue.activeId()?.let { activeId ->
                requeued = speechQueue.requeueActive(
                    activeId, resetRetry = true
                )
            }
            if (requeued != null) {
                speechWatchdog?.let {
                    avatarHandler.removeCallbacks(it)
                }
                speechWatchdog = null
            }
        }
        // forceCreate (manual reconnect, record 121):
        // bind a fresh engine even with sanoTTS selected
        // or nothing waiting, so the result is observable
        // and the voice list refreshes.
        val create = forceCreate || (systemSelected &&
            (old != null || requeued != null ||
                speechQueue.waitingCount() > 0))
        // A rebind (synth switch or speak error) retries
        // the preferred engine from scratch (record 110):
        // any init watchdog on the old instance and any
        // fallback state are void.
        cancelTtsInitWatchdogLocked()
        cancelTtsFallbackRecoveryLocked()
        ttsFallbackFor = null
        ttsPreferredStopped = null
        try { old?.shutdown() } catch (e: Exception) { /* ignore */ }
        tts = null
        ttsReady = false
        jaVoiceNames = emptyList()
        jaVoicesKnown = false
        val oldName = systemTtsEngineName
        systemTtsEngineName = null
        log(
            "memo: TTS system engine rebind ($reason, " +
                "old=${oldName ?: "none"}, " +
                "requeuedLen=${requeued?.text?.length ?: 0}, " +
                "waiting=${speechQueue.waitingCount()}, " +
                "create=$create)"
        )
        if (create) ensureSystemTtsLocked()
        updateSpeakingFace()
    }

    /**
     * Utterance error on [engine] (issue #1): a dead
     * Binder after an engine update surfaces here (or
     * as speak() ERROR in the pump). Rebind once and
     * retry the utterance; a second error drops it and
     * advances on the new engine. Errors from a stale
     * (already rebound/shut down) engine and for
     * non-active ids (flushed utterance reporting late)
     * never tear down the current engine.
     */
    private fun onSpeechError(
        engine: TextToSpeech, utteranceId: String?,
        errorCode: Int?
    ) {
        if (utteranceId == null) return
        synchronized(ttsLock) {
            if (tts !== engine) {
                log(
                    "memo: TTS error from stale engine ignored " +
                        "(code=${errorCode ?: "?"})"
                )
                return
            }
            if (speechQueue.activeId() != utteranceId) {
                log(
                    "memo: TTS error for non-active utterance " +
                        "ignored (code=${errorCode ?: "?"})"
                )
                return
            }
            speechWatchdog?.let {
                avatarHandler.removeCallbacks(it)
            }
            speechWatchdog = null
            val requeued = speechQueue.requeueActive(utteranceId)
            if (requeued == null) {
                log(
                    "memo: TTS utterance error after retry " +
                        "(code=${errorCode ?: "?"}); dropping it"
                )
                finishSpeechLocked(utteranceId)
                return
            }
            log(
                "memo: TTS utterance error " +
                    "(code=${errorCode ?: "?"}, " +
                    "len=${requeued.text.length}); " +
                    "rebinding and retrying once"
            )
            rebindSystemTtsLocked(
                "utterance error", restartActive = false
            )
        }
    }

    /**
     * Create the system engine if absent. Caller holds
     * ttsLock. First reply (or voice cycling, 0.17.1) creates
     * it; pump from onInit so the first turn is not silent.
     * Japanese preferred, default kept (and logged) when
     * unavailable. A failed init clears the reference and the
     * queue (stale speech must not surface turns later) so
     * the next reply retries instead of skipping forever
     * (review, low). Holding ttsLock across construction +
     * assignment means an async onInit blocks until tts is
     * installed; a (hypothetical) synchronous onInit on this
     * thread re-enters the lock before createdRef is set, so
     * its status is parked and replayed below.
     */
    private fun ensureSystemTtsLocked(
        engineOverride: String? = null
    ) {
        if (tts != null) return
        var createdRef: TextToSpeech? = null
        var pendingInitStatus: Int? = null
        val listener = TextToSpeech.OnInitListener { status ->
            synchronized(ttsLock) {
                val engine = createdRef
                if (engine == null) {
                    pendingInitStatus = status
                } else {
                    onTtsInitLocked(engine, status, engineOverride)
                }
            }
        }
        val created = if (engineOverride != null) {
            // Explicit fallback engine (record 110): the
            // preferred one did not initialize.
            TextToSpeech(appContext, listener, engineOverride)
        } else {
            TextToSpeech(appContext, listener)
        }
        createdRef = created
        // Pin the utterance attributes to media/speech
        // (0.20.23, record 126): with no attributes the
        // engine picks its own usage, and the
        // 2026-12-23 case had replies on the loudspeaker
        // while BT earphones were connected. Media
        // usage is what A2DP routing keys on.
        try {
            created.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    .build()
            )
        } catch (e: Exception) {
            log("memo: TTS setAudioAttributes failed: ${e.message}")
        }
        tts = created
        ttsReady = false
        // Record 145: name the engine actually requested,
        // not TextToSpeech.getDefaultEngine() (which
        // reports the preferred synth even when an
        // explicit fallback is bound).
        systemTtsEngineName = SystemTtsPrefs.boundEngineName(
            engineOverride,
            if (engineOverride == null) readDefaultSynth()
            else null,
            try { created.defaultEngine } catch (e: Exception) {
                null
            }
        )
        if (pendingInitStatus != null) {
            onTtsInitLocked(created, pendingInitStatus!!, engineOverride)
        } else {
            armTtsInitWatchdogLocked(created, engineOverride)
        }
    }

    /** Caller holds ttsLock. */
    private fun cancelTtsInitWatchdogLocked() {
        ttsInitWatchdog?.let { avatarHandler.removeCallbacks(it) }
        ttsInitWatchdog = null
    }

    /** Caller holds ttsLock. */
    private fun cancelTtsFallbackRecoveryLocked() {
        ttsFallbackRecovery?.let {
            avatarHandler.removeCallbacks(it)
        }
        ttsFallbackRecovery = null
    }

    /**
     * Whether [pkg] is in Android's stopped state
     * (force-stopped / never launched), in which its
     * TTS service cannot initialize until the app is
     * explicitly launched. Null when the package cannot
     * be queried. Caller holds ttsLock.
     */
    private fun isPackageStopped(pkg: String?): Boolean? {
        if (pkg.isNullOrEmpty()) return null
        return try {
            val info = appContext.packageManager
                .getApplicationInfo(pkg, 0)
            (info.flags and ApplicationInfo.FLAG_STOPPED) != 0
        } catch (e: Exception) {
            log(
                "memo: TTS package stopped check failed " +
                    "for $pkg: ${e.message}"
            )
            null
        }
    }

    /**
     * Schedule the next fallback-recovery check while a
     * fallback engine is bound. Caller holds ttsLock.
     */
    private fun scheduleTtsFallbackRecoveryLocked() {
        if (ttsFallbackFor == null ||
            ttsFallbackRecovery != null ||
            !bleGate.started
        ) {
            return
        }
        val r = Runnable {
            synchronized(ttsLock) {
                ttsFallbackRecovery = null
                maybeRecoverTtsFallbackLocked(
                    "periodic", allowWaiting = false
                )
            }
        }
        ttsFallbackRecovery = r
        avatarHandler.postDelayed(
            r, SystemTtsPrefs.FALLBACK_RECOVERY_CHECK_MS
        )
    }

    /**
     * Recover from fallback to the preferred engine
     * (record 145) once it is launchable again.
     * [allowWaiting] lets a speak/refresh that just
     * queued (or is about to read the voice list) switch
     * before its utterance/list, while an active
     * utterance is never interrupted. Returns true when
     * a rebind was started. Caller holds ttsLock.
     */
    private fun maybeRecoverTtsFallbackLocked(
        source: String, allowWaiting: Boolean
    ): Boolean {
        if (tts == null || !ttsReady ||
            ttsFallbackFor == null || !bleGate.started
        ) {
            return false
        }
        val preferred = readDefaultSynth()
        ttsPreferredStopped = isPackageStopped(preferred)
        // Never delay a waiting forced alarm label for
        // an engine switch (record 145).
        val switchIdle = speechQueue.activeId() == null &&
            !speechQueue.waitingForced() &&
            (allowWaiting || speechQueue.waitingCount() == 0)
        return when (SystemTtsPrefs.fallbackRecovery(
            fallbackFor = ttsFallbackFor,
            preferred = preferred,
            preferredStopped = ttsPreferredStopped,
            speechIdle = switchIdle,
            systemSelected =
                ttsEngine() == SanottsPrefs.ENGINE_SYSTEM
        )) {
            SystemTtsPrefs.FallbackRecovery.REBIND -> {
                log(
                    "memo: TTS preferred engine launchable " +
                        "again; recovering from fallback " +
                        "${systemTtsEngineName ?: "?"} to " +
                        "$preferred ($source, " +
                        "waiting=${speechQueue.waitingCount()})"
                )
                rebindSystemTtsLocked(
                    "fallback recovery",
                    restartActive = false,
                    forceCreate = true
                )
                true
            }
            SystemTtsPrefs.FallbackRecovery.WAIT -> {
                scheduleTtsFallbackRecoveryLocked()
                false
            }
            SystemTtsPrefs.FallbackRecovery.NONE -> false
        }
    }

    /**
     * Bound the wait for onInit (record 110). A
     * force-stopped preferred engine (chibi-tts observed
     * stopped=true, no process) never calls back, and
     * speakReply's "still initializing: onInit pumps"
     * path then queues replies forever with no log past
     * "TTS queued". On timeout the instance is shut down
     * and [fallbackFromInitFailureLocked] binds another
     * installed engine, keeping the queue.
     */
    private fun armTtsInitWatchdogLocked(
        created: TextToSpeech, engineOverride: String?
    ) {
        cancelTtsInitWatchdogLocked()
        val r = Runnable {
            synchronized(ttsLock) {
                if (tts !== created || ttsReady) return@Runnable
                ttsInitWatchdog = null
                log(
                    "memo: TTS init timed out after " +
                        "${SystemTtsPrefs.INIT_TIMEOUT_MS}ms " +
                        "(engine=${engineOverride ?: readDefaultSynth() ?: "(unset)"}, " +
                        "waiting=${speechQueue.waitingCount()})"
                )
                try { created.shutdown() } catch (e: Exception) { /* ignore */ }
                tts = null
                ttsReady = false
                fallbackFromInitFailureLocked(engineOverride)
            }
        }
        ttsInitWatchdog = r
        avatarHandler.postDelayed(r, SystemTtsPrefs.INIT_TIMEOUT_MS)
    }

    /**
     * Preferred-engine init failed or timed out: bind
     * another installed engine once, keeping queued
     * speech so replies are late rather than silent.
     * When the fallback itself fails (or none exists),
     * drop the queue like the old init-failure path and
     * clear the fallback mark so the next reply retries
     * the preferred engine. Caller holds ttsLock and has
     * already nulled [tts].
     */
    private fun fallbackFromInitFailureLocked(
        failedOverride: String?
    ) {
        jaVoiceNames = emptyList()
        jaVoicesKnown = false
        systemTtsEngineName = null
        if (failedOverride == null) {
            val preferred = readDefaultSynth()
            if (ttsFallbackFor != (preferred ?: "")) {
                val fallback = SystemTtsPrefs.pickFallbackEngine(
                    installedTtsEngines(), preferred
                )
                if (fallback != null) {
                    ttsFallbackFor = preferred ?: ""
                    ttsPreferredStopped =
                        isPackageStopped(preferred)
                    log(
                        "memo: TTS preferred engine unreachable; " +
                            "falling back to $fallback " +
                            "(preferred=${preferred ?: "(unset)"}, " +
                            "preferredStopped=" +
                            "${ttsPreferredStopped ?: "?"}, " +
                            "waiting=${speechQueue.waitingCount()})"
                    )
                    if (ttsPreferredStopped == true) {
                        updateStatus(
                            "優先TTSが停止中のため代替エンジンで" +
                                "読み上げます。優先エンジンの" +
                                "アプリを一度開いてください"
                        )
                    }
                    ensureSystemTtsLocked(engineOverride = fallback)
                    updateSpeakingFace()
                    return
                }
            }
        }
        val n = speechQueue.clear()
        cancelTtsFallbackRecoveryLocked()
        ttsFallbackFor = null
        ttsPreferredStopped = null
        log(
            "memo: TTS init failed with no fallback; " +
                "dropped $n queued, will retry on next reply"
        )
        completeTtsManualLocked(success = false, fallback = false)
        updateSpeakingFace()
    }

    /** Installed TTS engine packages, for the fallback pick. */
    private fun installedTtsEngines(): List<String> = try {
        appContext.packageManager.queryIntentServices(
            android.content.Intent(
                "android.intent.action.TTS_SERVICE"
            ), 0
        ).mapNotNull { it.serviceInfo?.packageName }
    } catch (e: Exception) {
        log("memo: TTS engine query failed: ${e.message}")
        emptyList()
    }

    /** onInit, caller holds ttsLock. */
    private fun onTtsInitLocked(
        created: TextToSpeech, status: Int,
        engineOverride: String? = null
    ) {
        if (tts !== created) {
            // Stale engine (stopped/replaced while initializing):
            // never install readiness or pump through it.
            log("memo: TTS init for stale engine ignored (status=$status)")
            try { created.shutdown() } catch (e: Exception) { /* ignore */ }
            return
        }
        cancelTtsInitWatchdogLocked()
        if (status != TextToSpeech.SUCCESS) {
            log("memo: TTS init failed (status=$status)")
            try { created.shutdown() } catch (e: Exception) { /* ignore */ }
            tts = null
            ttsReady = false
            fallbackFromInitFailureLocked(engineOverride)
            return
        }
        if (engineOverride == null) {
            // Preferred engine works again; any earlier
            // fallback mark is void.
            cancelTtsFallbackRecoveryLocked()
            ttsFallbackFor = null
            ttsPreferredStopped = null
        }
        val lang = created.setLanguage(Locale.JAPANESE)
        // Listener bound to this instance (issue #1): a
        // shut-down predecessor reporting onDone/onError
        // late must not finish or rebind over the engine
        // that replaced it.
        created.setOnUtteranceProgressListener(
            speechListenerFor(created)
        )
        ttsReady = true
        // Keep the actual bound name set at creation
        // (record 145); created.defaultEngine would
        // report the preferred synth on fallback.
        if (systemTtsEngineName == null) {
            systemTtsEngineName =
                SystemTtsPrefs.boundEngineName(
                    engineOverride, readDefaultSynth(),
                    try { created.defaultEngine }
                    catch (e: Exception) { null }
                )
        }
        // Cache Japanese voices for settings cycling and log
        // the full list once: which voice is actually in use
        // was unanswerable from logs before (0.17.1).
        jaVoiceNames = try {
            created.voices?.let { voices ->
                SystemTtsPrefs.jaVoiceNames(
                    voices.map { it.name to it.locale?.language }
                )
            } ?: emptyList()
        } catch (e: Exception) {
            log("memo: TTS voices query failed: ${e.message}")
            emptyList()
        }
        jaVoicesKnown = true
        val tuning = applySystemTtsTuningLocked(created)
        log(
            "memo: TTS ready (engine=${systemTtsEngineName ?: "?"}" +
                (if (engineOverride != null) ", fallback" else "") +
                ", preferred=${readDefaultSynth() ?: "(unset)"}" +
                ", preferredStopped=" +
                "${ttsPreferredStopped ?: "?"}, " +
                "ja setLanguage=$lang, $tuning, " +
                "jaVoices=${jaVoiceNames.joinToString(",")})"
        )
        if (!isTtsEnabled()) {
            // Reply speech queued before the toggle goes,
            // but forced alarm speech that started this
            // init must still speak (#13-2) — dropping it
            // silenced the first minute of ringing.
            applySpeechDropLocked(
                speechQueue.dropNonForced(),
                "TTS off during init"
            )
        }
        pumpSpeechQueueLocked()
        completeTtsManualLocked(
            success = true, fallback = engineOverride != null
        )
        if (engineOverride != null) {
            scheduleTtsFallbackRecoveryLocked()
        }
    }

    /** Submit the next queued utterance if the engine is idle. Caller holds ttsLock. */
    private fun pumpSpeechQueueLocked() {
        if (ttsEngine() == SanottsPrefs.ENGINE_SANOTTS) {
            val item = speechQueue.next() ?: run {
                updateSpeakingFace(); return
            }
            log(
                "memo: sanoTTS speak submitted (len=${item.text.length}, " +
                    "waiting=${speechQueue.waitingCount()})"
            )
            armSpeechWatchdogLocked(item)
            updateSpeakingFace()
            // Capture the generation token here, under
            // ttsLock, atomically against flush/watchdog/
            // stop (all of which stop the engine under the
            // same lock): a stop() after this point makes
            // the token stale, so the queued task aborts
            // instead of speaking flushed text (record 83
            // #1). The next utterance captures the new
            // generation and is unaffected.
            val engine = sanotts()
            val gen = engine.currentGeneration()
            try {
                sanottsExecutor.execute {
                    val ok = try {
                        // Forced alarm speech on the alarm
                        // stream (#15): media volume 0 must
                        // not silence the label.
                        engine.speak(
                            item.text, gen,
                            alarmUsage = item.forced,
                            preferredDevice =
                                if (item.forced) null
                                else btA2dpOutputDevice()
                        )
                    } catch (e: Throwable) {
                        log("sanotts: speak threw: ${e.message}"); false
                    }
                    if (!ok) {
                        log("sanotts: utterance not spoken (len=${item.text.length})")
                    }
                    finishSpeech(item.id)
                }
            } catch (e: RejectedExecutionException) {
                // Executor is never shut down, so this is
                // defensive: advance the queue rather than
                // stall it behind an utterance that will
                // never run. Caller holds ttsLock.
                log("sanotts: executor rejected utterance: ${e.message}")
                finishSpeechLocked(item.id)
            }
            return
        }
        val engine = tts
        if (engine == null || !ttsReady) return
        // Nothing waiting (record 83 low): skip the
        // tuning Binder IPC that an empty pump used to
        // run on every queue drain. (The utterance
        // listener is bound per engine at init, issue #1.)
        if (speechQueue.waitingCount() == 0) {
            updateSpeakingFace()
            return
        }
        // Re-apply tuning per utterance (0.17.1): settings
        // changes land on the next reply, and the log line
        // below always names the voice actually used.
        val tuning = applySystemTtsTuningLocked(engine)
        while (true) {
            val item = speechQueue.next() ?: break
            // Forced alarm speech on STREAM_ALARM (#15):
            // the default media stream is silent at media
            // volume 0.
            // Explicit stream (0.20.23): alarm for
            // forced label speech, media otherwise, so
            // no engine default can park replies on a
            // non-A2DP stream (record 126).
            val params = android.os.Bundle().apply {
                putInt(
                    TextToSpeech.Engine.KEY_PARAM_STREAM,
                    if (item.forced) {
                        android.media.AudioManager.STREAM_ALARM
                    } else {
                        android.media.AudioManager.STREAM_MUSIC
                    }
                )
            }
            val r = try {
                engine.speak(
                    item.text, TextToSpeech.QUEUE_ADD, params, item.id
                )
            } catch (e: Exception) {
                // A dead Binder usually reports ERROR, but
                // treat a throw the same way (issue #1).
                log("memo: TTS speak threw: ${e.message}")
                TextToSpeech.ERROR
            }
            log(
                "memo: TTS speak submitted (len=${item.text.length}, " +
                    "waiting=${speechQueue.waitingCount()}, result=$r, " +
                    "engine=${systemTtsEngineName ?: "?"}, $tuning, " +
                    "btA2dp=${outputDevices().any {
                        it.type ==
                            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    }}, wired=$headsetPlugged)"
            )
            if (r == TextToSpeech.SUCCESS) {
                armSpeechWatchdogLocked(item)
                break
            }
            // Submission refused (issue #1): the usual
            // cause is a dead Binder after the engine app
            // was updated in place. Rebind once and retry
            // this utterance on the fresh engine (onInit
            // pumps it from the head) instead of dropping
            // it and every following one against the same
            // dead engine. Already retried: drop it and
            // try the next one on the new engine, as
            // before, instead of stalling the queue.
            val requeued = speechQueue.requeueActive(item.id)
            if (requeued != null) {
                log(
                    "memo: TTS speak refused; rebinding and " +
                        "retrying once (len=${item.text.length})"
                )
                rebindSystemTtsLocked(
                    "speak error", restartActive = false
                )
                break
            }
            log(
                "memo: TTS speak refused after retry; " +
                    "dropping utterance (len=${item.text.length})"
            )
            speechQueue.finish(item.id)
        }
        updateSpeakingFace()
    }

    /**
     * Utterance callbacks bound to one engine instance
     * (issue #1): after a rebind the predecessor can
     * still report late, and its onDone must not finish
     * the requeued utterance now active on the new
     * engine (same id), nor its onError rebind again.
     * Identity is re-checked under ttsLock, atomic
     * against the rebind that replaced the engine.
     */
    private fun speechListenerFor(
        engine: TextToSpeech
    ) = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) { /* face via pump */ }
        override fun onDone(utteranceId: String?) {
            if (utteranceId == null) return
            synchronized(ttsLock) {
                if (tts !== engine) {
                    log("memo: TTS done from stale engine ignored")
                    return
                }
                finishSpeechLocked(utteranceId)
            }
        }
        @Deprecated("deprecated in API 21")
        override fun onError(utteranceId: String?) {
            onSpeechError(engine, utteranceId, null)
        }
        override fun onError(utteranceId: String?, errorCode: Int) {
            onSpeechError(engine, utteranceId, errorCode)
        }
    }

    /** Utterance finished/failed: advance the queue. */
    private fun finishSpeech(utteranceId: String?) {
        if (utteranceId == null) return
        synchronized(ttsLock) { finishSpeechLocked(utteranceId) }
    }

    /** Caller holds ttsLock. */
    private fun finishSpeechLocked(utteranceId: String) {
        // Stale completion (flushed utterance reporting late):
        // the queue has moved on, do not pump over the new one.
        if (!speechQueue.finish(utteranceId)) return
        speechWatchdog?.let { avatarHandler.removeCallbacks(it) }
        speechWatchdog = null
        // Record 145: switch back to the preferred
        // engine between utterances once it is
        // launchable again; waiting speech pumps on
        // its init instead of continuing on fallback.
        if (ttsEngine() == SanottsPrefs.ENGINE_SYSTEM &&
            maybeRecoverTtsFallbackLocked(
                "utterance done", allowWaiting = true
            )
        ) {
            return
        }
        pumpSpeechQueueLocked()
    }

    /**
     * If onDone never arrives (engine quirk), do not stall the
     * queue forever: after the estimated duration + buffer,
     * stop the engine and advance. Caller holds ttsLock.
     */
    private fun armSpeechWatchdogLocked(item: SpeechQueue.Item) {
        speechWatchdog?.let { avatarHandler.removeCallbacks(it) }
        // Record 114: the system estimate now budgets a
        // conservative 4 chars/s scaled by the speech-rate
        // setting (SystemTtsPrefs.utteranceWatchdogMs);
        // the old ~7 chars/s + 10 s / 90 s cap stopped
        // chibi-tts mid-sentence on long replies.
        // sanoTTS: first use extracts ~14MB of assets and RTF
        // is what the spike measures, so allow much longer.
        val engineKind = ttsEngine()
        val rate = ttsRate()
        val ms = if (engineKind == SanottsPrefs.ENGINE_SANOTTS) {
            (item.text.length * 1000L / 7 + 60_000L)
                .coerceIn(60_000L, 300_000L)
        } else {
            SystemTtsPrefs.utteranceWatchdogMs(
                item.text.length, rate
            )
        }
        val armedAtMs = SystemClock.elapsedRealtime()
        val r = Runnable {
            synchronized(ttsLock) {
                if (speechQueue.activeId() == item.id) {
                    // Lengths/timings/engine only, no text
                    // (record 114 diagnostics).
                    log(
                        "memo: TTS utterance watchdog fired; " +
                            "advancing queue len=${item.text.length} " +
                            "budgetMs=$ms " +
                            "elapsedMs=" +
                            "${SystemClock.elapsedRealtime() - armedAtMs} " +
                            "engine=$engineKind " +
                            "systemEngine=${systemTtsEngineName ?: "?"} " +
                            "rate=${SystemTtsPrefs.labelFor(rate)}"
                    )
                    try { tts?.stop() } catch (e: Exception) { /* ignore */ }
                    sanottsEngine?.stop()
                    finishSpeechLocked(item.id)
                }
            }
        }
        speechWatchdog = r
        avatarHandler.postDelayed(r, ms)
    }

    /**
     * TTS off: drop reply speech, keep forced alarm
     * speech and pump it (#13-2).
     */
    private fun dropNonForcedSpeech(reason: String) {
        synchronized(ttsLock) {
            applySpeechDropLocked(
                speechQueue.dropNonForced(), reason
            )
            pumpSpeechQueueLocked()
        }
    }

    /**
     * Alarm stopped/snoozed: drop forced alarm speech
     * (active utterance included), keep queued replies
     * and pump the next one (#13-2).
     */
    private fun dropForcedSpeech(reason: String) {
        synchronized(ttsLock) {
            applySpeechDropLocked(
                speechQueue.dropForced(), reason
            )
            pumpSpeechQueueLocked()
        }
    }

    /**
     * Apply a selective queue drop: if the active
     * utterance was dropped, stop the engine so it does
     * not keep talking (its late onDone is stale and
     * ignored by finishSpeech). Caller holds ttsLock;
     * caller pumps afterwards.
     */
    private fun applySpeechDropLocked(
        drop: SpeechQueue.Drop, reason: String
    ) {
        if (drop.dropped == 0) return
        if (drop.activeDropped) {
            speechWatchdog?.let {
                avatarHandler.removeCallbacks(it)
            }
            speechWatchdog = null
            try { tts?.stop() } catch (e: Exception) { /* ignore */ }
            sanottsEngine?.stop()
        }
        log(
            "memo: TTS speech dropped ($reason, " +
                "dropped=${drop.dropped})"
        )
        updateSpeakingFace()
    }

    /** User interrupt: drop active + queued speech at once. */
    private fun flushSpeechQueue(reason: String) {
        synchronized(ttsLock) { flushSpeechQueueLocked(reason) }
    }

    /** Caller holds ttsLock. */
    private fun flushSpeechQueueLocked(reason: String) {
        val dropped = speechQueue.clear()
        speechWatchdog?.let { avatarHandler.removeCallbacks(it) }
        speechWatchdog = null
        if (dropped > 0) {
            try { tts?.stop() } catch (e: Exception) { /* ignore */ }
            sanottsEngine?.stop()
            log("memo: TTS queue flushed ($reason, dropped=$dropped)")
        }
        updateSpeakingFace()
    }

    /**
     * Forget/unpair ends the Wi-Fi session too (W4; unpair was
     * missing it — review #5): credentials are gone, and the
     * network callback will not restart it (isSetUp() is false).
     * Shared by BLE forget and pairing-v5 unpair so the two paths
     * cannot drift again.
     */
    private fun stopWifiSessionAfterForget() {
        // stop() publishes Disconnected(STOPPED); the
        // refresh covers the deduped-publish case.
        wifiSession.stop()
        refreshWifiDisplay()
        refreshPttState()
    }

    private fun newMgConnection(conn: ConnState): MgConnection = MgConnection(
        nodeId = nodeId,
        mtu = { conn.mtu },
        send = { bytes -> sendMgControl(conn, bytes) },
        proofKey = { frozenProofKey() },
        creds = { storedMgCreds() },
        storeCreds = { c -> storeMgCreds(c) },
        clearCreds = {
            clearStoredCredentials()
            stopWifiSessionAfterForget()
            refreshAdvertising()
            updateStatus("credentials cleared (forget)")
        },
        settingGet = { id -> mgSettingGet(id) },
        settingSet = { id, v -> mgSettingSet(id, v) },
        sendData = { bytes -> sendMgData(conn, bytes) },
        onCaptureStart = { startCapture(conn) },
        onCaptureStop = { stopCapture(flush = true) },
        log = { msg -> log(msg) },
        registerMessage = { mgRegisterMessage() },
        invokeHandler = { name, params -> mgInvoke(name, params) },
        // Link-mode timers land back on the worker, the thread that
        // drives every MgConnection entry point; advScheduler only
        // keeps the clock (its own work must never block on a send).
        // A timer that outlives its connection is dropped, so a
        // mode notification never blocks the worker on a dead link.
        scheduleDelayed = { delayMs, action ->
            scheduleAdv(delayMs, TimeUnit.MILLISECONDS) {
                executeWorker {
                    if (synchronized(conns) { conns.values.contains(conn) }) action()
                }
            }
        }
    )

    /**
     * Fires one notification without waiting for its callback:
     * sets the characteristic value and calls
     * notifyCharacteristicChanged atomically under [notifyFireLock]
     * (the stack reads the value at notify time, and the audio
     * thread and the worker share the Data characteristic), and
     * accounts it in the connection's outstanding counter, which
     * onNotificationSent decrements. Returns whether the stack
     * accepted it into its queue; false means the queue is full
     * (or there is no server) and no callback will come.
     *
     * With [respectControlWaiting] (the audio sender, 0.5.5) the
     * fire is refused — false, nothing counted — if a notifyOne
     * caller has raised [controlWaiting]. The check is inside
     * [notifyFireLock] and notifyOne raises the flag under the
     * same lock, so the two are atomic against each other: either
     * the audio batch is counted outstanding before notifyOne's
     * drain check (and notifyOne waits for its ack), or the flag
     * is up first and the batch does not fire. No audio ack can
     * then release notifyOne's latch.
     */
    private fun fireNotify(
        conn: ConnState, ch: BluetoothGattCharacteristic, packet: ByteArray,
        respectControlWaiting: Boolean = false
    ): Boolean {
        if (!bleGate.serverOpen) return false
        val server = gattServer ?: return false
        synchronized(notifyFireLock) {
            if (respectControlWaiting && controlWaiting) return false
            ch.value = packet
            conn.notifyOutstanding.incrementAndGet()
            // Teardown may close the server between the snapshot
            // and here (0.16.3): a stack exception is just a
            // refused fire, never a crashed sender/worker thread.
            val ok = try {
                server.notifyCharacteristicChanged(conn.device, ch, false)
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                conn.notifyOutstanding.decrementAndGet()
                notifySignal.signal()
            }
            return ok
        }
    }

    /** Notifications awaiting onNotificationSent, across all live connections. */
    private fun totalOutstanding(): Int =
        synchronized(conns) { conns.values.sumOf { it.notifyOutstanding.get() } }

    /**
     * One notification on [ch], paced by onNotificationSent so a fast
     * burst cannot silently overrun the stack's notification queue.
     * Returns (stack accepted the notify, callback status): the status
     * is -1 when the callback never arrived within the wait.
     *
     * The audio sender fires Data batches from its own thread, and
     * onNotificationSent carries no characteristic, so an audio
     * callback could release this latch early (the 0.4.2
     * mirrorToNus lesson). To keep the release unambiguous, this
     * first raises [controlWaiting] (pausing the audio sender;
     * raised under [notifyFireLock] so an audio fire checking the
     * flag inside fireNotify is atomic against it) and waits for
     * every outstanding notification to drain before sending; the
     * only callback that can then arrive during the latch wait is
     * this send's own (the latch also checks the device address).
     * If the drain does not finish within 3 s — a lost callback, a
     * wedged stack — it logs and proceeds anyway rather than
     * deadlocking the worker; pacing degrades for that send.
     */
    private fun notifyOne(
        conn: ConnState, ch: BluetoothGattCharacteristic, packet: ByteArray
    ): Pair<Boolean, Int> = synchronized(notifyLock) {
        if (gattServer == null) return false to -1
        synchronized(notifyFireLock) { controlWaiting = true }
        notifySignal.signal()
        try {
            val drainDeadline = System.nanoTime() + 3_000_000_000L
            while (totalOutstanding() > 0) {
                if (System.nanoTime() >= drainDeadline) {
                    log(
                        "notifyOne: ${totalOutstanding()} notification(s) still " +
                            "outstanding after 3 s; sending anyway"
                    )
                    break
                }
                val remainMs =
                    (drainDeadline - System.nanoTime()) / 1_000_000L
                if (!notifySignal.awaitChange(remainMs) {
                        totalOutstanding() > 0
                    }
                ) break
            }
            val latch = java.util.concurrent.CountDownLatch(1)
            notifyLatch = latch
            notifyLatchAddress = conn.address
            lastNotifyStatus = -1
            if (!fireNotify(conn, ch, packet)) {
                notifyLatch = null
                notifyLatchAddress = null
                return false to -1
            }
            val arrived = try {
                latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                false
            }
            notifyLatch = null
            notifyLatchAddress = null
            if (!arrived) {
                // The callback is lost (or very late): heal the
                // outstanding counter so later sends do not each
                // pay the 3 s drain wait. If it does arrive late,
                // the floor-at-zero decrement absorbs it (at worst
                // it eats a later notification's count once).
                conn.notifyOutstanding.updateAndGet { maxOf(0, it - 1) }
                notifySignal.signal()
            }
            true to if (arrived) lastNotifyStatus else -1
        } finally {
            synchronized(notifyFireLock) { controlWaiting = false }
            notifySignal.signal()
        }
    }

    /** One whole Control notification, paced by onNotificationSent like the setup TX. */
    private fun sendMgControl(conn: ConnState, bytes: ByteArray) {
        val ch = controlChar ?: return
        if (!conn.controlSubscribed) { log("mg TX skipped: Control not subscribed"); return }
        if (bytes.size > minOf(conn.mtu - 3, 512)) {
            log("mg TX skipped: ${bytes.size} bytes over the link maximum")
            return
        }
        val (ok, _) = notifyOne(conn, ch, bytes)
        if (!ok) log("mg TX notify failed (${bytes.size} bytes)")
    }

    /**
     * One whole Data notification (turn audio: whole codec frames
     * back to back). The caller (the audio sender) paces itself
     * strictly on onNotificationSent since 0.5.5: it fires one
     * batch, waits for the connection's outstanding count to
     * return to zero, and only then fires the next. Every looser
     * scheme lost audio to this stack's internal queue, which
     * silently drops notifications the API accepted when it
     * overflows (0.5.2 fire-and-queue: 262 frames fired, 104
     * delivered; 0.5.3 window of 6: 598 fired, 300 delivered).
     * False means the stack queue is full — or a control send
     * raised [controlWaiting] in the race window and the fire was
     * refused atomically — and the caller waits briefly and
     * retries the same batch. Failures are counted by the caller,
     * not logged per frame (100 frames/s would flood the log).
     */
    private fun sendMgData(conn: ConnState, bytes: ByteArray): Boolean {
        val ch = dataChar ?: return false
        if (!conn.dataSubscribed) return false
        if (bytes.size > minOf(conn.mtu - 3, 512)) return false
        return fireNotify(conn, ch, bytes, respectControlWaiting = true)
    }

    // ------------------------------------------------- PTT voice capture (0.5.0)
    //
    // One turn's pipeline: a capture thread reads 160-sample (10 ms)
    // PCM chunks from AudioRecord, encodes each with a fresh Lc3Encoder
    // (LC3_FRAME_BYTES frames), and offers them to a bounded queue; a
    // sender
    // thread drains the queue through MgConnection.sendAudioData ->
    // sendMgData under strict ack pacing (0.5.5: one Data
    // notification in flight, wait for onNotificationSent before
    // firing the next; Control keeps its latch pacing, protected
    // by controlWaiting). The queue drops the OLDEST frame when
    // full (4 s of audio): latency stays bounded and the turn's
    // tail is never stuck behind a backlog. On PTT up,
    // stopCapture(flush = true) stops the recorder, then lets the
    // sender drain what is queued (patient wait, 30 s cap) before
    // MgConnection sends [gesture, button_up] / [stop_mic], so
    // audio never lands after button_up. A partial final frame
    // (< 10 ms) is discarded.
    // No pre-roll (optional per spec).
    //
    // 0.5.1 batching: on device (2026-12-12) one frame per
    // notification reached only ~14 notifications/s through the
    // onNotificationSent pacing — far under the 100 frames/s LC3
    // produces — so most of a 4.5 s utterance dropped from the
    // queue. The sender now packs whole frames back to back into
    // one Data notification (legal per mgcommands.h; up to 12 at
    // MTU 517), which multiplies the frame rate by the batch size
    // at the same notification rate.
    //
    // 0.5.2 fire-and-queue: batching alone was not enough. A short
    // utterance transcribed, but longer speech lost its tail: the
    // phone's Driver log showed audio arriving in bursts ~1.1 s
    // apart ("Audio gap ... resetting decoder"), and the Atom log
    // showed ~6.8 notifications/s — the onNotificationSent callback
    // rate on this stack — capping throughput at ~78 frames/s even
    // with 12-frame batches. The sender now fires batches without
    // waiting for the callback, pacing only on the stack queue's
    // full signal (notify returning false -> brief wait -> retry
    // the same batch). Control/Link sends keep their latch pacing,
    // protected from audio callbacks by the drain wait in
    // notifyOne; the audio sender pauses while a control send is
    // draining/sending (controlWaiting).
    //
    // 0.5.3 full batches + outstanding window + patient flush:
    // fire-and-queue overshot. The sender fired eagerly with small
    // batches (262 frames in 66 notifications, maxBatch=4,
    // retries=0 — the stack never said "full"), but the phone
    // received only 26 packets (104 frames): the stack silently
    // drops notifications when its internal queue overflows, and
    // notifyCharacteristicChanged returning true does not
    // guarantee delivery. The 2 s flush deadline then expired with
    // 41 notifications still outstanding, and button_up/stop_mic
    // queued behind them, reaching the phone ~8 s late. So now:
    // batches are filled before firing (up to ~110 ms wait), the
    // sender holds off while AUDIO_OUTSTANDING_WINDOW
    // notifications await their callback (pacing to the true air
    // rate without overflowing the stack), and the PTT-up flush
    // waits patiently (15 s cap, progress logged) for queue-empty
    // AND outstanding==0 before button_up.
    //
    // 0.5.5 strict ack pacing: window 6 was still too deep. On
    // device the sender fired 598 frames in 50 full batches and
    // the phone received 300; onNotificationSent stalled for
    // seconds at a time, each 3 s stall-reset fired six more
    // batches into the wedged stack queue, and roughly half the
    // audio vanished silently. link_mode (0.5.4) changed nothing
    // on air: the client acknowledged active and wrote it back,
    // but the burst cadence (~1 packet / 1.12 s at the phone) was
    // identical — connection-parameter requests are the device's
    // L2CAP job, which Android's public API cannot send, and the
    // client does not do it for us. The one scheme that delivered
    // ~90% was 0.5.1's latch pacing (one notification in flight);
    // its only problem was throughput with small batches. So the
    // sender now combines full 12-frame batches with strict
    // one-at-a-time ack pacing and NO stall-reset firing: a batch
    // whose ack does not arrive within AUDIO_ACK_TIMEOUT_MS is
    // counted lost, the counter is healed, and only then does the
    // next batch fire. Delivered rate is the ack rate times 12
    // (~78 frames/s at the measured ~6.5 acks/s); the 400-frame
    // queue plus the 30 s patient flush make utterances up to
    // ~18 s arrive complete, late rather than truncated. The
    // phone tolerates the gaps and keeps recording until
    // stop_mic, which still goes out only after the drain.
    //
    // 0.6.1-m4 LC3 16 kb/s + 1-PDU batches (Gemini proposal 1):
    // strict pacing delivered everything, but 32 kb/s (4,000 B/s)
    // exceeds the measured ~73 ms/LL-PDU link ceiling
    // (~3,280 B/s), so the backlog — and the PTT-up flush — grew
    // with utterance length. Frames are now 20 B (16 kb/s,
    // 2,000 B/s) and batches cap at 244 B (12 frames = 240 B, one
    // DLE PDU), for ~164 frames/s delivered against 100 captured:
    // realtime with headroom, flush should complete in <200 ms.
    // Pacing, queue, and flush cap are unchanged.

    private inner class CaptureSession(val conn: ConnState) {
        val queue = LinkedBlockingQueue<ByteArray>(CAPTURE_QUEUE_FRAMES)
        @Volatile var stopRequested = false
        @Volatile var drainAndExit = false
        @Volatile var abandoned = false
        /**
         * W4: why the turn was aborted (BLE disconnect / adapter
         * off), or null. Set from binder/receiver threads via
         * abortCapture, never through the worker queue — the
         * worker may be blocked in stopCapture's patient flush,
         * which is exactly the wait the abort must cut short
         * (the failed=412 / 30 s flush incident).
         */
        @Volatile var abortReason: String? = null
        /**
         * stopCapture claims the session instead of clearing the
         * runtime's reference up front, so abortCapture can still
         * find (and abort) a session whose flush is in progress.
         */
        @Volatile var stopClaimed = false
        /** Wall-clock deadline for the PTT-up flush; 0 = not draining. */
        @Volatile var drainDeadlineMs = 0L
        val sent = AtomicInteger(0)
        val dropped = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val notifications = AtomicInteger(0)
        val maxBatch = AtomicInteger(0)
        /** Batches re-fired after the stack queue reported full. */
        val retries = AtomicInteger(0)
        /** Batches whose ack never arrived within the bound (0.5.5). */
        val ackTimeouts = AtomicInteger(0)
        /** Frames in ack-timed-out batches: fired, presumed dropped. */
        val lost = AtomicInteger(0)
        /** Slowest fire-to-ack wait of the turn, ms (0.5.5). */
        val maxAckMs = AtomicInteger(0)
        var recorder: AudioRecord? = null
        val startedMs = System.currentTimeMillis()
        val levels = LevelStats()
        // Final mic route / capture rate (0.20.26,
        // record 129): SCO 8 kHz upsampled x2 into
        // the 16 kHz LC3 frames.
        var route = AudioPolicy.MicRoute.BUILTIN
        var rateHz = CAPTURE_RATE_HZ
        var captureThread: Thread? = null
        var senderThread: Thread? = null
    }

    private val captureLock = Any()
    @Volatile private var capture: CaptureSession? = null

    /**
     * W4: abort the running capture promptly because its BLE
     * connection died (disconnect callback, adapter off) —
     * mid-capture or mid-flush. Before this, a dead connection
     * left the sender retrying fires that could never land: the
     * queue filled to 400 frames and the PTT-up flush burned its
     * whole 30 s cap before giving up (failed=412). The existing
     * disconnect handler queued stopCapture on the worker, but
     * the worker is the thread blocked in that flush, and the
     * session reference was already cleared, so nothing could
     * preempt it.
     *
     * This runs synchronously on the caller's thread (binder /
     * receiver): flag the session abandoned (sender and flush
     * waits all check it in their poll slices), discard the
     * queued frames, and stop the recorder so the capture thread
     * unblocks. Cleanup (thread joins, release, turn summary)
     * stays with stopCapture — either the flush already running
     * on the worker, which now returns at once, or a queued
     * stopCapture(flush = false). [conn] null aborts whatever is
     * running (adapter off kills every connection).
     */
    private fun abortCapture(conn: ConnState?, reason: String) {
        val session = capture ?: return
        if (conn != null &&
            !W4Policy.captureAbortNeeded(session.conn.address, conn.address)
        ) {
            return
        }
        synchronized(session) {
            if (session.abortReason != null) return
            session.abortReason = reason
        }
        session.abandoned = true
        session.stopRequested = true
        notifySignal.signal()
        val discarded = session.queue.size
        session.queue.clear()
        try { session.recorder?.stop() } catch (e: Exception) { /* ignore */ }
        log(
            "mg: capture aborted ($reason); discarding $discarded queued " +
                "frames, sent=${session.sent.get()} " +
                "failed=${session.failed.get()}"
        )
    }

    /**
     * Starts LC3 capture for [conn]'s PTT turn. Called from
     * MgConnection.pttDown (worker thread) after the label is sent.
     * Any failure (no permission, AudioRecord init/start failure)
     * degrades the turn to signalling only, with the reason logged.
     */
    private fun startCapture(conn: ConnState) {
        val session = synchronized(captureLock) {
            if (capture != null) {
                log("mg: capture already running; ignoring start")
                return
            }
            CaptureSession(conn).also { capture = it }
        }
        flushSpeechQueue("recording start")
        fun fail(reason: String) {
            stopBtSco("mg")
            log("mg: capture not started: $reason (signalling only)")
            synchronized(captureLock) { if (capture === session) capture = null }
            try { session.recorder?.release() } catch (e: Exception) { /* ignore */ }
            session.recorder = null
        }
        if (!hasMicPermission()) {
            refreshMicState()
            fail("RECORD_AUDIO permission not granted")
            return
        }
        val micRoute = resolveMicRoute("mg")
        session.route = micRoute
        session.rateHz = AudioPolicy.captureRateHz(micRoute)
        val minBuf = AudioRecord.getMinBufferSize(
            session.rateHz, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf, CAPTURE_FRAME_SAMPLES * 2 * 8)
        val recorder = try {
            AudioRecord(
                captureSource(micRoute), session.rateHz,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                bufBytes
            )
        } catch (e: Exception) {
            fail("AudioRecord constructor threw: ${e.message}")
            return
        }
        session.recorder = recorder
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            fail("AudioRecord not initialized (state=${recorder.state})")
            return
        }
        preferMic(recorder, "mg", micRoute)
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            fail("startRecording threw: ${e.message}")
            return
        }
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            fail("not recording after startRecording (state=${recorder.recordingState})")
            return
        }
        session.senderThread = Thread({ captureSenderLoop(session) }, "ptt-audio-send")
            .apply { isDaemon = true; start() }
        session.captureThread = Thread({ captureLoop(session) }, "ptt-audio-capture")
            .apply { isDaemon = true; start() }
        logAudioRoute(recorder, "mg", micRoute)
        notifyRecording(true, 0f, session.startedMs)
        log("mg: capture started (LC3 ${CAPTURE_RATE_HZ} Hz mono, " +
            "capture ${session.rateHz} Hz route=$micRoute, " +
            "${CAPTURE_FRAME_BYTES} B / 10 ms frames, buffer $bufBytes B)")
    }

    /** Capture thread: PCM -> LC3 -> bounded queue (drop-oldest). */
    private fun captureLoop(session: CaptureSession) {
        val recorder = session.recorder ?: return
        val encoder = Lc3Encoder()
        val pcm = ShortArray(CAPTURE_FRAME_SAMPLES)
        // SCO 8 kHz: read half-frames and upsample x2
        // into each 16 kHz LC3 frame (0.20.26,
        // record 129). Native routes read directly.
        val raw = ShortArray(CAPTURE_FRAME_SAMPLES / 2)
        val upsampler = Upsampler2x()
        var filled = 0
        while (!session.stopRequested) {
            val n = try {
                if (session.rateHz == CAPTURE_RATE_HZ) {
                    recorder.read(pcm, filled, CAPTURE_FRAME_SAMPLES - filled)
                } else {
                    val rn = recorder.read(
                        raw, filled / 2,
                        CAPTURE_FRAME_SAMPLES / 2 - filled / 2
                    )
                    if (rn > 0) {
                        val tmp = ShortArray(rn * 2)
                        upsampler.process(raw, rn, tmp)
                        System.arraycopy(tmp, 0, pcm, filled, rn * 2)
                        rn * 2
                    } else rn
                }
            } catch (e: Exception) {
                if (!session.stopRequested) log("mg: capture read threw: ${e.message}")
                break
            }
            if (n <= 0) {
                if (!session.stopRequested) {
                    log("mg: capture read error $n; stopping capture")
                }
                break
            }
            filled += n
            if (filled == CAPTURE_FRAME_SAMPLES) {
                val chunkPeak = session.levels.add(pcm, CAPTURE_FRAME_SAMPLES)
                if (session.levels.chunks % 10 == 0) {
                    notifyRecording(
                        true, LevelStats.meterFraction(chunkPeak),
                        session.startedMs
                    )
                }
                val frame = ByteArray(CAPTURE_FRAME_BYTES)
                encoder.encode(pcm, 0, frame, 0, CAPTURE_FRAME_BYTES)
                if (!session.queue.offer(frame)) {
                    session.queue.poll() // drop oldest, keep latency bounded
                    session.dropped.incrementAndGet()
                    session.queue.offer(frame)
                }
                filled = 0
            }
        }
    }

    /**
     * Sender thread: queue -> full batched Data notifications
     * under strict ack pacing (0.5.5; see the capture comment
     * block for the 0.5.0-0.5.4 history). Each notification
     * carries whole LC3 frames back to back, up to what the
     * connection's MTU holds. While capturing, the sender
     * accumulates until the batch is full or
     * [CAPTURE_BATCH_FILL_MS] has passed since its first frame —
     * eager small batches waste the scarce notification rate. A
     * backlog fills the batch instantly. While draining for PTT
     * up, full batches fire at once and the final partial batch
     * flushes at queue-empty (no fill wait).
     *
     * One notification is in flight at a time, ever: after firing
     * a batch the sender waits for the connection's outstanding
     * count to return to zero (the batch's onNotificationSent)
     * before collecting the next batch. The stack silently drops
     * accepted notifications when its internal queue overflows,
     * and every scheme that let more than one batch queue up —
     * fire-and-queue (0.5.2), a window of six (0.5.3) — lost
     * roughly half the audio that way. If an ack does not arrive
     * within [AUDIO_ACK_TIMEOUT_MS] the batch is counted lost,
     * the counter is healed, and only then does sending continue;
     * there is no stall-reset firing. Before firing, the sender
     * also waits for a quiet link — no [controlWaiting] control
     * send draining/sending, nothing else outstanding (a raw
     * status, say) — so the batch's ack is unambiguous and no
     * audio ack can release a control send's latch; the fire
     * itself re-checks [controlWaiting] atomically inside
     * fireNotify. A fire returning false (stack queue full)
     * retries the same batch after a brief pause, bounded by the
     * flush deadline while draining; permanent failures (Data
     * unsubscribed — the peer went away) do not retry.
     */
    private fun captureSenderLoop(session: CaptureSession) {
        val batch = ArrayList<ByteArray>()
        while (!session.abandoned) {
            val first = try {
                session.queue.poll(50, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }
            if (first == null) {
                if (session.drainAndExit && session.queue.isEmpty()) break
                continue
            }
            batch.clear()
            batch.add(first)
            val maxFrames = audioFramesPerNotification(
                session.conn.mtu, CAPTURE_FRAME_BYTES, AUDIO_MAX_NOTIFY_BYTES
            )
            val fillDeadline = System.nanoTime() +
                CAPTURE_BATCH_FILL_MS * 1_000_000L
            while (batch.size < maxFrames) {
                val queued = session.queue.poll()
                if (queued != null) {
                    batch.add(queued)
                    continue
                }
                if (session.drainAndExit || session.abandoned) break
                val remainMs =
                    (fillDeadline - System.nanoTime()) / 1_000_000L
                if (remainMs <= 0) break
                // Poll in short slices so drain/abandon is noticed
                // promptly instead of after the whole fill wait.
                val next = try {
                    session.queue.poll(
                        minOf(remainMs, 10L), TimeUnit.MILLISECONDS
                    )
                } catch (e: InterruptedException) {
                    null
                }
                if (next != null) batch.add(next)
            }
            val payload = ByteArray(batch.size * CAPTURE_FRAME_BYTES)
            for ((i, frame) in batch.withIndex()) {
                System.arraycopy(
                    frame, 0, payload, i * CAPTURE_FRAME_BYTES,
                    CAPTURE_FRAME_BYTES
                )
            }
            // Ack-paced fire with retry. Permanent failures (Data
            // unsubscribed — the peer went away) do not retry; a
            // busy link or a full stack queue waits, until the
            // flush deadline while draining. While capturing there
            // is no deadline: the bounded capture queue's
            // drop-oldest is the backpressure, and order is
            // preserved.
            var delivered = false
            var fireStartMs = 0L
            // Pre-fire quiet-link wait state: when the wait began
            // (reset whenever an ack lands, i.e. the link is alive)
            // and the outstanding value last seen.
            var waitStartMs = System.currentTimeMillis()
            var lastOutstanding = session.conn.notifyOutstanding.get()
            while (!session.abandoned) {
                if (session.drainAndExit &&
                    System.currentTimeMillis() >= session.drainDeadlineMs
                ) break
                if (!session.conn.dataSubscribed) break
                // Permanent sendMgData refusals do not retry either.
                if (dataChar == null ||
                    payload.size > minOf(session.conn.mtu - 3, 512)
                ) break
                val outstanding = session.conn.notifyOutstanding.get()
                if (outstanding < lastOutstanding) {
                    waitStartMs = System.currentTimeMillis()
                }
                lastOutstanding = outstanding
                if (controlWaiting || outstanding > 0) {
                    // A Control/Link send is draining/sending, or a
                    // non-audio notification is still outstanding:
                    // wait for a quiet link so this batch is the
                    // only notification in flight. notifyOne
                    // self-heals its own count on latch timeout, so
                    // this clears in seconds; the generous bound
                    // only guards a lost callback, and healing the
                    // counter here cannot lose audio — nothing of
                    // ours is in flight yet.
                    if (System.currentTimeMillis() - waitStartMs >=
                        AUDIO_ACK_TIMEOUT_MS
                    ) {
                        log(
                            "mg: audio pre-fire wait stuck: " +
                                "outstanding=$outstanding " +
                                "controlWaiting=$controlWaiting for " +
                                "${AUDIO_ACK_TIMEOUT_MS} ms; " +
                                "resetting counter"
                        )
                        session.conn.notifyOutstanding.set(0)
                        notifySignal.signal()
                        lastOutstanding = 0
                        waitStartMs = System.currentTimeMillis()
                        continue
                    }
                    // Wait/notify (0.16.3): wake on ack /
                    // controlWaiting drop / abort / teardown;
                    // the timeout still bounds the stuck-link
                    // heal above and the flush drain deadline.
                    var waitMs = AUDIO_ACK_TIMEOUT_MS -
                        (System.currentTimeMillis() - waitStartMs)
                    if (session.drainAndExit) {
                        waitMs = minOf(
                            waitMs,
                            session.drainDeadlineMs -
                                System.currentTimeMillis()
                        )
                    }
                    if (!notifySignal.awaitChange(waitMs) {
                            !session.abandoned &&
                                session.conn.dataSubscribed &&
                                dataChar != null &&
                                (controlWaiting ||
                                    session.conn.notifyOutstanding.get() > 0)
                        }
                    ) break
                    continue
                }
                if (session.conn.mg.sendAudioData(payload)) {
                    delivered = true
                    fireStartMs = System.currentTimeMillis()
                    break
                }
                // False: the stack queue is full, or a control send
                // raised controlWaiting in the race window and
                // fireNotify refused atomically. Only the former
                // is a retry; the latter just pauses at the top of
                // the loop.
                if (!controlWaiting) session.retries.incrementAndGet()
                try {
                    Thread.sleep(AUDIO_RETRY_SLEEP_MS)
                } catch (e: InterruptedException) {
                    break
                }
            }
            if (delivered) {
                session.sent.addAndGet(batch.size)
                session.notifications.incrementAndGet()
                session.maxBatch.accumulateAndGet(batch.size) { a, b ->
                    maxOf(a, b)
                }
                // Strict ack pacing: wait for this batch's
                // onNotificationSent (outstanding back to zero)
                // before collecting the next batch. Frames keep
                // accumulating in the queue meanwhile, so the next
                // batch is full from the backlog. The flush join
                // in stopCapture is bounded by its own deadline
                // and abandons the session on timeout, which also
                // ends this wait.
                var acked = false
                while (!session.abandoned) {
                    if (session.conn.notifyOutstanding.get() == 0) {
                        acked = true
                        break
                    }
                    if (System.currentTimeMillis() - fireStartMs >=
                        AUDIO_ACK_TIMEOUT_MS
                    ) break
                    val remainMs = AUDIO_ACK_TIMEOUT_MS -
                        (System.currentTimeMillis() - fireStartMs)
                    if (!notifySignal.awaitChange(remainMs) {
                            !session.abandoned &&
                                session.conn.notifyOutstanding.get() > 0
                        }
                    ) break
                }
                val ackMs = (System.currentTimeMillis() - fireStartMs)
                    .toInt()
                session.maxAckMs.accumulateAndGet(ackMs) { a, b ->
                    maxOf(a, b)
                }
                if (!acked && !session.abandoned) {
                    // No ack within the bound: the stack most
                    // likely dropped the batch (or its callback).
                    // Count it lost, heal the counter (a late
                    // callback is absorbed by the floor at zero),
                    // and only then carry on. Firing more into a
                    // wedged queue is what lost half the audio in
                    // 0.5.2-0.5.4.
                    session.ackTimeouts.incrementAndGet()
                    session.lost.addAndGet(batch.size)
                    log(
                        "mg: audio ack timeout: batch of " +
                            "${batch.size} frames unacked for " +
                            "$ackMs ms; counting as lost, " +
                            "resetting counter"
                    )
                    session.conn.notifyOutstanding.set(0)
                    notifySignal.signal()
                }
            } else {
                session.failed.addAndGet(batch.size)
            }
        }
    }

    /**
     * Stops capture. With [flush], queued frames are sent before
     * returning: the flush is complete when the capture queue is
     * empty AND no fired notification is still outstanding on the
     * connection, bounded by a generous [CAPTURE_FLUSH_CAP_MS]
     * budget shared between the two waits (patient flush since
     * 0.5.3, 30 s cap since 0.5.5; the old 2 s cap expired with
     * 41 notifications outstanding and button_up reached the
     * phone ~8 s late behind them). With strict ack pacing the
     * sender exits only after its last batch is acked, so the
     * outstanding wait is normally already satisfied; it remains
     * as a second line of defence. Progress is logged every 2 s
     * once the flush passes 2 s. Without [flush], the backlog is
     * dropped. Idempotent and safe to call when nothing is
     * running. Logs the turn's frame counts and flush duration.
     */
    private fun stopCapture(flush: Boolean) {
        val session = capture ?: return
        stopCaptureSession(session, flush)
    }

    /**
     * Stop one specific session. Claim, don't clear (W4): the
     * reference stays until the stop completes so abortCapture
     * can find a session whose flush is in progress on this
     * thread and cut it short. A second stop for the same
     * session — or a queued stop that lands after a newer turn
     * replaced it — is a no-op, never a stop of the new turn.
     */
    private fun stopCaptureSession(session: CaptureSession, flush: Boolean) {
        synchronized(captureLock) {
            if (capture !== session || session.stopClaimed) return
            session.stopClaimed = true
        }
        try {
            stopCaptureClaimed(session, flush)
        } finally {
            synchronized(captureLock) {
                if (capture === session) capture = null
            }
        }
    }

    private fun stopCaptureClaimed(session: CaptureSession, flush: Boolean) {
        session.stopRequested = true
        stopBtSco("mg")
        try { session.recorder?.stop() } catch (e: Exception) { /* ignore */ }
        session.captureThread?.join(1000)
        var flushMs = 0L
        if (flush && session.abandoned) {
            // W4: the connection died before/during the flush;
            // there is nobody to flush to. Discard and finish now
            // instead of burning the 30 s cap (failed=412).
            val discarded = session.queue.size
            session.queue.clear()
            session.senderThread?.join(300)
            session.conn.notifyOutstanding.set(0)
            notifySignal.signal()
            log(
                "mg: capture flush skipped (aborted: " +
                    "${session.abortReason}); discarded $discarded frames"
            )
        } else if (flush) {
            val flushStartMs = System.currentTimeMillis()
            val deadlineMs = flushStartMs + CAPTURE_FLUSH_CAP_MS
            session.drainDeadlineMs = deadlineMs
            session.drainAndExit = true
            notifySignal.signal()
            var nextProgressMs = flushStartMs + 2000
            fun logProgress() {
                val now = System.currentTimeMillis()
                if (now >= nextProgressMs) {
                    log(
                        "mg: capture flush in progress: " +
                            "queued=${session.queue.size} frames " +
                            "outstanding=" +
                            "${session.conn.notifyOutstanding.get()} " +
                            "sent=${session.sent.get()} " +
                            "elapsedMs=${now - flushStartMs}"
                    )
                    nextProgressMs = now + 2000
                }
            }
            // Wait for the sender to drain the queue (it exits on
            // its own once the queue is empty), in slices so
            // progress can be logged.
            while (session.senderThread?.isAlive == true &&
                !session.abandoned &&
                System.currentTimeMillis() < deadlineMs
            ) {
                session.senderThread?.join(250)
                logProgress()
            }
            if (session.abandoned) {
                // W4: disconnect/adapter-off landed mid-flush.
                val discarded = session.queue.size
                session.queue.clear()
                session.senderThread?.join(300)
                log(
                    "mg: capture flush aborted (${session.abortReason}) " +
                        "after ${System.currentTimeMillis() - flushStartMs} ms; " +
                        "discarded $discarded queued frames"
                )
            } else if (session.senderThread?.isAlive == true) {
                log(
                    "mg: capture flush TIMED OUT after " +
                        "${CAPTURE_FLUSH_CAP_MS} ms; dropping " +
                        "${session.queue.size} queued frames, " +
                        "outstanding=" +
                        "${session.conn.notifyOutstanding.get()}"
                )
                session.abandoned = true
                notifySignal.signal()
            }
            // Fired is not delivered: wait for the stack to ack the
            // last batches too, within the same budget, so
            // button_up (sent by the caller right after) does not
            // overtake the turn's tail. notifyOne's own drain wait
            // is the second line of defence.
            while (session.conn.notifyOutstanding.get() > 0 &&
                !session.abandoned &&
                System.currentTimeMillis() < deadlineMs
            ) {
                val waitMs = minOf(
                    deadlineMs - System.currentTimeMillis(),
                    nextProgressMs - System.currentTimeMillis()
                )
                if (!notifySignal.awaitChange(waitMs) {
                        !session.abandoned &&
                            session.conn.notifyOutstanding.get() > 0
                    }
                ) break
                logProgress()
            }
            val outstanding = session.conn.notifyOutstanding.get()
            if (outstanding > 0) {
                log(
                    "mg: capture flush: $outstanding notification(s) still " +
                        "outstanding " +
                        (if (session.abandoned) "after abort" else "at deadline") +
                        "; resetting counter"
                )
                // Heal the counter: those callbacks are lost or
                // very late, and leaving the count up would make
                // every later paced send pay its drain wait. Late
                // callbacks are absorbed by the floor at zero.
                session.conn.notifyOutstanding.set(0)
                notifySignal.signal()
            }
            flushMs = System.currentTimeMillis() - flushStartMs
        } else {
            session.abandoned = true
            notifySignal.signal()
            session.senderThread?.join(300)
        }
        try { session.recorder?.release() } catch (e: Exception) { /* ignore */ }
        session.recorder = null
        log("mg: ptt audio frames sent=${session.sent.get()} " +
            "dropped=${session.dropped.get()} failed=${session.failed.get()} " +
            "notifications=${session.notifications.get()} " +
            "maxBatch=${session.maxBatch.get()} mtu=${session.conn.mtu} " +
            "retries=${session.retries.get()} " +
            "outstanding=${session.conn.notifyOutstanding.get()} " +
            "flushMs=$flushMs " +
            "ackTimeouts=${session.ackTimeouts.get()} " +
            "lost=${session.lost.get()} maxAckMs=${session.maxAckMs.get()} " +
            session.levels.summary())
        notifyRecording(false, 0f, session.startedMs)
    }

    // ------------------------------------------------------------------ identity

    private fun loadOrCreateSuffix(): String {
        val prefs = appContext.getSharedPreferences("identity", Context.MODE_PRIVATE)
        prefs.getString("suffix", null)?.let { return it }
        // First-run identity generation, following the Linux reference
        // (identity.py): Android exposes no real hardware MAC to apps, so
        // the identity is a random value generated once and persisted.
        // 3 random bytes -> 6 uppercase hex digits; all other identity
        // fields derive from the suffix as usual:
        //   name      = MuseGadget-XXXXXX
        //   node_id   = gadget-xxxxxx
        //   mac       = 02:00:5a:xx:xx:xx   (locally administered)
        //   device_id = hatch-link:02:00:5a:xx:xx:xx
        // (Through 0.4.0 a pinned constant was used instead, so a forced
        // reinstall after the signing key was lost kept the original
        // identity; see 015-M2-IDENTITY.md.)
        val bytes = ByteArray(3).also { SecureRandom().nextBytes(it) }
        val s = bytes.joinToString("") { "%02X".format(it) }
        prefs.edit().putString("suffix", s).apply()
        // No log() here: the value is visible in the
        // "app started; identity suffix=..." line logged right after.
        return s
    }

    // ------------------------------------------------------------------ BLE setup

    private fun startBle() = synchronized(bleLifecycleLock) { startBleLocked() }

    private fun startBleLocked() {
        // Record 83 #12: refuse after stop(), atomically —
        // this check and the open below run under the
        // lifecycle lock, and stop() flips started under
        // the same lock before destroying anything, so a
        // queued retryBle/REOPEN can no longer re-open a
        // GATT server on a stopped runtime (with the
        // advScheduler already shut down) and leak it.
        if (!bleGate.canOpenServer(gattServer != null)) {
            if (!bleGate.started) {
                log("startBle ignored: runtime stopped (queued retry/reopen lost the race with stop)")
            }
            return
        }
        bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bluetoothManager?.adapter
        val ad = adapter
        if (ad == null) {
            log("ERROR: no Bluetooth adapter")
            updateStatus("no adapter")
            return
        }
        if (!ad.isEnabled) {
            // A service cannot show the enable dialog; the Activity
            // does, then calls retryBle(). W4: the adapter-state
            // receiver also re-opens BLE on STATE_ON, so a boot
            // with Bluetooth off recovers without the Activity.
            adapterWasOff = true
            log("bluetooth is off; waiting for enable")
            updateStatus("bluetooth off")
            uiListener?.onBluetoothOff()
            return
        }
        multiAdvSupported = ad.isMultipleAdvertisementSupported
        log("isMultipleAdvertisementSupported=$multiAdvSupported")
        try {
            if (ad.name != deviceName) {
                val ok = ad.setName(deviceName)
                log("adapter name set to $deviceName (ok=$ok, now=${ad.name})")
            }
        } catch (e: Exception) {
            log("setName failed: ${e.message}")
        }
        openGattServer()
        // Advertising is NOT started here (0.3.7): it begins when the
        // sequential GATT service chain completes, so no central can
        // connect to a half-built table. See addNextGattService().
    }

    private fun newCccd() = BluetoothGattDescriptor(
        CCCD_UUID,
        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
    )

    // Caller holds bleLifecycleLock (startBleLocked).
    private fun openGattServer() {
        val mgr = bluetoothManager ?: return
        val server = mgr.openGattServer(appContext, gattCallback)
        gattServer = server
        if (server == null) {
            log("ERROR: openGattServer returned null")
            return
        }
        bleGate.markServerOpen()
        // Muse Link setup service (stays in the table after setup, so a
        // set-up gadget can be set up again on any connection).
        val rx = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val tx = BluetoothGattCharacteristic(
            TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        tx.addDescriptor(newCccd())
        txChar = tx
        val svc = BluetoothGattService(SVC_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(rx)
        svc.addCharacteristic(tx)
        log("GATT server open; the 5 services are added sequentially (0.3.7)")

        // musegadgets service: Control / Data (mgcommands.h GATT definition;
        // the ESP32 table uses Write Without Response + Notify for both).
        val control = BluetoothGattCharacteristic(
            MG_CONTROL_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        control.addDescriptor(newCccd())
        controlChar = control
        val data = BluetoothGattCharacteristic(
            MG_DATA_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        data.addDescriptor(newCccd())
        dataChar = data
        val mgSvc = BluetoothGattService(MG_SVC_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        mgSvc.addCharacteristic(control)
        mgSvc.addCharacteristic(data)

        // Battery Service (required): Battery Level, Read + Notify.
        val battery = BluetoothGattCharacteristic(
            BAS_LEVEL_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        battery.addDescriptor(newCccd())
        battery.value = byteArrayOf(currentBatteryLevel().toByte())
        batteryChar = battery
        val basSvc = BluetoothGattService(BAS_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        basSvc.addCharacteristic(battery)

        // Device Information Service (required): read-only strings.
        val disSvc = BluetoothGattService(DIS_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        fun disChar(uuid: UUID, value: String): BluetoothGattCharacteristic {
            val c = BluetoothGattCharacteristic(
                uuid, BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            c.value = value.toByteArray(Charsets.UTF_8)
            return c
        }
        disSvc.addCharacteristic(disChar(DIS_MANUFACTURER_UUID, "Unihertz"))
        disSvc.addCharacteristic(disChar(DIS_MODEL_UUID, "Atom"))
        disSvc.addCharacteristic(disChar(DIS_FIRMWARE_UUID, VERSION))
        disSvc.addCharacteristic(disChar(DIS_SOFTWARE_UUID, "mg1"))

        // Nordic UART Service (required): the debug console.
        val nusRx = BluetoothGattCharacteristic(
            NUS_RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val nusTx = BluetoothGattCharacteristic(
            NUS_TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        nusTx.addDescriptor(newCccd())
        nusTxChar = nusTx
        val nusSvc = BluetoothGattService(NUS_SVC_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        nusSvc.addCharacteristic(nusRx)
        nusSvc.addCharacteristic(nusTx)

        // Sequential add (0.3.7): queue the services in the same order
        // they were added in one burst up to 0.3.6, then add them one at
        // a time — each addService is issued only from the previous
        // service's onServiceAdded. Firing all five at once is the prime
        // suspect for the inconsistent handle table behind the dropped
        // MG Control CCCD write ("no desc for handle 49"); see 012-M2-GATT.md.
        gattServiceQueue = listOf(
            "link setup" to svc,
            "musegadgets" to mgSvc,
            "battery" to basSvc,
            "device information" to disSvc,
            "nordic uart" to nusSvc
        )
        gattServiceIndex = 0
        gattTableReady = false
        addNextGattService()
    }

    /**
     * Adds the next queued GATT service, or — when the queue drains —
     * marks the table final and starts advertising. Called once from
     * openGattServer() and then chained from onServiceAdded, so exactly
     * one addService is ever in flight. A synchronous refusal (addService
     * returning false, in which case no callback follows) advances the
     * chain here instead of stalling the table forever.
     */
    private fun addNextGattService() =
        synchronized(bleLifecycleLock) { addNextGattServiceLocked() }

    private fun addNextGattServiceLocked() {
        // Record 83 #12: a chain step landing after
        // teardown/stop closed the gate must not advance
        // (or complete) a dead run's table.
        if (!bleGate.serverOpen) return
        val server = gattServer ?: return
        if (gattServiceIndex >= gattServiceQueue.size) {
            gattTableReady = true
            log("GATT table complete: all ${gattServiceQueue.size} services added sequentially; starting advertising")
            startAdvertising()
            return
        }
        val (label, svc) = gattServiceQueue[gattServiceIndex]
        log("GATT addService ${gattServiceIndex + 1}/${gattServiceQueue.size} ($label) requested")
        if (!server.addService(svc)) {
            log("ERROR: addService($label) returned false; advancing chain without callback")
            gattServiceIndex++
            addNextGattServiceLocked()
        }
    }

    private fun currentBatteryLevel(): Int {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) level * 100 / scale else 100
        } catch (e: Exception) {
            100
        }
    }

    // One callback per payload, so the log says which turn is on air.
    // The start status is always logged: on this BT 4.2 MediaTek stack,
    // whether an advertising set can start at all in legacy mode (and
    // with what result) is only visible here. The on-air address itself
    // cannot be read back through any public API on API 28; it has to be
    // observed externally (nRF Connect) — see 007-M2-ADDR.md.
    // One callback instance per advertising run, stamped with the
    // advGeneration at start (0.16.3): a stopped/started callback
    // from a torn-down or superseded run must not flip the running
    // flags of the current run. stopAdvertisingSet needs the exact
    // instance that started the set, hence the stored refs (guarded
    // by bleLifecycleLock).
    private var advLinkCallback: AdvertisingSetCallback? = null
    private var advMgCallback: AdvertisingSetCallback? = null

    private fun makeAdvSetCallback(label: String, isLink: Boolean, gen: Int) =
        object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int
            ) {
                synchronized(bleLifecycleLock) {
                    if (gen != advGeneration || !bleGate.serverOpen) {
                        log("ADVSET started ($label) from stale run gen=$gen; ignored")
                        return
                    }
                    if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                        if (isLink) linkSetRunning = true else mgSetRunning = true
                        log("ADVSET started as $deviceName ($label) status=$status txPower=$txPower")
                        updateStatus(
                            if (advModeSetUp == true) "advertising (link/musegadgets, set up)"
                            else "advertising"
                        )
                    } else {
                        log("ERROR: ADVSET start failed ($label) status=$status")
                        updateStatus("advertising FAILED ($status)")
                    }
                }
            }

            override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
                synchronized(bleLifecycleLock) {
                    if (gen != advGeneration) return
                    if (isLink) linkSetRunning = false else mgSetRunning = false
                    log("ADVSET stopped ($label)")
                }
            }
        }

    private fun advSetParams(): AdvertisingSetParameters =
        AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            // 100 ms, the AdvertisingSet equivalent of the legacy
            // ADVERTISE_MODE_LOW_LATENCY used before this migration.
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()

    /** Link setup payload: flags (auto) + setup UUID + mfg FF FF <flags>. */
    private fun linkAdvData(setUp: Boolean): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .addServiceUuid(ParcelUuid(SVC_UUID))
        // Gadget setup v2 flags byte: bit0 set up, bit1 BLE gadget.
        .addManufacturerData(0xFFFF, byteArrayOf(if (setUp) 0x03 else 0x02))
        .build()

    /** musegadgets payload: the ESP32 companion turn — flags + MG UUID only. */
    private fun mgAdvData(): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .addServiceUuid(ParcelUuid(MG_SVC_UUID))
        .build()

    private fun scanResponseData(): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(true)
        .build()

    // ---- on-air byte layout, for the log (AD structures, in order) ----

    private fun hexBytes(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it) }

    private fun uuid128Ad(uuid: UUID): ByteArray {
        val bb = java.nio.ByteBuffer.wrap(ByteArray(16))
        bb.putLong(uuid.mostSignificantBits)
        bb.putLong(uuid.leastSignificantBits)
        return byteArrayOf(0x12, 0x07) + bb.array().reversedArray()
    }

    private fun nameAd(name: String): ByteArray {
        val n = name.toByteArray(Charsets.UTF_8)
        return byteArrayOf((n.size + 1).toByte(), 0x09) + n
    }

    private fun logAdvBytes(setUp: Boolean) {
        val flagsAd = byteArrayOf(0x02, 0x01, 0x06)
        val mfgByte: Byte = if (setUp) 0x03 else 0x02
        val mfgAd = byteArrayOf(0x04, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), mfgByte)
        log(
            "ADV link turn bytes: ${hexBytes(flagsAd)} | ${hexBytes(uuid128Ad(SVC_UUID))} | " +
                "${hexBytes(mfgAd)} ; scanRsp: ${hexBytes(nameAd(deviceName))}"
        )
        if (setUp) {
            log(
                "ADV mg turn bytes: ${hexBytes(flagsAd)} | ${hexBytes(uuid128Ad(MG_SVC_UUID))} " +
                    "; scanRsp: ${hexBytes(nameAd(deviceName))}"
            )
        }
    }

    // Caller holds bleLifecycleLock (startAdvertising / flip).
    private fun startAdvTurn(link: Boolean) {
        val adv = advertiser ?: return
        val setUp = advModeSetUp == true
        log("ADV: start requested (${if (link) "link" else "musegadgets"} set)")
        val callback = makeAdvSetCallback(
            if (link) "link turn" else "musegadgets turn", link, advGeneration
        )
        if (link) advLinkCallback = callback else advMgCallback = callback
        try {
            if (link) {
                adv.startAdvertisingSet(
                    advSetParams(), linkAdvData(setUp), scanResponseData(),
                    null, null, callback
                )
            } else {
                adv.startAdvertisingSet(
                    advSetParams(), mgAdvData(), scanResponseData(),
                    null, null, callback
                )
            }
        } catch (e: Exception) {
            log("startAdvertisingSet (${if (link) "link" else "mg"} turn) failed: ${e.message}")
        }
    }

    private fun stopAllAdvertising() =
        synchronized(bleLifecycleLock) { stopAllAdvertisingLocked() }

    private fun stopAllAdvertisingLocked() {
        advGeneration++
        log("ADV: stopAllAdvertising (linkRunning=$linkSetRunning mgRunning=$mgSetRunning)")
        val adv = advertiser ?: adapter?.bluetoothLeAdvertiser ?: return
        advLinkCallback?.let {
            try { adv.stopAdvertisingSet(it) } catch (e: Exception) { /* ignore */ }
        }
        advMgCallback?.let {
            try { adv.stopAdvertisingSet(it) } catch (e: Exception) { /* ignore */ }
        }
        advLinkCallback = null
        advMgCallback = null
        linkSetRunning = false
        mgSetRunning = false
    }

    /** One rotation step: end the current turn, start the other payload's. */
    private fun flipAdvTurn(gen: Int) {
        var nextLink = false
        synchronized(bleLifecycleLock) {
            if (gen != advGeneration || advModeSetUp != true ||
                !bleGate.serverOpen) return
            val adv = advertiser ?: return
            nextLink = !advTurnLink
            log("ADV: rotation flip (${if (advTurnLink) "link" else "musegadgets"} -> ${if (nextLink) "link" else "musegadgets"})")
            try {
                val cb = if (advTurnLink) advLinkCallback else advMgCallback
                if (cb != null) adv.stopAdvertisingSet(cb)
            } catch (e: Exception) { /* ignore */ }
        }
        scheduleAdv(60, TimeUnit.MILLISECONDS) {
            synchronized(bleLifecycleLock) {
                if (gen != advGeneration || advModeSetUp != true ||
                    !bleGate.serverOpen) return@scheduleAdv
                advTurnLink = nextLink
                startAdvTurn(nextLink)
            }
            scheduleAdv(ADV_TURN_MS, TimeUnit.MILLISECONDS) {
                flipAdvTurn(gen)
            }
        }
    }

    private fun startAdvertising() =
        synchronized(bleLifecycleLock) { startAdvertisingLocked() }

    private fun startAdvertisingLocked() {
        if (!bleGate.serverOpen) {
            log("startAdvertising skipped: BLE server not open (adapter off?)")
            return
        }
        if (!gattTableReady) {
            // 0.3.7: never advertise a half-built GATT table. The
            // sequential-add chain calls startAdvertising() again when
            // the last service lands, so a deferred start is not lost.
            log("startAdvertising deferred: GATT table not complete yet")
            return
        }
        val adv = adapter?.bluetoothLeAdvertiser
        advertiser = adv
        if (adv == null) {
            log("ERROR: no BLE advertiser")
            updateStatus("no advertiser")
            return
        }
        stopAllAdvertisingLocked()
        val setUp = isSetUp()
        advModeSetUp = setUp
        logAdvBytes(setUp)
        if (!setUp) {
            // Before setup: Link setup alone (0x02), as in the M1 build.
            advTurnLink = true
            startAdvTurn(true)
            log("startAdvertising requested (setUp=false, link only, via AdvertisingSet)")
            return
        }
        if (multiAdvSupported) {
            startAdvTurn(true)
            startAdvTurn(false)
            log("startAdvertising requested (setUp=true, link 0x03 + musegadgets simultaneously, via AdvertisingSet)")
        } else {
            // ESP32 ADV_TURN_MS rotation on the single advertiser, starting
            // with the Link turn (ble_server.c starts there too).
            advTurnLink = true
            startAdvTurn(true)
            val gen = advGeneration
            scheduleAdv(ADV_TURN_MS, TimeUnit.MILLISECONDS) {
                flipAdvTurn(gen)
            }
            log("startAdvertising requested (setUp=true, rotating link 0x03 / musegadgets every ${ADV_TURN_MS}ms, via AdvertisingSet)")
        }
    }

    /**
     * Freeze rule (0.3.6, extends the 0.3.4 fast-run rule): setUp flipped
     * false->true while a run is in progress. The phone recorded the Link
     * set's on-air address during pairing and reconnects to that very
     * address (CDM) to finish setup (token proof). 0.3.4/0.3.5 left the
     * Link set itself untouched but still ADDED the musegadgets set at
     * this instant — and the phone's CDM reconnect then timed out
     * without ever reaching the Atom (20:31 run): on this MediaTek
     * stack, ANY change to the advertising configuration appears to
     * re-roll the RPAs of the sets already running. So now the flip
     * changes NOTHING on air:
     *  - the running Link set is left completely untouched — no stop,
     *    no start, no data update; its payload keeps the 0x02 "not set
     *    up" byte for the rest of this run,
     *  - the musegadgets set is NOT started; it (and the 0x03 payload)
     *    appear only at the next app start, whose startAdvertising()
     *    re-reads isSetUp() and brings up the full set-up configuration
     *    in one go, likewise frozen for that run's life.
     * The advertising configuration is decided once at app start and
     * never changes for the life of the run.
     */
    private fun onBecameSetUpDuringRun(source: String) {
        // Record 83 #12: only a live run can be frozen.
        // After teardown/stop advModeSetUp is null and must
        // stay null until the next run's startAdvertising
        // re-reads isSetUp() — a late flip must not
        // resurrect it on a dead run.
        val applied = synchronized(bleLifecycleLock) {
            if (!bleGate.serverOpen) false else {
                advModeSetUp = true
                true
            }
        }
        if (!applied) {
            log("ADV: setUp flip ($source) ignored: BLE server not open")
            return
        }
        logBecameSetUpDuringRun(source)
    }

    private fun logBecameSetUpDuringRun(source: String) {
        log(
            "ADV: setUp flipped false->true ($source); advertising frozen for this run " +
                "- no set added, no data updated, nothing restarted " +
                "(linkRunning=$linkSetRunning mgRunning=$mgSetRunning, payload stays 0x02; " +
                "musegadgets set deferred to next app start)"
        )
    }

    /**
     * Re-syncs advertising with the setup state. A false->true flip is
     * routed to the non-destructive path above (fast-run rule); only
     * teardown flips (true->false: unpair / forget) and cold re-syncs
     * take the full stop/start in startAdvertising() — no setup
     * reconnect is pending in those flows.
     */
    private fun refreshAdvertising() {
        // Record 83 #12: the open check, the freeze
        // decision and the advModeSetUp flip are one atomic
        // step under the lifecycle lock — a teardown/stop
        // landing between a lock-free check and the flip
        // used to resurrect advModeSetUp on a dead run.
        // The log / advertising restart stay outside the
        // lock; startAdvertising re-checks the gate under
        // it, so a teardown in between still wins.
        var freeze = false
        val open = synchronized(bleLifecycleLock) {
            if (!bleGate.serverOpen) false else {
                freeze = advModeSetUp == false && isSetUp()
                if (freeze) advModeSetUp = true
                true
            }
        }
        if (!open) {
            log("ADV: refreshAdvertising skipped: BLE server not open")
            return
        }
        if (freeze) {
            logBecameSetUpDuringRun("refreshAdvertising guard")
            return
        }
        log("ADV: full advertising restart via refreshAdvertising (teardown or cold re-sync)")
        startAdvertising()
    }

    // ------------------------------------------------------------------ GATT callbacks

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            // Lifecycle lock + identity guard (0.16.3): a callback
            // from a torn-down run must not advance (or complete)
            // the current run's sequential-add chain.
            synchronized(bleLifecycleLock) {
                val expected =
                    gattServiceQueue.getOrNull(gattServiceIndex)?.second
                if (!bleGate.serverOpen || service == null || service !== expected) {
                    log("onServiceAdded stale/ignored status=$status uuid=${service?.uuid}")
                    return
                }
                log("onServiceAdded status=$status uuid=${service.uuid}")
                // Sequential-add chain (0.3.7): the next service is
                // added only now that this one is fully in the
                // table. A failure status is logged loudly but does
                // not stall the chain — the completion log line
                // makes a short table visible.
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("ERROR: onServiceAdded failed status=$status uuid=${service.uuid}; continuing chain")
                }
                gattServiceIndex++
                addNextGattServiceLocked()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            log("connection state: device=${device?.address} status=$status newState=$newState")
            if (device == null) return
            if (!bleGate.serverOpen) {
                log("connection state ignored: BLE server not open (stale callback)")
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Record 83 #12: registration + activeConn
                // assignment are atomic under the lifecycle
                // lock (connFor's gate), against the
                // teardown/stop destroy that clears conns
                // under the same lock. The lock-free
                // serverOpen check above is only a fast path;
                // a teardown landing after it makes connFor
                // refuse instead of registering a zombie.
                val (conn, generation) = synchronized(bleLifecycleLock) {
                    val c = connFor(device)
                    if (c != null) activeConn = c
                    c to bleGate.generation
                }
                if (conn == null) {
                    log("connection state ignored: BLE gate closed during CONNECTED (stale callback)")
                    return
                }
                // Create the mg session object now, as before, so its
                // state is ready before the first write lands.
                conn.mg
                batteryChar?.value = byteArrayOf(currentBatteryLevel().toByte())
                // Wake-lock/status side effects stay outside
                // the lock (record 52), re-validated against
                // the registration: if teardown/disconnect
                // already dropped this connection, its
                // release/notify already ran (or is running)
                // and acquiring here would leak the partial
                // wake lock with isConnected() false. If the
                // drop lands after the acquire, the second
                // check releases idle-checked (a Wi-Fi memo
                // turn holding the lock is never cut off);
                // if it lands after that, teardown's own
                // releaseWakeLockIfIdle runs after the
                // acquire and releases it.
                if (!isConnLive(conn, generation)) {
                    log("connected callback superseded by teardown/disconnect; wake lock not acquired")
                    return
                }
                acquireWakeLock()
                if (!isConnLive(conn, generation)) {
                    releaseWakeLockIfIdle()
                    log("connected callback superseded by teardown/disconnect; wake lock released")
                    return
                }
                onConnectionChanged?.invoke(true)
                updateStatus("connected: ${device.address}")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // Only THIS connection's state goes (0.4.0). Up to
                // 0.3.8 a disconnect wiped the single global state, so
                // the setup connection's late disconnect killed the
                // operational connection that had already replaced it.
                // Removal + active/pairing ref clearing are atomic
                // under the lifecycle lock (record 83 #12), against
                // a racing CONNECTED registration / teardown
                // destroy: a late disconnect can no longer null
                // the activeConn a newer connection just set.
                val conn = synchronized(bleLifecycleLock) {
                    val removed = synchronized(conns) {
                        conns.remove(device.address)
                    }
                    if (removed != null) {
                        if (activeConn === removed) activeConn = null
                        if (pairingConn === removed) pairingConn = null
                    }
                    removed
                }
                // Outstanding total just dropped with the conn:
                // wake drain/ack waiters (0.16.3).
                notifySignal.signal()
                if (conn == null) {
                    log("disconnect for untracked device ${device.address}; live state untouched")
                    return
                }
                // A disconnect mid-turn aborts capture at once (no
                // flush: the peer is gone). W4: the abort itself is
                // synchronous on this binder thread — queueing it
                // on the worker could not preempt a flush already
                // blocking that worker (30 s, failed=412). Only
                // the cleanup joins go to the worker; if a flush
                // is running there, the abort makes it return
                // promptly and this queued stop is a no-op.
                val dying = capture?.takeIf { it.conn === conn }
                abortCapture(conn, "BLE disconnect")
                // Toggle reset too (0.13.10, review #5): a BLE
                // toggle recording whose link died must not leave
                // headsetToggle recording=true (next click
                // swallowed as STOP, auto-stop timer armed).
                executeWorker {
                    resetToggleAfterBleLoss("BLE disconnect")
                    if (dying != null) {
                        stopCaptureSession(dying, flush = false)
                    }
                }
                // Like the reference: a disconnect clears the pairing
                // session — when this connection carried it.
                if (conn.hadLinkTraffic) {
                    pairing.reset()
                    plaintextBlocked = false
                    refreshConfirmUi()
                }
                if (!isConnected()) {
                    // Idle-checked: a Wi-Fi memo turn may still
                    // hold the lock (review #2).
                    releaseWakeLockIfIdle()
                    onConnectionChanged?.invoke(false)
                }
                if (activeConn == null) updateStatus("advertising")
                // If setup completed during the connection, bring the
                // musegadgets payload up WITHOUT touching the Link set
                // (fast-run rule). If it was cleared instead (unpair /
                // forget), a full restart is safe: no setup reconnect is
                // pending in that flow.
                if (advModeSetUp != null && advModeSetUp != isSetUp()) {
                    if (isSetUp()) {
                        onBecameSetUpDuringRun("disconnect state check")
                    } else {
                        refreshAdvertising()
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
            log("MTU changed: $mtu (device=${device?.address})")
            // connFor refuses (null) once the gate closed:
            // a stale MTU callback must not resurrect a
            // connection after teardown (record 83 #12).
            if (device != null) connFor(device)?.mtu = mtu
        }

        override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
            lastNotifyStatus = status
            // Account the fired notification (0.5.2). The connection
            // may already be gone (disconnect takes its counter with
            // it); the floor at zero absorbs late/duplicate callbacks
            // and the notifyOne latch-timeout self-heal.
            val addr = device?.address
            if (addr != null) {
                synchronized(conns) { conns[addr] }
                    ?.notifyOutstanding?.updateAndGet { maxOf(0, it - 1) }
                // Only this connection's callback releases the latch.
                if (addr == notifyLatchAddress) notifyLatch?.countDown()
            }
            // Ack waiters (0.16.3 wait/notify).
            notifySignal.signal()
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?, requestId: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic?
        ) {
            log("READ request uuid=${characteristic?.uuid} offset=$offset")
            val value = characteristic?.value ?: ByteArray(0)
            val part = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            gattServer?.let { srv -> try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, part) } catch (e: Exception) { /* teardown race */ } }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice?, requestId: Int, offset: Int,
            descriptor: BluetoothGattDescriptor?
        ) {
            log("DESCRIPTOR READ uuid=${descriptor?.uuid} offset=$offset")
            val value = descriptor?.value ?: ByteArray(0)
            val part = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            gattServer?.let { srv -> try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, part) } catch (e: Exception) { /* teardown race */ } }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice?, requestId: Int, descriptor: BluetoothGattDescriptor?,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val v = value ?: ByteArray(0)
            log("DESCRIPTOR WRITE uuid=${descriptor?.uuid} value=${toHex(v)}")
            if (!bleGate.serverOpen) return
            if (descriptor?.uuid == CCCD_UUID) {
                val on = v.size >= 2 && v[0].toInt() != 0
                descriptor.value = v
                val conn = device?.let { connFor(it) }
                when (descriptor.characteristic?.uuid) {
                    TX_UUID -> {
                        conn?.subscribed = on
                        log("TX notifications subscribed=$on (device=${device?.address})")
                    }
                    MG_CONTROL_UUID -> {
                        conn?.controlSubscribed = on
                        log("Control notifications subscribed=$on (device=${device?.address})")
                    }
                    MG_DATA_UUID -> {
                        conn?.dataSubscribed = on
                        log("Data notifications subscribed=$on (device=${device?.address})")
                    }
                    NUS_TX_UUID -> {
                        conn?.nusSubscribed = on
                        log("NUS TX notifications subscribed=$on (device=${device?.address})")
                    }
                    else -> log("CCCD write for ${descriptor.characteristic?.uuid}")
                }
            }
            // Subscription flips wake the sender's quiet-link wait.
            notifySignal.signal()
            if (responseNeeded) {
                gattServer?.let { srv -> try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) } catch (e: Exception) { /* teardown race */ } }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?, requestId: Int, characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val v = value ?: ByteArray(0)
            // Record 83 #12: stamp the queued worker task
            // with the generation captured atomically here
            // on the binder thread. The worker re-validates
            // it inside connFor's gate, so a task that runs
            // after adapter-off teardown cleared conns — or
            // after teardown + re-open, where serverOpen is
            // true again — drops instead of re-inserting a
            // zombie ConnState that would pin isConnected()
            // and leak the wake lock.
            val generation = bleGate.captureGeneration() ?: return
            if (responseNeeded) {
                gattServer?.let { srv -> try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) } catch (e: Exception) { /* teardown race */ } }
            }
            when (characteristic?.uuid) {
                RX_UUID -> executeWorker {
                    val conn = device?.let { connFor(it, generation) }
                    if (conn != null) {
                        handleRxWrite(conn, v)
                    } else if (device != null) {
                        log("RX write dropped: BLE run ended before worker ran (stale generation)")
                    }
                }
                MG_CONTROL_UUID -> executeWorker {
                    // Full payload, always: the tunnel diagnosis lives or
                    // dies by seeing exactly what the app writes here.
                    log("MG Control write (${v.size} bytes) hex=${toHex(v)} ascii=${toAscii(v)}")
                    val conn = device?.let { connFor(it, generation) }
                    if (conn != null) {
                        handleMgControlWrite(conn, v)
                    } else if (device != null) {
                        log("MG Control write dropped: BLE run ended before worker ran (stale generation)")
                    }
                }
                MG_DATA_UUID -> executeWorker {
                    log("MG Data write (${v.size} bytes) hex=${toHex(v)} ascii=${toAscii(v)}")
                    val conn = device?.let { connFor(it, generation) }
                    if (conn != null) {
                        conn.mg.handleDataWrite(v)
                    } else if (device != null) {
                        log("MG Data write dropped: BLE run ended before worker ran (stale generation)")
                    }
                }
                NUS_RX_UUID -> log("NUS RX (${v.size} bytes): ${String(v, Charsets.UTF_8).trim()}")
                else -> log("WRITE to unexpected uuid=${characteristic?.uuid} (${v.size} bytes)")
            }
        }
    }

    // ------------------------------------------------------------------ RX path

    /**
     * [0xFE, index, total] chunk reassembly — the Link framing, shared by
     * the Link service RX and by chunk-framed messages on the MG tunnel
     * (each bearer gets its own instance; sequences never interleave).
     */
    private inner class ChunkReassembler(private val label: String) {
        private val buf = mutableListOf<Byte>()
        private var total = 0
        private var nextIdx = 0

        val inProgress: Boolean get() = total > 0

        fun reset() {
            buf.clear()
            total = 0
            nextIdx = 0
        }

        fun isChunkStart(data: ByteArray): Boolean =
            data.size >= CHUNK_HEADER_BYTES && data[0].toInt() and 0xFF == CHUNK_MAGIC

        /** Feed one framed write; returns the reassembled message, or null. */
        fun feed(data: ByteArray): ByteArray? {
            val idx = data[1].toInt() and 0xFF
            val tot = data[2].toInt() and 0xFF
            log("$label chunk ${idx + 1}/$tot")
            if (tot == 0) {
                reset()
                return null
            }
            if (idx == 0 || total != tot) {
                reset()
                total = tot
            }
            if (idx != nextIdx || idx >= total) {
                log("$label chunk sequence error: idx=$idx expected=$nextIdx; resetting")
                reset()
                return null
            }
            for (i in CHUNK_HEADER_BYTES until data.size) buf.add(data[i])
            nextIdx = idx + 1
            if (nextIdx < total) return null
            val complete = ByteArray(buf.size) { buf[it] }
            reset()
            log("$label reassembled (${complete.size} bytes)")
            return complete
        }
    }

    private fun handleRxWrite(conn: ConnState, data: ByteArray) {
        log("RX write (${data.size} bytes) hex=${toHex(data)} ascii=${toAscii(data)}")
        if (conn.linkRx.isChunkStart(data)) {
            conn.linkRx.feed(data)?.let { dispatchMessage(conn, it, LinkTransport.LINK) }
            return
        }
        dispatchMessage(conn, data, LinkTransport.LINK)
    }

    /**
     * One musegadgets Control write, sorted into its three possible kinds:
     * a chunk-framed Link message (the Link framing, on the tunnel), a
     * raw-JSON Link message (the tunnel proper — the first write starts
     * with '{'; later writes of an over-MTU message are bare
     * continuations and just accumulate), or a binary mg command
     * (anything else; 0x7B is not a defined mg command, so the JSON test
     * cannot shadow a real one).
     */
    private fun handleMgControlWrite(conn: ConnState, v: ByteArray) {
        if (conn.mgRx.inProgress || (conn.mgJsonBuf.size() == 0 && conn.mgRx.isChunkStart(v))) {
            conn.mgRx.feed(v)?.let { dispatchMessage(conn, it, LinkTransport.MG) }
            return
        }
        if (conn.mgJsonBuf.size() > 0 || (v.isNotEmpty() && v[0].toInt() and 0xFF == 0x7B)) {
            conn.mgJsonBuf.write(v)
            drainMgJson(conn)
            return
        }
        // Binary mg command. The connection's state comes from connFor,
        // so this can no longer die with "no connection state" (0.4.0).
        conn.mg.handleWrite(v)
    }

    /**
     * Offset just past the end of the first complete JSON object in [b],
     * or -1 when [b] holds only a prefix. Byte-level scan: the structural
     * characters are ASCII, and UTF-8 continuation bytes (>= 0x80) can
     * never alias them, so multi-byte string content cannot confuse it.
     */
    private fun jsonObjectEnd(b: ByteArray): Int {
        var depth = 0
        var inStr = false
        var esc = false
        var started = false
        for (i in b.indices) {
            val c = b[i].toInt() and 0xFF
            if (inStr) {
                when {
                    esc -> esc = false
                    c == 0x5C -> esc = true
                    c == 0x22 -> inStr = false
                }
                continue
            }
            when (c) {
                0x22 -> inStr = true
                0x7B, 0x5B -> {
                    depth++
                    started = true
                }
                0x7D, 0x5D -> {
                    depth--
                    if (started && depth == 0) return i + 1
                }
            }
        }
        return -1
    }

    /** Dispatch every complete JSON object buffered from the tunnel. */
    private fun drainMgJson(conn: ConnState) {
        while (true) {
            val buf = conn.mgJsonBuf.toByteArray()
            if (buf.isEmpty()) return
            val end = jsonObjectEnd(buf)
            if (end < 0) {
                log("mg tunnel: JSON incomplete (${buf.size} bytes buffered; waiting for more writes)")
                return
            }
            val msg = buf.copyOfRange(0, end)
            val rest = buf.copyOfRange(end, buf.size)
            conn.mgJsonBuf.reset()
            if (rest.isNotEmpty()) conn.mgJsonBuf.write(rest)
            log("mg tunnel: JSON message complete (${msg.size} bytes)")
            dispatchMessage(conn, msg, LinkTransport.MG)
            if (rest.isEmpty()) return
        }
    }

    private fun dispatchMessage(conn: ConnState, data: ByteArray, transport: LinkTransport) {
        // This connection carries the Link pairing conversation now.
        conn.hadLinkTraffic = true
        // Record 83 #12: only a still-registered connection
        // of the live run becomes pairingConn — a write task
        // that obtained its conn before teardown must not
        // leave a zombie ref behind after the destroy
        // cleared it. (Processing the already-received
        // message itself continues, as before.)
        synchronized(bleLifecycleLock) {
            if (bleGate.serverOpen &&
                synchronized(conns) { conns[conn.address] === conn }
            ) {
                pairingConn = conn
            }
        }
        // Latch the conversation's transport for this connection: the
        // first Link message decides, and replies never switch bearers
        // mid-connection (a message on the other bearer is still served —
        // the state machine is one — but answered on the latched one).
        val latched = conn.linkTransport
        if (latched == null) {
            conn.linkTransport = transport
            log("link transport latched for this connection: $transport")
        } else if (latched != transport) {
            log("link message arrived on $transport; replies stay on latched $latched (no mixing)")
        }
        val text = try {
            String(data, Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
        log("RX message (${data.size} bytes): $text")
        val action = try {
            JSONObject(text).optString("action", "")
        } catch (e: Exception) {
            ""
        }
        when {
            // Public metadata, answered in plaintext at any time (the app
            // re-reads it when it restarts a handshake on the same connection).
            action == "get_device_info" -> {
                val info = buildDeviceInfo()
                log("TX device_info: $info")
                sendChunked(conn, info.toByteArray(Charsets.UTF_8))
            }
            action == "get_version" && !plaintextBlocked -> {
                val s = "version:$VERSION"
                log("TX status: $s")
                sendRawStatus(conn, s)
            }
            action == "pairing_client_hello" -> handleClientHello(conn, text)
            action == "pairing_encrypted" -> handleEncrypted(conn, text)
            plaintextBlocked -> log("plaintext action=$action ignored after pairing started")
            action in SENSITIVE_ACTIONS -> {
                log("plaintext sensitive action=$action refused: encryption required")
                sendStatus(conn, "error_encryption_required")
            }
            action == "" -> log("message has no action / not JSON; logged only")
            else -> log("OBSERVED action=$action (no response)")
        }
    }

    private fun handleClientHello(conn: ConnState, text: String) {
        try {
            val ready = pairing.handleClientHello(text)
            plaintextBlocked = true
            log("TX pairing_ready: $ready")
            sendChunked(conn, ready.toByteArray(Charsets.UTF_8))
            updateStatus("pairing: hello accepted; waiting for client_finished")
        } catch (e: PairingException) {
            log("pairing: client_hello refused: ${e.status}")
            sendStatus(conn, e.status)
        }
    }

    private fun handleEncrypted(conn: ConnState, text: String) {
        val plain = try {
            pairing.decrypt(text)
        } catch (e: PairingException) {
            log("pairing: decrypt failed: ${e.status}")
            sendStatus(conn, e.status)
            delayedDisconnect(conn)
            return
        }
        dispatchDecrypted(conn, plain)
    }

    private fun dispatchDecrypted(conn: ConnState, plain: String) {
        val obj = try {
            MiniJson.parseObject(plain)
        } catch (e: Exception) {
            null
        }
        val action = obj?.get("action") as? String ?: ""
        // Never log decrypted contents: actions and field names only.
        log("RX decrypted action=$action fields=${obj?.keys}")
        when {
            action == "pairing_client_finished" -> {
                if (pairing.handleClientFinished(plain)) {
                    // Emit the prompt before arming the button, as app.c does:
                    // an early press must not overtake the confirm_required record.
                    sendStatus(conn, "confirm_required")
                    pairing.armConfirmation()
                    updateStatus("pairing: press the Atom PTT key to confirm")
                    refreshConfirmUi()
                    log("pairing: confirm_required sent; PTT armed")
                } else {
                    log("pairing: client_finished rejected")
                    sendStatus(conn, "error_pairing_decrypt")
                    delayedDisconnect(conn)
                }
            }
            // The confirmation gate precedes every sensitive action
            // (ble_setup.py's dispatch order): an unconfirmed client
            // hears error_pairing_confirm_required and nothing else —
            // an unpair must not wipe the stored credentials first, and
            // a provision_v2 must not reach payload validation first.
            action in SENSITIVE_ACTIONS && !pairing.confirmed ->
                sendStatus(conn, "error_pairing_confirm_required")
            action == "wifi_scan" -> handleWifiScan(conn)
            action == "provision_v2" && obj != null -> handleProvision(conn, obj)
            action == "unpair" -> {
                log("pairing: unpair received; clearing stored credentials")
                clearStoredCredentials()
                stopWifiSessionAfterForget()
                invalidateProofsOnAllConns("unpair")
                pairing.reset()
                plaintextBlocked = false
                refreshConfirmUi()
                updateStatus("unpaired")
                refreshAdvertising()
            }
            else -> sendStatus(conn, "error_unknown_action")
        }
    }

    /**
     * wifi_scan: the dummy current-connection entry first (Linux
     * network.py current_connection_entry; an empty list stalls
     * the app's Wi-Fi picker, 025-REF-IOS-LINUX.md), then real
     * SSIDs from Android's cached scan results (0.10.1 user
     * request), shaped like esp32 send_cached_scan_to_client
     * {ssid,rssi,secure} and capped at its MAX_SCAN_RESULTS.
     * Cached results only — no startScan on the pairing path
     * (throttling, latency); a refresh is triggered after the
     * reply and at service start. Without location permission /
     * location services the cache is empty and this degrades to
     * the dummy-only answer. Counts only in the log, never SSID
     * values (they are the user's home network names).
     */
    private fun handleWifiScan(conn: ConnState) {
        val raw = cachedWifiScanResults()
        val entries = WifiScanPolicy.shape(WIFI_CURRENT_CONNECTION_LABEL, raw)
        val reply = MiniJson.stringify(
            linkedMapOf<String, Any?>(
                "type" to "wifi_scan_result",
                "networks" to entries.map { e ->
                    linkedMapOf<String, Any?>(
                        "ssid" to e.ssid,
                        "rssi" to e.rssi,
                        "secure" to e.secure
                    )
                }
            )
        )
        val envelope = pairing.encryptJson(reply)
        if (envelope == null) {
            log("wifi_scan refused: no live pairing session")
            sendStatus(conn, "error_encryption_required")
            return
        }
        log(
            "TX wifi_scan_result (cached=${raw.size}, " +
                "returned=${entries.size} incl. dummy)"
        )
        sendChunked(conn, envelope.toByteArray(Charsets.UTF_8))
        triggerWifiScan("wifi_scan reply")
    }

    /** Android's cached scan results; empty when unavailable. */
    private fun cachedWifiScanResults(): List<WifiScanPolicy.Raw> {
        return try {
            val wm = appContext.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val results = wm.scanResults ?: return emptyList()
            results.map {
                WifiScanPolicy.Raw(
                    ssid = it.SSID ?: "",
                    rssi = it.level,
                    capabilities = it.capabilities ?: ""
                )
            }
        } catch (e: Exception) {
            // SecurityException without location permission, etc.
            log("wifi_scan: cached results unavailable (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /**
     * Ask Android to refresh its scan cache (results are read
     * later, from cache). Best-effort: startScan is throttled
     * and needs CHANGE_WIFI_STATE + location permission.
     */
    private fun triggerWifiScan(reason: String) {
        try {
            val wm = appContext.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val started = wm.startScan()
            log("wifi_scan: cache refresh requested ($reason, accepted=$started)")
        } catch (e: Exception) {
            log("wifi_scan: cache refresh failed ($reason, ${e.javaClass.simpleName})")
        }
    }

    /**
     * Is Android on a Wi-Fi network? ConnectivityManager, not the
     * SSID string (review #10): with location services off,
     * connectionInfo.ssid reads "<unknown ssid>" on Android 9 and
     * the session start was refused while plainly online. The
     * SSID string is still what wifiJoinAcceptable compares.
     */
    private fun isOnWifiNetwork(): Boolean {
        if (synchronized(wifiNetworks) { wifiNetworks.isNotEmpty() }) return true
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (e: Exception) {
            false
        }
    }

    /** SSID of the Wi-Fi network Android is on now, or null. */
    private fun currentWifiSsid(): String? {
        return try {
            val wm = appContext.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo ?: return null
            if (info.networkId == -1) return null
            val ssid = info.ssid?.trim('"') ?: return null
            ssid.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
        } catch (e: Exception) {
            log("wifi: current SSID unreadable (${e.message})")
            null
        }
    }

    private fun handleProvision(conn: ConnState, obj: Map<String, Any?>) {
        val ssid = obj["ssid"] as? String
        val password = obj["password"] as? String
        val auth = obj["auth"] as? String
        val accessToken = obj["access_token"] as? String
        val refreshToken = obj["refresh_token"] as? String
        val tokenType = obj["token_type"] as? String
        val tokensOk = !accessToken.isNullOrEmpty() && !refreshToken.isNullOrEmpty() &&
            tokenType == "device"
        // wifi is "optional" since W0 (0.7.0): both ssid and password
        // absent/empty is token-only provisioning; a nonempty ssid runs
        // the Wi-Fi flow (protocols/README.md). Values are never
        // logged, only presence/lengths and the auth kind name.
        val tokenOnly = (ssid == null || ssid.isEmpty()) && (password == null || password.isEmpty())
        when {
            !tokensOk -> {
                log(
                    "provision_v2 refused: credentials missing/invalid " +
                        "(token_type=$tokenType, access present=${!accessToken.isNullOrEmpty()}, " +
                        "refresh present=${!refreshToken.isNullOrEmpty()})"
                )
                sendStatus(conn, "error_missing_credentials")
            }
            !pairing.markProvisioning() -> {
                log("provision_v2 refused: session not confirmed (state=${pairing.state})")
                sendStatus(conn, "error_pairing_confirm_required")
            }
            ssid.isNullOrEmpty() && !password.isNullOrEmpty() -> {
                // Password without an SSID names no network; the
                // old shape fell into wifiJoinAcceptable(ssid!!)
                // and threw NPE (review #11). Retryable, like a
                // wifi_failed join.
                log(
                    "provision_v2 Wi-Fi flow: password without ssid " +
                        "(password len=${password.length}); wifi_failed"
                )
                sendStatus(conn, "wifi_connecting")
                sendStatus(conn, "wifi_failed")
                updateStatus("setup: Wi-Fi join failed; waiting for retry")
            }
            !tokenOnly && !wifiJoinAcceptable(conn, ssid!!, password ?: "", auth) -> {
                // wifi_connecting/wifi_failed already sent; nothing is
                // stored and the session may retry (markProvisioning
                // accepts PROVISIONING again until a commit).
                updateStatus("setup: Wi-Fi join failed; waiting for retry")
            }
            else -> {
                storeCredentials(obj)
                pairing.markProvisionCommitted()
                // The commit replaced the token pair and K: proofs made
                // with the old K on live connections stop counting
                // (protocols/README), so every live connection forgets
                // its matched proof and sealed session now.
                invalidateProofsOnAllConns("provision_v2 committed")
                // Not part of the reference flow (the sdk_token normally rides
                // device -> app on pairing_confirmed), but if the app sends
                // one, keep it like any other credential: value never logged.
                (obj["sdk_token"] as? String)?.takeIf { it.isNotEmpty() }
                    ?.let { storeSdkToken(it, "provision_v2") }
                log(
                    "provision_v2 accepted: credentials stored " +
                        "(access_token len=${accessToken!!.length}, " +
                        "refresh_token len=${refreshToken!!.length}, " +
                        "ssid len=${ssid?.length ?: 0}, " +
                        "password len=${password?.length ?: 0}, auth=$auth, " +
                        "device_key fields present=${obj.containsKey("device_key")})"
                )
                sendStatus(conn, "auth_ok")
                updateStatus("setup complete (provisioned)")
                refreshPttState()
                // W1: with Wi-Fi provisioned and Android online, bring
                // the Noise session up right away (own thread; BLE
                // setup continues unaffected).
                if (!ssid.isNullOrEmpty()) {
                    startWifiSession("provision_v2 committed")
                }
                // Set up now. Freeze rule (0.3.6): do NOT touch
                // advertising here at all — no restart, no added set,
                // no data update. The phone is about to reconnect (CDM)
                // to the address it recorded during this very pairing,
                // and any advertising change can re-roll that address.
                onBecameSetUpDuringRun("provision_v2 accepted")
            }
        }
    }

    /**
     * W0 Wi-Fi flow: wifi_connecting, then wifi_connected only when
     * Android is already on the provisioned SSID (or the dummy
     * current-connection label was picked while online); otherwise
     * wifi_failed. Deliberately no WifiManager join attempt in the
     * spike: re-associating the user's phone-grade Wi-Fi stack from a
     * setup handler is the risky part, and W0 only has to prove the
     * app offers SSID entry and delivers the fields. Auth-kind
     * mismatches answer wifi_failed/unsupported_security per
     * protocols/README.md; a not-currently-joined SSID answers plain
     * wifi_failed (no reason: none of the spec's reasons honestly
     * describes "not joined, join not attempted").
     */
    private fun wifiJoinAcceptable(
        conn: ConnState, ssid: String, password: String, auth: String?
    ): Boolean {
        log(
            "provision_v2 Wi-Fi flow: ssid len=${ssid.length}, " +
                "password len=${password.length}, auth=$auth"
        )
        sendStatus(conn, "wifi_connecting")
        val authOk = when (auth) {
            null -> true
            "open" -> password.isEmpty()
            "psk", "sae" -> password.isNotEmpty()
            else -> false
        }
        if (!authOk) {
            log("wifi: auth kind/password mismatch; wifi_failed")
            sendStatus(conn, "wifi_failed", "unsupported_security")
            return false
        }
        val current = currentWifiSsid()
        val joined = current != null &&
            (ssid == current || ssid == WIFI_CURRENT_CONNECTION_LABEL)
        return if (joined) {
            log("wifi: already on the provisioned network; wifi_connected")
            sendStatus(conn, "wifi_connected")
            true
        } else {
            log("wifi: not on the provisioned network (current present=${current != null}); wifi_failed")
            sendStatus(conn, "wifi_failed")
            false
        }
    }

    private fun storeCredentials(obj: Map<String, Any?>) {
        val edit = pairingPrefs().edit()
        edit.putString("access_token", obj["access_token"] as? String)
        edit.putString("refresh_token", obj["refresh_token"] as? String)
        edit.putString("username", obj["username"] as? String ?: "")
        edit.putString("api_url", obj["api_url"] as? String ?: "")
        edit.putString("api_url_v2", obj["api_url_v2"] as? String ?: "")
        edit.putString("noise_host", obj["noise_host"] as? String ?: "")
        edit.putString("preferred_vm_id", obj["preferred_vm_id"] as? String ?: "")
        // W0: Wi-Fi credentials for W1, stored with the token pair.
        // Token-only provisioning clears any earlier network (the
        // setup skipped Wi-Fi; a stale SSID must not survive it).
        val wifiSsid = obj["ssid"] as? String
        if (!wifiSsid.isNullOrEmpty()) {
            edit.putString("wifi_ssid", wifiSsid)
            edit.putString("wifi_password", obj["password"] as? String ?: "")
            edit.putString("wifi_auth", obj["auth"] as? String ?: "")
        } else {
            edit.remove("wifi_ssid")
            edit.remove("wifi_password")
            edit.remove("wifi_auth")
        }
        edit.remove("access_expires_at")
        // W4 token reconciliation: a fresh commit supersedes any
        // Wi-Fi-rotated pair from a previous setup. wifi_* outrank
        // the provisioned pair in the Wi-Fi config lookup, so
        // leaving them would keep the session on the old account's
        // tokens; cleared, the lookup falls back to the pair just
        // committed. (A live session keeps its socket until it
        // drops; the next attempt reads the new pair.)
        for (key in W4Policy.WIFI_TOKEN_KEYS) edit.remove(key)
        // A setup commit derives the token proof key K from the access
        // token it provisioned and freezes it (mgcommands.h, Token proof);
        // credentials_update refreshes never re-derive it.
        (obj["access_token"] as? String)?.takeIf { it.isNotEmpty() }?.let { token ->
            val k = MgCrypto.proofKey(token, nodeId)
            edit.putString(
                "proof_key_b64",
                android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP)
            )
        }
        edit.putBoolean("paired", true)
        edit.putLong("paired_at_ms", System.currentTimeMillis())
        edit.apply()
    }

    /**
     * protocols/README: once a provision_v2 commits — and likewise when
     * an unpair wipes the pair — "a token proof made with the old K on a
     * live musegadgets connection no longer counts". Rewriting the
     * stored K in prefs is not enough: each live connection's
     * MgConnection keeps its own matched proof and the sealed session
     * built on it, so reset them all. (A session credentials_update is
     * NOT a commit and never triggers this: K is frozen at setup.)
     */
    private fun invalidateProofsOnAllConns(why: String) {
        val live = synchronized(conns) { conns.values.toList() }
        for (c in live) c.mg.resetProofAndSession()
        if (live.isNotEmpty()) {
            log("mg: proof/session invalidated on ${live.size} live connection(s) ($why)")
        }
    }

    private fun clearStoredCredentials() {
        val edit = pairingPrefs().edit()
        // The sdk_token is the device's own setup credential and survives an
        // unpair (as on the Linux client); the issued token pair and the
        // proof key K do not.
        for (key in listOf(
            "access_token", "refresh_token", "username", "api_url",
            "api_url_v2", "noise_host", "preferred_vm_id", "paired", "paired_at_ms",
            "access_expires_at", "proof_key_b64",
            "wifi_ssid", "wifi_password", "wifi_auth"
        ) + W4Policy.WIFI_TOKEN_KEYS) {
            // W4: wifi_* rotated tokens go too — left behind, a
            // forgotten gadget stayed credentialed on Wi-Fi and a
            // later re-setup inherited the old pair (see
            // storeCredentials).
            edit.remove(key)
        }
        edit.apply()
    }

    /**
     * Send a protocol status the way the reference does: sealed as an
     * encrypted record while a session lives; as a raw plaintext string only
     * for the small plaintext set while no session has started; otherwise
     * suppressed (the phone then learns from the disconnect that follows).
     */
    private fun sendStatus(conn: ConnState, status: String, reason: String? = null) {
        val envelope = pairing.encryptStatus(status, reason)
        if (envelope != null) {
            log("TX encrypted status: $status")
            sendChunked(conn, envelope.toByteArray(Charsets.UTF_8))
            return
        }
        if (plaintextBlocked || status !in PLAINTEXT_STATUSES) {
            log("TX status suppressed: $status")
            return
        }
        log("TX plaintext status: $status")
        sendRawStatus(conn, status)
    }

    private fun delayedDisconnect(conn: ConnState) {
        executeWorker {
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                return@executeWorker
            }
            try {
                gattServer?.cancelConnection(conn.device) // snapshot via @Volatile
                log("disconnected the pairing session after an error")
            } catch (e: Exception) {
                log("cancelConnection failed: ${e.message}")
            }
        }
    }

    private fun buildDeviceInfo(): String {
        // Shape mirrors the ESP32 reference implementation exactly
        // (esp32/main/app.c on_get_device_info + link_pairing.c
        // link_pairing_add_device_info), which protocols/README.md names as
        // the reference for Gadget setup over Muse Link. The Linux client
        // (ble_setup.py device_info + pairing.py device_info) agrees on the
        // shared fields. Field order follows the ESP32 construction.
        //
        // M0's first build sent "pairing_version" / "pairing_model" /
        // "pairing_suite" and omitted device_id, mac, pairing_auth_epoch and
        // firmware_version; the Muse app then never advanced past
        // get_device_info (see 002-M1-DEBUG.md). The correct pairing-version
        // field is "pairing_protocol".
        val obj = JSONObject()
        obj.put("type", "device_info")
        obj.put("node_id", nodeId)
        obj.put("version", VERSION)
        obj.put("device_id", deviceId)
        obj.put("mac", macAddress)
        obj.put("model", "hatch_link")
        obj.put("pairing_protocol", 5)
        obj.put("pairing_auth", "none")
        obj.put("pairing_auth_epoch", 0)
        obj.put("pairing_policy", "confirm_press")
        obj.put("firmware_version", VERSION)
        // W0 spike (0.7.0): declare Wi-Fi so the app offers SSID
        // entry during setup (protocols/README.md device_info;
        // ESP32 Wi-Fi boards with musegadgets send "optional" plus
        // the wifi_auth kinds provision_v2's auth may take).
        obj.put("wifi", "optional")
        obj.put("wifi_auth", JSONArray(listOf("open", "psk", "sae")))
        obj.put("mgcommands", 1)
        obj.put("build_sha", "")
        return obj.toString()
    }

    // ------------------------------------------------------------------ TX path

    private fun sendRawStatus(conn: ConnState, text: String) {
        if (conn.linkTransport == LinkTransport.MG) {
            // Tunneled conversation: the raw status rides Data instead.
            val ch = dataChar ?: return
            if (!conn.dataSubscribed) { log("mg tunnel TX status skipped: Data not subscribed"); return }
            val (ok, _) = notifyOne(conn, ch, text.toByteArray(Charsets.UTF_8))
            log("mg tunnel TX raw status sent ok=$ok")
            return
        }
        val tx = txChar ?: return
        if (!conn.subscribed) { log("TX status skipped: not subscribed"); return }
        // Raw (unpaced) as before, but through fireNotify so it is
        // counted in the outstanding total a paced send drains on.
        val ok = fireNotify(conn, tx, text.toByteArray(Charsets.UTF_8))
        log("TX raw status sent ok=$ok")
    }

    /**
     * A Link-protocol payload out. On the Link bearer this is the framed
     * send it always was; on the MG tunnel the payload goes to Data
     * notifications as raw JSON in ONE notification when it fits the
     * link maximum, with the [0xFE] chunk framing only as the fallback
     * for oversize payloads (pairing records are small; the fallback is
     * expected to stay unused, and logs loudly when it is not).
     */
    private fun sendChunked(conn: ConnState, data: ByteArray) {
        if (conn.linkTransport == LinkTransport.MG) {
            val ch = dataChar ?: return
            if (!conn.dataSubscribed) { log("mg tunnel TX skipped: Data not subscribed"); return }
            val maxSingle = minOf(conn.mtu - 3, 512)
            if (data.size <= maxSingle) {
                val (ok, _) = notifyOne(conn, ch, data)
                log("mg tunnel TX raw (${data.size} bytes) ok=$ok")
                return
            }
            log(
                "mg tunnel TX: ${data.size} bytes over one notification " +
                    "($maxSingle); falling back to [0xFE] chunk framing on Data"
            )
            sendFramedPackets(conn, data, ch, "mg tunnel TX")
            return
        }
        val tx = txChar ?: return
        if (!conn.subscribed) { log("TX chunked skipped: not subscribed"); return }
        sendFramedPackets(conn, data, tx, "TX")
    }

    /** The [0xFE, idx, total] packetization onto one notify characteristic. */
    private fun sendFramedPackets(
        conn: ConnState, data: ByteArray, ch: BluetoothGattCharacteristic, label: String
    ) {
        var usable = minOf(conn.mtu - 3, MAX_NOTIFY_CHUNK) - CHUNK_HEADER_BYTES
        if (usable <= 0) usable = 17
        val total = if (data.isEmpty()) 1 else (data.size + usable - 1) / usable
        log("$label chunked ${data.size} bytes -> $total chunks (mtu=${conn.mtu}, $usable/chunk)")
        for (i in 0 until total) {
            val off = i * usable
            val flen = minOf(usable, data.size - off).coerceAtLeast(0)
            val packet = ByteArray(CHUNK_HEADER_BYTES + flen)
            packet[0] = CHUNK_MAGIC.toByte()
            packet[1] = i.toByte()
            packet[2] = total.toByte()
            System.arraycopy(data, off, packet, CHUNK_HEADER_BYTES, flen)
            val (ok, cbStatus) = notifyOne(conn, ch, packet)
            if (!ok) { log("$label chunk $i/$total notify failed"); return }
            log(
                "$label chunk $i/$total (${packet.size}B) ok=true " +
                    "cb=${if (cbStatus >= 0) "status=$cbStatus" else "TIMEOUT"}"
            )
            if (i + 1 < total) {
                try { Thread.sleep(50) } catch (e: InterruptedException) { return }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun toHex(data: ByteArray): String {
        val sb = StringBuilder()
        for (b in data) sb.append("%02x".format(b))
        return sb.toString()
    }

    private fun toAscii(data: ByteArray): String {
        val sb = StringBuilder()
        for (b in data) {
            val c = b.toInt() and 0xFF
            sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
        }
        return sb.toString()
    }
}
