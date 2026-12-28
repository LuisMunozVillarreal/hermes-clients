package com.lm3labs.hermesbridge.data

import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An allowlist, not a general-purpose logger: never add caller-supplied strings, network
 * identifiers, exceptions or payloads here. English copy is intentional for shareable diagnostics.
 */
enum class ConnectionDiagnosticEvent(val message: String) {
    STARTED("Connection test started"),
    SYNC_STARTED("Sync started"),
    SYNC_FINISHED("Sync ended"),
    SYNC_CANCELLED("Sync cancelled"),
    CONFIG_UNAVAILABLE("Saved connection configuration unavailable; receiver check skipped"),
    RECEIVER_OK("Receiver health check succeeded"),
    RECEIVER_AUTH("Receiver rejected authentication"),
    RECEIVER_REJECTED("Receiver rejected the request"),
    RECEIVER_FAILED("Receiver check failed"),
    DIRECT_SELECTED("Authenticated receiver responded on the current route; no tunnel changes"),
    VPN_UNVERIFIED("Receiver check failed; another VPN or uncertain ownership blocks embedded startup; VPN unchanged"),
    NETWORK_UNKNOWN("Android active network capabilities unavailable; checking receiver"),
    VPN_RECORDED("Newly observed VPN recorded locally; WireGuard sent no activation acknowledgement"),
    CANCELLED("Connection test cancelled; new unverified owned startup is cleaned up"),
    FINISHED("Connection test ended"),
    NETWORK_NONE("Android active network: none"),
    VPN_OBSERVED("Android active network: VPN observed; tunnel identity is not confirmed by Android"),
    VPN_SELECTED("Owned embedded VPN authenticated and selected"),
    RECEIVER_CHECK("Receiver health check started"),
    RECEIVER_UNAVAILABLE("Receiver unavailable or transport check failed"),
    WG_INSTALLED("WireGuard installed: yes"),
    WG_MISSING("WireGuard installed: no"),
    CONTROL_GRANTED("WireGuard control permission: granted"),
    CONTROL_MISSING("WireGuard control permission: not granted"),
    NETWORK_DIRECT("Android active network: non-VPN"),
    DIRECT_CHECK("Direct receiver check started"),
    DIRECT_UNREACHABLE("Direct receiver check did not establish an accepted route"),
    REQUEST_SENT("Owned embedded service started; receiver authentication still required"),
    VPN_WAIT("Android has not exposed an active VPN; waiting"),
    VPN_TIMEOUT("Owned private connection did not become authenticated before timeout"),
}

internal enum class ReceiverOperation { IDENTITY, RECONCILE, UPLOAD, OTHER }
internal enum class TransportFailure { TLS, DNS, CONNECT, TIMEOUT, INTERRUPTED, EOF, SOCKET, IO }

/** Process memory only: shared across destinations, no persistence or automatic export. */
class ConnectionDiagnostics(
    private val wallClock: () -> Instant = Instant::now,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    companion object { val shared = ConnectionDiagnostics() }
    private var generation = 0L
    private var active: Session? = null
    private val mutableText = MutableStateFlow("")
    val text = mutableText.asStateFlow()

    @Synchronized
    internal fun currentSession(): Session? = active

    @Synchronized
    fun start(sync: Boolean = false): Session {
        // UI Test/Save may be refused by the operation coordinator. They do not own a sync export.
        if (!sync && active?.sync == true) return Session(elapsedClock(), generation, false, closed = true)
        active?.finish(cancelled = true)
        val session = Session(elapsedClock(), generation, sync)
        active = session
        session.record(if (sync) ConnectionDiagnosticEvent.SYNC_STARTED else ConnectionDiagnosticEvent.STARTED)
        return session
    }

    @Synchronized
    fun cancelActive() {
        active?.takeUnless { it.sync }?.finish(cancelled = true)
    }

    @Synchronized
    fun clear() {
        generation++
        mutableText.value = ""
    }

    inner class Session internal constructor(
        private val startedAt: Long,
        private val generationAtStart: Long,
        internal val sync: Boolean,
        private var closed: Boolean = false,
    ) {
        private var firstRecord = true

        internal fun networkFailure(operation: ReceiverOperation, failure: TransportFailure, reconnect: Boolean) {
            append("${operation.name} | failure=${failure.name} | reconnect=$reconnect")
        }

        fun recordReceiverOutcome(outcome: NetworkOutcome) = record(
            when (outcome) {
                NetworkOutcome.Success -> ConnectionDiagnosticEvent.RECEIVER_OK
                is NetworkOutcome.Retryable -> ConnectionDiagnosticEvent.RECEIVER_UNAVAILABLE
                is NetworkOutcome.Failure -> when (outcome.reason) {
                    "forbidden" -> ConnectionDiagnosticEvent.RECEIVER_AUTH
                    "validation" -> ConnectionDiagnosticEvent.RECEIVER_REJECTED
                    else -> ConnectionDiagnosticEvent.RECEIVER_FAILED
                }
            },
        )

        fun finish(cancelled: Boolean = false) {
            synchronized(this@ConnectionDiagnostics) {
                if (closed) return
                record(if (sync) {
                    if (cancelled) ConnectionDiagnosticEvent.SYNC_CANCELLED else ConnectionDiagnosticEvent.SYNC_FINISHED
                } else if (cancelled) ConnectionDiagnosticEvent.CANCELLED else ConnectionDiagnosticEvent.FINISHED)
                closed = true
                if (active === this) active = null
            }
        }

        fun stage(stage: String, count: Int = 0, reason: com.lm3labs.hermesbridge.archive.ArchiveError? = null) {
            if (stage !in com.lm3labs.hermesbridge.archive.AttemptStore.safeStages) return
            append("$stage | count=${count.coerceAtLeast(0)}" + (reason?.let { " | reason=${it.name}" } ?: ""))
        }

        fun record(event: ConnectionDiagnosticEvent, waitMs: Long? = null) {
            val wait = waitMs?.let { " | VPN wait: ${it.coerceAtLeast(0)} ms" }.orEmpty()
            append(event.message + wait)
        }

        private fun append(message: String) {
            synchronized(this@ConnectionDiagnostics) {
                if (closed || generationAtStart != generation) return
                val elapsedMs = if (firstRecord) 0 else elapsedClock() - startedAt
                firstRecord = false
                val line = "${wallClock()} +${elapsedMs.coerceAtLeast(0)} ms | $message"
                mutableText.value = (mutableText.value.lines().filter { it.isNotEmpty() } + line)
                    .takeLast(100).joinToString("\n")
            }
        }
    }
}