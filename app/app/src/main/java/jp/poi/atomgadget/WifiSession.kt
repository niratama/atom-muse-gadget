package jp.poi.atomgadget

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Phase 2 Wi-Fi Noise session. W1: fetch_vms -> WSS -> Noise XX ->
 * link.register -> read loop answering link.invoke. W3 adds:
 *  - residency: a supervisor thread keeps the session up with
 *    capped exponential backoff (W2-lite; token reconciliation with
 *    BLE write-back is still W2 proper);
 *  - POST /chat/subscribe (NDJSON) opened before any chat send, as
 *    the reference does (service.py send_and_wait); a 404 reopens
 *    after the first acknowledged send (the iOS ordering pitfall,
 *    025-REF-IOS-LINUX.md — expected only for unknown side chats,
 *    we post to the main chat);
 *  - voice-memo POST /chat/stream (link_client.py send_voice shape,
 *    chunked upload over 64 KiB) with reply tracking in
 *    [ChatTurnTracker]; the finished reply goes to [onReply].
 * W4 adds network-follow hooks (wake / markNetworkLost) driven by
 * the runtime's ConnectivityManager callback; the backoff itself
 * is unchanged.
 *
 * Token rules unchanged from W1: BLE-provisioned credentials are
 * read-only here; a refresh writes only the wifi_* prefs keys via
 * [storeWifiTokens]. Token values and reply contents are never
 * logged (lengths/status/keys only).
 *
 * Threading: the supervisor thread owns connect + read loop. Voice
 * sends run on their own thread; every encrypt+send pair is
 * serialized under sendLock so Noise nonce order matches wire
 * order. Decryption happens only in the read loop.
 */
class WifiSession(
    private val config: () -> Config?,
    private val registerMessage: (String) -> Map<String, Any?>,
    // Command name + params object (0.18.13 params plumbing).
    private val invokeHandler: (String, Map<String, Any?>) -> Any?,
    private val storeWifiTokens: (access: String, refresh: String) -> Unit,
    // Structured state (record 83 #6): Connecting / Up /
    // Reconnecting(attempt, reason, nextRetry) /
    // Disconnected(reason). The old (up, detail) pair had
    // its detail discarded by the runtime, which left the
    // avatar on "接続中…" through the whole backoff.
    private val onState: (WifiLinkState) -> Unit,
    // (reply text, own-turn user utterance or null) — the
    // utterance pairs into chat history (0.13.2); out-of-turn
    // replies ([to_atom], or all when speak-all is on) pass null.
    // Own-turn final presentation also passes the spoken
    // diff (record 91): intermediate replies already
    // presented early via [onEarlyReply] were read aloud
    // then (record 95), so the final spoken text can be
    // a subset of the displayed text.
    // Out-of-turn replies pass null (speak the full text).
    private val onReply: (String, String?, String?) -> Unit,
    // Intermediate reply early display (record 91): a
    // reply that finished while the agent is still busy
    // (e.g. waiting_for_subagents) is shown in the bubble
    // at once, cumulative across intermediates for the
    // bubble plus the newly claimed diff for TTS
    // (record 95), without history. The final [onReply]
    // still fires at turn end with the full text.
    private val onEarlyReply: (String, String) -> Unit = { _, _ -> },
    // Transcript early display: fired during a turn as soon
    // as tracker.userText changes to a non-empty value (the
    // message.user row landing, incl. held pre-ack rows
    // replayed by acknowledge), well before the reply is
    // presented. A later row replacing the capture fires
    // again with the new text. Content is never logged
    // (length only).
    private val onTranscript: (String) -> Unit = {},
    // Server activity (record 93): agent.status
    // activity_code/text, in or out of turn, for the
    // main-screen state label. Null clears it.
    private val onActivity: (String?, String?) -> Unit = { _, _ -> },
    // 0.10.1 (review #2): fired exactly once per posted voice
    // turn, on every ending (reply presented, empty, ack
    // timeout/non-2xx/unparseable/unbound, send failure, session
    // teardown mid-turn), so the runtime can release the memo
    // wake lock on paths where onReply never runs.
    private val onTurnEnded: () -> Unit = {},
    // Side-chat target (0.13.4): "" = main chat. Read at each
    // subscribe/send/history so a settings change applies
    // without rebuilding the session; reconnectSubscribe()
    // re-targets the live subscription.
    private val chatSessionId: () -> String = { "" },
    // Speak-all-replies setting (0.13.6): read per out-of-turn
    // event by the tracker, so toggling applies live.
    private val speakAllReplies: () -> Boolean = { false },
    private val log: (String) -> Unit
) {
    data class Config(
        val nodeId: String,
        val accessToken: String,
        val refreshToken: String,
        val sdkToken: String?,
        val apiUrlV2: String,
        val noiseHost: String,
        val preferredVmId: String
    )

    private enum class AttemptKind {
        DROPPED, FAILED, AUTH_FAILED, NO_CREDENTIALS
    }

    /** How one attempt ended, with the classified reason. */
    private data class AttemptOutcome(
        val kind: AttemptKind,
        val reason: WifiFailureReason
    )

    @Volatile private var supervisorRunning = false
    @Volatile private var stopRequested = false
    /**
     * Record 83 #6: set when the supervisor exits on
     * AUTH_FAILED / NO_CREDENTIALS. While set, wake() is
     * refused and the network callback must not start()
     * either (W4Policy.networkAction) — only a manual
     * start() (settings button, fresh provisioning)
     * respawns. Guarded by this object's lock for writes;
     * volatile so the runtime can read it lock-free.
     */
    @Volatile private var manualRestartOnly = false
    /** Last Wi-Fi network gone (markNetworkLost) and not
     *  yet seen back (wake / start). While set, attempts
     *  still run on the backoff schedule but never publish
     *  Connecting, so the face is not WORKING offline. */
    @Volatile private var networkLost = false
    @Volatile private var linkState: WifiLinkState =
        WifiLinkState.Disconnected(WifiFailureReason.STOPPED)
    /** Serializes linkState changes + onState callbacks so
     *  publishers on different threads cannot deliver out
     *  of order. Lock order: this -> stateLock; the
     *  callback must not call synchronized WifiSession
     *  methods (volatile reads only). */
    private val stateLock = Any()
    /**
     * W4: a prompt-reconnect request (Wi-Fi became available, or a
     * manual start) that arrived while an attempt was in flight.
     * The backoff wait consumes it and skips the sleep, so the
     * wake is not lost just because it beat the wait. Cleared when
     * the session comes up.
     */
    @Volatile private var wakeRequested = false
    @Volatile private var up = false
    @Volatile private var ws: WebSocketClient? = null
    @Volatile private var transport: NoiseTransport? = null
    @Volatile private var controlStreamId = -1L
    @Volatile private var subscribeStreamId = -1L
    @Volatile private var subscribeOpen = false
    /** Bumped per openSubscribe; stale handlers (replaced
     *  subscription after a side-chat change) must not flip
     *  subscribeOpen for the current one. */
    // Atomic (0.13.10, review #8): bumped from the session,
    // voice-send and side-chat-switch threads alike.
    private val subscribeGeneration = AtomicInteger(0)
    @Volatile private var registerOk = false

    private val sendLock = Any()
    private val wakeLock = Object()
    private val handlers = ConcurrentHashMap<Long, (NoiseEnvelope.Frame) -> Unit>()
    private val tracker = ChatTurnTracker(speakAll = speakAllReplies)
    private val trackerLock = Any()
    @Volatile private var turnPresented = true
    /** Guarded by trackerLock: onTurnEnded still owed for this turn. */
    private var turnCallbackPending = false
    /**
     * Serializes reply presentation callbacks (early,
     * final, out-of-turn) so a ticker-driven final
     * presentation cannot overtake an early display
     * claimed just before it (record 91), and vice
     * versa. Claims happen under trackerLock; callbacks
     * run under this lock only, never both.
     */
    private val presentationLock = Any()

    fun isUp(): Boolean = up
    fun isRunning(): Boolean = supervisorRunning
    fun state(): WifiLinkState = linkState
    fun isManualRestartOnly(): Boolean = manualRestartOnly

    /**
     * Publish a state change (deduped). [up] follows the
     * state, so PTT routing and the display cannot drift.
     * Caller may hold this object's lock (start / wake /
     * stop / supervise finally); lock order this ->
     * stateLock, and the callback only reads volatiles.
     */
    private fun publish(state: WifiLinkState) {
        synchronized(stateLock) {
            if (linkState == state) return
            linkState = state
            up = state is WifiLinkState.Up
            if (up) wakeRequested = false
            onState(state)
        }
    }

    /**
     * Publish from the supervisor / read loop, unless a
     * stop (or a terminal exit) has already superseded
     * this attempt — a stale Reconnecting must not
     * overwrite stop()'s Disconnected(STOPPED).
     */
    private fun publishIfActive(state: WifiLinkState) {
        synchronized(this) {
            if (stopRequested || manualRestartOnly) return
            publish(state)
        }
    }

    /**
     * Start the supervisor if needed. A manual start while
     * backing off wakes it immediately. This is also the
     * only way back from an auth / no-credentials exit
     * (record 83 #6): it clears [manualRestartOnly].
     */
    fun start(reason: String): Boolean {
        val spawned = synchronized(this) {
            manualRestartOnly = false
            networkLost = false
            if (supervisorRunning) {
                log(
                    "wifi-session: reconnect requested ($reason); " +
                        "waking supervisor"
                )
                // A start racing a stop (supervisor still
                // winding down) cancels the stop instead of
                // being swallowed by it. wakeRequested
                // doubles as the restart request if the
                // supervisor is already on its way out
                // (review #3): supervise()'s finally
                // re-checks it under this same lock and
                // respawns instead of exiting supervisorless.
                stopRequested = false
                wakeRequested = true
                if (!up) publish(WifiLinkState.Connecting)
                false
            } else {
                stopRequested = false
                spawnSupervisorLocked(reason)
                if (!up) publish(WifiLinkState.Connecting)
                true
            }
        }
        synchronized(wakeLock) { wakeLock.notifyAll() }
        return spawned
    }

    /** Caller holds this object's lock (start / supervise finally). */
    private fun spawnSupervisorLocked(reason: String) {
        supervisorRunning = true
        Thread({ supervise(reason) }, "wifi-session").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * Stop the supervisor. Synchronized with start / wake /
     * the supervise finally (record 83 #6): a wake that
     * lands while the supervisor is winding down can no
     * longer read supervisorRunning=true, return true, and
     * then watch the finally exit supervisorless — the
     * exit decision and every wake/stop are atomic under
     * this lock, so one of them wins cleanly.
     */
    fun stop() {
        synchronized(this) {
            stopRequested = true
            wakeRequested = false
            publish(
                WifiLinkState.Disconnected(
                    WifiFailureReason.STOPPED
                )
            )
        }
        synchronized(wakeLock) { wakeLock.notifyAll() }
        try { ws?.close() } catch (_: Exception) {}
    }

    /**
     * W4 network-follow: Wi-Fi became available while the
     * supervisor is backing off (or mid-attempt). Wake it
     * now instead of letting it sleep out the backoff; the
     * failure budget is unchanged (a supervisor that
     * already gave up is restarted by start(), with a
     * fresh budget). Returns false when no supervisor is
     * running — the caller then starts one — and also
     * when stopped or in manual-restart-only (auth /
     * no-credentials) state, where the caller must NOT
     * start one (W4Policy.networkAction gates that).
     */
    fun wake(reason: String): Boolean {
        synchronized(this) {
            if (!supervisorRunning || stopRequested ||
                manualRestartOnly
            ) {
                return false
            }
            log(
                "wifi-session: wake requested ($reason); " +
                    "reconnecting promptly"
            )
            networkLost = false
            wakeRequested = true
            if (!up) publish(WifiLinkState.Connecting)
        }
        synchronized(wakeLock) { wakeLock.notifyAll() }
        return true
    }

    /**
     * W4 network-follow: the last Wi-Fi network went away.
     * Mark the session down immediately (Disconnected /
     * NETWORK, never the WORKING face) and close the
     * socket so the read loop ends now instead of at the
     * next ping timeout; the supervisor then retries under
     * its normal backoff, and wake() on the network's
     * return cuts that wait short. A stopped or
     * auth-terminal session keeps its own reason.
     */
    fun markNetworkLost() {
        synchronized(this) {
            networkLost = true
            if (supervisorRunning && !stopRequested &&
                !manualRestartOnly
            ) {
                log("wifi-session: Wi-Fi lost; marking session down")
                publish(
                    WifiLinkState.Disconnected(
                        WifiFailureReason.NETWORK
                    )
                )
            }
        }
        try { ws?.close() } catch (_: Exception) {}
    }

    private fun supervise(reason: String) {
        var failures = 0
        var backoffMs = INITIAL_BACKOFF_MS
        // Terminal state for the finally to publish if this
        // supervisor exits without respawning.
        var exitState: WifiLinkState =
            WifiLinkState.Disconnected(WifiFailureReason.STOPPED)
        try {
            log("wifi-session: supervisor starting ($reason)")
            while (!stopRequested) {
                // Connecting only for an attempt actually in
                // flight, and not while the network is known
                // gone (record 83 #6).
                if (!networkLost) {
                    publishIfActive(WifiLinkState.Connecting)
                }
                val upSince = System.currentTimeMillis()
                val outcome = try {
                    runSession()
                } catch (e: Exception) {
                    log(
                        "wifi-session: attempt ended with " +
                            "${e.javaClass.simpleName}: ${e.message}"
                    )
                    val reason = if (e is WebSocketException &&
                        e.httpStatus > 0
                    ) {
                        WifiLinkStates.classifyHttpStatus(
                            e.httpStatus
                        )
                    } else {
                        WifiLinkStates.classifyFailure(e)
                    }
                    AttemptOutcome(
                        if (reason == WifiFailureReason.AUTH) {
                            AttemptKind.AUTH_FAILED
                        } else {
                            AttemptKind.FAILED
                        },
                        reason
                    )
                }
                if (stopRequested) break
                when (outcome.kind) {
                    AttemptKind.NO_CREDENTIALS,
                    AttemptKind.AUTH_FAILED -> {
                        log(
                            "wifi-session: ${outcome.reason} " +
                                "(${outcome.kind}); supervisor " +
                                "stopping (manual start only)"
                        )
                        // Atomic with wake(): from here a
                        // wake is refused and any wake that
                        // raced in before the classification
                        // is dropped, so the finally cannot
                        // respawn into dead credentials.
                        synchronized(this) {
                            manualRestartOnly = true
                            wakeRequested = false
                        }
                        exitState = WifiLinkState.Disconnected(
                            outcome.reason
                        )
                        return
                    }
                    else -> Unit
                }
                if (registerOk &&
                    System.currentTimeMillis() - upSince >=
                    STABLE_UP_MS
                ) {
                    failures = 0
                    backoffMs = INITIAL_BACKOFF_MS
                }
                failures++
                if (failures > MAX_CONSECUTIVE_FAILURES) {
                    log(
                        "wifi-session: $failures consecutive " +
                            "failures; supervisor stopping " +
                            "(manual start retries)"
                    )
                    exitState = WifiLinkState.Disconnected(
                        outcome.reason
                    )
                    return
                }
                // Decide the wait first so Reconnecting can
                // carry the real next-retry delay; a pending
                // wake means no sleep at all.
                val waitMs = synchronized(wakeLock) {
                    if (wakeRequested && !stopRequested) {
                        wakeRequested = false
                        log(
                            "wifi-session: wake pending; " +
                                "reconnecting now (failure " +
                                "$failures/" +
                                "$MAX_CONSECUTIVE_FAILURES)"
                        )
                        0L
                    } else {
                        log(
                            "wifi-session: reconnect in " +
                                "${backoffMs / 1000}s (failure " +
                                "$failures/" +
                                "$MAX_CONSECUTIVE_FAILURES, " +
                                "reason=${outcome.reason})"
                        )
                        backoffMs
                    }
                }
                // The backoff wait is Reconnecting, not
                // Connecting: the face goes dark and the
                // summary shows attempt / reason / next.
                publishIfActive(
                    WifiLinkState.Reconnecting(
                        attempt = failures,
                        maxAttempts = MAX_CONSECUTIVE_FAILURES,
                        reason = outcome.reason,
                        nextRetryMs = waitMs
                    )
                )
                if (waitMs > 0L) {
                    synchronized(wakeLock) {
                        // Re-check under wakeLock: a wake
                        // that landed after the decision
                        // above notified before we waited.
                        if (!wakeRequested && !stopRequested) {
                            try {
                                wakeLock.wait(waitMs)
                            } catch (_: InterruptedException) {}
                        }
                        wakeRequested = false
                    }
                }
                backoffMs = minOf(backoffMs * 2, MAX_BACKOFF_MS)
            }
        } finally {
            // Exit decision atomic with start() / wake() /
            // stop() (review #3, record 83 #6): a manual
            // start that landed while this supervisor was
            // winding down respawns a fresh supervisor
            // instead of being lost; a wake cannot (it is
            // refused once manualRestartOnly / stopRequested
            // is set, and cleared when they are set). The
            // terminal state is published under the same
            // lock so a racing start's Connecting cannot be
            // overwritten by a stale Disconnected.
            val respawn = synchronized(this) {
                if (wakeRequested && !stopRequested &&
                    !manualRestartOnly
                ) {
                    wakeRequested = false
                    spawnSupervisorLocked(
                        "restart after supervisor exit"
                    )
                    true
                } else {
                    supervisorRunning = false
                    publish(exitState)
                    false
                }
            }
            if (respawn) {
                log(
                    "wifi-session: supervisor restarting " +
                        "(start raced exit)"
                )
            } else {
                log("wifi-session: supervisor stopped")
            }
        }
    }

    /** One connect + read-loop attempt. Returns why it ended. */
    private fun runSession(): AttemptOutcome {
        registerOk = false
        subscribeOpen = false
        handlers.clear()
        // New session = new subscribe stream with fresh seq
        // numbering (0.13.10, review #2).
        synchronized(trackerLock) { tracker.resetStreamSeq() }
        val cfg = config() ?: run {
            log("wifi-session: no provisioned credentials; not starting")
            return AttemptOutcome(
                AttemptKind.NO_CREDENTIALS,
                WifiFailureReason.NO_CREDENTIALS
            )
        }
        val apiRoot = apiRoot(cfg.apiUrlV2)
        val noiseHost = noiseHost(cfg.noiseHost)
        log("wifi-session: api=$apiRoot noise_host=$noiseHost node=${cfg.nodeId}")

        var access = cfg.accessToken
        var refresh = cfg.refreshToken
        var fetch = fetchVms(apiRoot, access)
        var vms = fetch.vms
        var status = fetch.httpStatus
        if (status == 401 || status == 403) {
            log(
                "wifi-session: fetch_vms $status; " +
                    "refreshing device token"
            )
            val refreshed = refreshTokens(apiRoot, refresh, cfg)
            // Only an explicit auth refusal kills the supervisor;
            // a transient refresh failure (Wi-Fi blip, 5xx) stays
            // on the backoff retry path (review #4).
            val tokens = refreshed.tokens ?: return if (
                WifiSessionPolicy.refreshFailureIsAuth(refreshed.httpStatus)
            ) {
                AttemptOutcome(
                    AttemptKind.AUTH_FAILED,
                    WifiFailureReason.AUTH
                )
            } else {
                log(
                    "wifi-session: token refresh failed transiently " +
                        "(status=${refreshed.httpStatus}); will retry"
                )
                AttemptOutcome(
                    AttemptKind.FAILED, refreshed.reason
                )
            }
            access = tokens.first
            refresh = tokens.second
            storeWifiTokens(access, refresh)
            fetch = fetchVms(apiRoot, access)
            vms = fetch.vms
            status = fetch.httpStatus
            if (status == 401 || status == 403) {
                return AttemptOutcome(
                    AttemptKind.AUTH_FAILED,
                    WifiFailureReason.AUTH
                )
            }
        }
        if (vms.isEmpty()) {
            log(
                "wifi-session: fetch_vms gave no VMs " +
                    "(status=$status, reason=${fetch.reason})"
            )
            return AttemptOutcome(
                AttemptKind.FAILED, fetch.reason
            )
        }
        val vm = selectVm(vms, cfg.preferredVmId)
        log(
            "wifi-session: fetch_vms OK (${vms.size} VMs), selected " +
                "vm_id=${vm.vmId} default=${vm.isDefault}"
        )

        val client = try {
            openNoiseSocket(noiseHost, vm)
        } catch (e: WebSocketException) {
            if (e.httpStatus == 401 || e.httpStatus == 403) {
                log("wifi-session: upgrade HTTP ${e.httpStatus}; re-fetching VMs once")
                val vms2 = fetchVms(apiRoot, access).vms
                val vm2 = selectVm(vms2.ifEmpty { vms }, cfg.preferredVmId)
                openNoiseSocket(noiseHost, vm2)
            } else throw e
        }
        ws = client
        try {
            log("wifi-session: websocket upgraded")
            val initiator = NoiseXxInitiator()
            initiator.initialize()
            client.sendBinary(initiator.writeMessage1())
            val msg2 = client.receiveBinary()
            initiator.readMessage2(msg2)
            client.sendBinary(initiator.writeMessage3())
            val (send, recv) = initiator.split()
            val tp = NoiseTransport(send, recv)
            transport = tp
            log("wifi-session: Noise handshake OK")

            val registerId = UUID.randomUUID().toString()
            val decoder = ControlMessageDecoder()
            // Handler needs the stream id, which encryption
            // allocates; a one-element holder breaks the cycle
            // while still registering before the send.
            val controlId = longArrayOf(-1L)
            val control = sendWithHandler(
                client,
                { frame ->
                    onControlFrame(client, tp, controlId[0], registerId, decoder, frame)
                }
            ) {
                tp.startStreamRequest(
                    "POST", CONTROL_PATH, service = NoiseEnvelope.SERVICE_GADGET
                ).also { controlId[0] = it.streamId }
            }
            controlStreamId = control.streamId
            val registerJson = MiniJson.stringify(registerMessage(registerId))
            sendControlMessage(client, tp, control.streamId, registerJson)
            log("wifi-session: link.register sent (id=$registerId, ${registerJson.length} chars)")

            // Subscription before any chat send (service.py).
            openSubscribe(client, tp)

            val ticker = Thread({ turnTicker() }, "wifi-turn-ticker").also {
                it.isDaemon = true
                it.start()
            }
            try {
                readLoop(client, tp)
            } finally {
                ticker.interrupt()
            }
            // Clean read-loop exit: stop() or the socket
            // closed under us by markNetworkLost().
            return AttemptOutcome(
                AttemptKind.DROPPED,
                if (networkLost) {
                    WifiFailureReason.NETWORK
                } else {
                    WifiFailureReason.UNKNOWN
                }
            )
        } finally {
            transport = null
            controlStreamId = -1
            subscribeStreamId = -1
            subscribeOpen = false
            handlers.clear()
            finishTurn()
            try { client.close() } catch (_: Exception) {}
            if (ws === client) ws = null
        }
    }

    private fun openNoiseSocket(noiseHost: String, vm: Vm): WebSocketClient {
        // vm_id verbatim: hyphens must not be %2D-encoded (iOS finding).
        val path = "/v1/noise?vm_id=" + encodeQueryComponent(vm.vmId)
        return WebSocketClient.connect(
            host = noiseHost,
            path = path,
            headers = mapOf(
                "Authorization" to "Bearer ${vm.authToken}",
                "User-Agent" to USER_AGENT
            )
        )
    }

    /** encodeURIComponent-style, matching link_client.py _URI_COMPONENT_SAFE. */
    private fun encodeQueryComponent(value: String): String {
        val safe = "-_.!~*'()"
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in safe) {
                sb.append(ch)
            } else {
                sb.append('%').append(String.format("%02X", c))
            }
        }
        return sb.toString()
    }

    private fun httpHeaders(extra: List<NoiseEnvelope.Header>): List<NoiseEnvelope.Header> =
        extra + listOf(
            NoiseEnvelope.Header("x-request-id", UUID.randomUUID().toString()),
            NoiseEnvelope.Header("x-app-id", "musegadget")
        )

    /**
     * An encrypt/send failure after encryption has begun may
     * have advanced the Noise send nonce without the frame
     * reaching the wire; client and server nonces then diverge
     * permanently and every later send fails decryption
     * (0.13.10, review #1). The only safe recovery is to close
     * the socket and let the supervisor reconnect with a fresh
     * handshake.
     */
    private fun closeAfterSendFailure(client: WebSocketClient, e: Exception) {
        log(
            "wifi-session: send failed after encrypt " +
                "(${e.javaClass.simpleName}: ${e.message}); " +
                "closing socket for reconnect (nonce safety)"
        )
        try { client.close() } catch (_: Exception) { /* ignore */ }
    }

    /**
     * Encrypt, register the response handler, then send — all
     * under sendLock (review #3). Registering after sendBinary
     * raced the read loop: a fast response found no handler and
     * was dropped, leaving the sender to time out. The handler
     * is in place before any frame reaches the wire; a send
     * failure unregisters it again.
     */
    private fun sendWithHandler(
        client: WebSocketClient,
        handler: (NoiseEnvelope.Frame) -> Unit,
        encrypt: () -> NoiseTransport.Encrypted
    ): NoiseTransport.Encrypted = synchronized(sendLock) {
        var enc: NoiseTransport.Encrypted? = null
        try {
            enc = encrypt()
            handlers[enc.streamId] = handler
            for (frame in enc.frames) client.sendBinary(frame)
        } catch (e: Exception) {
            enc?.let { handlers.remove(it.streamId) }
            closeAfterSendFailure(client, e)
            throw e
        }
        enc!!
    }

    /** Encrypt + send atomically: nonce order must match wire order. */
    private fun sendEncrypted(client: WebSocketClient, frames: () -> List<ByteArray>) {
        synchronized(sendLock) {
            try {
                for (frame in frames()) client.sendBinary(frame)
            } catch (e: Exception) {
                closeAfterSendFailure(client, e)
                throw e
            }
        }
    }

    /**
     * Best-effort stream reset (0.13.10, review #8): tell the
     * server to stop sending on a stream nobody reads any more
     * (history timeout/overflow), instead of letting a late
     * large response stream into the void. Failure is logged
     * only — sendEncrypted already closed the socket if the
     * nonce may have diverged.
     */
    private fun resetStreamQuietly(
        client: WebSocketClient, tp: NoiseTransport,
        streamId: Long, why: String
    ) {
        try {
            sendEncrypted(client) { tp.encryptReset(streamId) }
        } catch (e: Exception) {
            log(
                "wifi-session: stream reset failed ($why, " +
                    "${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    private fun sendControlMessage(
        client: WebSocketClient, tp: NoiseTransport, streamId: Long, json: String
    ) {
        val data = json.toByteArray(Charsets.UTF_8)
        require(data.size + 4 <= MAX_CONTROL_MESSAGE_BYTES) { "control message too large" }
        val framed = ByteArray(4 + data.size)
        framed[0] = data.size.toByte()
        framed[1] = (data.size ushr 8).toByte()
        framed[2] = (data.size ushr 16).toByte()
        framed[3] = (data.size ushr 24).toByte()
        data.copyInto(framed, 4)
        synchronized(sendLock) {
            try {
                val frames = tp.encryptBodyChunk(
                    streamId, framed, service = NoiseEnvelope.SERVICE_GADGET
                )
                for (frame in frames) client.sendBinary(frame)
            } catch (e: Exception) {
                closeAfterSendFailure(client, e)
                throw e
            }
        }
    }

    // -----------------------------------------------------------------------
    // Chat subscribe + voice memo (W3)
    // -----------------------------------------------------------------------

    private fun openSubscribe(client: WebSocketClient, tp: NoiseTransport) {
        val sessionId = chatSessionId()
        val body = ChatSubscribe.bodyJson(sessionId)
            .toByteArray(Charsets.UTF_8)
        val generation = subscribeGeneration.incrementAndGet()
        val ndjson = NdjsonDecoder()
        val enc = sendWithHandler(client, { frame ->
            if (generation != subscribeGeneration.get()) {
                // Replaced subscription (side-chat change): its
                // late frames/end must not touch current state.
                return@sendWithHandler
            }
            when (frame) {
                is NoiseEnvelope.Response -> {
                    if (frame.status in 200..299) {
                        subscribeOpen = true
                        log("wifi-session: chat subscribe open (status=${frame.status})")
                    } else {
                        subscribeOpen = false
                        log(
                            "wifi-session: chat subscribe HTTP ${frame.status}" +
                                if (frame.status == 404) {
                                    " (will reopen after first send)"
                                } else ""
                        )
                    }
                    if (frame.body.isNotEmpty()) onChatBytes(ndjson, frame.body)
                    if (frame.endBody) {
                        // Server ended the subscription cleanly;
                        // without this the next memo never
                        // re-subscribes (review #12).
                        subscribeOpen = false
                        log("wifi-session: chat subscribe ended (endBody)")
                    }
                }
                is NoiseEnvelope.BodyChunk -> {
                    onChatBytes(ndjson, frame.data)
                    if (frame.endBody) {
                        subscribeOpen = false
                        log("wifi-session: chat subscribe ended (endBody)")
                    }
                }
                is NoiseEnvelope.Reset -> {
                    subscribeOpen = false
                    log(
                        "wifi-session: chat subscribe reset code=${frame.code} " +
                            "reason=${frame.reason}"
                    )
                }
            }
        }) {
            tp.encryptHttpRequest(
                "POST", SUBSCRIBE_PATH, body,
                headers = httpHeaders(
                    listOf(
                        NoiseEnvelope.Header("Content-Type", "application/json"),
                        NoiseEnvelope.Header("Accept", "application/x-ndjson")
                    )
                )
            )
        }
        subscribeStreamId = enc.streamId
        log(
            "wifi-session: chat subscribe requested " +
                "(stream=${enc.streamId}, sideChat=" +
                if (sessionId.isEmpty()) "main"
                else sessionId.take(8) + "…)"
        )
    }

    /**
     * Side-chat setting changed (0.13.4): reset the old
     * subscription stream and open a new one for the current
     * chatSessionId. No-op while the session is down — the
     * next connect subscribes with the new id anyway. A 404
     * (side chat not created yet) is handled by the existing
     * reopen-after-first-send path.
     */
    fun reconnectSubscribe(reason: String) {
        val tp = transport
        val client = ws
        if (!up || tp == null || client == null) {
            log("wifi-session: subscribe reconnect deferred ($reason; session down)")
            return
        }
        val oldStream = subscribeStreamId
        subscribeOpen = false
        // The new subscription is a new stream for a (possibly)
        // different chat: seq dedup restarts with it, or
        // out-of-turn replies are dropped until the next turn
        // (0.13.10, review #2).
        synchronized(trackerLock) { tracker.resetStreamSeq() }
        if (oldStream >= 0) {
            handlers.remove(oldStream)
            try {
                sendEncrypted(client) { tp.encryptReset(oldStream) }
            } catch (e: Exception) {
                // sendEncrypted already closed the socket
                // (nonce may have diverged): opening the
                // new subscription on it is pointless
                // (record 83 low). The supervisor's next
                // connect subscribes with the new id.
                log(
                    "wifi-session: subscribe reset failed " +
                        "(${e.javaClass.simpleName}: ${e.message}); " +
                        "not reopening on the closed socket"
                )
                return
            }
        }
        log("wifi-session: reopening chat subscribe ($reason)")
        try {
            openSubscribe(client, tp)
        } catch (e: Exception) {
            log(
                "wifi-session: subscribe reopen failed " +
                    "(${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    /** NDJSON lines (link_client.py subscribe_chat), bounded per line. */
    private class NdjsonDecoder {
        private var buf = ByteArray(0)

        fun feed(data: ByteArray): List<String> {
            buf += data
            val out = mutableListOf<String>()
            while (true) {
                val nl = buf.indexOf('\n'.code.toByte())
                if (nl < 0) {
                    if (buf.size > MAX_CHAT_EVENT_BYTES) {
                        buf = ByteArray(0)
                        throw NoiseException("chat event exceeds 256 KiB")
                    }
                    break
                }
                val line = buf.copyOfRange(0, nl)
                buf = buf.copyOfRange(nl + 1, buf.size)
                if (line.isNotEmpty()) out.add(String(line, Charsets.UTF_8))
            }
            return out
        }
    }

    /** Assistant payload shapes already logged (record 109). */
    private val assistantShapesLogged = LinkedHashSet<String>()

    /**
     * Shape-only log for assistant completion events,
     * in or out of turn (record 109): the old diagnostic
     * only ran during an own turn, so Web-started replies
     * left no shape at all and label-only display_text
     * could not be told apart from a client-side strip.
     * Deduped by shape; no text/labels/paths/ids.
     */
    private fun logAssistantShape(event: Map<String, Any?>) {
        val name = event["event"] as? String ?: return
        if (name != "message.assistant" &&
            name != "delta.message_done") return
        @Suppress("UNCHECKED_CAST")
        val payload = event["payload"] as? Map<String, Any?>
        if (payload?.get("role") == "user") return
        val shape = "wifi-session: assistant shape event=$name " +
            assistantPayloadShape(payload)
        synchronized(assistantShapesLogged) {
            if (!assistantShapesLogged.add(shape)) return
            while (assistantShapesLogged.size > 32) {
                assistantShapesLogged.remove(
                    assistantShapesLogged.first())
            }
        }
        log(shape)
    }

    private fun onChatBytes(ndjson: NdjsonDecoder, data: ByteArray) {
        val lines = try {
            ndjson.feed(data)
        } catch (e: Exception) {
            log("wifi-session: chat stream dropped (${e.message})")
            return
        }
        for (line in lines) {
            val event = try {
                MiniJson.parseObject(line)
            } catch (e: Exception) {
                log("wifi-session: dropping malformed chat event (${line.length} chars)")
                continue
            }
            if (event["type"] != "event") {
                if (synchronized(trackerLock) { tracker.isActive }) {
                    log(
                        "wifi-session: chat non-event type=${event["type"]} " +
                            "keys=${event.keys}"
                    )
                }
                continue
            }
            captureActivity(event)
            logAssistantShape(event)
            val marked: ChatTurnTracker.OutOfTurnPresentation?
            val decision: String
            val state: String
            val wasActive: Boolean
            val transcript: String?
            synchronized(trackerLock) {
                wasActive = tracker.isActive
                val userTextBefore = tracker.userText
                marked = tracker.feedPresentation(event)
                transcript = transcriptChange(
                    wasActive, userTextBefore, tracker.userText
                )
                decision = tracker.lastDecision
                state = tracker.debugState()
            }
            if (wasActive) {
                // Diagnostic shape log: names/keys/id lengths only,
                // never content or id values.
                @Suppress("UNCHECKED_CAST")
                val payload = event["payload"] as? Map<String, Any?>
                fun idLen(vararg keys: String): Int =
                    keys.firstNotNullOfOrNull { k ->
                        (payload?.get(k) as? String)?.length
                            ?: (event[k] as? String)?.length
                    } ?: -1
                log(
                    "wifi-session: chat event name=${event["event"]} " +
                        "seq=${event["seq"]} keys=${event.keys} " +
                        "payloadKeys=${payload?.keys} " +
                        "msgIdLen=${idLen("message_id", "id")} " +
                        "parentLen=${idLen("reply_to_message_id", "parent_message_id")} " +
                        "sessionLen=${idLen("session_id")} " +
                        "role=${payload?.get("role")} " +
                        "status=${payload?.get("status")} " +
                        "activity=${payload?.get("activity_code")} " +
                        "textLen=${(payload?.get("text") as? String)?.length ?: -1} " +
                        "displayLen=${(payload?.get("display_text") as? String)?.length ?: -1} " +
                        "contentLen=${(payload?.get("content") as? String)?.length ?: -1} " +
                        "decision=$decision $state"
                )
            }
            // Early display, outside trackerLock like onReply.
            if (transcript != null) fireTranscript(transcript)
            if (marked != null) {
                log(
                    "wifi-session: out-of-turn reply presented " +
                        "(len=${marked.text.length}, " +
                        "spokenLen=${marked.spokenText.length}, " +
                        "updated=${marked.updated}, " +
                        "decision=$decision)"
                )
                synchronized(presentationLock) {
                    // Spoken diff (record 112): an updated
                    // row that only adds media refs shows
                    // the chip without re-reading the reply.
                    onReply(marked.text, null, marked.spokenText)
                }
            }
            // Intermediate reply done while busy: bubble
            // now, TTS at final presentation (record 91).
            checkEarlyReply()
        }
        checkTurnComplete()
    }

    /**
     * Forward agent.status activity for the state label
     * (record 93), regardless of turn state, so Web- or
     * schedule-started work shows too. Session guard:
     * main chat accepts is_thread != true; a side-chat
     * subscription accepts its own session id (or an
     * is_thread status with no session id, which the
     * targeted subscription already scoped).
     */
    private fun captureActivity(event: Map<String, Any?>) {
        if (event["event"] != "agent.status") return
        @Suppress("UNCHECKED_CAST")
        val payload = event["payload"] as? Map<String, Any?> ?: return
        val code = payload["activity_code"] as? String ?: return
        val target = chatSessionId()
        val session = (payload["session_id"] as? String)
            ?: (event["session_id"] as? String)
        val isThread = payload["is_thread"] == true
        val accept = if (target.isEmpty()) {
            !isThread
        } else {
            session == target || (session == null && isThread)
        }
        if (!accept) return
        try {
            onActivity(code, payload["activity_text"] as? String)
        } catch (e: Exception) {
            log("wifi-session: activity callback failed (${e.javaClass.simpleName})")
        }
    }

    /**
     * The transcript to early-display, or null: only an
     * in-turn change of tracker.userText to a non-empty
     * value counts (a replaced capture re-fires). Caller
     * holds trackerLock; firing happens outside it.
     */
    private fun transcriptChange(
        wasActive: Boolean, before: String?, after: String?
    ): String? =
        if (wasActive && !after.isNullOrEmpty() && after != before) {
            after
        } else {
            null
        }

    /** Fire [onTranscript]; length-only log, callback guarded
     *  so a UI failure cannot kill the read loop / send. */
    private fun fireTranscript(text: String) {
        log("wifi-session: transcript captured (len=${text.length})")
        try {
            onTranscript(text)
        } catch (e: Exception) {
            // Class name only: an exception message must not
            // become a transcript-content leak.
            log(
                "wifi-session: onTranscript threw " +
                    e.javaClass.simpleName
            )
        }
    }

    /**
     * Present the turn's reply (ticker + event driven).
     * service.py send_and_wait returns on settled(), or complete()
     * with text; an empty turn is held for a late reply until the
     * bounded wait expires. 0.9.0 discarded empty turns on
     * complete() alone (~3 s quiet), before replies arrived.
     */
    /**
     * End the current turn and fire onTurnEnded exactly once
     * (review #2). Every sendVoiceMemo exit and the session
     * teardown funnel through here; checkTurnComplete presents
     * first, then calls this. Safe to call redundantly.
     */
    private fun finishTurn() {
        val notify = synchronized(trackerLock) {
            tracker.endTurn()
            turnPresented = true
            val owed = turnCallbackPending
            turnCallbackPending = false
            owed
        }
        if (notify) {
            try { onTurnEnded() } catch (e: Exception) {
                log("wifi-session: onTurnEnded threw: ${e.message}")
            }
        }
    }

    /**
     * Early-present a finished intermediate reply while
     * the agent is still busy (records 91/95). Claim under
     * trackerLock (turnPresented already claimed by the
     * final path means the full text is on its way, so
     * nothing is claimed early); callback under
     * presentationLock, outside trackerLock, guarded so
     * a UI failure cannot kill the read loop. The turn
     * itself stays open: memoTurnInFlight / thinking
     * face and the final presentation are unchanged.
     */
    private fun checkEarlyReply() {
        val early = synchronized(trackerLock) {
            if (turnPresented) return
            tracker.claimEarlyReply()
        } ?: return
        log(
            "wifi-session: intermediate reply early-displayed " +
                "(len=${early.displayText.length}, " +
                "spokenLen=${early.spokenText.length})"
        )
        synchronized(presentationLock) {
            try {
                onEarlyReply(early.displayText, early.spokenText)
            } catch (e: Exception) {
                // Class name only, like fireTranscript.
                log(
                    "wifi-session: onEarlyReply threw " +
                        e.javaClass.simpleName
                )
            }
        }
    }

    private fun checkTurnComplete() {
        val text: String?
        val userText: String?
        val spokenText: String
        val reason: String
        synchronized(trackerLock) {
            if (turnPresented) return
            reason = when {
                tracker.settled() -> "settled"
                tracker.presentationReady() -> "complete-with-text"
                tracker.timedOut() -> "timeout"
                else -> return
            }
            // Claim presentation under the lock so ticker and
            // event paths cannot both present; finishTurn (after
            // onReply) fires onTurnEnded exactly once.
            turnPresented = true
            text = tracker.replyText()
            // Spoken diff (records 91/95): intermediates
            // were spoken when claimed early; speech here
            // is only what has not been spoken yet.
            spokenText = tracker.finalSpokenText()
            userText = tracker.userText
            log(
                "wifi-session: voice turn ending reason=$reason " +
                    tracker.debugState()
            )
        }
        try {
            if (text.isNullOrEmpty()) {
                log("wifi-session: voice turn complete, no reply text ($reason)")
            } else {
                log(
                    "wifi-session: voice reply presented (len=${text.length}, " +
                        "spokenLen=${spokenText.length}, " +
                        "userTextLen=${userText?.length ?: -1}, $reason)"
                )
                synchronized(presentationLock) {
                    onReply(text, userText, spokenText)
                }
            }
        } finally {
            finishTurn()
        }
    }

    private fun turnTicker() {
        while (!Thread.currentThread().isInterrupted && !stopRequested) {
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
            checkEarlyReply()
            checkTurnComplete()
        }
    }

    /**
     * Post one voice memo. Returns false when the session is down or
     * a turn is already in flight; the caller then keeps the BLE
     * path. Sending/ack run on a worker thread; the reply arrives
     * via [onReply] when the turn completes.
     */
    fun postVoiceMemo(
        wav: ByteArray, sessionId: String,
        message: String = ""
    ): Boolean =
        postChatTurn("voice memo") { cfg ->
            VoiceMemo.payloadJson(
                cfg.nodeId, wav, sessionId, message
            )
        }

    /**
     * Post one plain text turn (0.14.4, side-chat list
     * request). Same turn tracking / reply path as a voice
     * memo; false when down or a turn is in flight.
     */
    fun postTextMessage(message: String, sessionId: String): Boolean =
        postChatTurn("text message") { cfg ->
            TextMessage.payloadJson(cfg.nodeId, message, sessionId)
        }

    /**
     * Post one camera photo (0.15.0). Same turn tracking /
     * reply path as a voice memo; false when down or a turn
     * is in flight.
     */
    fun postPhoto(jpeg: ByteArray, sessionId: String): Boolean =
        postChatTurn("photo") { cfg ->
            PhotoMessage.payloadJson(cfg.nodeId, jpeg, sessionId)
        }

    /**
     * Post one camera video (0.15.2). Same turn tracking /
     * reply path as a voice memo; false when down or a turn
     * is in flight.
     */
    fun postVideo(mp4: ByteArray, sessionId: String): Boolean =
        postChatTurn("video") { cfg ->
            VideoMessage.payloadJson(cfg.nodeId, mp4, sessionId)
        }

    private fun postChatTurn(
        tag: String,
        bodyJson: (Config) -> String
    ): Boolean {
        val tp = transport
        val client = ws
        if (!up || tp == null || client == null) return false
        synchronized(trackerLock) {
            if (tracker.isActive) {
                log("wifi-session: turn already in flight; $tag refused")
                return false
            }
            tracker.beginTurn()
            turnPresented = false
            turnCallbackPending = true
        }
        Thread({ sendChatTurn(client, tp, tag, bodyJson) }, "wifi-chat-send").also {
            it.isDaemon = true
            it.start()
        }
        return true
    }

    /**
     * GET /chat/history over the Noise session (0.13.2; SDK
     * esp32/AGENTS.md + muse_apps_chat.c, linux README). Blocking:
     * call from a worker thread, never the read loop (response
     * frames arrive there). Tries [ChatHistoryFetch.ladderFor]
     * largest first — the ESP32's limit=1 is its 12-17 KB inbound
     * buffer; ours buffers 1 MiB — stepping down on overflow or
     * failure, but not on auth/not-found (smaller won't help).
     * Returns paired turns (possibly empty), or null when the
     * session is down / every attempt failed; the caller then
     * keeps its local history. Logs counts/lengths only.
     */
    fun fetchChatHistory(): List<ChatTurn>? {
        val tp = transport
        val client = ws
        if (!up || tp == null || client == null) {
            log("wifi-session: chat history skipped (session down)")
            return null
        }
        val sessionId = chatSessionId()
        for (limit in ChatHistoryFetch.ladderFor(sessionId)) {
            val pending = PendingRequest()
            val streamId = try {
                sendWithHandler(client, pending::onFrame) {
                    tp.encryptHttpRequest(
                        "GET",
                        ChatHistoryFetch.path(limit, sessionId),
                        headers = httpHeaders(
                            listOf(NoiseEnvelope.Header(
                                "Accept", "application/json"))
                        )
                    )
                }.streamId
            } catch (e: Exception) {
                log(
                    "wifi-session: chat history send failed " +
                        "(${e.javaClass.simpleName}: ${e.message})"
                )
                return null
            }
            val done = pending.await(HISTORY_TIMEOUT_MS)
            handlers.remove(streamId)
            if (!done) {
                // 0.13.5: a timeout steps down the ladder like
                // overflow does. Returning here made the side
                // chat's limit=48 timeout final (no retry).
                log(
                    "wifi-session: chat history timeout " +
                        "limit=$limit; stepping down"
                )
                // Stop the late response at the source
                // (0.13.10, review #8).
                resetStreamQuietly(client, tp, streamId, "history timeout")
                continue
            }
            if (pending.overflow) {
                log(
                    "wifi-session: chat history overflow limit=$limit; " +
                        "stepping down"
                )
                resetStreamQuietly(client, tp, streamId, "history overflow")
                continue
            }
            val status = pending.status
            val body = pending.bodyText()
            if (status !in 200..299) {
                log(
                    "wifi-session: chat history HTTP $status " +
                        "limit=$limit body=${body.length} chars"
                )
                if (status in setOf(401, 403, 404)) return null
                continue
            }
            val response = try {
                MiniJson.parseObject(body)
            } catch (e: Exception) {
                log(
                    "wifi-session: chat history unparseable " +
                        "limit=$limit body=${body.length} chars"
                )
                continue
            }
            val donors = synchronized(trackerLock) {
                tracker.mediaDonorsSnapshot()
            }
            val turns = ChatHistoryFetch.parseTurns(response, donors)
            log(
                "wifi-session: chat history shape " +
                    ChatHistoryFetch.assistantShapeSummary(response))
            log(
                "wifi-session: chat history OK limit=$limit " +
                    "body=${body.length} chars " +
                    "entries=${ChatHistoryFetch.entryCount(response)} " +
                    "turns=${turns.size} " +
                    "withUser=${turns.count { it.userText != null }}"
            )
            return turns
        }
        log("wifi-session: chat history failed at every limit")
        return null
    }

    /**
     * GET /fs/raw/<path> in Range parts (record 97 spike,
     * record 98 media tap): fetch one VM file over the
     * Noise session, mirroring the ESP32 reference
     * semantics (image_fetch.c vm_next_range): a 206 body
     * is the requested range, a 200 at offset 0 is the
     * whole file (Range ignored), a 416 means the offset
     * is at EOF, and a short range ends the file.
     * Blocking: call from a worker thread, never the read
     * loop / invoke handler (response frames arrive on
     * the read loop). Path rules, caps and chunk sizes
     * live in [VmFileFetch]; only kind/status/bytes/
     * elapsed are logged, never the path or the bytes.
     *
     * [sink] receives body bytes as frames arrive (on the
     * read-loop thread: keep it to a file write). The
     * caller owns the destination: on a non-OK outcome
     * whatever was written is a partial temp file to
     * discard. [isCancelled] is polled while waiting and
     * between ranges; [onProgress] reports written bytes
     * and the Content-Range total when known.
     */
    private fun fetchVmFileCore(
        kind: MediaKind,
        path: String,
        limitBytes: Long,
        sink: (ByteArray) -> Unit,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long, Long?) -> Unit = { _, _ -> }
    ): VmFetchOutcome {
        val startedMs = System.currentTimeMillis()
        fun outcome(
            status: VmFetchStatus, http: Int = -1,
            bytes: Long = 0, total: Long? = null,
            chunks: Int = 0, type: String? = null
        ): VmFetchOutcome {
            val elapsed = System.currentTimeMillis() - startedMs
            log(
                "wifi-session: vm file kind=$kind " +
                    "status=$status http=$http bytes=$bytes " +
                    "chunks=$chunks in ${elapsed}ms"
            )
            return VmFetchOutcome(
                status, http, bytes, total, chunks, elapsed, type
            )
        }
        if (!VmFileFetch.isAllowedPath(kind, path)) {
            return outcome(VmFetchStatus.REFUSED)
        }
        val tp = transport
        val client = ws
        if (!up || tp == null || client == null) {
            return outcome(VmFetchStatus.OFFLINE)
        }
        val chunkBytes = VmFileFetch.chunkBytes(kind)
        val accept = when (kind) {
            MediaKind.IMAGE -> "image/*"
            MediaKind.AUDIO -> "audio/*"
            MediaKind.VIDEO -> "video/*"
            else -> "text/plain, text/markdown"
        }
        var offset = 0L
        var written = 0L
        var chunks = 0
        var http = -1
        var contentType: String? = null
        var totalBytes: Long? = null
        while (true) {
            if (isCancelled()) {
                return outcome(
                    VmFetchStatus.CANCELLED, http, written,
                    totalBytes, chunks, contentType
                )
            }
            // Cap this response at the remaining allowance
            // (+1 so crossing the limit reads as overflow,
            // i.e. TOO_LARGE, not a silent truncation).
            val remaining = limitBytes - offset
            val pending = PendingRequest(
                capBytes = (remaining + 1)
                    .coerceIn(1, Int.MAX_VALUE.toLong()).toInt(),
                sink = { status, data ->
                    if (status == 200 || status == 206) {
                        sink(data)
                        written += data.size
                    }
                }
            )
            val streamId = try {
                sendWithHandler(client, pending::onFrame) {
                    tp.encryptHttpRequest(
                        "GET",
                        VmFileFetch.requestPath(path),
                        headers = httpHeaders(
                            listOf(
                                NoiseEnvelope.Header(
                                    "Range",
                                    VmFileFetch.rangeHeader(
                                        offset, chunkBytes
                                    )
                                ),
                                NoiseEnvelope.Header(
                                    "Accept", accept
                                )
                            )
                        )
                    )
                }.streamId
            } catch (e: Exception) {
                log(
                    "wifi-session: vm file send failed " +
                        "(${e.javaClass.simpleName})"
                )
                return outcome(
                    VmFetchStatus.IO_ERROR, http, written,
                    totalBytes, chunks, contentType
                )
            }
            // Wait in slices so a viewer back-press cancels
            // promptly instead of at the chunk timeout.
            val deadline = System.currentTimeMillis() +
                VM_FILE_TIMEOUT_MS
            var done = false
            while (!done) {
                done = pending.await(200)
                if (!done && isCancelled()) {
                    handlers.remove(streamId)
                    resetStreamQuietly(
                        client, tp, streamId, "vm file cancel"
                    )
                    return outcome(
                        VmFetchStatus.CANCELLED, http, written,
                        totalBytes, chunks, contentType
                    )
                }
                if (!done &&
                    System.currentTimeMillis() >= deadline
                ) {
                    break
                }
            }
            handlers.remove(streamId)
            if (!done) {
                resetStreamQuietly(
                    client, tp, streamId, "vm file timeout"
                )
                return outcome(
                    VmFetchStatus.TIMEOUT, http, written,
                    totalBytes, chunks, contentType
                )
            }
            if (pending.sinkFailed) {
                resetStreamQuietly(
                    client, tp, streamId, "vm file sink"
                )
                return outcome(
                    VmFetchStatus.IO_ERROR, http, written,
                    totalBytes, chunks, contentType
                )
            }
            if (pending.overflow) {
                resetStreamQuietly(
                    client, tp, streamId, "vm file overflow"
                )
                return outcome(
                    VmFetchStatus.TOO_LARGE, pending.status,
                    written, totalBytes, chunks, contentType
                )
            }
            http = pending.status
            val bodyBytes = pending.receivedBytes
            val range = VmFileFetch.parseContentRange(
                VmFileFetch.header(
                    pending.headers, "Content-Range"
                )
            )
            if (range?.total != null) totalBytes = range.total
            if (contentType == null) {
                contentType = VmFileFetch.header(
                    pending.headers, "Content-Type"
                )
                if (!VmFileFetch.contentTypeCompatible(
                        kind, contentType
                    )
                ) {
                    return outcome(
                        VmFetchStatus.TYPE_MISMATCH, http,
                        written, totalBytes, chunks, contentType
                    )
                }
            }
            if (totalBytes != null && totalBytes > limitBytes) {
                return outcome(
                    VmFetchStatus.TOO_LARGE, http, written,
                    totalBytes, chunks, contentType
                )
            }
            chunks++
            if (written > limitBytes) {
                return outcome(
                    VmFetchStatus.TOO_LARGE, http, written,
                    totalBytes, chunks, contentType
                )
            }
            when {
                // Offset at EOF: empty file, or the last
                // range was exactly full (ESP32 semantics).
                http == 416 -> {
                    val total = totalBytes
                    return if (offset > 0 ||
                        total == null || total == 0L
                    ) {
                        outcome(
                            VmFetchStatus.OK, http, written,
                            totalBytes, chunks, contentType
                        )
                    } else {
                        outcome(
                            VmFetchStatus.HTTP_ERROR, http,
                            written, totalBytes, chunks,
                            contentType
                        )
                    }
                }
                http == 200 && offset == 0L -> {
                    onProgress(written, totalBytes ?: written)
                    return outcome(
                        VmFetchStatus.OK, http, written,
                        totalBytes ?: written, chunks,
                        contentType
                    )
                }
                http == 206 -> {
                    if (range?.start != null &&
                        range.start != offset
                    ) {
                        return outcome(
                            VmFetchStatus.HTTP_ERROR, http,
                            written, totalBytes, chunks,
                            contentType
                        )
                    }
                    offset += bodyBytes
                    onProgress(written, totalBytes)
                    val total = totalBytes
                    when {
                        total != null && offset >= total ->
                            return outcome(
                                VmFetchStatus.OK, http, written,
                                totalBytes, chunks, contentType
                            )
                        bodyBytes == 0L ->
                            // No progress and no EOF signal:
                            // do not spin on empty ranges.
                            return outcome(
                                if (total == null) {
                                    VmFetchStatus.OK
                                } else {
                                    VmFetchStatus.HTTP_ERROR
                                },
                                http, written, totalBytes,
                                chunks, contentType
                            )
                        bodyBytes < chunkBytes ->
                            return outcome(
                                VmFetchStatus.OK, http, written,
                                totalBytes, chunks, contentType
                            )
                    }
                }
                else -> return outcome(
                    VmFetchStatus.HTTP_ERROR, http, written,
                    totalBytes, chunks, contentType
                )
            }
        }
    }

    /**
     * Stream one VM media/document file to [dest] (a temp
     * file in the private media cache; the caller renames
     * on OK, deletes otherwise). Cap and chunk size come
     * from [kind] ([VmFileFetch.maxBytes]).
     */
    fun fetchVmFileToFile(
        kind: MediaKind,
        path: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long, Long?) -> Unit = { _, _ -> }
    ): VmFetchOutcome {
        val out = try {
            FileOutputStream(dest)
        } catch (e: Exception) {
            log(
                "wifi-session: vm file open failed " +
                    "(${e.javaClass.simpleName})"
            )
            return VmFetchOutcome(VmFetchStatus.IO_ERROR)
        }
        try {
            return fetchVmFileCore(
                kind, path, VmFileFetch.maxBytes(kind),
                sink = { data -> out.write(data) },
                isCancelled = isCancelled,
                onProgress = onProgress
            )
        } finally {
            try { out.close() } catch (e: Exception) { }
        }
    }

    /**
     * Record 97 spike form: one VM image into memory,
     * capped at [VmFileFetch.MAX_BYTES]. Kept for the
     * debug screen; the media viewer uses
     * [fetchVmFileToFile].
     */
    fun fetchVmFile(path: String): VmFileResult? {
        val out = ByteArrayOutputStream()
        val result = fetchVmFileCore(
            MediaKind.IMAGE, path,
            VmFileFetch.MAX_BYTES.toLong(),
            sink = { data -> out.write(data) }
        )
        if (result.status != VmFetchStatus.OK) return null
        return VmFileResult(
            out.toByteArray(), result.httpStatus,
            result.contentType, result.totalBytes,
            result.chunks, result.elapsedMs
        )
    }

    private fun sendChatTurn(
        client: WebSocketClient,
        tp: NoiseTransport,
        tag: String,
        bodyJson: (Config) -> String
    ) {
        val startedMs = System.currentTimeMillis()
        try {
            val cfg = config() ?: throw IllegalStateException("credentials gone")
            val body = bodyJson(cfg).toByteArray(Charsets.UTF_8)
            log(
                "wifi-session: $tag posting (body=${body.size}B, " +
                    "subscribeOpen=$subscribeOpen)"
            )
            val pending = PendingRequest()
            val streamId: Long
            if (body.size > MAX_INLINE_REQUEST_BYTES) {
                // Chunked upload (link_client.py _request): stream
                // request, then 16 KiB body chunks, end on the last.
                // Handler registered before the request frame is
                // sent (review #3).
                val enc = sendWithHandler(client, pending::onFrame) {
                    tp.startStreamRequest(
                        "POST", CHAT_PATH,
                        headers = httpHeaders(
                            listOf(NoiseEnvelope.Header("Content-Type", "application/json"))
                        )
                    )
                }
                streamId = enc.streamId
                var offset = 0
                while (offset < body.size) {
                    val end = minOf(offset + REQUEST_CHUNK_BYTES, body.size)
                    val part = body.copyOfRange(offset, end)
                    sendEncrypted(client) {
                        tp.encryptBodyChunk(streamId, part, endBody = end == body.size)
                    }
                    offset = end
                }
            } else {
                val enc = sendWithHandler(client, pending::onFrame) {
                    tp.encryptHttpRequest(
                        "POST", CHAT_PATH, body,
                        headers = httpHeaders(
                            listOf(NoiseEnvelope.Header("Content-Type", "application/json"))
                        )
                    )
                }
                streamId = enc.streamId
            }
            val acked = pending.await(REQUEST_TIMEOUT_MS)
            handlers.remove(streamId)
            if (!acked) {
                log("wifi-session: $tag ack timeout (${REQUEST_TIMEOUT_MS}ms)")
                finishTurn()
                return
            }
            if (pending.overflow) {
                log("wifi-session: $tag ack body exceeded cap; dropping turn")
                finishTurn()
                return
            }
            val status = pending.status
            val responseText = pending.bodyText()
            log(
                "wifi-session: $tag ack status=$status " +
                    "body=${responseText.length} chars " +
                    "in ${System.currentTimeMillis() - startedMs}ms"
            )
            if (status !in 200..299) {
                finishTurn()
                return
            }
            val response = try {
                MiniJson.parseObject(responseText)
            } catch (e: Exception) {
                log("wifi-session: $tag ack unparseable")
                finishTurn()
                return
            }
            // acknowledge replays held pre-ack events, which
            // can capture the transcript right here.
            var ackTranscript: String? = null
            val bound = synchronized(trackerLock) {
                val wasActive = tracker.isActive
                val userTextBefore = tracker.userText
                val acknowledged = tracker.acknowledge(response)
                ackTranscript = transcriptChange(
                    wasActive, userTextBefore, tracker.userText
                )
                acknowledged
            }
            ackTranscript?.let { fireTranscript(it) }
            @Suppress("UNCHECKED_CAST")
            val ackResult = (response["result"] as? Map<String, Any?>) ?: response
            fun ackIdLen(key: String) =
                (ackResult[key] as? String)?.length ?: -1
            log(
                "wifi-session: voice turn acknowledged=$bound " +
                    "(keys=${response.keys} " +
                    "msgIdLen=${ackIdLen("message_id")} " +
                    "replyToLen=${ackIdLen("reply_to_message_id")} " +
                    "sessionLen=${ackIdLen("session_id")})"
            )
            if (!bound) {
                finishTurn()
                return
            }
            // 404-ordering recovery: subscription refused before the
            // chat existed; the send created it, subscribe again.
            if (!subscribeOpen && up) {
                log("wifi-session: reopening chat subscribe after send")
                openSubscribe(client, tp)
            }
            // Held pre-ack events may already carry a
            // finished intermediate reply (record 91).
            checkEarlyReply()
            checkTurnComplete()
        } catch (e: Exception) {
            log(
                "wifi-session: $tag failed " +
                    "(${e.javaClass.simpleName}: ${e.message})"
            )
            finishTurn()
        }
    }

    /**
     * Collects one request's response until endBody (or reset).
     * Body accumulation is capped (review #12): past the cap the
     * request completes as overflow instead of OOMing on a
     * pathological response.
     */
    internal class PendingRequest(
        private val capBytes: Int = MAX_PENDING_BODY_BYTES,
        /**
         * Streaming sink (record 98): when set, body bytes
         * go to the sink (with the response status) as
         * frames arrive instead of being buffered, so a
         * multi-MiB media file never sits in memory. Runs
         * on the read-loop thread; a sink exception sets
         * [sinkFailed] and completes the request.
         */
        private val sink: ((Int, ByteArray) -> Unit)? = null
    ) {
        private val latch = CountDownLatch(1)
        @Volatile var status: Int = -1
            private set
        /** Response headers (record 97: Content-Range /
         *  Content-Type for /fs/raw); empty until the
         *  Response frame lands. */
        @Volatile var headers: List<NoiseEnvelope.Header> =
            emptyList()
            private set
        @Volatile var overflow: Boolean = false
            private set
        /** Sink threw (e.g. cache write failed). */
        @Volatile var sinkFailed: Boolean = false
            private set
        /** Body bytes accepted so far (sink or buffered). */
        @Volatile var receivedBytes: Long = 0
            private set
        private val body = ByteArrayOutputStream()

        private fun append(data: ByteArray) {
            synchronized(body) {
                if (overflow || sinkFailed) return
                if (receivedBytes + data.size > capBytes) {
                    overflow = true
                    latch.countDown()
                    return
                }
                receivedBytes += data.size
                val target = sink
                if (target != null) {
                    try {
                        target(status, data)
                    } catch (e: Exception) {
                        sinkFailed = true
                        latch.countDown()
                    }
                } else {
                    body.write(data)
                }
            }
        }

        fun onFrame(frame: NoiseEnvelope.Frame) {
            when (frame) {
                is NoiseEnvelope.Response -> {
                    status = frame.status
                    headers = frame.headers
                    append(frame.body)
                    if (frame.endBody) latch.countDown()
                }
                is NoiseEnvelope.BodyChunk -> {
                    append(frame.data)
                    if (frame.endBody) latch.countDown()
                }
                is NoiseEnvelope.Reset -> latch.countDown()
            }
        }

        fun await(timeoutMs: Long): Boolean =
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun bodyText(): String =
            synchronized(body) { body.toByteArray().toString(Charsets.UTF_8) }

        /** Raw body bytes (buffered form; empty with a sink). */
        fun bodyBytes(): ByteArray =
            synchronized(body) { body.toByteArray() }
    }

    // -----------------------------------------------------------------------
    // Read loop + control stream
    // -----------------------------------------------------------------------

    private fun readLoop(client: WebSocketClient, tp: NoiseTransport) {
        var lastPing = System.currentTimeMillis()
        while (!stopRequested) {
            val message = try {
                client.receiveBinary()
            } catch (e: java.net.SocketTimeoutException) {
                if (System.currentTimeMillis() - lastPing >= PING_INTERVAL_MS) {
                    client.sendPing()
                    lastPing = System.currentTimeMillis()
                }
                continue
            }
            val frame = tp.decryptFrame(message) ?: continue
            val handler = handlers[frame.streamId]
            if (handler != null) {
                handler(frame)
            } else {
                log(
                    "wifi-session: unhandled frame stream=${frame.streamId} " +
                        "type=${frame.javaClass.simpleName}"
                )
            }
        }
    }

    private fun onControlFrame(
        client: WebSocketClient, tp: NoiseTransport,
        controlStreamId: Long, registerId: String,
        decoder: ControlMessageDecoder, frame: NoiseEnvelope.Frame
    ) {
        when (frame) {
            is NoiseEnvelope.Response ->
                log(
                    "wifi-session: control response status=${frame.status} " +
                        "body=${frame.body.size}B end=${frame.endBody}"
                )
            is NoiseEnvelope.BodyChunk -> {
                for (msg in decoder.feed(frame.data)) {
                    onControlMessage(client, tp, controlStreamId, registerId, msg)
                }
            }
            is NoiseEnvelope.Reset ->
                log(
                    "wifi-session: control reset code=${frame.code} " +
                        "reason=${frame.reason}"
                )
        }
    }

    private fun onControlMessage(
        client: WebSocketClient, tp: NoiseTransport,
        controlStreamId: Long, registerId: String, msg: Map<String, Any?>
    ) {
        val method = msg["method"] as? String
        val id = msg["id"] as? String
        when {
            id == registerId -> {
                registerOk = true
                log("wifi-session: link.register reply received (keys=${msg.keys})")
                publishIfActive(WifiLinkState.Up)
            }
            method == "link.invoke" -> {
                // Id validation + handler try/catch live
                // in LinkInvoke (record 83 #10): an
                // invalid id drops the invoke unrun, a
                // handler failure answers ok:false
                // instead of escaping the read loop and
                // tearing down the whole Noise session.
                val resultJson = LinkInvoke.resultJson(
                    msg, invokeHandler
                ) { log("wifi-session: $it") }
                if (resultJson != null) {
                    sendControlMessage(
                        client, tp, controlStreamId, resultJson
                    )
                }
            }
            else -> log("wifi-session: control message method=$method id=$id (no answer)")
        }
    }

    /** u32-LE length-prefixed JSON, spanning body chunks (link_client.MessageDecoder). */
    private class ControlMessageDecoder {
        private var buf = ByteArray(0)

        fun feed(data: ByteArray): List<Map<String, Any?>> {
            buf += data
            val out = mutableListOf<Map<String, Any?>>()
            while (buf.size >= 4) {
                val length = (buf[0].toInt() and 0xff) or
                    ((buf[1].toInt() and 0xff) shl 8) or
                    ((buf[2].toInt() and 0xff) shl 16) or
                    ((buf[3].toInt() and 0xff) shl 24)
                if (length < 0 || length > MAX_INBOUND_MESSAGE) {
                    throw NoiseException("inbound control message too large: $length")
                }
                if (buf.size < 4 + length) break
                val raw = buf.copyOfRange(4, 4 + length)
                buf = buf.copyOfRange(4 + length, buf.size)
                if (raw.isEmpty()) continue // keepalive
                try {
                    out.add(MiniJson.parseObject(String(raw, Charsets.UTF_8)))
                } catch (e: Exception) {
                    // Malformed control message: drop it, keep the stream.
                }
            }
            return out
        }
    }

    // -----------------------------------------------------------------------
    // HTTPS API (muse_api.py): fetch_vms, refresh, host allowlist
    // -----------------------------------------------------------------------

    data class Vm(
        val vmId: String,
        val authToken: String,
        val isDefault: Boolean
    )

    private fun apiRoot(apiUrlV2: String): String {
        val allowed = listOf("https://api.muse.ai", "https://hatch-api.meta.ai")
        return if (apiUrlV2.isNotEmpty() && apiUrlV2 in allowed) {
            apiUrlV2.trimEnd('/')
        } else {
            if (apiUrlV2.isNotEmpty()) {
                log("wifi-session: saved api_url_v2 not allowed; using default")
            }
            "https://api.muse.ai"
        }
    }

    private fun noiseHost(saved: String): String =
        if (saved == "hatch.metaaivm.com") saved else {
            if (saved.isNotEmpty()) log("wifi-session: saved noise_host not allowed; using default")
            "hatch.metaaivm.com"
        }

    private fun selectVm(vms: List<Vm>, preferredVmId: String): Vm {
        if (preferredVmId.isNotEmpty()) {
            vms.firstOrNull { it.vmId == preferredVmId }?.let { return it }
        }
        return vms.firstOrNull { it.isDefault } ?: vms.first()
    }

    /**
     * fetch_vms outcome: VMs, HTTP status (null on
     * transport failure), and the classified failure
     * reason (record 83 #6 — a DNS failure used to be
     * swallowed into status=null here and never shown).
     */
    private class FetchResult(
        val vms: List<Vm>,
        val httpStatus: Int?,
        val reason: WifiFailureReason
    )

    private fun fetchVms(root: String, accessToken: String): FetchResult {
        val (status, body) = try {
            httpRequest(
                "GET", root + "/fetch_vms",
                headers = mapOf(
                    "Authorization" to "Bearer $accessToken",
                    "X-API-Version" to "1.0.0",
                    "User-Agent" to USER_AGENT
                ),
                body = null
            )
        } catch (e: Exception) {
            log("wifi-session: fetch_vms transport failure: ${e.message}")
            return FetchResult(
                emptyList(), null,
                WifiLinkStates.classifyFailure(e)
            )
        }
        if (status != 200) {
            log("wifi-session: fetch_vms HTTP $status")
            return FetchResult(
                emptyList(), status,
                WifiLinkStates.classifyHttpStatus(status)
            )
        }
        val data = try {
            MiniJson.parseObject(body)
        } catch (e: Exception) {
            log("wifi-session: fetch_vms unparseable response (${body.length} chars)")
            return FetchResult(
                emptyList(), status,
                WifiFailureReason.SERVER
            )
        }
        if (data["error_title"] != null || data["backend_error_code"] != null) {
            log("wifi-session: fetch_vms error response (keys=${data.keys})")
            return FetchResult(
                emptyList(), status,
                WifiFailureReason.SERVER
            )
        }
        val list = data["vm_list"] as? List<*> ?: run {
            log("wifi-session: fetch_vms missing vm_list")
            return FetchResult(
                emptyList(), status,
                WifiFailureReason.SERVER
            )
        }
        val vms = mutableListOf<Vm>()
        for (entry in list) {
            val e = entry as? Map<*, *> ?: continue
            val token = e["vm_auth_token"] as? String ?: continue
            val url = (e["vm_ws_url"] as? String) ?: (e["vm_url"] as? String) ?: continue
            if (url.isEmpty() || token.isEmpty()) continue
            vms.add(
                Vm(
                    vmId = (e["vm_id"] as? String) ?: (e["vm_name"] as? String) ?: "",
                    authToken = token,
                    isDefault = e["default"] == true
                )
            )
        }
        return FetchResult(
            vms, status,
            if (vms.isEmpty()) {
                WifiFailureReason.SERVER
            } else {
                WifiFailureReason.UNKNOWN
            }
        )
    }

    /**
     * Refresh outcome: tokens, or the HTTP status that
     * failed (null = transport) plus its classified
     * reason (record 83 #6).
     */
    private class RefreshResult(
        val tokens: Pair<String, String>?,
        val httpStatus: Int?,
        val reason: WifiFailureReason
    )

    /** Rotate via refresh token; status distinguishes auth death from a blip. */
    private fun refreshTokens(root: String, refreshToken: String, cfg: Config): RefreshResult {
        // Apps may hand over refresh tokens already carrying the
        // hatch_refresh: prefix; doubling it is rejected (muse_api.py).
        val raw = refreshToken.substringAfterLast(':')
        val bodyMap = linkedMapOf<String, Any?>("device_id" to cfg.nodeId)
        if (!cfg.sdkToken.isNullOrEmpty()) bodyMap["sdk_token"] = cfg.sdkToken
        val (status, body) = try {
            httpRequest(
                "POST", root + "/device_token/refresh",
                headers = mapOf(
                    "Authorization" to "Bearer hatch_refresh:$raw",
                    "Content-Type" to "application/json",
                    "User-Agent" to USER_AGENT
                ),
                body = MiniJson.stringify(bodyMap).toByteArray(Charsets.UTF_8)
            )
        } catch (e: Exception) {
            log("wifi-session: token refresh transport failure: ${e.message}")
            return RefreshResult(
                null, null, WifiLinkStates.classifyFailure(e)
            )
        }
        if (status != 200) {
            log("wifi-session: token refresh HTTP $status")
            return RefreshResult(
                null, status,
                WifiLinkStates.classifyHttpStatus(status)
            )
        }
        val data = try {
            MiniJson.parseObject(body)
        } catch (e: Exception) {
            log("wifi-session: token refresh unparseable response")
            return RefreshResult(
                null, status, WifiFailureReason.SERVER
            )
        }
        @Suppress("UNCHECKED_CAST")
        val payload = (data["payload"] as? Map<String, Any?>) ?: data
        val access = payload["access_token"] as? String
        val refresh = payload["refresh_token"] as? String
        if (access.isNullOrEmpty() || refresh.isNullOrEmpty()) {
            log("wifi-session: token refresh response missing tokens")
            return RefreshResult(
                null, status, WifiFailureReason.SERVER
            )
        }
        log(
            "wifi-session: token refresh OK (access len=${access.length}, " +
                "refresh len=${refresh.length}; stored to wifi_* keys only)"
        )
        return RefreshResult(
            access to refresh, status,
            WifiFailureReason.UNKNOWN
        )
    }

    /**
     * One HTTPS request, redirects followed only within the origin
     * (max 5; POST only 307/308), as muse_api.py. Returns
     * (status, bodyText).
     */
    private fun httpRequest(
        method: String, url: String, headers: Map<String, String>, body: ByteArray?
    ): Pair<Int, String> {
        var currentUrl = url
        var redirects = 0
        while (true) {
            val conn = URL(currentUrl).openConnection() as HttpsURLConnection
            // try/finally (record 83 low): disconnect and
            // stream close on EVERY path — an exception
            // from responseCode/readBytes used to leak
            // the connection.
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                conn.requestMethod = method
                for ((k, v) in headers) conn.setRequestProperty(k, v)
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body) }
                }
                val status = conn.responseCode
                if (status in 301..308 && status != 304) {
                    val location = conn.getHeaderField("Location")
                    val followable = location != null &&
                        (method == "GET" || status == 307 || status == 308) &&
                        redirects < MAX_REDIRECTS &&
                        sameOrigin(currentUrl, location)
                    if (!followable) {
                        log("wifi-session: HTTP $status redirect not followed")
                        return status to ""
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                val stream = if (status in 200..299) {
                    conn.inputStream
                } else {
                    conn.errorStream
                }
                val text = stream?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                } ?: ""
                return status to text
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun sameOrigin(a: String, b: String): Boolean {
        return try {
            val ua = URL(a)
            val ub = URL(ua, b)
            ua.protocol == ub.protocol && ua.host.equals(ub.host, ignoreCase = true) &&
                effectivePort(ua) == effectivePort(ub)
        } catch (e: Exception) {
            false
        }
    }

    private fun effectivePort(u: URL): Int =
        if (u.port != -1) u.port else u.defaultPort

    companion object {
        private const val CONTROL_PATH = "/api/gadget/control"
        private const val CHAT_PATH = "/chat/stream"
        private const val SUBSCRIBE_PATH = "/chat/subscribe"
        // muse_apps_chat.c HISTORY_TIMEOUT_MS is 15 s; 30 s
        // here (0.13.5): the side-chat history page is slower
        // than the main chat's, and a stepped-down retry
        // follows a timeout anyway.
        private const val HISTORY_TIMEOUT_MS = 30_000L
        // Per-Range timeout for /fs/raw (record 97); a
        // 32 KiB part over Wi-Fi should land far sooner.
        private const val VM_FILE_TIMEOUT_MS = 15_000L
        // Kept in step with GadgetRuntime.VERSION by hand (this
        // file stays Android-free for the JVM tests).
        private const val USER_AGENT = "atomgadget/0.20.45 (Unihertz Atom; Android 9)"
        private const val PING_INTERVAL_MS = 20_000L
        private const val MAX_REDIRECTS = 5
        private const val MAX_CONTROL_MESSAGE_BYTES = 256 * 1024
        private const val MAX_INBOUND_MESSAGE = 4 * 1024 * 1024
        private const val MAX_CHAT_EVENT_BYTES = 256 * 1024
        private const val MAX_INLINE_REQUEST_BYTES = 64 * 1024
        private const val REQUEST_CHUNK_BYTES = 16 * 1024
        private const val REQUEST_TIMEOUT_MS = 60_000L
        internal const val MAX_PENDING_BODY_BYTES = 1024 * 1024
        // Supervisor backoff (W2-lite): 5 s doubling to 60 s, give
        // up after 20 consecutive failures without a stable session.
        private const val INITIAL_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val MAX_CONSECUTIVE_FAILURES = 20
        private const val STABLE_UP_MS = 60_000L
    }
}
