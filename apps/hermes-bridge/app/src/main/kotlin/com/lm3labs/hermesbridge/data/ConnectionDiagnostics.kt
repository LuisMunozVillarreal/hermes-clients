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
    CONFIG_UNAVAILABLE("Saved connection configuration unavailable; receiver check skipped"),
    RECEIVER_OK("Receiver health check succeeded"),
    RECEIVER_AUTH("Receiver rejected authentication"),
    RECEIVER_REJECTED("Receiver rejected the request"),
    RECEIVER_FAILED("Receiver check failed"),
    DIRECT_SELECTED("Direct receiver responded; selected direct network"),
    VPN_UNVERIFIED("Active VPN does not match the locally recorded session; receiver check skipped"),
    NETWORK_UNKNOWN("Android active network capabilities unavailable; receiver check skipped"),
    VPN_RECORDED("Newly observed VPN recorded locally; WireGuard sent no activation acknowledgement"),
    CANCELLED("Connection test cancelled; any sent request cannot be recalled"),
    FINISHED("Connection test ended"),
    NETWORK_NONE("Android active network: none"),
    VPN_OBSERVED("Android active network: VPN observed; tunnel identity is not confirmed by Android"),
    VPN_SELECTED("Selected VPN matches the locally recorded session"),
    RECEIVER_CHECK("Receiver health check started"),
    RECEIVER_UNAVAILABLE("Receiver unavailable or transport check failed"),
    WG_INSTALLED("WireGuard installed: yes"),
    WG_MISSING("WireGuard installed: no"),
    CONTROL_GRANTED("WireGuard control permission: granted"),
    CONTROL_MISSING("WireGuard control permission: not granted"),
    NETWORK_DIRECT("Android active network: non-VPN"),
    DIRECT_CHECK("Direct receiver check started"),
    DIRECT_UNREACHABLE("Direct receiver check did not establish an accepted route"),
    REQUEST_SENT("WireGuard UP broadcast request sent; activation is not confirmed"),
    VPN_WAIT("Android has not exposed an active VPN; waiting"),
    VPN_TIMEOUT("Request sent, but Android exposed no active VPN before timeout; no acknowledgement is available, so the reason is unknown"),
}

/** ViewModel-owned memory only: no logs, preferences, backups or automatic export. */
class ConnectionDiagnostics(
    private val wallClock: () -> Instant = Instant::now,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var generation = 0L
    private var active: Session? = null
    private val mutableText = MutableStateFlow("")
    val text = mutableText.asStateFlow()

    @Synchronized
    fun start(): Session {
        cancelActive()
        val session = Session(elapsedClock(), generation)
        active = session
        session.record(ConnectionDiagnosticEvent.STARTED)
        return session
    }

    @Synchronized
    fun cancelActive() {
        active?.finish(cancelled = true)
    }

    @Synchronized
    fun clear() {
        generation++
        mutableText.value = ""
    }

    inner class Session internal constructor(
        private val startedAt: Long,
        private val generationAtStart: Long,
    ) {
        private var firstRecord = true
        private var closed = false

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
                record(if (cancelled) ConnectionDiagnosticEvent.CANCELLED else ConnectionDiagnosticEvent.FINISHED)
                closed = true
                if (active === this) active = null
            }
        }

        fun record(event: ConnectionDiagnosticEvent, waitMs: Long? = null) {
            synchronized(this@ConnectionDiagnostics) {
                if (closed || generationAtStart != generation) return
                val elapsedMs = if (firstRecord) 0 else elapsedClock() - startedAt
                firstRecord = false
                val wait = waitMs?.let { " | VPN wait: ${it.coerceAtLeast(0)} ms" }.orEmpty()
                val line = "${wallClock()} +${elapsedMs.coerceAtLeast(0)} ms | ${event.message}$wait"
                mutableText.value = (mutableText.value.lines().filter { it.isNotEmpty() } + line)
                    .takeLast(100).joinToString("\n")
            }
        }
    }
}
