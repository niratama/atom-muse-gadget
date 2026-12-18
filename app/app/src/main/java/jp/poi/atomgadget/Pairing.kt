package jp.poi.atomgadget

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Muse Link pairing protocol v5 (community mode), device side.
 *
 * Ported from the reference implementations in the official muse-gadget-sdk:
 * esp32/main/link_pairing.c + pairing_transcript.c (named the reference by
 * protocols/README.md) and linux/src/musegadget/pairing.py, which agree on the
 * wire format. Verified against esp32/tests/vectors/link_pairing_v5.json by
 * PairingVectorTest (see test-pairing.sh).
 *
 * This file is pure JVM (java.security / javax.crypto only) so the exact same
 * code runs in the Android app and in the JVM vector tests.
 *
 * Differences from the ESP32 build, by design for this gadget:
 *  - policy is configurable; production uses "confirm_press" (the Atom has a
 *    physical PTT key), like the ESP32 button builds. The Linux client uses
 *    "confirm_app" instead.
 *  - a gadget's confirm prompt has no timer (CONFIG_MUSE_GADGET_BLE_AUDIO
 *    semantics in link_pairing.c): CONFIRM_REQUIRED does not expire.
 */

class PairingException(val status: String) : Exception(status)

// ---------------------------------------------------------------------------
// base64url (unpadded), with the reference decoder's strictness: only
// [A-Za-z0-9_-], no padding, length % 4 != 1.
// ---------------------------------------------------------------------------

object B64Url {
    fun encode(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun decode(text: String?): ByteArray {
        if (text == null || text.isEmpty() || text.length > 4096 || text.length % 4 == 1) {
            throw IllegalArgumentException("invalid base64url length")
        }
        for (c in text) {
            if (!(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_')) {
                throw IllegalArgumentException("invalid base64url char")
            }
        }
        val padded = text + "=".repeat((4 - text.length % 4) % 4)
        return Base64.getUrlDecoder().decode(padded)
    }
}

// ---------------------------------------------------------------------------
// Minimal JSON parser/serializer: enough for the setup protocol (objects,
// arrays, strings, numbers, booleans, null). Numbers parse to Double.
// ---------------------------------------------------------------------------

object MiniJson {
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.readValue()
        p.skipWs()
        if (!p.atEnd()) throw IllegalArgumentException("trailing data")
        return v
    }

    fun parseObject(text: String): Map<String, Any?> {
        val v = parse(text)
        if (v !is Map<*, *>) throw IllegalArgumentException("not a JSON object")
        @Suppress("UNCHECKED_CAST")
        return v as Map<String, Any?>
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long -> sb.append(v.toString())
            is Double -> writeDouble(sb, v)
            is Float -> writeDouble(sb, v.toDouble())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, value)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                v.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    writeValue(sb, e)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("cannot stringify ${v.javaClass}")
        }
    }

    /**
     * Numbers (record 83 low): NaN/Infinity have no JSON
     * form — emitting them produced invalid JSON the
     * peer then choked on, so refuse loudly instead. A
     * huge integral Double must not saturate through
     * toLong() into Long.MAX_VALUE; beyond the exact
     * Long range it goes out in scientific notation,
     * which is valid JSON. Float is accepted (it used
     * to throw as an unknown type).
     */
    private fun writeDouble(sb: StringBuilder, v: Double) {
        if (!v.isFinite()) {
            throw IllegalArgumentException(
                "cannot stringify non-finite number"
            )
        }
        if (v == Math.floor(v) &&
            v >= Long.MIN_VALUE.toDouble() &&
            v < 9223372036854775808.0 // 2^63, first Double past Long.MAX
        ) {
            sb.append(v.toLong().toString())
        } else {
            sb.append(v.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0
        fun atEnd() = pos >= text.length
        fun skipWs() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun readValue(): Any? {
            if (pos >= text.length) throw IllegalArgumentException("unexpected end")
            return when (text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> readNumber()
            }
        }

        private fun expect(lit: String) {
            if (!text.startsWith(lit, pos)) throw IllegalArgumentException("bad literal")
            pos += lit.length
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < text.length && text[pos] == '}') { pos++; return out }
            while (true) {
                skipWs()
                val key = readString()
                skipWs()
                if (pos >= text.length || text[pos] != ':') throw IllegalArgumentException("expected :")
                pos++
                skipWs()
                out[key] = readValue()
                skipWs()
                if (pos >= text.length) throw IllegalArgumentException("unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return out }
                    else -> throw IllegalArgumentException("expected , or }")
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++ // [
            val out = ArrayList<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') { pos++; return out }
            while (true) {
                skipWs()
                out.add(readValue())
                skipWs()
                if (pos >= text.length) throw IllegalArgumentException("unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return out }
                    else -> throw IllegalArgumentException("expected , or ]")
                }
            }
        }

        private fun readString(): String {
            if (pos >= text.length || text[pos] != '"') throw IllegalArgumentException("expected string")
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) break
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw IllegalArgumentException("bad \\u")
                                sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape $e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun readNumber(): Double {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos] in "0123456789.eE+-") pos++
            if (start == pos) throw IllegalArgumentException("bad value")
            return text.substring(start, pos).toDouble()
        }
    }
}

// ---------------------------------------------------------------------------
// Crypto primitives, mirroring link_pairing.c.
// ---------------------------------------------------------------------------

object PairingCrypto {
    const val VERSION = 5
    const val MODEL = "hatch_link"
    const val SUITE = "p256-hkdf-sha256-aes-gcm-v1"
    const val AUTH_COMMUNITY = "none"
    const val POLICY_BUTTON = "confirm_press"
    const val POLICY_APP = "confirm_app"
    const val RECORD_LABEL = "hatch-link ble setup v1"
    const val SESSION_ID_LABEL = "hatch-link session id v1"
    const val CONFIRM_TIMEOUT_SECONDS = 60

    const val POINT_BYTES = 65
    const val NONCE_BYTES = 16
    const val KEY_BYTES = 32
    const val SESSION_ID_BYTES = 16
    const val GCM_TAG_BYTES = 16

    const val DIR_TO_DEVICE = 0   // "m2d"
    const val DIR_FROM_DEVICE = 1 // "d2m"

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** HKDF (extract + expand), any output length; the protocol uses 32. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = KEY_BYTES): ByteArray {
        val prk = hmacSha256(salt, ikm)
        return hkdfExpand(prk, info, length)
    }

    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int = KEY_BYTES): ByteArray {
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            val n = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }

    /** Canonical v5 transcript (pairing_transcript.c). No trailing newline. */
    fun buildTranscript(
        community: Boolean,
        authEpoch: Int,
        policy: String,
        deviceId: String,
        nodeId: String,
        mac: String,
        firmwareVersion: String,
        mobilePubB64: String,
        devicePubB64: String,
        mobileNonceB64: String,
        deviceNonceB64: String
    ): String {
        val auth = if (community) AUTH_COMMUNITY else "fleet_ecdsa_p256_v1"
        val timeout = if (policy == POLICY_BUTTON) CONFIRM_TIMEOUT_SECONDS else 0
        return listOf(
            "hatch-link-pairing-v$VERSION",
            "version=$VERSION",
            "initiator_role=mobile",
            "responder_role=link",
            "device_id=$deviceId",
            "node_id=$nodeId",
            "mac=$mac",
            "model=$MODEL",
            "firmware_version=$firmwareVersion",
            "selected_cipher_suite=$SUITE",
            "pairing_auth=$auth",
            "pairing_auth_epoch=$authEpoch",
            "pairing_policy=$policy",
            "confirm_timeout_seconds=$timeout",
            "mobile_pub=$mobilePubB64",
            "device_pub=$devicePubB64",
            "mobile_nonce=$mobileNonceB64",
            "device_nonce=$deviceNonceB64"
        ).joinToString("\n")
    }

    class SessionKeys(
        val sessionSecret: ByteArray,
        /** Decrypts records the phone sends ("mobile->device"). */
        val rxKey: ByteArray,
        /** Encrypts records the device sends ("device->mobile"). */
        val txKey: ByteArray,
        val sessionId: ByteArray
    ) {
        val sessionIdB64: String get() = B64Url.encode(sessionId)
    }

    /** Key schedule from link_pairing.c derive_session_keys(). */
    fun deriveSessionKeys(
        ecdhSecret: ByteArray,
        mobileNonce: ByteArray,
        deviceNonce: ByteArray,
        transcriptHash: ByteArray
    ): SessionKeys {
        val salt = sha256(mobileNonce + deviceNonce + transcriptHash)
        val sessionSecret = hkdf(ecdhSecret, salt, RECORD_LABEL.toByteArray(Charsets.US_ASCII))
        val rxKey = hkdfExpand(sessionSecret, "mobile->device".toByteArray(Charsets.US_ASCII))
        val txKey = hkdfExpand(sessionSecret, "device->mobile".toByteArray(Charsets.US_ASCII))
        val sidHash = sha256(
            SESSION_ID_LABEL.toByteArray(Charsets.US_ASCII) + transcriptHash + ecdhSecret
        )
        return SessionKeys(sessionSecret, rxKey, txKey, sidHash.copyOf(SESSION_ID_BYTES))
    }

    fun recordNonce(direction: Int, counter: Long): ByteArray {
        val nonce = ByteArray(12)
        nonce[0] = direction.toByte()
        for (i in 0 until 8) {
            nonce[11 - i] = (counter ushr (8 * i)).toByte()
        }
        return nonce
    }

    fun recordAad(sessionIdB64: String, direction: Int, counter: Long): ByteArray {
        val dir = if (direction == DIR_TO_DEVICE) "m2d" else "d2m"
        return "$RECORD_LABEL|$sessionIdB64|$dir|$counter".toByteArray(Charsets.US_ASCII)
    }

    /** Returns ciphertext and tag separately, as the wire envelope carries them. */
    fun gcmEncrypt(
        key: ByteArray, plaintext: ByteArray, direction: Int, counter: Long, sessionIdB64: String
    ): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BYTES * 8, recordNonce(direction, counter))
        )
        cipher.updateAAD(recordAad(sessionIdB64, direction, counter))
        val sealed = cipher.doFinal(plaintext)
        return Pair(
            sealed.copyOf(sealed.size - GCM_TAG_BYTES),
            sealed.copyOfRange(sealed.size - GCM_TAG_BYTES, sealed.size)
        )
    }

    fun gcmDecrypt(
        key: ByteArray, ciphertext: ByteArray, tag: ByteArray,
        direction: Int, counter: Long, sessionIdB64: String
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BYTES * 8, recordNonce(direction, counter))
        )
        cipher.updateAAD(recordAad(sessionIdB64, direction, counter))
        return cipher.doFinal(ciphertext + tag)
    }

    // ---- P-256 helpers -----------------------------------------------------

    /**
     * secp256r1 domain parameters, constructed from the standard constants
     * instead of AlgorithmParameters so the values are identical (and present)
     * on every provider, including Android 9's Conscrypt.
     */
    val ecParams: ECParameterSpec by lazy {
        fun hex(s: String) = BigInteger(s, 16)
        val p = hex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF")
        val a = hex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC")
        val b = hex("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B")
        val g = ECPoint(
            hex("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296"),
            hex("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5")
        )
        val n = hex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551")
        ECParameterSpec(java.security.spec.EllipticCurve(java.security.spec.ECFieldFp(p), a, b), g, n, 1)
    }

    fun generateKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return gen.generateKeyPair()
    }

    fun publicPointBytes(pub: ECPublicKey): ByteArray {
        val out = ByteArray(POINT_BYTES)
        out[0] = 0x04
        System.arraycopy(toFixed32(pub.w.affineX), 0, out, 1, 32)
        System.arraycopy(toFixed32(pub.w.affineY), 0, out, 33, 32)
        return out
    }

    fun publicFromPointBytes(bytes: ByteArray): ECPublicKey {
        if (bytes.size != POINT_BYTES || bytes[0].toInt() != 0x04) {
            throw IllegalArgumentException("invalid point encoding")
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        if (!isOnCurve(x, y)) throw IllegalArgumentException("point not on curve")
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams)) as ECPublicKey
    }

    fun isOnCurve(x: BigInteger, y: BigInteger): Boolean {
        val curve = ecParams.curve
        val p = (curve.field as java.security.spec.ECFieldFp).p
        val lhs = y.multiply(y).mod(p)
        val rhs = x.multiply(x).multiply(x)
            .add(curve.a.multiply(x))
            .add(curve.b)
            .mod(p)
        return lhs == rhs
    }

    /** ECDH with the shared secret normalized to the 32-byte X coordinate. */
    fun ecdh(privateKey: ECPrivateKey, peerPublic: ECPublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublic, true)
        val secret = ka.generateSecret()
        return when {
            secret.size == KEY_BYTES -> secret
            secret.size < KEY_BYTES -> ByteArray(KEY_BYTES - secret.size) + secret
            else -> secret.copyOfRange(secret.size - KEY_BYTES, secret.size)
        }
    }

    private fun toFixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val n = minOf(raw.size, 32)
        System.arraycopy(raw, raw.size - n, out, 32 - n, n)
        return out
    }
}

// ---------------------------------------------------------------------------
// Session state machine, mirroring link_pairing.c / pairing.py.
// ---------------------------------------------------------------------------

class PairingSession(
    private val nodeId: String,
    private val deviceId: String,
    private val mac: String,
    private val firmwareVersion: String,
    private val policy: String = PairingCrypto.POLICY_BUTTON,
    private val sdkTokenProvider: () -> String? = { null },
    private val keyPairFactory: () -> KeyPair = { PairingCrypto.generateKeyPair() },
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {}
) {
    enum class State { IDLE, WAIT_CLIENT_FINISHED, CONFIRM_REQUIRED, READY, PROVISIONING }

    var state: State = State.IDLE
        private set

    private var keys: PairingCrypto.SessionKeys? = null
    private var rxCounter = 0L
    private var txCounter = 0L
    private var deadlineMs = 0L
    private var confirmationArmed = false
    private var provisionCommitted = false
    private var generation = 0

    val sessionIdB64: String? get() = keys?.sessionIdB64
    val confirmed: Boolean get() = state == State.READY || state == State.PROVISIONING

    @Synchronized
    fun reset() {
        generation++
        clearLocked()
    }

    private fun clearLocked() {
        keys = null
        rxCounter = 0
        txCounter = 0
        deadlineMs = 0
        confirmationArmed = false
        provisionCommitted = false
        state = State.IDLE
    }

    /** True if the session had expired (and was cleared), like expired_locked(). */
    private fun expireLocked(): Boolean {
        if (state == State.IDLE || deadlineMs == 0L) return false
        if (clockMs() <= deadlineMs) return false
        log("pairing session timed out in state $state")
        clearLocked()
        return true
    }

    /**
     * Handle a plaintext pairing_client_hello; returns the pairing_ready JSON.
     * Throws PairingException with the wire status on any failure. A hello that
     * fails validation changes nothing (the reference checks the hello's key
     * material before wiping the old session).
     */
    @Synchronized
    fun handleClientHello(helloJson: String): String {
        val hello = try {
            MiniJson.parseObject(helloJson)
        } catch (e: Exception) {
            throw PairingException("error_pairing_invalid_hello")
        }
        val version = hello["version"]
        if (version !is Number || version.toDouble() != PairingCrypto.VERSION.toDouble()
            || hello["pairing_auth"] != PairingCrypto.AUTH_COMMUNITY
            || hello["pairing_policy"] != policy
        ) {
            throw PairingException("error_pairing_invalid_hello")
        }
        val mobilePubB64 = hello["mobile_pub"] as? String
            ?: throw PairingException("error_pairing_invalid_hello")
        val mobileNonceB64 = hello["mobile_nonce"] as? String
            ?: throw PairingException("error_pairing_invalid_hello")
        val mobilePubBytes: ByteArray
        val mobileNonce: ByteArray
        val mobilePub: ECPublicKey
        try {
            mobilePubBytes = B64Url.decode(mobilePubB64)
            mobileNonce = B64Url.decode(mobileNonceB64)
            if (mobileNonce.size != PairingCrypto.NONCE_BYTES) throw IllegalArgumentException("nonce size")
            mobilePub = PairingCrypto.publicFromPointBytes(mobilePubBytes)
        } catch (e: Exception) {
            throw PairingException("error_pairing_invalid_hello")
        }

        // Validated: start the new session.
        reset()
        val deviceKeyPair = keyPairFactory()
        val devicePubBytes = PairingCrypto.publicPointBytes(deviceKeyPair.public as ECPublicKey)
        val deviceNonce = randomBytes(PairingCrypto.NONCE_BYTES)

        // The transcript carries the canonical re-encodings, as the reference does.
        val mobilePubCanon = B64Url.encode(mobilePubBytes)
        val devicePubCanon = B64Url.encode(devicePubBytes)
        val mobileNonceCanon = B64Url.encode(mobileNonce)
        val deviceNonceCanon = B64Url.encode(deviceNonce)

        val transcript = PairingCrypto.buildTranscript(
            community = true, authEpoch = 0, policy = policy,
            deviceId = deviceId, nodeId = nodeId, mac = mac,
            firmwareVersion = firmwareVersion,
            mobilePubB64 = mobilePubCanon, devicePubB64 = devicePubCanon,
            mobileNonceB64 = mobileNonceCanon, deviceNonceB64 = deviceNonceCanon
        )
        val transcriptHash = PairingCrypto.sha256(transcript.toByteArray(Charsets.UTF_8))
        val ecdhSecret = PairingCrypto.ecdh(deviceKeyPair.private as ECPrivateKey, mobilePub)
        val sessionKeys = PairingCrypto.deriveSessionKeys(ecdhSecret, mobileNonce, deviceNonce, transcriptHash)

        keys = sessionKeys
        rxCounter = 0
        txCounter = 0
        state = State.WAIT_CLIENT_FINISHED
        deadlineMs = clockMs() + CLIENT_FINISHED_TIMEOUT_MS
        log("pairing: session started (session_id=${sessionKeys.sessionIdB64})")

        val reply = linkedMapOf<String, Any?>(
            "type" to "pairing_ready",
            "version" to PairingCrypto.VERSION,
            "device_id" to deviceId,
            "node_id" to nodeId,
            "mac" to mac,
            "model" to PairingCrypto.MODEL,
            "firmware_version" to firmwareVersion,
            "pairing_auth" to PairingCrypto.AUTH_COMMUNITY,
            "pairing_auth_epoch" to 0,
            "pairing_policy" to policy,
            "device_pub" to devicePubCanon,
            "device_nonce" to deviceNonceCanon,
            "transcript_hash" to B64Url.encode(transcriptHash),
            "session_id" to sessionKeys.sessionIdB64
        )
        return MiniJson.stringify(reply)
    }

    /**
     * Open one mobile-to-device pairing_encrypted envelope; returns plaintext.
     * Any failure clears the session and throws PairingException, as the
     * reference does.
     */
    @Synchronized
    fun decrypt(envelopeJson: String): String {
        val sessionKeys = keys
        if (expireLocked() || sessionKeys == null || state == State.IDLE) {
            reset()
            throw PairingException("error_pairing_decrypt")
        }
        try {
            val env = MiniJson.parseObject(envelopeJson)
            if (env["session_id"] != sessionKeys.sessionIdB64) throw IllegalArgumentException("wrong session")
            val counterText = env["counter"] as? String ?: throw IllegalArgumentException("counter not a string")
            if (counterText.isEmpty() || !counterText.all { it in '0'..'9' }) {
                throw IllegalArgumentException("counter not decimal")
            }
            val counter = counterText.toLongOrNull() ?: throw IllegalArgumentException("counter overflow")
            if (counter != rxCounter) throw IllegalArgumentException("unexpected counter $counter != $rxCounter")
            val ciphertext = B64Url.decode(env["ciphertext"] as? String)
            val tag = B64Url.decode(env["tag"] as? String)
            if (tag.size != PairingCrypto.GCM_TAG_BYTES) throw IllegalArgumentException("tag size")
            val plain = PairingCrypto.gcmDecrypt(
                sessionKeys.rxKey, ciphertext, tag,
                PairingCrypto.DIR_TO_DEVICE, counter, sessionKeys.sessionIdB64
            )
            rxCounter++
            return String(plain, Charsets.UTF_8)
        } catch (e: PairingException) {
            throw e
        } catch (e: Exception) {
            reset()
            throw PairingException("error_pairing_decrypt")
        }
    }

    /**
     * The first decrypted record must be exactly {"action":"pairing_client_finished"}.
     * On success the session needs the physical confirmation (CONFIRM_REQUIRED).
     */
    @Synchronized
    fun handleClientFinished(plaintextJson: String): Boolean {
        val ok = try {
            val cmd = MiniJson.parseObject(plaintextJson)
            cmd.size == 1 && cmd["action"] == "pairing_client_finished"
        } catch (e: Exception) {
            false
        }
        if (!ok || expireLocked() || state != State.WAIT_CLIENT_FINISHED || rxCounter != 1L) {
            reset()
            return false
        }
        generation++
        state = State.CONFIRM_REQUIRED
        // A gadget's prompt has no timer: it stays until the press, a dismiss,
        // or the phone giving up (link_pairing.c, CONFIRM_ONE_PRESS builds).
        deadlineMs = 0
        confirmationArmed = false
        log("pairing: client_finished accepted; confirmation required")
        return true
    }

    /** Arm physical input only after the encrypted prompt has been emitted. */
    @Synchronized
    fun armConfirmation() {
        if (state == State.CONFIRM_REQUIRED) confirmationArmed = true
    }

    fun disarmConfirmation() {
        synchronized(this) {
            if (state == State.CONFIRM_REQUIRED) confirmationArmed = false
        }
    }

    /** A press/tap while the prompt is up and armed confirms the session. */
    @Synchronized
    fun confirm(): Boolean {
        if (expireLocked() || state != State.CONFIRM_REQUIRED || !confirmationArmed) return false
        generation++
        state = State.READY
        deadlineMs = clockMs() + CONFIRMED_TIMEOUT_MS
        confirmationArmed = false
        log("pairing: confirmed by physical input")
        return true
    }

    val awaitingConfirmation: Boolean
        @Synchronized get() = state == State.CONFIRM_REQUIRED && !expireLocked()

    @Synchronized
    fun markProvisioning(): Boolean {
        // PROVISIONING is accepted again so a session whose Wi-Fi join
        // failed (wifi_failed) may retry with another network, as
        // protocols/README.md allows. Once a setup commits, the session
        // is consumed: re-setup needs a fresh hello + press.
        if (expireLocked() || provisionCommitted ||
            (state != State.READY && state != State.PROVISIONING)) return false
        generation++
        state = State.PROVISIONING
        deadlineMs = clockMs() + PROVISIONING_TIMEOUT_MS
        return true
    }

    /** Mark this session consumed by a committed provision_v2. */
    @Synchronized
    fun markProvisionCommitted() {
        provisionCommitted = true
    }

    /** Seal a device-to-mobile record; null when there is no live session. */
    @Synchronized
    fun encryptJson(plaintext: String): String? {
        val sessionKeys = keys
        if (expireLocked() || sessionKeys == null || state == State.IDLE) return null
        val counter = txCounter
        val (ciphertext, tag) = PairingCrypto.gcmEncrypt(
            sessionKeys.txKey, plaintext.toByteArray(Charsets.UTF_8),
            PairingCrypto.DIR_FROM_DEVICE, counter, sessionKeys.sessionIdB64
        )
        txCounter++
        val envelope = linkedMapOf<String, Any?>(
            "type" to "pairing_encrypted",
            "session_id" to sessionKeys.sessionIdB64,
            "counter" to counter.toString(),
            "ciphertext" to B64Url.encode(ciphertext),
            "tag" to B64Url.encode(tag)
        )
        return MiniJson.stringify(envelope)
    }

    /**
     * Seal a status record ({"type":"status","status":...}). The
     * pairing_confirmed status carries the device-held sdk_token when one is
     * configured, exactly as the reference firmware does.
     */
    fun encryptStatus(status: String, reason: String? = null): String? {
        val message = LinkedHashMap<String, Any?>()
        message["type"] = "status"
        message["status"] = status
        // wifi_failed may carry a reason (protocols/README.md).
        if (reason != null) message["reason"] = reason
        if (status == "pairing_confirmed") {
            val token = sdkTokenProvider()
            if (!token.isNullOrEmpty()) message["sdk_token"] = token
        }
        return encryptJson(MiniJson.stringify(message))
    }

    companion object {
        const val CLIENT_FINISHED_TIMEOUT_MS = 60_000L
        const val CONFIRMED_TIMEOUT_MS = 120_000L
        const val PROVISIONING_TIMEOUT_MS = 120_000L
    }
}
