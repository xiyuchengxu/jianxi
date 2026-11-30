package dev.rain.laundry.diagnostics

import dev.rain.laundry.UiState
import dev.rain.laundry.core.BusinessRejected
import dev.rain.laundry.core.InvalidWaterStatus
import dev.rain.laundry.core.NetworkUnavailable
import dev.rain.laundry.core.SessionExpired
import dev.rain.laundry.core.WaterPhase
import dev.rain.laundry.core.WaterStartNotSent
import dev.rain.laundry.diagnostics.DiagnosticDetail.*
import kotlinx.coroutines.CancellationException

/** Describe the controls the user could see, without recording account, outlet or order identifiers. */
internal fun UiState.waterDiagnosticState(): Set<DiagnosticDetail> = buildSet {
    if (waterAuthorizationPending) add(AUTH_PENDING)
    val session = waterSession?.takeIf { it.device.id == waterDevice?.id && it.outlet.id == waterOutlet?.id }
    if (session == null) {
        add(NO_ACTIVE_SESSION)
        return@buildSet
    }
    add(when (session.phase) {
        WaterPhase.STARTING -> PHASE_STARTING
        WaterPhase.WAITING -> PHASE_WAITING
        WaterPhase.USING -> PHASE_USING
        WaterPhase.ENDING -> PHASE_ENDING
        WaterPhase.SETTLING -> PHASE_SETTLING
        WaterPhase.ENDED -> PHASE_ENDED
        WaterPhase.UNKNOWN -> PHASE_UNKNOWN
        WaterPhase.REJECTED -> PHASE_REJECTED
        WaterPhase.ARCHIVED_FAULT -> PHASE_ARCHIVED_FAULT
    })
    if (session.recovered) add(SESSION_RECOVERED)
    if (waterStatusStale) add(CACHED_STATUS)
    if (session.active) add(when {
        waterDevice?.supportAppFinish != true -> REMOTE_STOP_UNSUPPORTED
        waterStatus?.mine != true -> REMOTE_STOP_OWNERSHIP_UNCONFIRMED
        else -> REMOTE_STOP_AVAILABLE
    })
}

internal suspend fun traceWaterAction(
    action: DiagnosticDetail, state: () -> UiState, current: () -> Boolean = { true }, block: suspend () -> Unit
) = DiagnosticsLog.withTrace {
    val start = System.nanoTime()
    fun record(status: DiagnosticStatus, extra: Set<DiagnosticDetail> = emptySet()) {
        val elapsed = (System.nanoTime() - start) / 1_000_000
        DiagnosticsLog.record(DiagnosticOperation.WATER_ACTION, status,
            durationMs = if (status == DiagnosticStatus.STARTED) null else elapsed,
            details = (if (current()) state().waterDiagnosticState() else setOf(STALE_RESULT)) + action + extra)
    }
    record(DiagnosticStatus.STARTED)
    try {
        block()
        if (current()) record(DiagnosticStatus.SUCCESS)
        else record(DiagnosticStatus.SKIPPED, setOf(STALE_RESULT))
    } catch (error: Exception) {
        val status = when {
            error is CancellationException -> DiagnosticStatus.CANCELLED
            !current() -> DiagnosticStatus.SKIPPED
            error is SessionExpired -> DiagnosticStatus.SESSION_EXPIRED
            error is NetworkUnavailable -> DiagnosticStatus.NETWORK_ERROR
            error is InvalidWaterStatus -> DiagnosticStatus.INVALID_RESPONSE
            error is BusinessRejected || error is WaterStartNotSent -> DiagnosticStatus.REJECTED
            else -> DiagnosticStatus.FAILED
        }
        record(status)
        throw error
    }
}
