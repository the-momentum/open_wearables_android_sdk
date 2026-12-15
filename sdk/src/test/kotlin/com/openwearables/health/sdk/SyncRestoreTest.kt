package com.openwearables.health.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncRestoreTest {

    private val day = 24L * 60 * 60 * 1000

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    private fun entry(
        sdkTypes: List<String>?,
        start: String,
        end: String,
        completed: Boolean? = null,
        exportedStart: String? = null,
    ): String {
        val names = sdkTypes?.let { list -> ""","sdkTypes":[${list.joinToString(",") { "\"$it\"" }}]""" } ?: ""
        val exported = exportedStart?.let { """{"startDate":"$it","endDate":"$end"}""" } ?: "null"
        return """{"type":"x","kind":"series"$names,"historicalSyncCompleted":$completed,""" +
            """"coveredRange":{"startDate":"$start","endDate":"$end"},"exportedRange":$exported}"""
    }

    private fun status(vararg entries: String) =
        """{"provider":"health_connect","historicalSyncCompleted":null,"dataTypes":[${entries.joinToString(",")}]}"""

    @Test
    fun heldSpanIsSkippedLessTheOverlapAtBothEnds() {
        val json = status(entry(listOf("HEART_RATE"), "2026-01-01T00:00:00Z", "2026-12-01T00:00:00.5Z"))

        val windows = SyncRestore.windows(json, listOf("heartRate", "steps"), day)

        assertEquals(
            mapOf("heartRate" to RestoreWindow(ms("2026-01-02T00:00:00Z"), ms("2026-11-30T00:00:00.5Z"))),
            windows,
        )
    }

    @Test
    fun serverWithoutSdkTypesRestoresNothing() {
        val json = status(entry(null, "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z"))

        assertTrue(SyncRestore.windows(json, listOf("heartRate"), day).isEmpty())
    }

    @Test
    fun spanShorterThanTheOverlapIsSentAgain() {
        val json = status(entry(listOf("WEIGHT"), "2026-12-01T00:00:00Z", "2026-12-02T12:00:00Z"))

        assertTrue(SyncRestore.windows(json, listOf("bodyMass"), day).isEmpty())
    }

    @Test
    fun latestExportThatStoppedShortResumesFromWhereItGot() {
        val json = status(
            entry(listOf("STEP_COUNT"), "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z", false, "2026-06-01T00:00:00Z"),
        )

        assertEquals(ms("2026-06-02T00:00:00Z"), SyncRestore.windows(json, listOf("steps"), day)["steps"]?.heldFrom)
    }

    @Test
    fun typeSharingAnEntryIsSentInFullUntilAnExportFinished() {
        val group = listOf("MENSTRUAL_FLOW", "SEXUAL_ACTIVITY")
        val unknown = status(entry(group, "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z"))
        val finished = status(entry(group, "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z", completed = true))

        assertTrue(SyncRestore.windows(unknown, listOf("menstrualFlow"), day).isEmpty())
        assertEquals(setOf("menstrualFlow"), SyncRestore.windows(finished, listOf("menstrualFlow"), day).keys)
    }

    @Test
    fun aliasesOfOneStreamShareItsWindow() {
        val json = status(
            entry(listOf("BLOOD_PRESSURE_SYSTOLIC"), "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z"),
            entry(listOf("FOOD"), "2026-01-01T00:00:00Z", "2026-12-01T00:00:00Z"),
        )

        val windows = SyncRestore.windows(json, listOf("bloodPressure", "dietaryProtein", "nutrition"), day)

        assertEquals(setOf("bloodPressure", "dietaryProtein", "nutrition"), windows.keys)
    }

    @Test
    fun filterOutsideDropsOnlyTheHeldSpan() {
        val source = UnifiedSource(null, null, null, null, null, null, null)
        fun record(start: String) = UnifiedRecord("id-$start", "HEART_RATE", start, start, null, source, 60.0, "bpm", null, null)
        val data = UnifiedHealthData(records = listOf("2026-01-01", "2026-03-01", "2026-06-01").map(::record))

        val kept = data.filterOutside("2026-02-01", "2026-06-01").records.map { it.startDate }

        assertEquals(listOf("2026-01-01", "2026-06-01"), kept)
    }
}
