package dev.rain.laundry.data

import com.google.gson.JsonElement
import dev.rain.laundry.core.ClientError
import dev.rain.laundry.core.InvalidWaterStatus
import dev.rain.laundry.core.WaterRules
import dev.rain.laundry.core.WaterStatus
import dev.rain.laundry.core.WaterStatusField
import dev.rain.laundry.diagnostics.DiagnosticDetail
import dev.rain.laundry.diagnostics.DiagnosticDetail.*
import dev.rain.laundry.diagnostics.DiagnosticOperation
import dev.rain.laundry.diagnostics.DiagnosticOperation.WATER_STATUS_DECODE
import dev.rain.laundry.diagnostics.DiagnosticStatus
import dev.rain.laundry.diagnostics.DiagnosticsLog

private val waterStatusCodes = listOf(STATUS_0, STATUS_1, STATUS_2, STATUS_3, STATUS_4, STATUS_5, STATUS_6)
private val waterWorkCodes = listOf(WORK_STATUS_0, WORK_STATUS_1, WORK_STATUS_2, WORK_STATUS_3)

/** Preserve only JSON shape. In particular a JSON string may contain an account or order identifier. */
internal fun JsonElement?.waterDataShape(): DiagnosticDetail = when {
    this == null || isJsonNull -> DATA_NULL
    isJsonArray -> DATA_ARRAY
    isJsonObject -> DATA_OBJECT
    asJsonPrimitive.isBoolean -> DATA_BOOLEAN
    asJsonPrimitive.isNumber -> DATA_NUMBER
    else -> DATA_STRING
}

internal fun decodeWaterStatus(data: JsonElement): WaterStatus {
    val parsed = try {
        WaterRules.status(data)
    } catch (error: InvalidWaterStatus) {
        val details = when (error.field) {
            WaterStatusField.PAYLOAD -> setOf(data.waterDataShape())
            WaterStatusField.STATUS -> setOf(INVALID_STATUS, data.asJsonObject.get("status").waterDataShape())
            WaterStatusField.WORK_STATUS -> setOf(INVALID_WORK_STATUS, data.asJsonObject.get("workStatus").waterDataShape())
            WaterStatusField.AMOUNT -> setOf(INVALID_AMOUNT, data.asJsonObject.get("amount").waterDataShape())
        }
        DiagnosticsLog.record(WATER_STATUS_DECODE, DiagnosticStatus.INVALID_RESPONSE, details = details)
        throw error
    }
    val details = buildSet {
        add(waterStatusCodes[parsed.status])
        add(waterWorkCodes[parsed.workStatus])
        if (data.asJsonObject.get("workStatus")?.isJsonPrimitive != true) add(WORK_STATUS_DEFAULTED)
        if (parsed.amount.isNotBlank()) add(HAS_AMOUNT)
        if (parsed.identify.isNotBlank()) add(HAS_IDENTIFY)
    }
    DiagnosticsLog.record(WATER_STATUS_DECODE, DiagnosticStatus.SUCCESS, details = details)
    return parsed
}

internal fun invalidWaterResult(operation: DiagnosticOperation, message: String, vararg details: DiagnosticDetail): Nothing {
    DiagnosticsLog.record(operation, DiagnosticStatus.INVALID_RESPONSE, details = details.toSet())
    throw ClientError(message)
}
