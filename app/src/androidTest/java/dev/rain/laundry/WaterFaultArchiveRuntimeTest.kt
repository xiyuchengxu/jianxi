package dev.rain.laundry

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.rain.laundry.core.ClientError
import dev.rain.laundry.core.WaterDevice
import dev.rain.laundry.core.WaterOutlet
import dev.rain.laundry.core.WaterPhase
import dev.rain.laundry.core.WaterSession
import dev.rain.laundry.core.WaterStatus
import dev.rain.laundry.data.SessionVault
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Android Keystore and actual atomic preference edits using only isolated synthetic records. */
@RunWith(AndroidJUnit4::class)
class WaterFaultArchiveRuntimeTest {
    private val outlet = WaterOutlet("fixture-outlet", "fixture-outlet-name")
    private val device = WaterDevice("fixture-device", "fixture-device-name", "fixture-device-imei",
        "fixture-shop", "fixture-org", listOf(outlet), true)

    private fun session(owner: String, time: Long) =
        WaterSession(owner, device, outlet, WaterPhase.UNKNOWN, startedAt = time, lastStatus = WaterStatus(6, 1))

    @Test fun archiveSurvivesNextSessionAndCannotBeReactivatedByLateResults() = isolatedVault { context, prefs ->
        val vault = SessionVault(context)
        vault.login("water-fixture-account-a", "fixture-token")
        val first = session(vault.owner(), 1)
        vault.saveWater(first)
        val archived = first.copy(phase = WaterPhase.ARCHIVED_FAULT)
        assertEquals(listOf(archived), vault.archiveWaterFault(archived))
        assertEquals(listOf(archived), vault.archiveWaterFault(archived))
        assertEquals(archived, vault.water())
        assertThrows(ClientError::class.java) { vault.saveWater(first) }

        val second = session(vault.owner(), 2).copy(phase = WaterPhase.STARTING)
        vault.saveWater(second)
        val restored = SessionVault(context)
        assertEquals(listOf(archived), restored.archivedWaterFaults())
        assertEquals(second, restored.water())
        assertThrows(ClientError::class.java) { restored.archiveWaterFault(archived) }
        assertThrows(ClientError::class.java) { restored.saveWater(first) }
        assertEquals(second, restored.water())
        assertTrue(restored.orders().isEmpty())
        assertFalse(prefs.all.values.any { it.toString().contains("fixture-device-name") })
        // A process may have died after saving STARTING; it can still exit after a fresh idle fault check.
        assertEquals(2, restored.archiveWaterFault(second.copy(phase = WaterPhase.ARCHIVED_FAULT)).size)
    }

    @Test fun accountIsolationAndBoundedRecencyArePreservedAcrossLogin() = isolatedVault { context, _ ->
        val vault = SessionVault(context)
        vault.login("water-fixture-account-a", "fixture-token-a")
        val a = vault.owner()
        for (n in 1L..22L) {
            val record = session(a, n)
            vault.saveWater(record)
            vault.archiveWaterFault(record.copy(phase = WaterPhase.ARCHIVED_FAULT))
        }
        assertEquals((22L downTo 3L).toList(), vault.archivedWaterFaults().map { it.startedAt })
        val fromA = vault.archivedWaterFaults().first()
        vault.login("water-fixture-account-b", "fixture-token-b")
        assertTrue(vault.archivedWaterFaults().isEmpty())
        assertNull(vault.water())
        val b = session(vault.owner(), 23)
        vault.saveWater(b)
        assertThrows(ClientError::class.java) { vault.archiveWaterFault(fromA) }
        assertEquals(b, vault.water())
        vault.logout()
        assertTrue(vault.archivedWaterFaults().isEmpty())
        assertThrows(ClientError::class.java) { vault.archiveWaterFault(b.copy(phase = WaterPhase.ARCHIVED_FAULT)) }
        vault.login("water-fixture-account-a", "fixture-token-a")
        assertEquals(20, SessionVault(context).archivedWaterFaults().size)
    }

    @Test fun newOccupationOrSettlementForTheSameAttemptRejectsAnOldArchiveAction() = isolatedVault { context, _ ->
        val vault = SessionVault(context)
        vault.login("water-fixture-account", "fixture-token")
        val candidate = session(vault.owner(), 1)
        for (phase in listOf(WaterPhase.USING, WaterPhase.ENDING, WaterPhase.SETTLING, WaterPhase.ENDED)) {
            val newer = candidate.copy(phase = phase)
            vault.saveWater(newer)
            assertThrows(ClientError::class.java) { vault.archiveWaterFault(candidate.copy(phase = WaterPhase.ARCHIVED_FAULT)) }
            assertEquals(newer, vault.water())
            assertTrue(vault.archivedWaterFaults().isEmpty())
        }
        val nowOccupied = candidate.copy(lastStatus = WaterStatus(6, 3))
        vault.saveWater(nowOccupied)
        assertThrows(ClientError::class.java) { vault.archiveWaterFault(candidate.copy(phase = WaterPhase.ARCHIVED_FAULT)) }
        assertEquals(nowOccupied, vault.water())
    }

    private fun isolatedVault(test: (Context, SharedPreferences) -> Unit) {
        val testApp = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "water-fault-fixture-" + UUID.randomUUID()
        val prefs = testApp.getSharedPreferences(file, Context.MODE_PRIVATE)
        val context = object : ContextWrapper(testApp) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        try { test(context, prefs) } finally { testApp.deleteSharedPreferences(file) }
    }
}
