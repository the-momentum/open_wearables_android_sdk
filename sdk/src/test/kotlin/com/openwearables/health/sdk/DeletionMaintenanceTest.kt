package com.openwearables.health.sdk

import android.app.Activity
import kotlinx.coroutines.test.runTest
import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeletionMaintenanceTest {

    private val now = Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
    private val today = DeletionDay.number(now)
    private val directory: File = createTempDirectory("ow-maintenance").toFile()
    private val store = DeletionIndexStore(File(directory, "index"))
    private val provider = FakeProvider()
    private val uploads = mutableListOf<Pair<UnifiedHealthData, List<ReplaceRange>>>()
    private var cancelled = false
    private var target = today - 3
    private var onUpload: () -> Unit = {}

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun maintenance(types: List<String> = listOf("steps", "heartRate")) = DeletionMaintenance(
        provider = provider,
        store = store,
        types = types,
        targetDay = { target },
        syncStartMs = null,
        changeToken = { "token" },
        upload = { data, ranges ->
            uploads.add(data to ranges)
            onUpload()
            true
        },
        deadlineMs = Long.MAX_VALUE,
        isCancelled = { cancelled },
        logger = {},
        now = { now },
    )

    private fun at(day: Int, minute: Int) = DeletionDay.start(day) + minute * 60_000L

    private fun deleteFromProvider(type: String, ids: Collection<String>) {
        provider.records[type]!!.removeAll { it.id in ids }
        store.addPending(type, ids)
    }

    @Test
    fun theFirstRunBuildsTheWholeTarget() = runTest {
        provider.add("steps", "a", at(today - 1, 10))

        maintenance().run()

        assertTrue(store.state("steps", today - 3).isReady)
        assertEquals(listOf(today - 1), store.state("steps", today - 3).days(containing = "a"))
        assertTrue(uploads.isEmpty())
    }

    @Test
    fun aBulkDeletionIsResolvedByResendingItsDay() = runTest {
        for (day in today - 2..today) repeat(100) { provider.add("steps", "$day-$it", at(day, it)) }
        maintenance().run()
        val deleted = (0 until 50).map { "${today - 1}-$it" }
        deleteFromProvider("steps", deleted)

        val run = maintenance()
        run.run()

        assertEquals(1, uploads.size)
        val (data, ranges) = uploads.single()
        assertEquals(50, data.records.size)
        assertEquals(listOf(ReplaceRange("STEP_COUNT", DeletionDay.start(today - 1), DeletionDay.start(today))), ranges)
        assertTrue(store.pendingDeletions().isEmpty())
        assertEquals(50, run.report.deletionsResolved)
        assertEquals(50, store.state("steps", today - 3).days[today - 1]?.count)
    }

    @Test
    fun aRecordAcrossMidnightResendsBothDays() = runTest {
        provider.add("heartRate", "night", at(today - 2, 1430), at(today - 2, 1439), at(today - 1, 5))
        provider.add("heartRate", "morning", at(today - 1, 480))
        maintenance().run()
        deleteFromProvider("heartRate", listOf("night"))

        maintenance().run()

        assertEquals(setOf(today - 2, today - 1), uploads.map { DeletionDay.number(it.second.single().startMs) }.toSet())
        assertEquals(listOf("morning"), uploads.flatMap { it.first.records }.map { it.providerRecordId }.distinct())
        assertTrue(store.pendingDeletions().isEmpty())
    }

    @Test
    fun aMovedRecordDoesNotLetTheTypeSettleEarly() = runTest {
        val dayA = today - 2
        val dayB = today - 1
        provider.add("steps", "moved", at(dayA, 10))
        provider.add("steps", "a1", at(dayA, 20))
        provider.add("steps", "a2", at(dayA, 25))
        provider.add("steps", "b", at(dayB, 30))
        maintenance().run()
        provider.records["steps"]!!.removeAll { it.id == "moved" }
        provider.add("steps", "moved", at(dayB, 40))
        store.update("steps", today - 3) {
            it.insertSynced(mapOf("moved" to setOf(dayB)), today, mayBeUpdates = true)
        }
        deleteFromProvider("steps", listOf("a1", "a2", "b"))

        val run = maintenance()
        run.run()

        assertEquals(setOf(dayA, dayB), uploads.map { DeletionDay.number(it.second.single().startMs) }.toSet())
        assertTrue(store.pendingDeletions().isEmpty())
        assertEquals(2, run.report.daysResent)
    }

    @Test
    fun aDeletionFoundWhileCheckingWaitsForTheNextRun() = runTest {
        provider.add("steps", "a", at(today - 1, 10))
        provider.add("steps", "b", at(today - 1, 20))
        maintenance().run()
        deleteFromProvider("steps", listOf("a"))
        provider.deletedSinceSync.add("b")

        maintenance().run()

        assertTrue(uploads.isEmpty())
        assertEquals(setOf("a", "b"), store.pendingDeletions()["steps"])
    }

    @Test
    fun nothingIsUploadedOnceTheSyncIsCancelled() = runTest {
        provider.add("steps", "a", at(today - 1, 10))
        maintenance().run()
        deleteFromProvider("steps", listOf("a"))
        provider.onChangesRead = { cancelled = true }

        maintenance().run()

        assertTrue(uploads.isEmpty())
        assertEquals(setOf("a"), store.pendingDeletions()["steps"])
    }

    @Test
    fun aDeletionOutsideTheFiltersIsDroppedAndReported() = runTest {
        provider.add("steps", "a", at(today - 1, 10))
        maintenance().run()
        store.addPending("steps", listOf("unknown"))

        val run = maintenance()
        run.run()

        assertTrue(uploads.isEmpty())
        assertTrue(store.pendingDeletions().isEmpty())
        assertEquals(mapOf("steps" to 1), run.report.notFoundByType)
    }

    @Test
    fun theResentDayStartsAtTheSyncStart() = runTest {
        provider.add("steps", "early", at(today - 1, 60))
        provider.add("steps", "late", at(today - 1, 600))
        provider.add("steps", "gone", at(today - 1, 700))
        maintenance().run()
        deleteFromProvider("steps", listOf("gone"))
        val syncStart = at(today - 1, 120)

        DeletionMaintenance(
            provider, store, listOf("steps"), { today - 3 }, syncStart, { "token" },
            { data, ranges -> uploads.add(data to ranges); true }, Long.MAX_VALUE, { false }, {}, { now },
        ).run()

        val (data, ranges) = uploads.single()
        assertEquals(listOf("late"), data.records.map { it.id })
        assertEquals(syncStart, ranges.single().startMs)
    }

    @Test
    fun aSignOutDuringAnUploadLeavesNoFiles() = runTest {
        provider.add("steps", "a", at(today - 1, 10))
        provider.add("steps", "b", at(today - 1, 20))
        maintenance().run()
        deleteFromProvider("steps", listOf("a"))
        onUpload = { store.clear() }

        maintenance().run()

        assertEquals(1, uploads.size)
        assertFalse(store.directory.exists())
    }

    @Test
    fun theTargetKeepsToTheYearTheSyncStartAndTheReadableHistory() {
        assertEquals(today - DeletionMaintenance.RETENTION_DAYS, deletionIndexTarget(now, null, null))
        assertEquals(today - 20, deletionIndexTarget(now, at(today - 20, 600), null))
        assertEquals(today - 3, deletionIndexTarget(now, at(today - 20, 600), at(today - 5, 600)))
    }

    @Test
    fun withoutTheHistoryPermissionTheIndexDropsDaysItCanNoLongerRead() = runTest {
        provider.add("steps", "old", at(today - 8, 10))
        provider.add("steps", "recent", at(today - 2, 10))
        target = today - 10
        maintenance().run()
        assertEquals(listOf(today - 8), store.state("steps", target).days(containing = "old"))

        provider.readableSinceMs = at(today - 5, 600)
        target = deletionIndexTarget(now, null, provider.readableSinceMs)
        maintenance().run()

        val state = store.state("steps", target)
        assertTrue(state.isReady)
        assertTrue(state.days.keys.all { it >= today - 3 })
        assertEquals(listOf(today - 2), state.days(containing = "recent"))
        assertEquals(0, provider.refusedReads)
    }

    @Test
    fun aResentDayCarriesWhatOtherTypesUploadUnderItsType() = runTest {
        provider.add("heartRate", "kept", at(today - 1, 600))
        provider.add("heartRate", "gone", at(today - 1, 660))
        provider.add("bloodPressure", "pressure", at(today - 1, 720))
        provider.companions["heartRate"] = listOf("bloodPressure")
        maintenance(listOf("heartRate", "bloodPressure")).run()
        deleteFromProvider("heartRate", listOf("gone"))

        maintenance(listOf("heartRate", "bloodPressure")).run()

        val (data, ranges) = uploads.single()
        assertEquals(setOf("kept", "pressure-pulse"), data.records.map { it.id }.toSet())
        assertEquals(listOf("HEART_RATE"), ranges.map { it.type })
    }

    private class FakeRecord(val id: String, val times: List<Long>)

    private class FakeProvider : HealthDataProvider {
        val records = mutableMapOf<String, MutableList<FakeRecord>>()
        val deletedSinceSync = mutableListOf<String>()
        val companions = mutableMapOf<String, List<String>>()
        var onChangesRead: () -> Unit = {}
        var readableSinceMs: Long? = null
        var refusedReads = 0

        fun add(type: String, id: String, vararg times: Long) {
            records.getOrPut(type) { mutableListOf() }.add(FakeRecord(id, times.toList()))
        }

        override val providerId = "google"
        override val providerName = "Fake"
        override fun isAvailable() = true
        override suspend fun connect() = true
        override fun disconnect() {}
        override fun setActivity(activity: Activity?) {}
        override fun setTrackedTypes(typeIds: List<String>) {}
        override fun getTrackedTypes(): Set<String> = records.keys
        override suspend fun requestAuthorization(typeIds: List<String>) = true
        override suspend fun readData(typeId: String, sinceTimestamp: Long?, limit: Int) =
            ProviderReadResult(UnifiedHealthData(), null)

        override fun deletionReplaceTypes(typeId: String) = when (typeId) {
            "steps" -> listOf("STEP_COUNT")
            "heartRate" -> listOf("HEART_RATE")
            "bloodPressure" -> listOf("BLOOD_PRESSURE_SYSTOLIC")
            else -> emptyList()
        }

        override fun deletionCompanionTypes(typeId: String) = companions[typeId].orEmpty()

        override suspend fun readDeletionWindow(
            typeId: String,
            startMs: Long,
            endMs: Long,
            onPage: (UnifiedHealthData) -> Unit,
        ): Boolean {
            if (readableSinceMs?.let { startMs < it } == true) {
                refusedReads++
                return false
            }
            val matching = records[typeId].orEmpty().filter { r -> r.times.any { it in startMs until endMs } }
            onPage(UnifiedHealthData(records = matching.flatMap { unified(typeId, it) }))
            return true
        }

        override suspend fun deletionReadableSinceMs() = readableSinceMs

        override suspend fun changesSince(typeId: String, token: String): DeletionChanges {
            onChangesRead()
            return DeletionChanges(emptySet(), deletedSinceSync.toList())
        }

        private fun unified(typeId: String, record: FakeRecord): List<UnifiedRecord> {
            val source = UnifiedSource(null, null, null, null, null, null, null)
            val type = deletionReplaceTypes(typeId).single()
            if (typeId == "bloodPressure") {
                val iso = UnifiedTimestamp.fromEpochMs(record.times.single())
                return listOf(
                    UnifiedRecord("${record.id}-sys", type, iso, iso, null, source, 120.0, null, record.id, null),
                    UnifiedRecord("${record.id}-pulse", "HEART_RATE", iso, iso, null, source, 70.0, null, record.id, null),
                )
            }
            if (record.times.size == 1) {
                val iso = UnifiedTimestamp.fromEpochMs(record.times.single())
                return listOf(UnifiedRecord(record.id, type, iso, iso, null, source, 1.0, null, null, null))
            }
            return record.times.mapIndexed { i, time ->
                val iso = UnifiedTimestamp.fromEpochMs(time)
                UnifiedRecord("${record.id}-s$i", type, iso, iso, null, source, 1.0, null, record.id, null)
            }
        }
    }
}
