package jp.poi.atomgadget

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Noise_XX_25519_AESGCM_SHA256 initiator, ported from the SDK's Linux
 * reference (linux/src/musegadget/noise/noise_xx.py). Only the
 * initiator side: the device always initiates, with fresh ephemeral
 * and static keys per connection and empty payloads.
 *
 * The nonce IV is 0x00000000 || nonce as BIG-endian u64 — the
 * reference's quirk, not standard Noise little-endian
 * (noise_xx.py build_nonce_iv; 025-REF-IOS-LINUX.md). Getting this
 * wrong fails the handshake against the real VM while passing any
 * self-test, hence the Python interop test (test-noise.sh).
 */
class NoiseException(message: String) : Exception(message)

private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

/** Noise HKDF (2 outputs): temp=HMAC(ck,ikm), o1=HMAC(temp,0x01), o2=HMAC(temp,o1||0x02). */
private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
    val temp = hmacSha256(chainingKey, ikm)
    val o1 = hmacSha256(temp, byteArrayOf(1))
    val o2 = hmacSha256(temp, o1 + byteArrayOf(2))
    return o1 to o2
}

class NoiseCipherState {
    private var key: ByteArray? = null
    private var nonce = 0L
    private var poisoned = false

    fun initializeKey(k: ByteArray) {
        checkAlive()
        require(k.size == 32) { "AES-GCM key must be 32 bytes" }
        key = k.copyOf()
        nonce = 0
    }

    fun hasKey(): Boolean = key != null

    @Synchronized
    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        checkAlive()
        val k = key ?: return plaintext
        return try {
            gcm(Cipher.ENCRYPT_MODE, k, nextNonce(), ad, plaintext)
        } catch (e: Exception) {
            poisoned = true
            throw e
        }
    }

    @Synchronized
    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        checkAlive()
        val k = key ?: return ciphertext
        return try {
            gcm(Cipher.DECRYPT_MODE, k, nextNonce(), ad, ciphertext)
        } catch (e: Exception) {
            poisoned = true
            throw NoiseException("CipherState: decrypt failed")
        }
    }

    private fun checkAlive() {
        if (poisoned) throw NoiseException("CipherState: poisoned after prior failure")
    }

    private fun nextNonce(): Long {
        if (nonce >= MAX_SAFE_NONCE) {
            poisoned = true
            throw NoiseException("CipherState: nonce exhausted")
        }
        return nonce++
    }

    private fun gcm(mode: Int, k: ByteArray, n: Long, ad: ByteArray, data: ByteArray): ByteArray {
        // IV: 4 zero bytes || nonce big-endian (reference quirk).
        val iv = ByteArray(12)
        for (i in 0 until 8) iv[11 - i] = (n ushr (8 * i)).toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        if (ad.isNotEmpty()) cipher.updateAAD(ad)
        return cipher.doFinal(data)
    }

    companion object {
        private const val MAX_SAFE_NONCE = (1L shl 53) - 1
    }
}

private class NoiseSymmetricState {
    private var ck = ByteArray(32)
    private var h = ByteArray(32)
    private var cipher = NoiseCipherState()

    fun initialize() {
        val name = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
        // Protocol name is 29 bytes <= hashlen 32: zero-pad, no hashing.
        h = ByteArray(32)
        name.copyInto(h)
        ck = h.copyOf()
        mixHash(ByteArray(0)) // empty prologue
    }

    fun mixHash(data: ByteArray) {
        h = MessageDigest.getInstance("SHA-256").digest(h + data)
    }

    fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = hkdf2(ck, ikm)
        ck = newCk
        cipher = NoiseCipherState()
        cipher.initializeKey(tempK)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(h, plaintext)
        mixHash(ct)
        return ct
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        ck = ByteArray(32)
        h = ByteArray(32)
        val c1 = NoiseCipherState(); c1.initializeKey(k1)
        val c2 = NoiseCipherState(); c2.initializeKey(k2)
        return c1 to c2
    }
}

/** XX initiator: -> e ; <- e, ee, s, es ; -> s, se. Payloads empty. */
class NoiseXxInitiator {
    private val ss = NoiseSymmetricState()
    private var e: X25519.KeyPair? = null
    private var s: X25519.KeyPair? = null
    private var re: ByteArray? = null
    private var phase = 0 // 0 created, 1 init, 2 msg1 sent, 3 msg2 read, 4 msg3 sent, 5 split, 6 dead

    fun initialize() {
        requirePhase(0, "initialize")
        ss.initialize()
        phase = 1
    }

    fun writeMessage1(): ByteArray {
        requirePhase(1, "writeMessage1")
        return try {
            val kp = X25519.generateKeyPair()
            e = kp
            ss.mixHash(kp.publicKey)
            ss.encryptAndHash(ByteArray(0))
            phase = 2
            kp.publicKey
        } catch (ex: Exception) {
            phase = 6
            throw ex
        }
    }

    /** Returns the (empty) responder payload. */
    fun readMessage2(msg: ByteArray): ByteArray {
        requirePhase(2, "readMessage2")
        if (msg.size < MIN_MSG2_LEN) {
            phase = 6
            throw NoiseException("NoiseXX: message 2 too short (${msg.size} < $MIN_MSG2_LEN)")
        }
        return try {
            var offset = 0
            val remoteE = msg.copyOfRange(offset, offset + 32)
            re = remoteE
            ss.mixHash(remoteE)
            offset += 32
            val ee = X25519.scalarmult(e!!.privateKey, remoteE)
            ss.mixKey(ee)
            val rs = ss.decryptAndHash(msg.copyOfRange(offset, offset + 48))
            offset += 48
            val es = X25519.scalarmult(e!!.privateKey, rs)
            ss.mixKey(es)
            val payload = ss.decryptAndHash(msg.copyOfRange(offset, msg.size))
            phase = 3
            payload
        } catch (ex: Exception) {
            phase = 6
            throw ex
        }
    }

    fun writeMessage3(): ByteArray {
        requirePhase(3, "writeMessage3")
        return try {
            val kp = X25519.generateKeyPair()
            s = kp
            val encS = ss.encryptAndHash(kp.publicKey)
            val se = X25519.scalarmult(kp.privateKey, re!!)
            ss.mixKey(se)
            val encPayload = ss.encryptAndHash(ByteArray(0))
            phase = 4
            encS + encPayload
        } catch (ex: Exception) {
            phase = 6
            throw ex
        }
    }

    /** (send, recv) cipher states for transport. */
    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        requirePhase(4, "split")
        phase = 5
        val result = ss.split()
        e = null; s = null; re = null
        return result
    }

    private fun requirePhase(expected: Int, method: String) {
        if (phase == 6) throw NoiseException("NoiseXX: $method called on dead handshake")
        if (phase != expected) {
            throw NoiseException("NoiseXX: $method in wrong phase (expected $expected, got $phase)")
        }
    }

    companion object {
        private const val MIN_MSG2_LEN = 32 + 48 + 16
    }
}
