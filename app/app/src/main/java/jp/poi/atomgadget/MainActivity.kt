package jp.poi.atomgadget

import android.Manifest
import android.app.Activity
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
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

/**
 * M1: advertise as a Muse Gadget (Link setup), expose the Muse Link setup
 * GATT service, and run the community pairing v5 handshake (Pairing.kt):
 * pairing_client_hello -> pairing_ready, encrypted pairing_client_finished,
 * a physical PTT-key press (or screen tap) as the confirmation, encrypted
 * pairing_confirmed, then token-only provision_v2 -> auth_ok.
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
 * M2-ADDR.md.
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
 * which re-reads isSetUp()). See M2-FAST.md.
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
 * it during that run. See M2-FREEZE.md.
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
 * Binary mg commands on Control are untouched. See M2-TUNNEL.md.
 *
 * M2 back half (0.4.0): the VM session payload runs end to end
 * (MgProtocol.kt: POST /link-control + link.register on state open,
 * link.invoke answered with link.result), the PTT key opens a session
 * and signals its turn ([gesture] + change_data_type; the SBC audio
 * frames themselves are not encoded yet — no SBC encoder is available
 * to this build, see M2-SESSION.md), and all per-connection state
 * (subscriptions, MTU, the mg session object, the tunnel latch and
 * reassemblers) now lives in a ConnState keyed by device address. In
 * the 22:02 run the setup connection's late DISCONNECTED callback
 * landed after the operational connection's CONNECTED and wiped the
 * single global state, so the app's "Enable push-to-talk" and
 * "Device session hello" Control writes died with "no connection
 * state"; a disconnect now removes only its own connection's state,
 * and a write for a device whose CONNECTED callback was missed still
 * gets a state on demand instead of being dropped. See M2-SESSION.md.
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
 * and contents are unchanged. See M2-GATT.md.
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
class MainActivity : Activity() {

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
        private const val VERSION = "0.4.3-m2-probe"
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
        private const val REQ_ENABLE_BT = 2
    }

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var confirmButton: Button
    private lateinit var tokenStateView: TextView
    private lateinit var tokenInput: EditText
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var pairing: PairingSession
    @Volatile private var plaintextBlocked = false

    private var bluetoothManager: BluetoothManager? = null
    private var adapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    // Sequential GATT table build (0.3.7): services are queued here in
    // order and added one at a time, chained from onServiceAdded; the
    // table is final (and advertising may start) only when the queue
    // drains. See M2-GATT.md.
    private var gattServiceQueue: List<Pair<String, BluetoothGattService>> = emptyList()
    @Volatile private var gattServiceIndex = 0
    @Volatile private var gattTableReady = false
    private var txChar: BluetoothGattCharacteristic? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null
    private var nusTxChar: BluetoothGattCharacteristic? = null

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

    /** The state for [device], created on demand (see ConnState). */
    private fun connFor(device: BluetoothDevice): ConnState {
        val addr = device.address
        synchronized(conns) {
            conns[addr]?.let { return it }
            val conn = ConnState(device)
            conns[addr] = conn
            return conn
        }
    }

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
    // chosen by the Bluetooth stack, not by apps. See M2-ADDR.md.)

    // TX flow control: sendChunked waits for onNotificationSent per chunk so
    // a fast burst cannot silently overrun the stack's notification queue
    // (a dropped middle chunk makes the peer's reassembly hang forever,
    // which is indistinguishable from a validation abort on its side).
    @Volatile private var notifyLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var lastNotifyStatus: Int = -1

    private lateinit var suffix: String          // 6 uppercase hex, stable per install
    private val deviceName: String get() = "MuseGadget-$suffix"
    private val nodeId: String get() = "gadget-" + suffix.lowercase(Locale.US)

    // Synthetic persistent MAC, in the spirit of the Linux client's generated
    // identity (identity.py generates and stores a MAC). Android 9 will not
    // reveal the real Bluetooth address to apps. The format must match the
    // references exactly: lowercase hex, colon-separated (identity.py
    // validates its stored MAC against [0-9a-f]{2}(:[0-9a-f]{2}){5} and
    // esp32 identity.c formats s_mac with %02x). An earlier build used
    // uppercase ("02:00:5A:F1:11:26"), which no reference ever emits; the
    // Muse app plausibly rejects it when validating pairing_ready
    // (see M1-DEBUG2.md). The last three bytes are the identity suffix, so
    // mac-without-colons ends with the six hex digits of node_id, digit for
    // digit including case, as the apps expect (linux/AGENTS.md, "Pairing").
    private val macAddress: String
        get() = "02:00:5a:" + suffix.lowercase(Locale.US).chunked(2).joinToString(":")
    private val deviceId: String get() = "hatch-link:$macAddress"

    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        suffix = loadOrCreateSuffix()
        buildUi()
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
        registerReceiver(pttReceiver, IntentFilter().apply {
            addAction("android.intent.action.PTT.down")
            addAction("android.intent.action.PTT.up")
        })
        log("app started; identity suffix=$suffix name=$deviceName node=$nodeId")
        log("device identity: device_id=$deviceId mac=$macAddress")
        log("device_info payload: ${buildDeviceInfo()}")
        refreshTokenState()
        log("PTT receiver registered (PTT.down confirms a pairing prompt)")
        worker.execute { cryptoSelfTest() }

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            log("requesting ACCESS_FINE_LOCATION")
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
        } else {
            startBle()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            log("location permission granted=$granted")
            startBle()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT) {
            log("bluetooth enable result=$resultCode")
            if (resultCode == RESULT_OK) startBle()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(pttReceiver) } catch (e: Exception) { /* ignore */ }
        stopAllAdvertising()
        advScheduler.shutdownNow()
        try { gattServer?.close() } catch (e: Exception) { /* ignore */ }
        worker.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Atom Gadget M2"
            textSize = 20f
        }
        statusView = TextView(this).apply { textSize = 15f }
        logView = TextView(this).apply { textSize = 12f }
        root.addView(title)
        root.addView(statusView)
        confirmButton = Button(this).apply {
            text = "ペアリングを承認（PTTの代替）"
            isEnabled = false
            // doConfirm sends (sendChunked -> notifyOne waits on a latch
            // and sleeps between chunks); it must not run on the UI
            // thread, and it must not race the PTT path's use of the
            // shared notify latch — hence the worker, like the PTT path.
            setOnClickListener { worker.execute { doConfirm("screen tap") } }
        }
        root.addView(confirmButton)
        tokenStateView = TextView(this).apply { textSize = 13f }
        root.addView(tokenStateView)
        tokenInput = EditText(this).apply {
            hint = "SDK token (mgst_...)"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(tokenInput)
        val saveToken = Button(this).apply {
            text = "SDKトークンを保存"
            setOnClickListener {
                val value = tokenInput.text.toString().trim()
                if (value.isNotEmpty()) {
                    storeSdkToken(value, "manual entry")
                    tokenInput.text.clear()
                } else {
                    log("sdk token save ignored: empty input")
                }
            }
        }
        root.addView(saveToken)
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        setContentView(root)
        updateStatus("starting")
    }

    private fun pairingPrefs() = getSharedPreferences("pairing", Context.MODE_PRIVATE)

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
        runOnUiThread {
            tokenStateView.text =
                if (token.isNullOrEmpty()) "SDK token: not set"
                else "SDK token: set (len=${token.length})"
        }
    }

    private fun refreshConfirmUi() {
        val awaiting = pairing.awaitingConfirmation
        runOnUiThread { confirmButton.isEnabled = awaiting }
    }

    private fun storeSdkToken(value: String, source: String) {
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
                    if (pairing.awaitingConfirmation) {
                        worker.execute { doConfirm("PTT key") }
                    } else if (isSetUp()) {
                        worker.execute {
                            val conn = activeConn
                            if (conn == null) {
                                log("PTT down: no live connection; the press is not signalled")
                            } else {
                                conn.mg.pttDown()
                            }
                        }
                    }
                }
                "android.intent.action.PTT.up" -> {
                    log("PTT up broadcast received")
                    if (!pairing.awaitingConfirmation && isSetUp()) {
                        worker.execute { activeConn?.mg?.pttUp() }
                    }
                }
            }
        }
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
        runOnUiThread { statusView.text = "name: $deviceName\nnode: $nodeId\nstatus: $text" }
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
        runOnUiThread {
            logView.text = synchronized(logLines) { logLines.joinToString("\n") }
        }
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
        val v = getSharedPreferences("mg_settings", Context.MODE_PRIVATE).getInt("audio_codec", -1)
        return if (v >= 0) v else null
    }

    private fun mgSettingSet(id: Int, value: Int) {
        if (id != MgConnection.SET_AUDIO_CODEC) return
        getSharedPreferences("mg_settings", Context.MODE_PRIVATE).edit()
            .putInt("audio_codec", value).apply()
    }

    /** The link.register document this Atom sends when a VM session opens. */
    private fun mgRegisterMessage(): Map<String, Any?> = linkedMapOf(
        "type" to "req",
        "id" to "reg-1",
        "method" to "link.register",
        "params" to linkedMapOf(
            "node_id" to nodeId,
            "display_name" to deviceName,
            "platform" to "android",
            "version" to VERSION,
            "device_family" to "gadget",
            "model_id" to "atom",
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
                )
            )
        )
    )

    /**
     * Answers a link.invoke for the commands mgRegisterMessage declares
     * (the invoke handler receives the command name, as the reference's
     * TEST_PAYLOADS lookup does). display.card is acknowledged and
     * logged for now (rendering the card lands in M3); device.health
     * reports the battery level.
     */
    private fun mgInvoke(name: String): Any? = when (name) {
        "display.card" -> {
            log("mg: display.card invoked (rendering lands in M3)")
            updateStatus("display.card invoked")
            linkedMapOf("shown" to true)
        }
        "device.health" -> linkedMapOf(
            "battery" to currentBatteryLevel(), "overall" to "ok"
        )
        else -> null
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
            refreshAdvertising()
            updateStatus("credentials cleared (forget)")
        },
        settingGet = { id -> mgSettingGet(id) },
        settingSet = { id, v -> mgSettingSet(id, v) },
        log = { msg -> log(msg) },
        registerMessage = { mgRegisterMessage() },
        invokeHandler = { name -> mgInvoke(name) }
    )

    /**
     * One notification on [ch], paced by onNotificationSent so a fast
     * burst cannot silently overrun the stack's notification queue.
     * Returns (stack accepted the notify, callback status): the status
     * is -1 when the callback never arrived within the wait.
     */
    private fun notifyOne(
        conn: ConnState, ch: BluetoothGattCharacteristic, packet: ByteArray
    ): Pair<Boolean, Int> {
        val server = gattServer ?: return false to -1
        ch.value = packet
        val latch = java.util.concurrent.CountDownLatch(1)
        notifyLatch = latch
        lastNotifyStatus = -1
        val ok = server.notifyCharacteristicChanged(conn.device, ch, false)
        if (!ok) {
            notifyLatch = null
            return false to -1
        }
        val arrived = try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            false
        }
        notifyLatch = null
        return true to if (arrived) lastNotifyStatus else -1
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

    // ------------------------------------------------------------------ identity

    private fun loadOrCreateSuffix(): String {
        val prefs = getSharedPreferences("identity", Context.MODE_PRIVATE)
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
        // identity; see M2-IDENTITY.md.)
        val bytes = ByteArray(3).also { SecureRandom().nextBytes(it) }
        val s = bytes.joinToString("") { "%02X".format(it) }
        prefs.edit().putString("suffix", s).apply()
        // No log() here: loadOrCreateSuffix runs before buildUi(), and log()
        // touches the (lateinit) log view. The value is visible in the
        // "app started; identity suffix=..." line logged right after.
        return s
    }

    // ------------------------------------------------------------------ BLE setup

    private fun startBle() {
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bluetoothManager?.adapter
        val ad = adapter
        if (ad == null) {
            log("ERROR: no Bluetooth adapter")
            updateStatus("no adapter")
            return
        }
        if (!ad.isEnabled) {
            log("bluetooth is off; asking to enable")
            updateStatus("bluetooth off")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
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

    private fun openGattServer() {
        val mgr = bluetoothManager ?: return
        val server = mgr.openGattServer(this, gattCallback)
        gattServer = server
        if (server == null) {
            log("ERROR: openGattServer returned null")
            return
        }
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
        // MG Control CCCD write ("no desc for handle 49"); see M2-GATT.md.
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
    private fun addNextGattService() {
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
            addNextGattService()
        }
    }

    private fun currentBatteryLevel(): Int {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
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
    // observed externally (nRF Connect) — see M2-ADDR.md.
    private fun makeAdvSetCallback(label: String, isLink: Boolean) =
        object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int
            ) {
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

            override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
                if (isLink) linkSetRunning = false else mgSetRunning = false
                log("ADVSET stopped ($label)")
            }
        }

    private val advSetLinkCallback = makeAdvSetCallback("link turn", true)
    private val advSetMgCallback = makeAdvSetCallback("musegadgets turn", false)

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

    private fun startAdvTurn(link: Boolean) {
        val adv = advertiser ?: return
        val setUp = advModeSetUp == true
        log("ADV: start requested (${if (link) "link" else "musegadgets"} set)")
        try {
            if (link) {
                adv.startAdvertisingSet(
                    advSetParams(), linkAdvData(setUp), scanResponseData(),
                    null, null, advSetLinkCallback
                )
            } else {
                adv.startAdvertisingSet(
                    advSetParams(), mgAdvData(), scanResponseData(),
                    null, null, advSetMgCallback
                )
            }
        } catch (e: Exception) {
            log("startAdvertisingSet (${if (link) "link" else "mg"} turn) failed: ${e.message}")
        }
    }

    private fun stopAllAdvertising() {
        advGeneration++
        log("ADV: stopAllAdvertising (linkRunning=$linkSetRunning mgRunning=$mgSetRunning)")
        val adv = advertiser ?: adapter?.bluetoothLeAdvertiser ?: return
        try { adv.stopAdvertisingSet(advSetLinkCallback) } catch (e: Exception) { /* ignore */ }
        try { adv.stopAdvertisingSet(advSetMgCallback) } catch (e: Exception) { /* ignore */ }
    }

    /** One rotation step: end the current turn, start the other payload's. */
    private fun flipAdvTurn(gen: Int) {
        if (gen != advGeneration || advModeSetUp != true) return
        val adv = advertiser ?: return
        val nextLink = !advTurnLink
        log("ADV: rotation flip (${if (advTurnLink) "link" else "musegadgets"} -> ${if (nextLink) "link" else "musegadgets"})")
        try {
            adv.stopAdvertisingSet(if (advTurnLink) advSetLinkCallback else advSetMgCallback)
        } catch (e: Exception) { /* ignore */ }
        advScheduler.schedule({
            if (gen != advGeneration || advModeSetUp != true) return@schedule
            advTurnLink = nextLink
            startAdvTurn(nextLink)
            advScheduler.schedule(
                { flipAdvTurn(gen) },
                ADV_TURN_MS, java.util.concurrent.TimeUnit.MILLISECONDS
            )
        }, 60, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun startAdvertising() {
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
        stopAllAdvertising()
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
            advScheduler.schedule(
                { flipAdvTurn(gen) },
                ADV_TURN_MS, java.util.concurrent.TimeUnit.MILLISECONDS
            )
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
        advModeSetUp = true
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
        if (advModeSetUp == false && isSetUp()) {
            onBecameSetUpDuringRun("refreshAdvertising guard")
            return
        }
        log("ADV: full advertising restart via refreshAdvertising (teardown or cold re-sync)")
        startAdvertising()
    }

    // ------------------------------------------------------------------ GATT callbacks

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            log("onServiceAdded status=$status uuid=${service?.uuid}")
            // Sequential-add chain (0.3.7): the next service is added
            // only now that this one is fully in the table. A failure
            // status is logged loudly but does not stall the chain —
            // the completion log line makes a short table visible.
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("ERROR: onServiceAdded failed status=$status uuid=${service?.uuid}; continuing chain")
            }
            gattServiceIndex++
            addNextGattService()
        }

        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            log("connection state: device=${device?.address} status=$status newState=$newState")
            if (device == null) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val conn = connFor(device)
                activeConn = conn
                // Create the mg session object now, as before, so its
                // state is ready before the first write lands.
                conn.mg
                batteryChar?.value = byteArrayOf(currentBatteryLevel().toByte())
                updateStatus("connected: ${device.address}")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // Only THIS connection's state goes (0.4.0). Up to
                // 0.3.8 a disconnect wiped the single global state, so
                // the setup connection's late disconnect killed the
                // operational connection that had already replaced it.
                val conn = synchronized(conns) { conns.remove(device.address) }
                if (conn == null) {
                    log("disconnect for untracked device ${device.address}; live state untouched")
                    return
                }
                if (activeConn === conn) activeConn = null
                if (pairingConn === conn) pairingConn = null
                // Like the reference: a disconnect clears the pairing
                // session — when this connection carried it.
                if (conn.hadLinkTraffic) {
                    pairing.reset()
                    plaintextBlocked = false
                    refreshConfirmUi()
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
            if (device != null) connFor(device).mtu = mtu
        }

        override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
            lastNotifyStatus = status
            notifyLatch?.countDown()
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?, requestId: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic?
        ) {
            log("READ request uuid=${characteristic?.uuid} offset=$offset")
            val value = characteristic?.value ?: ByteArray(0)
            val part = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, part)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice?, requestId: Int, offset: Int,
            descriptor: BluetoothGattDescriptor?
        ) {
            log("DESCRIPTOR READ uuid=${descriptor?.uuid} offset=$offset")
            val value = descriptor?.value ?: ByteArray(0)
            val part = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, part)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice?, requestId: Int, descriptor: BluetoothGattDescriptor?,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val v = value ?: ByteArray(0)
            log("DESCRIPTOR WRITE uuid=${descriptor?.uuid} value=${toHex(v)}")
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
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?, requestId: Int, characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val v = value ?: ByteArray(0)
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            when (characteristic?.uuid) {
                RX_UUID -> worker.execute {
                    if (device != null) handleRxWrite(connFor(device), v)
                }
                MG_CONTROL_UUID -> worker.execute {
                    // Full payload, always: the tunnel diagnosis lives or
                    // dies by seeing exactly what the app writes here.
                    log("MG Control write (${v.size} bytes) hex=${toHex(v)} ascii=${toAscii(v)}")
                    if (device != null) handleMgControlWrite(connFor(device), v)
                }
                MG_DATA_UUID -> worker.execute {
                    log("MG Data write (${v.size} bytes) hex=${toHex(v)} ascii=${toAscii(v)}")
                    if (device != null) connFor(device).mg.handleDataWrite(v)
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
        pairingConn = conn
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
            action == "provision_v2" && obj != null -> handleProvision(conn, obj)
            action == "unpair" -> {
                log("pairing: unpair received; clearing stored credentials")
                clearStoredCredentials()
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

    private fun handleProvision(conn: ConnState, obj: Map<String, Any?>) {
        val ssid = obj["ssid"] as? String
        val password = obj["password"] as? String
        val accessToken = obj["access_token"] as? String
        val refreshToken = obj["refresh_token"] as? String
        val tokenType = obj["token_type"] as? String
        val tokensOk = !accessToken.isNullOrEmpty() && !refreshToken.isNullOrEmpty() &&
            tokenType == "device"
        // wifi is "none" for this gadget: provisioning must be token-only
        // (ssid and password both absent or empty), per protocols/README.md.
        val tokenOnly = (ssid == null || ssid.isEmpty()) && (password == null || password.isEmpty())
        when {
            tokensOk && !tokenOnly -> {
                log("provision_v2 refused: Wi-Fi credentials sent to a wifi=none gadget")
                sendStatus(conn, "error_wifi_unsupported")
            }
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
            else -> {
                storeCredentials(obj)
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
                        "device_key fields present=${obj.containsKey("device_key")})"
                )
                sendStatus(conn, "auth_ok")
                updateStatus("setup complete (provisioned)")
                // Set up now. Freeze rule (0.3.6): do NOT touch
                // advertising here at all — no restart, no added set,
                // no data update. The phone is about to reconnect (CDM)
                // to the address it recorded during this very pairing,
                // and any advertising change can re-roll that address.
                onBecameSetUpDuringRun("provision_v2 accepted")
            }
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
        edit.remove("access_expires_at")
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
            "access_expires_at", "proof_key_b64"
        )) {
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
    private fun sendStatus(conn: ConnState, status: String) {
        val envelope = pairing.encryptStatus(status)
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
        worker.execute {
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                return@execute
            }
            try {
                gattServer?.cancelConnection(conn.device)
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
        // get_device_info (see M1-DEBUG.md). The correct pairing-version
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
        obj.put("wifi", "none")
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
        tx.value = text.toByteArray(Charsets.UTF_8)
        val ok = gattServer?.notifyCharacteristicChanged(conn.device, tx, false) ?: false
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
