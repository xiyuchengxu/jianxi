package dev.rain.laundry.diagnostics

import android.os.Build
import dev.rain.laundry.BuildConfig
import java.time.Instant
import java.time.OffsetDateTime

/** Fixed labels only. Account, device and request values have no place in this schema. */
enum class DiagnosticOperation {
    APP_FOREGROUND, SMS, LOGIN, DEVICE_LOOKUP, DEVICE_STATUS, MODE_LIST, QUOTE,
    ORDER_CREATE, ORDER_QUERY, ORDER_SYNC, ORDER_CANCEL,
    PAYMENT_CHECK, PAYMENT_SDK_RETURN, PAYMENT_ROUTE, PAYMENT_PREPARE, PAYMENT_SUBMIT, PAYMENT_QUERY,
    WATER_ROUTE, WATER_ROUTE_SELECT, WATER_BILL_ROUTE, WATER_AUTH_POLICY,
    WATER_START, WATER_QUERY, WATER_STOP, WATER_COMMAND_QUERY, WATER_SETTLEMENT,
    AUTHORIZATION_QUERY, AUTHORIZATION_OPEN,
    WATER_ACTION, WATER_SESSION_STATE, WATER_STATUS_DECODE, WATER_START_RESULT,
    WATER_COMMAND_RESULT, WATER_STOP_RESULT, WATER_SETTLEMENT_RESULT
}

enum class DiagnosticStatus {
    SUCCESS, REJECTED, NETWORK_ERROR, SESSION_EXPIRED, INVALID_RESPONSE, CANCELLED, HTTP_ERROR, FAILED,
    STARTED, SKIPPED, UNCONFIRMED, PENDING
}

enum class DiagnosticDetail {
    REFRESH_MANUAL, REFRESH_POLL, START_CONFIRMED, STOP_CONFIRMED, OUTLET_SELECTED, DEVICE_SELECTED,
    SESSION_RESTORED, SESSION_RECOVERED, CACHED_STATUS, ARCHIVE_FAULT_CONFIRMED, PHASE_ARCHIVED_FAULT,
    PHASE_STARTING, PHASE_WAITING, PHASE_USING, PHASE_ENDING, PHASE_SETTLING, PHASE_ENDED,
    PHASE_UNKNOWN, PHASE_REJECTED, REMOTE_STOP_AVAILABLE, REMOTE_STOP_UNSUPPORTED,
    REMOTE_STOP_OWNERSHIP_UNCONFIRMED,
    NO_ACTIVE_SESSION, NO_DEVICE, NO_OUTLET, AUTH_PENDING, BUSY, LOGIN_REQUIRED, ORDER_PENDING,
    PAYMENT_UNAVAILABLE, LOCATION_REQUIRED, STALE_RESULT,
    DATA_NULL, DATA_OBJECT, DATA_ARRAY, DATA_STRING, DATA_NUMBER, DATA_BOOLEAN,
    INVALID_STATUS, INVALID_WORK_STATUS, INVALID_AMOUNT,
    STATUS_0, STATUS_1, STATUS_2, STATUS_3, STATUS_4, STATUS_5, STATUS_6,
    WORK_STATUS_0, WORK_STATUS_1, WORK_STATUS_2, WORK_STATUS_3, WORK_STATUS_DEFAULTED,
    HAS_AMOUNT, HAS_IDENTIFY, HAS_ORDER_NUMBER, HAS_COMMAND_ID, POINTS_UNVERIFIED,
    ACKNOWLEDGED, NOT_ACKNOWLEDGED, MISSING_COMMAND_STATE, MISSING_COMMAND_ID,
    BILL_PENDING, BILL_READY, MISSING_IDENTIFY, INVALID_BILL, BILL_ID_MISMATCH,
    BILL_PAYMENT_UNSUPPORTED, BILL_PAYMENT_MISMATCH, INVALID_BILL_STATUS
}

data class DiagnosticEntry(
    val timeMs: Long,
    val operation: DiagnosticOperation,
    val status: DiagnosticStatus,
    val durationMs: Long? = null,
    val errorCode: Int? = null,
    val details: Set<DiagnosticDetail> = emptySet(),
    val trace: Int? = null,
    val buildCode: Int? = null
)

internal object DiagnosticCodec {
    const val MAX_ENTRIES = 1000
    const val MAX_SERIALIZED_CHARS = 1_048_576
    const val MAX_DURATION_MS = 3_600_000L
    const val MAX_TRACE = 999_999
    private const val MAX_TIME_MS = 253_402_300_799_999L
    private const val MAX_DETAILS = 24
    private const val MAX_ROW_LENGTH = MAX_SERIALIZED_CHARS / MAX_ENTRIES - 2
    private val operations = DiagnosticOperation.entries.associateBy { it.name }
    private val statuses = DiagnosticStatus.entries.associateBy { it.name }
    private val detailNames = DiagnosticDetail.entries.associateBy { it.name }

    fun entry(now: Long, operation: DiagnosticOperation, status: DiagnosticStatus,
        durationMs: Long?, errorCode: Int?, details: Set<DiagnosticDetail> = emptySet(),
        trace: Int? = null) = DiagnosticEntry(
        now.coerceIn(0, MAX_TIME_MS), operation, status,
        durationMs?.takeIf { it >= 0 }?.coerceAtMost(MAX_DURATION_MS),
        errorCode?.takeIf { it in 0..999_999 }, details.take(MAX_DETAILS).toSet(),
        trace?.takeIf { it in 1..MAX_TRACE }, BuildConfig.VERSION_CODE)

    fun append(entries: List<DiagnosticEntry>, value: DiagnosticEntry): List<DiagnosticEntry> =
        if (entries.size < MAX_ENTRIES) entries + value else entries.takeLast(MAX_ENTRIES - 1) + value

    private fun detailText(details: Set<DiagnosticDetail>): String =
        if (details.isEmpty()) "-" else details.sorted().joinToString(",") { it.name }

    private fun isValid(value: DiagnosticEntry): Boolean =
        value.timeMs in 0..MAX_TIME_MS && (value.durationMs == null || value.durationMs in 0..MAX_DURATION_MS) &&
            (value.errorCode == null || value.errorCode in 0..999_999) &&
            (value.trace == null || value.trace in 1..MAX_TRACE) &&
            (value.buildCode == null || value.buildCode > 0) && value.details.size <= MAX_DETAILS

    fun encode(entries: List<DiagnosticEntry>): String = buildString {
        append("v2\n")
        entries.takeLast(MAX_ENTRIES).filter(::isValid).forEach { value ->
            append(value.timeMs).append('|').append(value.operation.name).append('|').append(value.status.name)
                .append('|').append(value.durationMs ?: "-").append('|').append(value.errorCode ?: "-")
                .append('|').append(value.trace ?: "-").append('|').append(value.buildCode ?: "-")
                .append('|').append(detailText(value.details)).append('\n')
        }
    }

    fun decode(raw: String?): List<DiagnosticEntry> {
        if (raw == null || raw.length > MAX_SERIALIZED_CHARS) return emptyList()
        val rows = raw.lineSequence().iterator()
        val legacy = when (rows.next()) {
            "v1" -> true
            "v2" -> false
            else -> return emptyList()
        }
        val result = ArrayDeque<DiagnosticEntry>()
        for (row in rows) {
            if (row.isEmpty() || row.length > MAX_ROW_LENGTH) continue
            val value = decodeRow(row, legacy) ?: continue
            if (result.size == MAX_ENTRIES) result.removeFirst()
            result.addLast(value)
        }
        return result.toList()
    }

    private fun decodeRow(row: String, legacy: Boolean): DiagnosticEntry? {
        val fields = row.split('|')
        if (fields.size != (if (legacy) 5 else 8)) return null
        val time = fields[0].toLongOrNull() ?: return null
        val operation = operations[fields[1]] ?: return null
        val status = statuses[fields[2]] ?: return null
        val duration = if (fields[3] == "-") null else fields[3].toLongOrNull() ?: return null
        val code = if (fields[4] == "-") null else fields[4].toIntOrNull() ?: return null
        val trace = if (legacy || fields[5] == "-") null else fields[5].toIntOrNull() ?: return null
        val build = if (legacy || fields[6] == "-") null else fields[6].toIntOrNull() ?: return null
        val details = if (legacy || fields[7] == "-") emptySet() else {
            fields[7].split(',').map { detailNames[it] ?: return null }.toSet()
        }
        return DiagnosticEntry(time, operation, status, duration, code, details, trace, build).takeIf(::isValid)
    }

    fun export(entries: List<DiagnosticEntry>, exportedAt: OffsetDateTime = OffsetDateTime.now()): String = buildString {
        val records = entries.takeLast(MAX_ENTRIES).filter(::isValid)
        append("Jianxi local diagnostics v2\n")
        append("export_app_version=").append(BuildConfig.VERSION_NAME)
            .append(" export_build=").append(BuildConfig.VERSION_CODE).append(" android_api=").append(Build.VERSION.SDK_INT).append('\n')
        append("exported_at_local=").append(exportedAt).append(" records=").append(records.size)
            .append(" capacity=").append(MAX_ENTRIES).append('\n')
        append("time_utc\toperation\tstatus\tduration_ms\terror_code\ttrace\tevent_build\tdetails\n")
        records.forEach { value ->
            append(Instant.ofEpochMilli(value.timeMs)).append('\t').append(value.operation.name)
                .append('\t').append(value.status.name).append('\t').append(value.durationMs ?: "-")
                .append('\t').append(value.errorCode ?: "-").append('\t').append(value.trace ?: "-")
                .append('\t').append(value.buildCode ?: "-").append('\t').append(detailText(value.details)).append('\n')
        }
    }
}
