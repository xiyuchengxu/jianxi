package dev.rain.laundry.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.time.OffsetDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class DiagnosticCodecTest {
    private val exportTime = OffsetDateTime.parse("2026-11-26T10:07:00+08:00")
    private fun entry(time: Long = 1_700_000_000_000) = DiagnosticEntry(time,
        DiagnosticOperation.ORDER_QUERY, DiagnosticStatus.SUCCESS, 123, null)

    @Test fun newestResultsSurviveRolloverAndReload() {
        var history = emptyList<DiagnosticEntry>()
        repeat(DiagnosticCodec.MAX_ENTRIES + 150) { history = DiagnosticCodec.append(history, entry(it.toLong())) }
        assertEquals(DiagnosticCodec.MAX_ENTRIES, history.size)
        assertEquals(150L, history.first().timeMs)
        assertEquals(DiagnosticCodec.MAX_ENTRIES + 149L, history.last().timeMs)
        assertEquals(history, DiagnosticCodec.decode(DiagnosticCodec.encode(history)))
    }

    @Test fun everyPredefinedOperationAndStatusRoundTripsWithoutFreeText() {
        val values = DiagnosticOperation.entries.flatMap { operation ->
            DiagnosticStatus.entries.map { status -> DiagnosticEntry(1_700_000_000_000, operation, status) }
        }.takeLast(DiagnosticCodec.MAX_ENTRIES)
        assertEquals(values, DiagnosticCodec.decode(DiagnosticCodec.encode(values)))
    }

    @Test fun sensitiveTextOrAdditionalFieldsCannotBecomeAnExportedEvent() {
        val malicious = "v1\n" +
            "1700000000000|ORDER_QUERY|SUCCESS|123|-\n" +
            "1700000000001|https://server.invalid/private|FAILED|1|401\n" +
            "1700000000002|LOGIN|Authorization: private-session|2|-\n" +
            "1700000000003|LOGIN|FAILED|3|401|server-message\n" +
            "1700000000004|LOGIN|FAILED|private-body|401\n"
        val decoded = DiagnosticCodec.decode(malicious)
        assertEquals(listOf(entry()), decoded)
        val exported = DiagnosticCodec.export(decoded)
        assertFalse(exported.contains("private"))
        assertFalse(exported.contains("server-message"))
        assertFalse(exported.contains("Authorization"))
        assertTrue(exported.contains("ORDER_QUERY\tSUCCESS\t123\t-"))
    }

    @Test fun corruptedNumericFieldsAreRejectedInsteadOfDisplayed() {
        val rows = listOf(
            "-1|LOGIN|FAILED|1|401",
            "9999999999999999999|LOGIN|FAILED|1|401",
            "1700000000000|LOGIN|FAILED|-1|401",
            "1700000000000|LOGIN|FAILED|3600001|401",
            "1700000000000|LOGIN|FAILED|1|-1",
            "1700000000000|LOGIN|FAILED|1|1000000",
            "1700000000000|LOGIN|FAILED|1.5|401"
        )
        rows.forEach { assertTrue(it, DiagnosticCodec.decode("v1\n$it\n").isEmpty()) }
    }

    @Test fun emptyUnknownOrOversizedStorageDoesNotLeakRawContent() {
        for (raw in listOf(null, "", "v3\n", "{private-json}", "v1\n" + "x".repeat(DiagnosticCodec.MAX_SERIALIZED_CHARS))) {
            assertTrue(DiagnosticCodec.decode(raw).isEmpty())
        }
    }

    @Test fun recorderBoundsTimesDurationsAndErrorCodes() {
        val normalized = DiagnosticCodec.entry(-1, DiagnosticOperation.LOGIN, DiagnosticStatus.HTTP_ERROR,
            Long.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(0L, normalized.timeMs)
        assertEquals(DiagnosticCodec.MAX_DURATION_MS, normalized.durationMs)
        assertNull(normalized.errorCode)
        val negative = DiagnosticCodec.entry(1, DiagnosticOperation.LOGIN, DiagnosticStatus.FAILED, -2, -1)
        assertNull(negative.durationMs)
        assertNull(negative.errorCode)
    }

    @Test fun textExportUsesUtcFixedColumnNamesAndOnlyBoundedRecords() {
        val history = List(DiagnosticCodec.MAX_ENTRIES + 50) { entry(1_700_000_000_000 + it) }
        val exported = DiagnosticCodec.export(history, exportTime)
        assertTrue(exported.startsWith("Jianxi local diagnostics v2\nexport_app_version="))
        assertTrue(exported.contains("exported_at_local=2026-11-26T10:07+08:00 records="))
        assertTrue(exported.contains("time_utc\toperation\tstatus\tduration_ms\terror_code\ttrace\tevent_build\tdetails\n"))
        assertEquals(DiagnosticCodec.MAX_ENTRIES + 4, exported.lineSequence().filter { it.isNotEmpty() }.count())
        assertTrue(exported.contains("2023-11-14T22:13:20.050Z\tORDER_QUERY\tSUCCESS\t123\t-"))
        assertFalse(exported.contains("2023-11-14T22:13:20Z\t"))
    }

    @Test fun exportedPublicEntriesStillPassTheFixedSchema() {
        val invalid = entry().copy(timeMs = Long.MAX_VALUE, errorCode = -42)
        assertEquals(DiagnosticCodec.export(emptyList(), exportTime), DiagnosticCodec.export(listOf(invalid), exportTime))
    }

    @Test fun legacyEntriesKeepUnknownBuildAndTraceAcrossMigration() {
        val old = DiagnosticCodec.decode("v1\n1700000000000|WATER_QUERY|SUCCESS|81|-\n").single()
        assertNull(old.trace)
        assertNull(old.buildCode)
        val current = DiagnosticCodec.entry(1_700_000_001_000, DiagnosticOperation.WATER_ACTION, DiagnosticStatus.SKIPPED,
            null, null, setOf(DiagnosticDetail.STOP_CONFIRMED, DiagnosticDetail.REMOTE_STOP_UNSUPPORTED), 42)
        assertTrue(current.buildCode!! > 0)
        val restored = DiagnosticCodec.decode(DiagnosticCodec.encode(listOf(old, current)))
        assertEquals(listOf(old, current), restored)
        val exported = DiagnosticCodec.export(restored, exportTime)
        assertTrue(exported.contains("WATER_QUERY\tSUCCESS\t81\t-\t-\t-\t-"))
        assertTrue(exported.contains("\t42\t${current.buildCode}\tSTOP_CONFIRMED,REMOTE_STOP_UNSUPPORTED"))
    }

    @Test fun unrecognizedDetailsAndIdentifiersAreRejected() {
        val fields = "1700000000000|WATER_ACTION|SKIPPED|-|-"
        val bad = listOf("|0|50|BUSY", "|1000000|50|BUSY", "|123|0|BUSY", "|123|50|BUSY,private-token",
            "|123|50|device-ID", "|123|50|BUSY|private-token")
        for (suffix in bad) assertTrue(DiagnosticCodec.decode("v2\n" + fields + suffix + "\n").isEmpty())
    }

    @Test fun traceFollowsNestedDispatchersAndIsReleasedAtEnd() = runBlocking {
        val previous = DiagnosticsLog.currentTrace()
        DiagnosticsLog.withTrace {
            val trace = DiagnosticsLog.currentTrace()
            assertNotNull(trace)
            withContext(Dispatchers.IO) {
                DiagnosticsLog.withTrace {
                    assertEquals(trace, DiagnosticsLog.currentTrace())
                    DiagnosticsLog.record(DiagnosticOperation.WATER_ACTION, DiagnosticStatus.STARTED)
                    assertEquals(trace, DiagnosticsLog.entries.value.last().trace)
                }
            }
        }
        assertEquals(previous, DiagnosticsLog.currentTrace())
    }
}
