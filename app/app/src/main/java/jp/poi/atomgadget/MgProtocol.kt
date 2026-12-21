package jp.poi.atomgadget

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The musegadgets operational protocol (M2 front half): the part of
 * protocols/mgcommands.h a set-up gadget must serve on the musegadgets
 * Control characteristic so the Muse app finishes setup — request_status /
 * supported_features enumeration, settings, the token proof (command 34),
 * and the device session's credential handover (hello -> sealed
 * credentials, credentials_update -> credentials_saved, session clear).
 *
 * Written against the SDK's reference device (protocols/test-vectors/
 * mg_session_ref.py, mg_token_proof_ref.py, mg_session_seal_ref.py) and
 * validated against their official test vectors (see test-mg.sh).
 *
 * M2 back half (0.4.0): the VM session payload inside session data is
 * implemented the way mg_session_ref.py's Device implements it — on
 * state open the device queues the POST /link-control stream frame and
 * the link.register record, flushes them as sealed data as far as the
 * client's credit allows, validates incoming ServiceResponseEnvelopes,
 * and answers link.invoke on the control stream with link.result. The
 * register document and the invoke payloads are the caller's (the
 * reference's TEST_COMMANDS / TEST_PAYLOADS in the vector harness).
 *
 * All entry points run on MainActivity's single worker thread; no locking.
 */

/** The stored credential pair the session hands over / refreshes. */
data class MgCreds(
    val accessToken: String,
    val refreshToken: String,
    /** access_expires_at (seconds since epoch), when the client supplied one. */
    val expiresAt: Long? = null
)

object MgCrypto {
    private const val PROOF_SALT = "mg token proof v1"
    private const val PROOF_DEVICE_LABEL = "mg token proof v1 device"
    private const val PROOF_CLIENT_LABEL = "mg token proof v1 client"
    private const val SEAL_SALT = "mg session seal v1"
    private const val SEAL_STREAM_LABEL = "mg session seal v1 stream"
    private const val SEAL_TAG_LABEL = "mg session seal v1 tag"

    const val DIR_DEVICE_TO_CLIENT = 1
    const val DIR_CLIENT_TO_DEVICE = 2

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** HKDF-SHA256 (RFC 5869) with a text salt, as the gadget protocols use it. */
    fun hkdf(ikm: ByteArray, salt: String, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(salt.toByteArray(Charsets.UTF_8), ikm)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    // ---- token proof ----

    /** K = HKDF(salt "mg token proof v1", IKM access token UTF-8, info node_id UTF-8, 32). */
    fun proofKey(accessToken: String, nodeId: String): ByteArray =
        hkdf(accessToken.toByteArray(Charsets.UTF_8), PROOF_SALT,
            nodeId.toByteArray(Charsets.UTF_8), 32)

    fun deviceMac(k: ByteArray, clientNonce: ByteArray, deviceNonce: ByteArray): ByteArray =
        hmacSha256(k, PROOF_DEVICE_LABEL.toByteArray(Charsets.UTF_8) + clientNonce + deviceNonce)

    fun clientMac(k: ByteArray, clientNonce: ByteArray, deviceNonce: ByteArray): ByteArray =
        hmacSha256(k, PROOF_CLIENT_LABEL.toByteArray(Charsets.UTF_8) + clientNonce + deviceNonce)

    // ---- session seal v1 ----

    /** (enc, mac) = HKDF(salt "mg session seal v1", IKM K, info cn||dn||node_id UTF-8, 64). */
    fun sealKeys(k: ByteArray, clientNonce: ByteArray, deviceNonce: ByteArray, nodeId: String): Pair<ByteArray, ByteArray> {
        val okm = hkdf(k, SEAL_SALT, clientNonce + deviceNonce + nodeId.toByteArray(Charsets.UTF_8), 64)
        return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 64)
    }

    private fun keystream(encKey: ByteArray, direction: Int, counter: Long, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var block = 0
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(encKey, "HmacSHA256"))
            mac.update(SEAL_STREAM_LABEL.toByteArray(Charsets.UTF_8))
            mac.update(direction.toByte())
            mac.update(be32(counter))
            mac.update(be32(block.toLong()))
            out.write(mac.doFinal())
            block++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun tag(macKey: ByteArray, direction: Int, counter: Long, ct: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(macKey, "HmacSHA256"))
        mac.update(SEAL_TAG_LABEL.toByteArray(Charsets.UTF_8))
        mac.update(direction.toByte())
        mac.update(be32(counter))
        mac.update(be32(ct.size.toLong()))
        mac.update(ct)
        return mac.doFinal().copyOf(16)
    }

    /** Sealed bytes = counter (uint32 BE) || ciphertext || tag (16). */
    fun seal(encKey: ByteArray, macKey: ByteArray, direction: Int, counter: Long, plaintext: ByteArray): ByteArray {
        val ks = keystream(encKey, direction, counter, plaintext.size)
        val ct = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor ks[i].toInt()).toByte() }
        return be32(counter) + ct + tag(macKey, direction, counter, ct)
    }

    /** Opens sealed bytes whose counter must equal [expectedCounter]; null on any mismatch. */
    fun unseal(encKey: ByteArray, macKey: ByteArray, direction: Int, expectedCounter: Long, sealed: ByteArray): ByteArray? {
        if (sealed.size < 20) return null
        val counter = be32At(sealed, 0)
        if (counter != expectedCounter) return null
        val ct = sealed.copyOfRange(4, sealed.size - 16)
        val wantTag = sealed.copyOfRange(sealed.size - 16, sealed.size)
        if (!constantTimeEquals(tag(macKey, direction, counter, ct), wantTag)) return null
        val ks = keystream(encKey, direction, counter, ct.size)
        return ByteArray(ct.size) { i -> (ct[i].toInt() xor ks[i].toInt()).toByte() }
    }

    fun be32(v: Long): ByteArray = byteArrayOf(
        (v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()
    )

    fun be32At(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var d = 0
        for (i in a.indices) d = d or (a[i].toInt() xor b[i].toInt())
        return d == 0
    }
}

/**
 * LC3 frame size for PTT capture: 20 bytes per 10 ms frame =
 * 16 kb/s, the mgcommands.h minimum (MG_LC3_MIN_FRAME_BYTES).
 * Lowered from 40 B / 32 kb/s in 0.6.1-m4 (Gemini proposal 1,
 * 027-gemini-audio-speedup-proposal-0.6.0-m4.md §2): the measured link
 * ceiling is ~73 ms per LL PDU (~3,280 B/s), so 32 kb/s
 * (4,000 B/s) backlogged ~22 frames/s no matter the pacing, while
 * 16 kb/s (2,000 B/s) leaves 1.64x headroom. Shared by the
 * change_data_type label below and the capture pipeline
 * (GadgetRuntime) so the two cannot drift.
 */
const val LC3_FRAME_BYTES = 20

/**
 * How many whole [frameBytes]-byte codec frames fit in one Data
 * notification at [mtu]: the ATT payload is mtu - 3, capped at the
 * 512-byte characteristic value limit the platform send path also
 * applies, and at [maxNotifyBytes] when the caller wants a smaller
 * batch (the audio sender caps at 244 B so a batch fits one DLE
 * PDU — 0.6.1-m4). A live-audio notification carries whole codec
 * frames only, back to back, and a frame is never split across
 * notifications (mgcommands.h, Data) — so the sender batches up to
 * this many frames per notification. Falls back to 1 when the MTU
 * is unknown or too small for even one frame (the send then fails
 * cleanly and is counted, as a single-frame send would).
 */
fun audioFramesPerNotification(
    mtu: Int,
    frameBytes: Int,
    maxNotifyBytes: Int = 512
): Int {
    if (frameBytes <= 0) return 1
    return (minOf(mtu - 3, 512, maxNotifyBytes) / frameBytes).coerceAtLeast(1)
}

/**
 * Shared link.invoke dispatch for both control paths
 * (BLE here, Wi-Fi in WifiSession; record 83 #10).
 * Validates the invoke id before any side effect and
 * contains handler failures, so one bad invoke can
 * neither run a command it cannot answer for nor
 * tear down the session / drop the link.result.
 */
object LinkInvoke {
    /**
     * Runs [handler] for one link.invoke [msg] and
     * returns the link.result JSON to send back, or
     * null when the invoke must be dropped: a missing,
     * empty, or non-string id cannot be correlated
     * with a result, so the handler is not run at
     * all (no alarm.set / geofence.set side effects
     * behind an unanswerable invoke). A handler
     * exception — or a payload MiniJson cannot
     * serialise — becomes ok:false with the exception
     * class only (messages may carry paths/values).
     * [log] receives one line per invoke, unprefixed;
     * callers add their transport prefix.
     */
    fun resultJson(
        msg: Map<String, Any?>,
        handler: (String, Map<String, Any?>) -> Any?,
        log: (String) -> Unit
    ): String? {
        val name = msg["command"] as? String ?: ""
        val invokeId = (msg["id"] as? String)
            ?.takeIf { it.isNotEmpty() }
        if (invokeId == null) {
            log(
                "link.invoke command=$name dropped: " +
                    "missing/invalid id"
            )
            return null
        }
        @Suppress("UNCHECKED_CAST")
        val params = msg["params"] as? Map<String, Any?>
            ?: emptyMap()
        return try {
            val payload = handler(name, params)
            val result = if (payload != null) {
                linkedMapOf<String, Any?>(
                    "method" to "link.result",
                    "id" to invokeId,
                    "ok" to true,
                    "payload" to payload
                )
            } else {
                linkedMapOf<String, Any?>(
                    "method" to "link.result",
                    "id" to invokeId,
                    "ok" to false,
                    "error" to "no command named $name"
                )
            }
            val json = MiniJson.stringify(result)
            log(
                "link.invoke command=$name -> " +
                    "link.result ok=${payload != null}"
            )
            json
        } catch (e: Exception) {
            log(
                "link.invoke command=$name -> " +
                    "link.result ok=false " +
                    "error=handler failed: " +
                    e.javaClass.simpleName
            )
            MiniJson.stringify(
                linkedMapOf<String, Any?>(
                    "method" to "link.result",
                    "id" to invokeId,
                    "ok" to false,
                    "error" to "handler failed: " +
                        e.javaClass.simpleName
                )
            )
        }
    }
}

class MgConnection(
    private val nodeId: String,
    private val mtu: () -> Int,
    /** Sends one whole Control notification (already sized to the link). */
    private val send: (ByteArray) -> Unit,
    /**
     * Sends one whole Data notification; returns whether the stack
     * accepted it. Turn audio rides here: a notification carries
     * whole codec frames back to back, each independently decodable
     * (mgcommands.h, Data).
     */
    private val sendData: (ByteArray) -> Boolean = { false },
    /**
     * A PTT turn's audio should start (the codec is the persisted
     * audio_codec setting, LC3 only — see pttDown). Called after
     * [gesture, button_down] and the change_data_type label are sent.
     * The platform side owns recording and encoding; frames come back
     * through [sendAudioData].
     */
    private val onCaptureStart: (Int) -> Unit = {},
    /**
     * The PTT turn is ending: stop capture and flush queued frames.
     * Called BEFORE [gesture, button_up] / [stop_mic] are sent, and
     * expected to block until the flush is done (bounded), so the
     * turn's audio never lands after its button_up. Idempotent: a
     * no-op when no capture is running.
     */
    private val onCaptureStop: () -> Unit = {},
    /** The frozen token proof key K, or null when no token is stored. */
    private val proofKey: () -> ByteArray?,
    /** The stored credentials, or null when no token pair is stored. */
    private val creds: () -> MgCreds?,
    /** Stores a refreshed pair (credentials_update / a setup commit). */
    private val storeCreds: (MgCreds) -> Boolean,
    /** Erases the stored pair and K (a Forget: token proof clear, session clear). */
    private val clearCreds: () -> Unit,
    /** Persisted setting value (audio_codec), or null when never set. */
    private val settingGet: (Int) -> Int?,
    private val settingSet: (Int, Int) -> Unit,
    private val log: (String) -> Unit,
    private val random: (Int) -> ByteArray = { n ->
        ByteArray(n).also { java.security.SecureRandom().nextBytes(it) }
    },
    /** The gadget already has a task (work that wants a session) at connect time. */
    initialTask: Boolean = false,
    /**
     * The link.register request object this device sends on its
     * /link-control stream when a session opens (mg_session_ref.py's
     * register_request): {"type":"req","id":...,"method":"link.register",
     * "params":{...}}. Serialised compact, keys in map order.
     */
    private val registerMessage: () -> Map<String, Any?> = { emptyMap() },
    /**
     * Answers a link.invoke: the result payload for a command this
     * device implements, or null for "no command named ..." (the
     * reference's TEST_PAYLOADS lookup). Receives the command
     * name and its params object (0.18.13: params used to be
     * dropped here, which kept argument-taking commands like
     * alarm.set / display.card from seeing their arguments).
     */
    private val invokeHandler: (String, Map<String, Any?>) -> Any? =
        { _, _ -> null },
    /**
     * Runs [action] after [delayMs] on the same thread that drives
     * this connection (the platform's worker). Only the link-mode
     * timers use it (the 5 s activity tail, the 30 s client-active
     * fallback); stale actions are filtered by a generation counter,
     * so the scheduler needs no cancellation. Default no-op keeps
     * the JVM harness deterministic (it captures and fires manually).
     */
    private val scheduleDelayed: (Long, () -> Unit) -> Unit = { _, _ -> }
) {
    companion object {
        const val CMD_ERROR = 25
        const val CMD_CHANGE_DATA_TYPE = 8
        const val CMD_REQUEST_STATUS = 10
        // Push-to-talk (mgcommands.h): the client enables it with
        // set_settings [push_to_talk_enabled, 1]; a press is the device
        // notifying [gesture, button_down], a change_data_type, the
        // audio on Data, then [gesture, button_up] and [stop_mic].
        const val CMD_START_MIC = 1
        const val CMD_STOP_MIC = 2
        const val CMD_GESTURE = 11
        const val GESTURE_BUTTON_DOWN = 0
        const val GESTURE_BUTTON_UP = 1
        /** The /link-control stream id inside the VM session (mg_session_ref.py). */
        const val CTRL_STREAM_ID = 1
        // mgcommands.h: mg_command_get_settings = 63, mg_command_set_settings
        // = 65. (0.3.7 and earlier had these two swapped in dispatch; the
        // enumeration bytes never changed — see 013-M2-PROOF.md.)
        const val CMD_GET_SETTINGS = 63
        const val CMD_SET_SETTINGS = 65
        const val CMD_TOKEN_PROOF = 34
        const val CMD_SESSION = 0x89

        const val ERR_UNSUPPORTED = 1
        const val ERR_INVALID_LENGTH = 2
        const val ERR_INVALID_VALUE = 3
        const val ERR_BUSY = 4
        const val ERR_NOT_FOUND = 5
        const val ERR_PROOF_REQUIRED = 6
        const val ERR_INSECURE = 7

        const val SUB_HELLO = 0
        const val SUB_STATE = 1
        const val SUB_OPEN_REQUEST = 2
        const val SUB_DATA = 3
        const val SUB_CREDIT = 4
        const val SUB_ABORT = 5
        const val SUB_CREDENTIALS = 6
        const val SUB_CREDENTIALS_UPDATE = 7
        const val SUB_CREDENTIALS_SAVED = 8
        const val SUB_WAKE = 11
        const val SUB_CLEAR = 12

        const val FRAG_FIRST = 1
        const val FRAG_LAST = 2
        const val FRAG_SEALED = 4
        const val FIRST_HEADER = 7
        const val DATA_HEADER = 3
        const val SEAL_OVERHEAD = 20

        const val SESSION_VERSION = 1
        const val MIN_MESSAGE = 4096
        const val MAX_MESSAGE = 16 * 1024 * 1024
        const val DEVICE_MAX_MESSAGE = 16384
        const val DEVICE_WINDOW = 4096
        const val MAX_CREDENTIALS = 2048
        const val MIN_ATT_MTU = 100
        const val COUNTER_MAX = 0xFFFFFFFFL

        const val HELLO_FLAG_SEALED = 1
        const val HELLO_FLAG_SEALED_SAVED = 2

        const val STATE_CLOSED = 0
        const val STATE_CONNECTING = 1
        const val STATE_OPEN = 2
        const val STATE_NO_NETWORK = 3
        const val STATE_AUTH_FAILED = 4
        const val STATE_NOT_ENROLLED = 5
        const val STATE_TOO_LARGE = 6

        const val SET_SPEC_VERSION = 0
        const val SET_PTT_ENABLED = 2
        const val SET_AUDIO_CODEC = 7
        // Capture rate / bitrate settings (mgcommands.h): u16 values.
        // NOT offered by this build — the planned LC3 encoder
        // (lc3-kotlin) is 16 kHz mono only, so there is no 24 kHz or
        // bitrate choice to accept (see 019-M2-LC3-PLAN.md §2-6). The ids
        // exist so settingWidth() can state their true widths.
        const val SET_CAPTURE_RATE = 13
        const val SET_CAPTURE_BITRATE = 14
        // Link mode / link params (mgcommands.h, Link modes): 16 is a
        // per-connection uint8 mg_link_mode_t (ready at every connect,
        // never proof-refused); 17 is the read-only 6-byte report of
        // the connection parameters the controller granted (all zero
        // when it hasn't reported any — Android's GATT server never
        // reports them, so zeros are what we answer).
        const val SET_LINK_MODE = 16
        const val SET_LINK_PARAMS = 17
        const val LINK_SLEEP = 0
        const val LINK_READY = 1
        const val LINK_ACTIVE = 2
        const val AUDIO_CODEC_DEFAULT = 1 // SBC
        const val DATA_TYPE_LC3 = 19

        private val STATE_NAMES = arrayOf(
            "closed", "connecting", "open", "no_network", "auth_failed", "not_enrolled", "too_large"
        )
    }

    // ---- per-connection settings (never persisted) ----
    private var pttEnabled = true

    // Link mode (mgcommands.h, Link modes). linkClientMode is the
    // mode the client last wrote (ready until it writes); linkActivity
    // is our own activity (a PTT turn) forcing active; linkEffective
    // is the last effective mode notified to the client. linkGen
    // invalidates pending timer actions (the 5 s activity tail, the
    // 30 s client-active fallback) whenever the state moves on.
    private var linkClientMode = LINK_READY
    private var linkActivity = false
    private var linkEffective = LINK_READY
    private var linkGen = 0

    // ---- token proof state ----
    private var proofClientNonce: ByteArray? = null
    private var proofDeviceNonce: ByteArray? = null
    private var proofResponded = false
    // Read cross-thread from MainActivity's log mirror, hence @Volatile.
    @Volatile var proofMatched = false
        private set

    // ---- session state (mirrors mg_session_ref.py's Device) ----
    private var helloDone = false
    private var noncesTaken = false
    private var sealEnc: ByteArray? = null
    private var sealMac: ByteArray? = null
    private var txNext: Long = 0
    private var rxNext: Long = 0
    private var rxHole: Long = 0
    private var savedSealed = false
    private var clientWindow: Int = 0
    private var sendCredit: Long = 0
    private var stateOpen = false
    private var ended = false
    private var endedKind = STATE_CLOSED
    private var noReask = false
    private val reaskSeries = mutableSetOf<Int>()
    private var task = initialTask
    private var clearPending = false
    private var overruns = 0

    /** One fragmented message being reassembled (data / update / clear have separate slots). */
    private class FragSlot {
        var buf: ByteArrayOutputStream? = null
        var total: Int = 0
        var counter: Long = -1
        var credited: Int = 0
        fun reset() {
            buf = null; total = 0; counter = -1; credited = 0
        }
    }

    private val dataIn = FragSlot()
    private val credIn = FragSlot()
    private val clearIn = FragSlot()

    // ---- VM session payload layer (mg_session_ref.py's outq / flush) ----
    /** Whole plaintext ServiceRequestEnvelopes waiting to go out as data. */
    private val outq = ArrayDeque<ByteArray>()
    /** Bytes of outq.first() already sent. */
    private var outOff = 0
    /** The device counter reserved for outq.first(), once flush takes it. */
    private var outCtr: Long? = null
    /** The sealed form of outq.first() under outCtr. */
    private var outBlob: ByteArray? = null
    /**
     * Sealed credentials_saved answers owed: the refresh token each one
     * confirms (null = a "not saved" answer, nine zero bytes). They go
     * out before the next data message is reserved, or right after the
     * reserved one completes (the reference's held / release_held).
     */
    private val heldSaved = mutableListOf<String?>()
    /** /link-control body bytes not yet a whole length-prefixed record. */
    private val ctrlBuf = ByteArrayOutputStream()

    private fun spent(): Boolean = sealEnc != null && txNext > COUNTER_MAX

    // ------------------------------------------------------------ dispatch

    /** One Control write from the client. */
    fun handleWrite(msg: ByteArray) {
        if (msg.isEmpty()) {
            sendError(CMD_SESSION, ERR_INVALID_LENGTH)
            return
        }
        when (msg[0].toInt() and 0xFF) {
            CMD_REQUEST_STATUS -> {
                log("mg: request_status -> change_data_type + supported_features")
                sendDataType()
                sendFeatures()
            }
            CMD_GET_SETTINGS -> onGetSettings(msg)
            CMD_SET_SETTINGS -> onSetSettings(msg)
            CMD_TOKEN_PROOF -> onTokenProof(msg)
            CMD_SESSION -> onSession(msg)
            else -> {
                log("mg: unsupported command ${msg[0].toInt() and 0xFF} (${msg.size} bytes)")
                sendError(msg[0].toInt() and 0xFF, ERR_UNSUPPORTED)
            }
        }
    }

    /** Bytes on the musegadgets Data characteristic: the audio/stream channel, not session frames. */
    fun handleDataWrite(bytes: ByteArray) {
        log("mg: Data characteristic write (${bytes.size} bytes) — stream channel, not handled in M2 front half")
    }

    private fun sendError(cmd: Int, code: Int) {
        send(
            byteArrayOf(
                CMD_ERROR.toByte(), cmd.toByte(), 1,
                (code and 0xFF).toByte(), ((code shr 8) and 0xFF).toByte()
            )
        )
    }

    private fun sessionError(code: Int) = sendError(CMD_SESSION, code)

    private fun maxWrite(): Int = minOf(mtu() - 3, 512).coerceAtLeast(1)

    /** Splits one session message into fragments of one sub-command and sends them in order. */
    private fun sendFragmented(sub: Int, payload: ByteArray, sealed: Boolean) {
        val mw = maxWrite()
        var off = 0
        var first = true
        while (first || off < payload.size) {
            val header = if (first) FIRST_HEADER else DATA_HEADER
            val n = minOf(mw - header, payload.size - off).coerceAtLeast(0)
            var flags = (if (first) FRAG_FIRST else 0) or
                (if (off + n >= payload.size) FRAG_LAST else 0) or
                (if (sealed) FRAG_SEALED else 0)
            val frame = ByteArrayOutputStream()
            frame.write(CMD_SESSION)
            frame.write(sub)
            frame.write(flags)
            if (first) frame.write(le32(payload.size))
            frame.write(payload, off, n)
            send(frame.toByteArray())
            off += n
            first = false
        }
    }

    /**
     * The reference's release_held: the sealed credentials_saved answers
     * owed, each on the next device counter. A held entry is the refresh
     * token it confirms (plaintext [1] + the first 8 bytes of its
     * SHA-256), or null for a "not saved" answer (nine zero bytes).
     */
    private fun releaseHeld() {
        if (heldSaved.isEmpty()) return
        val enc = sealEnc ?: return
        val mac = sealMac ?: return
        val held = heldSaved.toList()
        heldSaved.clear()
        for (token in held) {
            val plain = if (token != null) {
                byteArrayOf(1) + MgCrypto.sha256(token.toByteArray(Charsets.UTF_8)).copyOf(8)
            } else {
                ByteArray(9)
            }
            val sealed = MgCrypto.seal(enc, mac, MgCrypto.DIR_DEVICE_TO_CLIENT, txNext, plain)
            txNext++
            sendFragmented(SUB_CREDENTIALS_SAVED, sealed, sealed = true)
        }
    }

    /**
     * The reference's flush: sends queued VM session messages as data,
     * as far as the client's credit allows. In a sealed session a
     * message is reserved the next device counter when flush first
     * takes it, sealed whole, then fragmented; credit counts sealed
     * bytes. Held credentials_saved answers go out before a new
     * message is reserved, and right after a reserved one completes.
     */
    private fun flushSessionOut() {
        val sealed = sealEnc != null
        if (sealed && outCtr == null && heldSaved.isNotEmpty()) releaseHeld()
        while (stateOpen && outq.isNotEmpty()) {
            var msg = outq.first()
            if (sealed) {
                if (outCtr == null) {
                    if (txNext > COUNTER_MAX) {
                        // No counter left: nothing more goes out in
                        // this session (the reference drops the queue).
                        outq.clear()
                        break
                    }
                    outCtr = txNext
                    txNext++
                    outBlob = MgCrypto.seal(
                        sealEnc!!, sealMac!!, MgCrypto.DIR_DEVICE_TO_CLIENT, outCtr!!, msg
                    )
                }
                msg = outBlob!!
            }
            val off = outOff
            val first = off == 0
            if (sendCredit <= 0 || (sealed && first && sendCredit < 4)) break
            val room = maxWrite() - (if (first) FIRST_HEADER else DATA_HEADER)
            val n = minOf(room.toLong(), (msg.size - off).toLong(), sendCredit).toInt()
            if (n <= 0) break
            val flags = (if (first) FRAG_FIRST else 0) or
                (if (off + n >= msg.size) FRAG_LAST else 0) or
                (if (sealed) FRAG_SEALED else 0)
            val frame = ByteArrayOutputStream()
            frame.write(CMD_SESSION)
            frame.write(SUB_DATA)
            frame.write(flags)
            if (first) frame.write(le32(msg.size))
            frame.write(msg, off, n)
            send(frame.toByteArray())
            sendCredit -= n
            outOff += n
            if (outOff == msg.size) {
                outq.removeFirst()
                outOff = 0
                if (sealed) {
                    outCtr = null
                    outBlob = null
                    releaseHeld()
                }
            }
        }
    }

    // ------------------------------------------------------------ features / settings

    /**
     * The change_data_type notification that opens a request_status answer
     * (mgcommands.h, Connection flow step 2; the reference's send_data_type()
     * in mg_proto.c): [mg_command_change_data_type, <current Data type>].
     * The current type is the configured capture codec (the reference's
     * data_type starts at settings.codec). For SBC the reference sends the
     * 9-byte codec label (mg_codec_label): 16000 Hz, 1 channel, 60-byte
     * frames (bitpool 26, 16 blocks x 8 subbands), 8000 us per frame.
     * LC3 takes the same 9-byte label with its own format: 16000 Hz,
     * 1 channel, [LC3_FRAME_BYTES]-byte frames (20 B = 16 kb/s since
     * 0.6.1-m4, below the MG_LC3_DEFAULT_* 40 B / 32 kb/s so the
     * stream fits the measured link ceiling), 10000 us per frame
     * (params 4 and 5 are u16, as mg_codec_label writes them). The
     * client decodes per this label (mgcommands.h).
     * settingValue() only ever yields SBC or LC3 (it sanitises the
     * stored setting), so the plain two-byte form mg_codec_change_data_type
     * uses for a type with no format of its own never occurs here; the
     * else branch is the SBC label as a safe fallback.
     *
     * This frame must start with CMD_CHANGE_DATA_TYPE (8): a leading
     * supported_features byte (16) makes the client take the frame for the
     * command list itself (see 013-M2-PROOF.md).
     */
    private fun sendDataType() {
        val codec = settingValue(SET_AUDIO_CODEC) ?: AUDIO_CODEC_DEFAULT
        if (codec == DATA_TYPE_LC3) {
            send(
                byteArrayOf(
                    CMD_CHANGE_DATA_TYPE.toByte(), DATA_TYPE_LC3.toByte(),
                    0x80.toByte(), 0x3E, // 16000 Hz, little-endian
                    1, // channels
                    LC3_FRAME_BYTES.toByte(), 0, // frame bytes (u16 LE)
                    0x10, 0x27 // 10000 us (u16 LE)
                )
            )
        } else { // SBC (and any fallback)
            send(
                byteArrayOf(
                    CMD_CHANGE_DATA_TYPE.toByte(), 1,
                    0x80.toByte(), 0x3E, // 16000 Hz, little-endian
                    1, // channels
                    60, 0, // frame bytes
                    0x40, 0x1F // 8000 us
                )
            )
        }
    }

    private fun codecName(codec: Int): String = when (codec) {
        AUDIO_CODEC_DEFAULT -> "SBC"
        DATA_TYPE_LC3 -> "LC3"
        else -> "unknown"
    }

    private fun sendFeatures() {
        // Commands this build answers (mgcommands.h enumeration order:
        // command list, session caps, then the rest).
        send(byteArrayOf(16, 10, 63, 65, 34, CMD_SESSION.toByte()))
        // Session caps, typed: sealed | client_refreshes (the ESP32 BLE
        // build's mg_session_caps; sealed_clear is not declared, so Forget
        // goes through the token proof's clear instead).
        send(byteArrayOf(16, 0xFE.toByte(), CMD_SESSION.toByte(), 0x03))
        // start_mic capture codecs, typed (mgcommands.h): the codecs a
        // start_mic could capture, SBC first then LC3 — the reference's
        // mg_codec_list() order. NOTE: command 1 itself is still
        // unimplemented and answers ERR_UNSUPPORTED (019-M2-LC3-PLAN.md
        // §2-5); PTT turns are the capture path this build implements
        // (LC3 audio since 0.5.0; SBC stays declared for the reference
        // list shape but has no encoder here — see pttDown).
        send(byteArrayOf(16, 0xFE.toByte(), CMD_START_MIC.toByte(), 1, DATA_TYPE_LC3.toByte()))
        // Capture formats per codec, typed, owned by change_data_type:
        // (codec, count, count x (rate u16 LE, min kb/s u16 LE,
        // max kb/s u16 LE)). SBC: 16000 Hz at 60..60 kb/s, matching the
        // 60-byte SBC label. LC3: 16000 Hz at 16..96 kb/s (the ESP32
        // MG_CODEC_LC3_MIN/MAX_KBPS). 24 kHz is deliberately NOT listed
        // for either codec: the planned lc3-kotlin encoder is 16 kHz
        // mono only, and settings 13/14 are not offered (below).
        send(
            byteArrayOf(
                16, 0xFE.toByte(), CMD_CHANGE_DATA_TYPE.toByte(),
                1, 1, 0x80.toByte(), 0x3E, 60, 0, 60, 0,
                DATA_TYPE_LC3.toByte(), 1, 0x80.toByte(), 0x3E, 16, 0, 96, 0
            )
        )
        // Settings present: spec_version, push_to_talk_enabled,
        // audio_codec, link_mode, link_params. Listing link_mode is
        // what tells the client this gadget holds a link mode at all
        // (mgcommands.h, Link modes); without it the client keeps the
        // link slow and PTT audio arrives in ~1.1 s bursts (0.5.3
        // on-device evidence, 021-M2-AUDIO.md).
        send(
            byteArrayOf(
                16, 0xFE.toByte(), 65,
                SET_SPEC_VERSION.toByte(), SET_PTT_ENABLED.toByte(),
                SET_AUDIO_CODEC.toByte(), SET_LINK_MODE.toByte(),
                SET_LINK_PARAMS.toByte()
            )
        )
    }

    /**
     * Byte width of a setting's value (mgcommands.h); 0 for an id this
     * build does not know. 13/14 are u16 by spec but are NOT offered:
     * settingValue() returns null for them, so a set stops as
     * unsupported (the plan's chosen handling, 019-M2-LC3-PLAN.md §2-6).
     * Their true widths are recorded here defensively, so the table
     * stays spec-correct if they are ever accepted.
     */
    private fun settingWidth(id: Int): Int = when (id) {
        SET_SPEC_VERSION, SET_PTT_ENABLED, SET_AUDIO_CODEC, SET_LINK_MODE -> 1
        SET_CAPTURE_RATE, SET_CAPTURE_BITRATE -> 2
        SET_LINK_PARAMS -> 6
        else -> 0
    }

    private fun settingValue(id: Int): Int? = when (id) {
        SET_SPEC_VERSION -> 1
        SET_PTT_ENABLED -> if (pttEnabled) 1 else 0
        // A stored codec this build cannot encode reads as SBC — the
        // ESP32 resets an unsupported stored codec to SBC at init
        // (mg_proto_init / mg_codec_supported).
        SET_AUDIO_CODEC -> (settingGet(id) ?: AUDIO_CODEC_DEFAULT)
            .takeIf { it == AUDIO_CODEC_DEFAULT || it == DATA_TYPE_LC3 }
            ?: AUDIO_CODEC_DEFAULT
        // Reads return the effective mode, never a held client write
        // (mgcommands.h, Link modes).
        SET_LINK_MODE -> linkEffective
        // Six zero bytes: the controller hasn't reported any
        // parameters (on Android it never does). The value is only a
        // known-marker here; onGetSettings writes width-many bytes.
        SET_LINK_PARAMS -> 0
        else -> null
    }

    // ------------------------------------------------------------ link mode

    private fun linkModeName(mode: Int): String = when (mode) {
        LINK_SLEEP -> "sleep"
        LINK_READY -> "ready"
        LINK_ACTIVE -> "active"
        else -> "unknown"
    }

    /**
     * The unsolicited settings report for the effective link mode:
     * [get_settings, link_mode, mode] (mgcommands.h, Link modes +
     * Settings reports). Goes through the ordinary Control send, so
     * on device it rides the notifyOne latch path.
     */
    private fun notifyLinkMode() {
        send(
            byteArrayOf(
                CMD_GET_SETTINGS.toByte(), SET_LINK_MODE.toByte(),
                linkEffective.toByte()
            )
        )
    }

    /** Recompute the effective mode; notify the client on a change. */
    private fun recomputeLinkMode(reason: String) {
        val effective =
            if (linkActivity || linkClientMode == LINK_ACTIVE) LINK_ACTIVE else linkClientMode
        if (effective == linkEffective) return
        linkEffective = effective
        log("mg: link_mode -> ${linkModeName(effective)} ($reason)")
        notifyLinkMode()
    }

    /**
     * Our own activity starts (a PTT press): the device goes active
     * on its own, at touch-down, never slower than without the
     * setting (mgcommands.h, Link modes).
     */
    private fun linkActivityStart(reason: String) {
        linkGen++ // a pending tail / client-active timer is stale now
        if (!linkActivity) {
            linkActivity = true
            recomputeLinkMode(reason)
        }
    }

    /**
     * Our own activity ended (stop_mic sent): stay active for a 5 s
     * tail, then return to the client's mode. A press during the
     * tail re-enters linkActivityStart and invalidates this timer.
     */
    private fun linkActivityEnd(reason: String) {
        if (!linkActivity) return
        val gen = ++linkGen
        scheduleDelayed(5_000) {
            if (gen != linkGen) return@scheduleDelayed
            linkActivity = false
            recomputeLinkMode(reason)
            armClientActiveTimeout()
        }
    }

    /**
     * A client write of active pins the link fast ahead of a stream;
     * with no activity for 30 s it falls back to ready, so a client
     * that disappears can't pin it active (mgcommands.h, Link modes).
     */
    private fun armClientActiveTimeout() {
        if (linkClientMode != LINK_ACTIVE || linkActivity) return
        val gen = ++linkGen
        scheduleDelayed(30_000) {
            if (gen != linkGen) return@scheduleDelayed
            if (linkClientMode == LINK_ACTIVE && !linkActivity) {
                linkClientMode = LINK_READY
                recomputeLinkMode("client active timeout")
            }
        }
    }

    private fun onLinkModeWrite(value: Int) {
        // The write itself is logged by onSetSettings' pair log.
        linkClientMode = value
        // A write of ready/sleep during our activity is held: the
        // effective mode stays active and the client sees the held
        // mode in the notification when the activity ends.
        recomputeLinkMode("client write")
        armClientActiveTimeout()
    }

    private fun onGetSettings(msg: ByteArray) {
        val out = ByteArrayOutputStream()
        out.write(CMD_GET_SETTINGS)
        var i = 1
        while (i < msg.size) {
            val id = msg[i].toInt() and 0xFF
            val value = settingValue(id)
            if (value == null) {
                log("mg: get_settings: unknown parameter $id (truncating)")
                break
            }
            out.write(id)
            // Value in its parameter's width, little-endian (every
            // offered setting but link_params is one byte; link_params
            // is six zero bytes — see settingValue).
            for (j in 0 until settingWidth(id)) out.write((value shr (8 * j)) and 0xFF)
            i++
        }
        val frame = out.toByteArray()
        log("mg: get_settings -> ${frame.size} bytes")
        send(frame)
    }

    private fun onSetSettings(msg: ByteArray) {
        var i = 1
        var applied = 0
        while (i < msg.size) {
            val id = msg[i].toInt() and 0xFF
            val width = settingWidth(id)
            if (width == 0 || settingValue(id) == null && id != SET_PTT_ENABLED && id != SET_AUDIO_CODEC) {
                log("mg: set_settings: unknown parameter $id (truncating)")
                sendError(CMD_SET_SETTINGS, ERR_UNSUPPORTED)
                return
            }
            if (i + 1 + width > msg.size) {
                sendError(CMD_SET_SETTINGS, ERR_INVALID_LENGTH)
                return
            }
            // Little-endian, the spec's byte order for multi-byte
            // setting values (link_params says so explicitly). Only
            // the first four bytes are accumulated: the one wider
            // value (link_params, 6 bytes) is read-only and refused
            // below whatever it holds.
            var value = 0
            for (j in 0 until minOf(width, 4)) {
                value = value or ((msg[i + 1 + j].toInt() and 0xFF) shl (8 * j))
            }
            i += 1 + width
            // Every parsed pair is logged, audio_codec unmistakably: the
            // LC3 probe reads the client's codec choice from logcat, both
            // the pre-proof attempt (skipped below) and the post-proof
            // re-send (persisted further down).
            when (id) {
                SET_AUDIO_CODEC ->
                    log("mg: set_settings audio_codec=$value (${codecName(value)})")
                SET_LINK_MODE ->
                    log("mg: set_settings link_mode=${linkModeName(value)} (client)")
                else -> log("mg: set_settings param $id = $value")
            }
            if (id == SET_SPEC_VERSION) continue // read-only; a set is a no-op
            if (id == SET_LINK_PARAMS) {
                // Read-only: set_settings refuses it with invalid_value
                // (mgcommands.h, mg_setting_parameter_link_params).
                log("mg: set_settings link_params is read-only (refused)")
                sendError(CMD_SET_SETTINGS, ERR_INVALID_VALUE)
                return
            }
            val persistent = id == SET_AUDIO_CODEC
            if (persistent && !proofMatched) {
                // A persistent change on a set-up device needs the proof.
                // Per-connection settings (push_to_talk_enabled, link_mode)
                // are never refused for this.
                log("mg: set_settings: persistent change without a matched proof (skipped)")
                sendError(CMD_SET_SETTINGS, ERR_PROOF_REQUIRED)
                return
            }
            when (id) {
                SET_PTT_ENABLED -> pttEnabled = value != 0
                SET_LINK_MODE -> {
                    if (value != LINK_SLEEP && value != LINK_READY && value != LINK_ACTIVE) {
                        log("mg: set_settings link_mode=$value invalid (rejected)")
                        sendError(CMD_SET_SETTINGS, ERR_INVALID_VALUE)
                        return
                    }
                    onLinkModeWrite(value)
                }
                SET_AUDIO_CODEC -> {
                    // Only codecs this build can encode are accepted
                    // (the ESP32's mg_codec_supported check rejects any
                    // other value at set time and keeps the old one).
                    if (value != AUDIO_CODEC_DEFAULT && value != DATA_TYPE_LC3) {
                        log(
                            "mg: set_settings audio_codec=$value unsupported " +
                                "(rejected; keeping ${settingValue(SET_AUDIO_CODEC)})"
                        )
                        sendError(CMD_SET_SETTINGS, ERR_INVALID_VALUE)
                        return
                    }
                    settingSet(id, value)
                    log("mg: audio_codec persisted = $value (${codecName(value)})")
                }
            }
            applied++
        }
        log("mg: set_settings applied=$applied")
    }

    // ------------------------------------------------------------ token proof (command 34)

    private fun onTokenProof(msg: ByteArray) {
        if (msg.size < 2) {
            sendError(CMD_TOKEN_PROOF, ERR_INVALID_LENGTH)
            return
        }
        when (msg[1].toInt() and 0xFF) {
            0 -> onProofChallenge(msg)
            2 -> onProofConfirm(msg)
            4 -> onProofClear()
            else -> {
                log("mg: token_proof: unsupported sub ${msg[1].toInt() and 0xFF}")
                sendError(CMD_TOKEN_PROOF, ERR_UNSUPPORTED)
            }
        }
    }

    private fun onProofChallenge(msg: ByteArray) {
        if (msg.size != 18) {
            sendError(CMD_TOKEN_PROOF, ERR_INVALID_LENGTH)
            return
        }
        val k = proofKey()
        if (k == null) {
            log("mg: token_proof challenge but no token stored")
            sendError(CMD_TOKEN_PROOF, ERR_NOT_FOUND)
            return
        }
        // A challenge resets the proof and any sealed session with it.
        resetProofAndSession()
        val cn = msg.copyOfRange(2, 18)
        val dn = random(16)
        proofClientNonce = cn
        proofDeviceNonce = dn
        proofResponded = true
        val mac = MgCrypto.deviceMac(k, cn, dn)
        log("mg: token_proof challenge -> response (device_nonce + device_mac)")
        send(byteArrayOf(CMD_TOKEN_PROOF.toByte(), 1) + dn + mac)
    }

    private fun onProofConfirm(msg: ByteArray) {
        if (msg.size != 34) {
            sendError(CMD_TOKEN_PROOF, ERR_INVALID_LENGTH)
            return
        }
        val cn = proofClientNonce
        val dn = proofDeviceNonce
        val k = proofKey()
        val matched = if (cn != null && dn != null && k != null && proofResponded) {
            MgCrypto.constantTimeEquals(msg.copyOfRange(2, 34), MgCrypto.clientMac(k, cn, dn))
        } else false
        if (matched) {
            proofMatched = true
            // A new matching proof: the next sealed hello takes these
            // nonces; session counters restart (mg_session_ref new_proof).
            helloDone = false
            noncesTaken = false
            sealEnc = null
            sealMac = null
            dropPartials()
            txNext = 0
            rxNext = 0
            rxHole = 0
            log("mg: token_proof confirm MATCHED")
        } else {
            proofResponded = false
            proofClientNonce = null
            proofDeviceNonce = null
            log("mg: token_proof confirm did not match (state=${if (cn == null) "no challenge" else "responded=$proofResponded"})")
        }
        send(byteArrayOf(CMD_TOKEN_PROOF.toByte(), 3, if (matched) 1 else 0))
        if (matched) {
            // Tell the client the current effective link mode once
            // setup completes (ready, unless a turn is already
            // running): the unsolicited [get_settings, link_mode,
            // mode] report (mgcommands.h, Link modes + Settings
            // reports). Later changes notify through recomputeLinkMode.
            log("mg: link_mode = ${linkModeName(linkEffective)} (proof matched; notifying)")
            notifyLinkMode()
        }
    }

    private fun onProofClear() {
        if (!proofMatched) {
            log("mg: token_proof clear without a matched proof")
            sendError(CMD_TOKEN_PROOF, ERR_INVALID_VALUE)
            return
        }
        // The result goes out first; then the pair and K are erased.
        send(byteArrayOf(CMD_TOKEN_PROOF.toByte(), 3, 1))
        log("mg: token_proof clear: erasing the stored pair and K (forget)")
        clearCreds()
        resetProofAndSession()
    }

    /**
     * Forget the matched proof and the sealed session built on it.
     * Internal callers: a fresh token-proof challenge and a proof clear.
     * External caller: MainActivity, when a provision_v2 commits or an
     * unpair wipes the stored pair — protocols/README requires that a
     * proof made with the old K on a live connection no longer counts,
     * so every live connection's state must be reset at the commit.
     */
    fun resetProofAndSession() {
        proofClientNonce = null
        proofDeviceNonce = null
        proofResponded = false
        proofMatched = false
        helloDone = false
        noncesTaken = false
        sealEnc = null
        sealMac = null
        clearPending = false
        // dropPartials first (as the reference's new_proof does): its
        // reset_session may hand a reserved counter back, and only then
        // do the counters restart at 0.
        dropPartials()
        txNext = 0
        rxNext = 0
        rxHole = 0
    }

    // ------------------------------------------------------------ session (command 0x89)

    private fun onSession(msg: ByteArray) {
        if (msg.size < 2) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        val sub = msg[1].toInt() and 0xFF
        val p = msg.copyOfRange(2, msg.size)
        // A sealed clear taken (the reference's write() guard): the
        // session ends with its answer and nothing reopens it — only
        // hello, credit, data, abort and a state that closes still run.
        val clearBlocked = clearPending && sub != SUB_HELLO && sub != SUB_CREDIT &&
            sub != SUB_DATA && sub != SUB_ABORT &&
            !(sub == SUB_STATE && p.isNotEmpty() && (p[0].toInt() and 0xFF) != STATE_OPEN)
        if (clearBlocked) {
            sessionError(ERR_INVALID_VALUE)
            flushSessionOut()
            if (clearPending && outCtr == null && heldSaved.isEmpty()) clearAnswer()
            return
        }
        when (sub) {
            SUB_HELLO -> onHello(p)
            SUB_STATE -> onState(p)
            SUB_OPEN_REQUEST -> {
                // Device -> client only.
                log("mg: session open_request from the client (unsupported direction)")
                sessionError(ERR_UNSUPPORTED)
            }
            SUB_DATA -> onData(p)
            SUB_CREDIT -> onCredit(p)
            SUB_ABORT -> onAbort()
            SUB_CREDENTIALS -> {
                log("mg: session credentials from the client (unsupported direction)")
                sessionError(ERR_UNSUPPORTED)
            }
            SUB_CREDENTIALS_UPDATE -> onCredentialsUpdate(p)
            SUB_CREDENTIALS_SAVED -> {
                log("mg: session credentials_saved from the client (unsupported direction)")
                sessionError(ERR_UNSUPPORTED)
            }
            SUB_WAKE -> onWake()
            SUB_CLEAR -> onSessionClear(p)
            else -> {
                log("mg: session: unsupported sub $sub")
                sessionError(ERR_UNSUPPORTED)
            }
        }
        // The reference's write() tail: queued data goes out as far as
        // credit allows after every session write, and a taken clear's
        // answer follows whatever was already going out.
        flushSessionOut()
        if (clearPending && outCtr == null && heldSaved.isEmpty()) clearAnswer()
    }

    /**
     * The reference's reset_session: the outgoing queue and the message
     * being received go, open closes, send credit refills to the window.
     * A counter reserved for a message of which no byte went out is
     * given back (the client never saw it).
     */
    private fun resetSession() {
        if (outCtr != null && outOff == 0) txNext--
        outCtr = null
        outBlob = null
        outq.clear()
        outOff = 0
        dataIn.reset()
        ctrlBuf.reset()
        stateOpen = false
        sendCredit = clientWindow.toLong()
    }

    /**
     * The reference's drop_partials (a new proof, a new sealed hello):
     * every sealed message part way in or out goes, with the counters it
     * touched — a reserved outgoing counter is NOT given back here (it
     * is consumed), unlike reset_session's.
     */
    private fun dropPartials() {
        credIn.reset()
        clearIn.reset()
        clearPending = false
        heldSaved.clear()
        outCtr = null
        outBlob = null
        rxHole = 0
        resetSession()
    }

    private fun rxOk(c: Long): Boolean =
        c == rxNext || (rxHole != 0L && c == rxNext - rxHole)

    private fun rxTake(c: Long) {
        if (c == rxNext) {
            rxNext++
            rxHole = if (rxHole == 0L || rxHole == 255L) 0 else rxHole + 1
        } else {
            rxHole = 0
        }
    }

    private fun rxUnuse(c: Long) {
        if (rxNext == c + 1) {
            rxNext = c
            rxHole = if (rxHole > 1) rxHole - 1 else 0
        } else if (c < rxNext && rxNext - c <= 255) {
            rxHole = rxNext - c
        }
    }

    private fun onHello(p: ByteArray) {
        if (p.size < 9) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        val version = p[0].toInt() and 0xFF
        val maxMessage = le32At(p, 1)
        val window = le32At(p, 5)
        val flags = if (p.size > 9) p[9].toInt() and 0xFF else 0
        val stored = creds()
        if (stored == null) {
            log("mg: session hello but no token stored")
            sessionError(ERR_NOT_FOUND)
            return
        }
        if (!proofMatched) {
            log("mg: session hello before a matched token proof")
            sessionError(ERR_PROOF_REQUIRED)
            return
        }
        if (flags and HELLO_FLAG_SEALED == 0) {
            log("mg: session hello unsealed -> insecure")
            sessionError(ERR_INSECURE)
            return
        }
        if (version != SESSION_VERSION || maxMessage < MIN_MESSAGE || maxMessage > MAX_MESSAGE ||
            window < 4 || window > maxMessage || mtu() < MIN_ATT_MTU
        ) {
            log("mg: session hello invalid (version=$version max=$maxMessage window=$window mtu=${mtu()})")
            sessionError(ERR_INVALID_VALUE)
            return
        }
        if (noncesTaken) {
            log("mg: session hello: this proof already opened a session")
            sessionError(ERR_PROOF_REQUIRED)
            return
        }
        val k = proofKey()
        val cn = proofClientNonce
        val dn = proofDeviceNonce
        if (k == null || cn == null || dn == null) {
            sessionError(ERR_PROOF_REQUIRED)
            return
        }
        noncesTaken = true
        helloDone = true
        noReask = false
        reaskSeries.clear()
        ended = false
        clientWindow = window.toInt()
        dropPartials()
        val (enc, mac) = MgCrypto.sealKeys(k, cn, dn, nodeId)
        sealEnc = enc
        sealMac = mac
        txNext = 1 // the credentials take device -> client counter 0
        rxNext = 0
        rxHole = 0
        savedSealed = flags and HELLO_FLAG_SEALED_SAVED != 0
        val echo = HELLO_FLAG_SEALED or (if (savedSealed) HELLO_FLAG_SEALED_SAVED else 0)
        log("mg: session hello OK (client max=$maxMessage window=$window sealed_saved=$savedSealed); sending hello + sealed credentials")
        send(byteArrayOf(CMD_SESSION.toByte(), SUB_HELLO.toByte(), SESSION_VERSION.toByte()) + le32(DEVICE_MAX_MESSAGE) + le32(DEVICE_WINDOW) + byteArrayOf(echo.toByte()))
        val doc = credentialsJson(stored)
        val sealed = MgCrypto.seal(enc, mac, MgCrypto.DIR_DEVICE_TO_CLIENT, 0, doc.toByteArray(Charsets.UTF_8))
        sendFragmented(SUB_CREDENTIALS, sealed, sealed = true)
    }

    private fun credentialsJson(c: MgCreds): String {
        val obj = linkedMapOf<String, Any?>(
            "node_id" to nodeId,
            "access_token" to c.accessToken,
            "refresh_token" to c.refreshToken
        )
        if (c.expiresAt != null) obj["access_expires_at"] = c.expiresAt
        return MiniJson.stringify(obj)
    }

    private fun onState(p: ByteArray) {
        if (p.size < 3) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        if (!helloDone) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val st = p[0].toInt() and 0xFF
        if (st > STATE_TOO_LARGE) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val epoch = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        log("mg: session state -> ${STATE_NAMES[st]} (epoch=$epoch)")
        // The reference's on_state: reset_session first (the message in
        // progress and the outgoing queue go, open closes, credit
        // refills); credentials_saved answers still owed go out on the
        // next counters before the state is acted on.
        resetSession()
        if (heldSaved.isNotEmpty()) releaseHeld()
        onStateEnded(st)
    }

    private fun onStateEnded(st: Int) {
        ended = st == STATE_CLOSED || st == STATE_NO_NETWORK || st == STATE_NOT_ENROLLED ||
            st == STATE_AUTH_FAILED || st == STATE_TOO_LARGE
        endedKind = if (st == STATE_NO_NETWORK) STATE_NO_NETWORK else STATE_CLOSED
        when (st) {
            STATE_OPEN -> {
                stateOpen = true
                noReask = false
                startSession()
            }
            STATE_NOT_ENROLLED, STATE_AUTH_FAILED, STATE_TOO_LARGE -> noReask = true
            STATE_CLOSED, STATE_NO_NETWORK -> {
                if (task && !noReask && !clearPending && endedKind !in reaskSeries) {
                    reaskSeries.add(endedKind)
                    log("mg: session ended with a task active -> open_request(1)")
                    send(byteArrayOf(CMD_SESSION.toByte(), SUB_OPEN_REQUEST.toByte(), 1))
                }
            }
        }
    }

    /**
     * What a Wi-Fi device does once its Noise session is up (the
     * reference's start_session): open the /link-control stream, then
     * the link.register record on it. The envelopes queue; flush sends
     * them under the client's credit.
     */
    private fun startSession() {
        log("mg: session OPEN — queueing POST /link-control + link.register")
        outq.addLast(
            MgProto.requestEnvelope(MgProto.requestFrame(CTRL_STREAM_ID, "POST", "/link-control"))
        )
        outq.addLast(
            MgProto.requestEnvelope(
                MgProto.bodyChunkFrame(
                    CTRL_STREAM_ID, MgProto.controlMessage(MiniJson.stringify(registerMessage()))
                )
            )
        )
    }

    private fun onCredit(p: ByteArray) {
        if (p.size < 4) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        if (!helloDone) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        sendCredit += le32At(p, 0)
    }

    private fun onAbort() {
        if (!helloDone) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        log("mg: session abort from the client")
        dropIn(0)
    }

    private fun onWake() {
        // Never sealed, no reply; honored only after the hello.
        if (!helloDone) return
        log("mg: session wake")
        setTask(true)
    }

    /**
     * A task (work that wants a session: a talk press, traffic owed) starts
     * or ends — mg_session_ref's set_task. One starting while no session is
     * open asks for one at once, under the re-ask series rules.
     */
    fun setTask(active: Boolean) {
        task = active
        if (!active || stateOpen || noReask || endedKind in reaskSeries) return
        reaskSeries.add(endedKind)
        log("mg: task started with no session open -> open_request(1)")
        send(byteArrayOf(CMD_SESSION.toByte(), SUB_OPEN_REQUEST.toByte(), 1))
    }

    /**
     * The stack keepalive: while a session is open, the credit the device
     * owes for messages it has fully taken — this device returns a taken
     * message's credit at once, so it always owes 0.
     */
    fun nudge() {
        if (helloDone && stateOpen) sendCreditFrame(0)
    }

    // ------------------------------------------------------------ push-to-talk

    /**
     * The Atom's PTT key went down (mgcommands.h, Push-to-talk): the
     * press is a task (it asks for the VM session with open_request
     * when none is open), then the turn's own frames — [gesture,
     * button_down], then the change_data_type for the capture codec —
     * then the audio frames on Data until the key goes up. Capture is
     * LC3-only in this build (lc3-kotlin, vendored; 021-M2-AUDIO.md): if
     * the persisted audio_codec is SBC the turn is signalled exactly
     * as specified but carries no audio, since there is no SBC
     * encoder. No pre-roll (optional per spec; not implemented).
     */
    fun pttDown() {
        if (!pttEnabled) {
            log("mg: PTT down ignored (push-to-talk disabled by the client)")
            return
        }
        val codec = settingValue(SET_AUDIO_CODEC) ?: AUDIO_CODEC_DEFAULT
        // Go active at touch-down, before the turn's own frames, so
        // the client can speed the link up at the turn's start
        // (mgcommands.h, Link modes).
        linkActivityStart("ptt down")
        setTask(true)
        send(byteArrayOf(CMD_GESTURE.toByte(), GESTURE_BUTTON_DOWN.toByte()))
        sendDataType()
        if (codec == DATA_TYPE_LC3) {
            log("mg: PTT down — task + [gesture, button_down] + change_data_type (LC3); starting capture")
            onCaptureStart(codec)
        } else {
            log("mg: PTT down — task + [gesture, button_down] + change_data_type (${codecName(codec)}); no SBC encoder in this build, signalling only")
        }
    }

    /**
     * The PTT key went up: flush the turn's audio first (onCaptureStop
     * blocks until queued frames are sent), then [gesture, button_up]
     * and [stop_mic] end the utterance. Capture is stopped even when
     * push-to-talk was disabled mid-turn, so the microphone never
     * outlives the press.
     */
    fun pttUp() {
        onCaptureStop()
        if (pttEnabled) {
            log("mg: PTT up — [gesture, button_up] + [stop_mic]")
            send(byteArrayOf(CMD_GESTURE.toByte(), GESTURE_BUTTON_UP.toByte()))
            send(byteArrayOf(CMD_STOP_MIC.toByte()))
        }
        // The turn's activity ends here; the link stays active for
        // the 5 s tail, then returns to the client's mode. Runs even
        // when push-to-talk was disabled mid-turn (no button_up sent),
        // so the link never stays pinned by a turn that ended.
        linkActivityEnd("activity ended")
    }

    /**
     * Turn audio on Data: [payload] is one notification's worth of
     * whole codec frames back to back (see
     * [audioFramesPerNotification] for how many fit). Called by the
     * platform capture pipeline; returns whether the stack accepted
     * the notification.
     */
    fun sendAudioData(payload: ByteArray): Boolean = sendData(payload)

    /** Gives back the un-credited bytes of the data message being received, plus [extra]. */
    private fun dropIn(extra: Int) {
        val held = dataIn.buf?.let { it.size() - dataIn.credited } ?: 0
        val n = held + extra
        dataIn.reset()
        if (n > 0) sendCreditFrame(n)
    }

    private fun sendCreditFrame(n: Int) {
        send(byteArrayOf(CMD_SESSION.toByte(), SUB_CREDIT.toByte()) + le32(n))
    }

    private fun onData(p: ByteArray) {
        if (p.isEmpty()) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        if (!helloDone || !stateOpen) {
            log("mg: session data while not open (helloDone=$helloDone open=$stateOpen)")
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val flags = p[0].toInt() and 0xFF
        var rest = p.copyOfRange(1, p.size)
        if (clearPending || spent()) {
            sessionError(ERR_INVALID_VALUE)
            dropIn(if (flags and FRAG_FIRST != 0) (p.size - 5).coerceAtLeast(0) else p.size - 1)
            return
        }
        val sealed = sealEnc != null
        if (flags and FRAG_FIRST != 0) {
            if (rest.size < 4) {
                sessionError(ERR_INVALID_LENGTH)
                return
            }
            val total = le32At(rest, 0)
            rest = rest.copyOfRange(4, rest.size)
            if (sealed && flags and FRAG_SEALED == 0) {
                sessionError(ERR_INSECURE)
                if (rest.isNotEmpty()) sendCreditFrame(rest.size)
                return
            }
            if (sealed && rest.size < 4) {
                sessionError(ERR_INVALID_LENGTH)
                dropIn(rest.size)
                return
            }
            if (dataIn.buf != null || total == 0L || total > DEVICE_MAX_MESSAGE ||
                (sealed && total <= SEAL_OVERHEAD)
            ) {
                sessionError(ERR_INVALID_VALUE)
                dropIn(rest.size)
                return
            }
            if (sealed) {
                val ctr = MgCrypto.be32At(rest, 0)
                if (!rxOk(ctr)) {
                    log("mg: session data counter $ctr is not the next ($rxNext, hole=$rxHole)")
                    sessionError(ERR_INVALID_VALUE)
                    dropIn(rest.size)
                    return
                }
                rxTake(ctr)
                dataIn.counter = ctr
            }
            dataIn.buf = ByteArrayOutputStream()
            dataIn.total = total.toInt()
            dataIn.credited = 0
        } else if (dataIn.buf == null) {
            sessionError(ERR_INVALID_VALUE)
            dropIn(rest.size)
            return
        }
        val buf = dataIn.buf!!
        if (rest.isEmpty() || buf.size() + rest.size > dataIn.total ||
            ((flags and FRAG_LAST != 0) != (buf.size() + rest.size == dataIn.total)) ||
            (sealed && flags and FRAG_SEALED == 0)
        ) {
            sessionError(ERR_INVALID_VALUE)
            dropIn(rest.size)
            return
        }
        if (buf.size() - dataIn.credited + rest.size > DEVICE_WINDOW) {
            overruns++
            log("mg: session data overrun #$overruns (past the granted window; dropped)")
            sessionError(ERR_INVALID_VALUE)
            dropIn(rest.size)
            return
        }
        buf.write(rest)
        if (flags and FRAG_LAST == 0) {
            val held = buf.size() - dataIn.credited
            if (held >= DEVICE_WINDOW) {
                dataIn.credited += held
                sendCreditFrame(held)
            }
            return
        }
        val message = buf.toByteArray()
        val ctr = dataIn.counter
        val back = message.size - dataIn.credited
        dataIn.reset()
        var payload = message
        if (sealed) {
            val pt = MgCrypto.unseal(sealEnc!!, sealMac!!, MgCrypto.DIR_CLIENT_TO_DEVICE, ctr, message)
            if (pt == null) {
                log("mg: session data refused at its tag (counter $ctr given back)")
                rxUnuse(ctr)
                sessionError(ERR_INVALID_VALUE)
                if (back > 0) sendCreditFrame(back)
                return
            }
            payload = pt
        }
        // The reference's on_data tail: the plaintext must decode as a
        // ServiceResponseEnvelope, or the message is refused (its
        // counter stays used) and its credit given back.
        val envelope = MgProto.envelopePayload(payload)
        if (envelope == null) {
            log("mg: session data refused: not a ServiceResponseEnvelope (counter $ctr stays used)")
            sessionError(ERR_INVALID_VALUE)
            if (back > 0) sendCreditFrame(back)
            return
        }
        if (back > 0) sendCreditFrame(back)
        handlePayload(envelope)
    }

    /**
     * One ServiceResponseEnvelope's payload from the VM: one
     * ServiceFrame (the reference's handle). Body chunks on the
     * /link-control stream accumulate into length-prefixed JSON
     * records; each whole record goes to onControlMessage. Other
     * streams are the session's own (voice, files — later milestones)
     * and are only logged here.
     */
    private fun handlePayload(payload: ByteArray) {
        val frame = MgProto.parse(payload) ?: return
        val stream = (frame[1]?.firstOrNull() as? Long)?.toInt() ?: 0
        val chunkBytes = frame[4]?.firstOrNull() as? ByteArray ?: return
        if (stream != CTRL_STREAM_ID) {
            log("mg: VM session frame on stream $stream (${payload.size} bytes) — not handled in M2")
            return
        }
        val chunk = MgProto.parse(chunkBytes) ?: return
        val data = chunk[1]?.firstOrNull() as? ByteArray ?: ByteArray(0)
        ctrlBuf.write(data)
        while (true) {
            val buf = ctrlBuf.toByteArray()
            if (buf.size < 4) return
            val n = le32At(buf, 0)
            if (n < 0 || buf.size < 4 + n) return
            val body = buf.copyOfRange(4, 4 + n.toInt())
            ctrlBuf.reset()
            if (buf.size > 4 + n) ctrlBuf.write(buf, 4 + n.toInt(), buf.size - 4 - n.toInt())
            if (body.isEmpty()) continue // an empty record is a keepalive
            val msg = try {
                @Suppress("UNCHECKED_CAST")
                MiniJson.parse(String(body, Charsets.UTF_8)) as? Map<String, Any?>
            } catch (e: Exception) {
                null
            }
            if (msg == null) {
                log("mg: /link-control record is not a JSON object (${body.size} bytes); ignored")
                continue
            }
            onControlMessage(msg)
        }
    }

    /**
     * One /link-control record (the reference's on_control): only
     * link.invoke is answered — with a link.result record on the same
     * stream, queued for flush. The link.register reply and anything
     * else need no answer.
     */
    private fun onControlMessage(msg: Map<String, Any?>) {
        if (msg["method"] != "link.invoke") {
            log("mg: /link-control message method=${msg["method"]} (no answer)")
            return
        }
        // Id validation + handler try/catch live in
        // LinkInvoke (record 83 #10): an invalid id
        // drops the invoke unrun, a handler failure
        // still answers ok:false instead of losing
        // the link.result.
        val resultJson = LinkInvoke.resultJson(
            msg, invokeHandler
        ) { log("mg: $it") } ?: return
        outq.addLast(
            MgProto.requestEnvelope(
                MgProto.bodyChunkFrame(
                    CTRL_STREAM_ID,
                    MgProto.controlMessage(resultJson)
                )
            )
        )
    }

    private fun onCredentialsUpdate(p: ByteArray) {
        if (p.isEmpty()) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        if (!helloDone || clearPending || spent()) {
            if (spent()) credIn.reset()
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val flags = p[0].toInt() and 0xFF
        var rest = p.copyOfRange(1, p.size)
        if (flags and FRAG_FIRST != 0) {
            if (rest.size < 4) {
                sessionError(ERR_INVALID_LENGTH)
                return
            }
            val total = le32At(rest, 0)
            rest = rest.copyOfRange(4, rest.size)
            if (flags and FRAG_SEALED == 0) {
                credIn.reset()
                sessionError(ERR_INSECURE)
                return
            }
            if (rest.size < 4) {
                credIn.reset()
                sessionError(ERR_INVALID_LENGTH)
                return
            }
            val ctr = MgCrypto.be32At(rest, 0)
            if (credIn.buf != null || total < SEAL_OVERHEAD + 1 ||
                total > MAX_CREDENTIALS + SEAL_OVERHEAD || !rxOk(ctr)
            ) {
                credIn.reset()
                sessionError(ERR_INVALID_VALUE)
                return
            }
            credIn.counter = ctr
            rxTake(ctr)
            credIn.buf = ByteArrayOutputStream()
            credIn.total = total.toInt()
        } else if (credIn.buf == null) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val buf = credIn.buf!!
        if (rest.isEmpty() || buf.size() + rest.size > credIn.total ||
            ((flags and FRAG_LAST != 0) != (buf.size() + rest.size == credIn.total)) ||
            flags and FRAG_SEALED == 0
        ) {
            credIn.reset()
            sessionError(ERR_INVALID_VALUE)
            return
        }
        buf.write(rest)
        if (flags and FRAG_LAST == 0) return
        val blob = buf.toByteArray()
        val ctr = credIn.counter
        credIn.reset()
        val text = MgCrypto.unseal(sealEnc!!, sealMac!!, MgCrypto.DIR_CLIENT_TO_DEVICE, ctr, blob)
        if (text == null) {
            log("mg: credentials_update refused at its tag (counter $ctr given back)")
            rxUnuse(ctr)
            sessionError(ERR_INVALID_VALUE)
            return
        }
        if (text.size > MAX_CREDENTIALS) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val update = parseCredentialsUpdate(text)
        if (update == null) {
            log("mg: credentials_update malformed (not a JSON pair)")
            sessionError(ERR_INVALID_VALUE)
            return
        }
        // The whole stored document goes back in the next credentials, so
        // it must still fit after the refresh.
        if (credentialsJson(update).toByteArray(Charsets.UTF_8).size > MAX_CREDENTIALS) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val ok = storeCreds(update)
        log("mg: credentials_update stored=$ok (pair lengths ${update.accessToken.length}/${update.refreshToken.length}, expires=${update.expiresAt != null})")
        // The reference: a saved pair clears the no-reask latch (new
        // credentials may fix what ended the session).
        if (ok) noReask = false
        task = true
        sendSaved(ok, update.refreshToken)
        if (ended && !stateOpen) {
            reaskSeries.clear()
            reaskSeries.add(endedKind)
            log("mg: credentials_update while ended -> open_request(1)")
            send(byteArrayOf(CMD_SESSION.toByte(), SUB_OPEN_REQUEST.toByte(), 1))
        }
    }

    private fun parseCredentialsUpdate(text: ByteArray): MgCreds? {
        if (text.isEmpty() || text[0] != 0x7B.toByte()) return null
        val textStr = String(text, Charsets.UTF_8)
        // A duplicate of one of the three known keys is invalid_value in
        // the reference (its pairs hook raises); MiniJson would silently
        // keep the last, so scan the raw object for repeats first.
        if (hasDuplicateKnownKey(textStr)) return null
        val obj = try {
            MiniJson.parse(textStr) as? Map<*, *>
        } catch (e: Exception) {
            null
        } ?: return null
        @Suppress("UNCHECKED_CAST")
        val map = obj as Map<String, Any?>
        val access = (map["access_token"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val refresh = (map["refresh_token"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        // access_expires_at counts only as a positive integer (the
        // reference keeps one that fits 64 bits). MiniJson parses every
        // number to Double, so an integral Double is what an integer
        // literal looks like here; epoch seconds are exact in a Double.
        // (Above 2^63 a Double can no longer name the exact integer the
        // reference would keep; toLong() saturates. Epoch seconds are
        // nowhere near that.)
        val exp = when (val raw = map["access_expires_at"]) {
            is Long -> raw.takeIf { it > 0 }
            is Double -> if (raw > 0.0 && raw == Math.floor(raw) && raw < 1.8446744073709552E19) {
                raw.toLong()
            } else null
            else -> null
        }
        return MgCreds(access, refresh, exp)
    }

    private fun sendSaved(ok: Boolean, refreshToken: String) {
        if (!savedSealed) {
            // The legacy unsealed one-byte answer; it uses no counter.
            send(byteArrayOf(CMD_SESSION.toByte(), SUB_CREDENTIALS_SAVED.toByte(), if (ok) 1 else 0))
            return
        }
        // The sealed answer is held behind a data message whose counter
        // is already reserved, and released right after it (the
        // reference's held / release_held); with none reserved it goes
        // out at once.
        heldSaved.add(if (ok) refreshToken else null)
        if (outCtr == null) releaseHeld()
    }

    private fun onSessionClear(p: ByteArray) {
        if (p.isEmpty()) {
            sessionError(ERR_INVALID_LENGTH)
            return
        }
        if (!helloDone) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        if (spent()) {
            clearIn.reset()
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val flags = p[0].toInt() and 0xFF
        var rest = p.copyOfRange(1, p.size)
        if (flags and FRAG_FIRST != 0) {
            if (rest.size < 4) {
                sessionError(ERR_INVALID_LENGTH)
                return
            }
            val total = le32At(rest, 0)
            rest = rest.copyOfRange(4, rest.size)
            if (sealEnc == null || flags and FRAG_SEALED == 0) {
                clearIn.reset()
                sessionError(ERR_INSECURE)
                return
            }
            if (rest.size < 4) {
                clearIn.reset()
                sessionError(ERR_INVALID_LENGTH)
                return
            }
            val ctr = MgCrypto.be32At(rest, 0)
            if (total != (SEAL_OVERHEAD + 1).toLong() || clearPending || !rxOk(ctr)) {
                clearIn.reset()
                sessionError(ERR_INVALID_VALUE)
                return
            }
            clearIn.counter = ctr
            rxTake(ctr)
            if (credIn.buf != null) {
                // A credentials_update is arriving: busy, its counter used.
                clearIn.reset()
                sessionError(ERR_BUSY)
                return
            }
            clearIn.buf = ByteArrayOutputStream()
            clearIn.total = total.toInt()
        } else if (clearIn.buf == null) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        val buf = clearIn.buf!!
        if (rest.isEmpty() || buf.size() + rest.size > clearIn.total ||
            ((flags and FRAG_LAST != 0) != (buf.size() + rest.size == clearIn.total)) ||
            flags and FRAG_SEALED == 0
        ) {
            clearIn.reset()
            sessionError(ERR_INVALID_VALUE)
            return
        }
        buf.write(rest)
        if (flags and FRAG_LAST == 0) return
        val blob = buf.toByteArray()
        val ctr = clearIn.counter
        clearIn.reset()
        val pt = MgCrypto.unseal(sealEnc!!, sealMac!!, MgCrypto.DIR_CLIENT_TO_DEVICE, ctr, blob)
        if (pt == null) {
            rxUnuse(ctr)
            sessionError(ERR_INVALID_VALUE)
            return
        }
        if (pt.size != 1 || pt[0].toInt() != 0) {
            sessionError(ERR_INVALID_VALUE)
            return
        }
        // Taken: the pair and K are erased at once. The sealed [1]
        // answer goes out on the next device counter once what was
        // already going out is out (the reference's on_clear /
        // clear_answer); then the session ends.
        log("mg: session clear taken — erasing the stored pair and K (forget)")
        clearCreds()
        clearPending = true
        if (outOff == 0) {
            // Nothing of a reserved message went out: it never will,
            // and its counter goes back.
            if (outCtr != null) {
                txNext--
                outCtr = null
                outBlob = null
            }
            outq.clear()
        } else {
            // Only the message part way out goes before the answer.
            while (outq.size > 1) outq.removeLast()
        }
        if (outCtr == null && heldSaved.isEmpty()) clearAnswer()
    }

    /**
     * The sealed [1] answer to a taken clear, on the next device
     * counter; then the session ends. The derived keys stay only to
     * seal this answer.
     */
    private fun clearAnswer() {
        val enc = sealEnc
        val mac = sealMac
        clearPending = false
        if (enc != null && mac != null) {
            val answer = MgCrypto.seal(enc, mac, MgCrypto.DIR_DEVICE_TO_CLIENT, txNext, byteArrayOf(1))
            sendFragmented(SUB_CLEAR, answer, sealed = true)
            txNext++
        }
        helloDone = false
        sealEnc = null
        sealMac = null
        proofMatched = false
        proofClientNonce = null
        proofDeviceNonce = null
        credIn.reset()
        resetSession()
    }

    /**
     * Shallow scan of a flat JSON object for a repeated known key. String
     * escapes are kept raw (a known key written with \u escapes would be
     * missed; the client writes plain ASCII keys).
     */
    private fun hasDuplicateKnownKey(text: String): Boolean {
        val known = setOf("access_token", "refresh_token", "access_expires_at")
        val seen = mutableSetOf<String>()
        var i = 0
        val n = text.length
        fun skipWs() {
            while (i < n && text[i] <= ' ') i++
        }
        fun readString(): String? {
            if (i >= n || text[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = text[i]
                if (c == '\\' && i + 1 < n) {
                    sb.append(text[i + 1])
                    i += 2
                    continue
                }
                if (c == '"') {
                    i++
                    return sb.toString()
                }
                sb.append(c)
                i++
            }
            return null
        }
        fun skipValue() {
            skipWs()
            if (i >= n) return
            when (text[i]) {
                '"' -> readString()
                '{', '[' -> {
                    var depth = 0
                    while (i < n) {
                        val c = text[i]
                        if (c == '"') {
                            readString()
                            continue
                        }
                        if (c == '{' || c == '[') depth++
                        if (c == '}' || c == ']') {
                            depth--
                            if (depth == 0) {
                                i++
                                return
                            }
                        }
                        i++
                    }
                }
                else -> {
                    while (i < n && text[i] != ',' && text[i] != '}') i++
                }
            }
        }
        skipWs()
        if (i >= n || text[i] != '{') return false
        i++
        while (true) {
            skipWs()
            if (i >= n || text[i] == '}') return false
            val key = readString() ?: return false
            if (key in known && !seen.add(key)) return true
            skipWs()
            if (i < n && text[i] == ':') i++
            skipValue()
            skipWs()
            if (i < n && text[i] == ',') {
                i++
                continue
            }
            return false
        }
    }

    // ------------------------------------------------------------ helpers

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )

    private fun le32At(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)
}

/**
 * The protobuf the VM session payload is written in, ported from
 * mg_session_ref.py (which encodes byte for byte as
 * esp32/components/noise_core's ServiceCodec does): zero values are
 * omitted, fields in order. A ServiceRequestEnvelope is the frame in
 * field 2 (field 1, the service, is Daemon = 0 and so omitted); a
 * ServiceResponseEnvelope carries its frame in field 1.
 */
object MgProto {
    fun varint(v: Long): ByteArray {
        var x = v
        val out = ByteArrayOutputStream()
        while (true) {
            val b = (x and 0x7F).toInt()
            x = x ushr 7
            out.write(if (x != 0L) b or 0x80 else b)
            if (x == 0L) return out.toByteArray()
        }
    }

    /** A varint field; omitted when the value is 0. */
    fun vfield(num: Int, v: Long): ByteArray =
        if (v == 0L) ByteArray(0) else varint((num shl 3).toLong()) + varint(v)

    /** A length-delimited field; omitted when empty unless [keepEmpty]. */
    fun dfield(num: Int, data: ByteArray, keepEmpty: Boolean = false): ByteArray {
        if (data.isEmpty() && !keepEmpty) return ByteArray(0)
        return varint(((num shl 3) or 2).toLong()) + varint(data.size.toLong()) + data
    }

    /** A stream-open request frame (field 2 = the request, always present). */
    fun requestFrame(stream: Int, verb: String, path: String): ByteArray {
        val req = dfield(1, verb.toByteArray(Charsets.UTF_8)) +
            dfield(2, path.toByteArray(Charsets.UTF_8))
        return vfield(1, stream.toLong()) + dfield(2, req, keepEmpty = true)
    }

    /** A body chunk frame (field 4 = the chunk; field 1 of it is the data). */
    fun bodyChunkFrame(stream: Int, data: ByteArray, endBody: Boolean = false): ByteArray {
        val chunk = dfield(1, data) + vfield(2, if (endBody) 1 else 0)
        return vfield(1, stream.toLong()) + dfield(4, chunk, keepEmpty = true)
    }

    /** ServiceRequestEnvelope for the Daemon service (0, omitted). */
    fun requestEnvelope(frame: ByteArray): ByteArray = dfield(2, frame)

    /** One /link-control record: uint32 LE length, then the compact JSON. */
    fun controlMessage(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        return byteArrayOf(
            (body.size and 0xFF).toByte(), ((body.size shr 8) and 0xFF).toByte(),
            ((body.size shr 16) and 0xFF).toByte(), ((body.size shr 24) and 0xFF).toByte()
        ) + body
    }

    /**
     * Decodes one protobuf message into field -> values (varints as
     * Long, the rest as ByteArray). Null when the bytes use a wire type
     * outside 0/1/2/5 or overrun the message.
     */
    fun parse(data: ByteArray): Map<Int, List<Any>>? {
        val out = LinkedHashMap<Int, MutableList<Any>>()
        var i = 0
        while (i < data.size) {
            val (key, ni) = readVarint(data, i) ?: return null
            i = ni
            val num = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> {
                    val (v, ni2) = readVarint(data, i) ?: return null
                    i = ni2
                    out.getOrPut(num) { mutableListOf() }.add(v)
                }
                2 -> {
                    val (n, ni2) = readVarint(data, i) ?: return null
                    i = ni2
                    if (n < 0 || n > (data.size - i).toLong()) return null
                    out.getOrPut(num) { mutableListOf() }.add(data.copyOfRange(i, i + n.toInt()))
                    i += n.toInt()
                }
                1 -> {
                    if (data.size - i < 8) return null
                    out.getOrPut(num) { mutableListOf() }.add(data.copyOfRange(i, i + 8))
                    i += 8
                }
                5 -> {
                    if (data.size - i < 4) return null
                    out.getOrPut(num) { mutableListOf() }.add(data.copyOfRange(i, i + 4))
                    i += 4
                }
                else -> return null
            }
        }
        return out
    }

    /**
     * A ServiceResponseEnvelope's payload (field 1, the last one if
     * repeated; empty when absent), or null when the bytes don't decode
     * as noise_core's ServiceCodec decodes them — the reference's
     * envelope_payload rules: field numbers 1..2^29-1 outside
     * 19000..19999, wire types 0/1/2/5 only (field 1 delimited),
     * varints of at most 10 bytes, every value inside the message. So
     * a lone 0x00, or anything starting 0x00, 0x01 or '{', is never an
     * envelope.
     */
    fun envelopePayload(message: ByteArray): ByteArray? {
        var i = 0
        var payload = ByteArray(0)
        while (i < message.size) {
            val (key, ni) = readVarintStrict(message, i) ?: return null
            i = ni
            val num = key ushr 3
            val wire = (key and 7).toInt()
            if (num <= 0 || num >= (1L shl 29) || num in 19000L..19999L ||
                wire !in intArrayOf(0, 1, 2, 5) || (num == 1L && wire != 2)
            ) return null
            when (wire) {
                0 -> {
                    val (_, ni2) = readVarintStrict(message, i) ?: return null
                    i = ni2
                }
                2 -> {
                    val (n, ni2) = readVarintStrict(message, i) ?: return null
                    i = ni2
                    if (n < 0 || n > (message.size - i).toLong()) return null
                    if (num == 1L) payload = message.copyOfRange(i, i + n.toInt())
                    i += n.toInt()
                }
                1 -> {
                    if (message.size - i < 8) return null
                    i += 8
                }
                5 -> {
                    if (message.size - i < 4) return null
                    i += 4
                }
            }
        }
        return payload
    }

    /** Lenient varint (the generic parse): at most 10 bytes. */
    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var v = 0L
        var i = start
        for (n in 0 until 10) {
            if (i >= data.size) return null
            val b = data[i].toInt() and 0xFF
            v = v or ((b and 0x7F).toLong() shl (7 * n))
            i++
            if (b and 0x80 == 0) return v to i
        }
        return null
    }

    /**
     * The ServiceCodec's varint: at most 10 bytes, and the tenth byte
     * may carry only its lowest bit (a value that fits 64 bits).
     */
    private fun readVarintStrict(data: ByteArray, start: Int): Pair<Long, Int>? {
        var v = 0L
        var i = start
        for (n in 0 until 10) {
            if (i >= data.size) return null
            val b = data[i].toInt() and 0xFF
            if (n == 9 && b and 0xFE != 0) return null
            v = v or ((b and 0x7F).toLong() shl (7 * n))
            i++
            if (b and 0x80 == 0) return v to i
        }
        return null
    }
}
