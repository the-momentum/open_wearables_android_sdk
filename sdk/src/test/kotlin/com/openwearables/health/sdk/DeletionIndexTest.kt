package com.openwearables.health.sdk

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeletionIndexTest {

    private val directories = mutableListOf<File>()

    private fun temporaryDirectory(): File =
        File(createTempDirectory("ow-deletion").toFile(), "index").also { directories.add(it.parentFile!!) }

    @AfterTest
    fun cleanUp() {
        directories.forEach { it.deleteRecursively() }
    }

    private fun id() = UUID.randomUUID().toString()

    // Bloom filter

    @Test
    fun insertedIdsAreAlwaysFound() {
        val bloom = DayBloom.withCapacity(1000)
        val ids = List(1000) { id() }
        ids.forEach { bloom.insert(it) }

        assertTrue(ids.all { bloom.mightContain(it) })
        assertEquals(1000, bloom.count)
        assertFalse(bloom.isOverfull)
    }

    @Test
    fun falsePositivesStayNearOnePercentAtCapacity() {
        val bloom = DayBloom.withCapacity(2000)
        repeat(2000) { bloom.insert(id()) }

        val hits = (0 until 20_000).count { bloom.mightContain(id()) }
        assertTrue(hits / 20_000.0 < 0.02, "false-positive rate ${hits / 20_000.0}")
    }

    @Test
    fun similarIdsSpreadLikeRandomOnes() {
        val bloom = DayBloom.withCapacity(2000)
        repeat(2000) { bloom.insert("record-$it") }

        val hits = (2000 until 22_000).count { bloom.mightContain("record-$it") }
        assertTrue(hits / 20_000.0 < 0.02, "false-positive rate ${hits / 20_000.0}")
    }

    @Test
    fun filterSizeFollowsCapacity() {
        val bloom = DayBloom.withCapacity(1000)

        assertEquals(9592, bloom.bitCount)
        assertEquals(7, bloom.hashCount)
    }

    @Test
    fun filterIsOverfullPastItsCapacity() {
        val bloom = DayBloom.withCapacity(2)
        repeat(3) { bloom.insert(id()) }

        assertTrue(bloom.isOverfull)
    }

    @Test
    fun filterSurvivesEncoding() {
        val bloom = DayBloom.withCapacity(50)
        val id = id()
        bloom.insert(id)

        val decoded = Json.decodeFromString<DayBloom>(Json.encodeToString(bloom))

        assertEquals(bloom, decoded)
        assertTrue(decoded.mightContain(id))
    }

    // Day filters of one type

    @Test
    fun syncedRecordsGoOnlyToCoveredDays() {
        val state = DeletionIndexState(frontierDay = 100, targetDay = 50)
        val covered = id()
        val notYetBuilt = id()

        state.insert(covered, day = 101, today = 101)
        state.insert(notYetBuilt, day = 99, today = 101)

        assertEquals(listOf(101), state.days(containing = covered))
        assertEquals(emptyList(), state.days(containing = notYetBuilt))
        assertNull(state.days[99])
    }

    @Test
    fun nothingIsCoveredBeforeTheBuildStarts() {
        val state = DeletionIndexState(targetDay = 50)
        state.insert(id(), day = 100, today = 100)

        assertTrue(state.days.isEmpty())
        assertFalse(state.isReady)
    }

    @Test
    fun readyOnceTheBuildReachesItsTarget() {
        assertFalse(DeletionIndexState(frontierDay = 51, targetDay = 50).isReady)
        assertTrue(DeletionIndexState(frontierDay = 50, targetDay = 50).isReady)
    }

    @Test
    fun replacingADayDropsTheDeletedId() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val deleted = id()
        val kept = id()
        state.replaceDay(12, listOf(deleted, kept), today = 20)

        state.replaceDay(12, listOf(kept), today = 20)

        assertEquals(listOf(12), state.days(containing = kept))
        assertEquals(emptyList(), state.days(containing = deleted))
    }

    @Test
    fun aRebuiltDayStillFindsWhatItHeldBefore() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val deletedMeanwhile = id()
        val kept = id()
        state.replaceDay(12, listOf(deletedMeanwhile, kept), today = 20)

        state.rebuildDay(12, listOf(kept), today = 20)

        assertEquals(listOf(12), state.days(containing = deletedMeanwhile))
        assertEquals(listOf(12), state.days(containing = kept))
    }

    @Test
    fun aResentDayDropsWhatItHeldBeforeItsRebuild() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val deleted = id()
        state.replaceDay(12, listOf(deleted), today = 20)
        state.rebuildDay(12, listOf(id()), today = 20)

        state.replaceDay(12, listOf(id()), today = 20)

        assertEquals(emptyList(), state.days(containing = deleted))
        assertNull(state.retired?.get(12))
    }

    @Test
    fun aStateWithoutOldFiltersReadsBack() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)

        assertEquals(state, Json.decodeFromString<DeletionIndexState>(Json.encodeToString(state)))
    }

    @Test
    fun anEmptyDayHasNoFilter() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.replaceDay(12, listOf(id()), today = 20)

        state.replaceDay(12, emptyList(), today = 20)

        assertNull(state.days[12])
    }

    @Test
    fun recentDaysGetRoomToGrow() {
        assertEquals(512, DeletionIndexState.capacity(forSamples = 100, day = 20, today = 20))
        assertEquals(2000, DeletionIndexState.capacity(forSamples = 1000, day = 19, today = 20))
        assertEquals(1250, DeletionIndexState.capacity(forSamples = 1000, day = 18, today = 20))
        assertEquals(32, DeletionIndexState.capacity(forSamples = 0, day = 18, today = 20))
    }

    // Records on several days

    @Test
    fun aSeriesRecordGoesToEveryDayItHasASampleOn() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val parent = id()
        val beforeMidnight = DeletionDay.start(12) + DeletionDay.MILLIS - 60_000
        val afterMidnight = DeletionDay.start(13) + 60_000
        val records = listOf(beforeMidnight, beforeMidnight + 30_000, afterMidnight).mapIndexed { i, time ->
            sample("$parent-s$i", parent, time)
        }

        state.insertSynced(daysByRecord(records), today = 20)

        assertEquals(listOf(12, 13), state.days(containing = parent))
        assertEquals(1, state.days[12]?.count)
        assertTrue(state.days[12]?.exact == true)
        assertEquals(2, state.weight(parent))
    }

    @Test
    fun anUpdatedRecordThatMovedLeavesItsOldDayInexact() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val moved = id()
        val other = id()
        state.replaceDay(12, listOf(moved, other), today = 20)
        state.replaceDay(13, listOf(id()), today = 20)

        state.insertSynced(mapOf(moved to setOf(13)), today = 20, mayBeUpdates = true)

        assertFalse(state.days[12]!!.exact)
        assertEquals(DayCheck.Unknown, state.check(12, setOf(other), emptySet()))
        assertTrue(state.days[13]!!.exact)
    }

    @Test
    fun aRecordFromTheExportDoesNotTouchOtherDays() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val id = id()
        state.replaceDay(12, listOf(id), today = 20)

        state.insertSynced(mapOf(id to setOf(13)), today = 20)

        assertTrue(state.days[12]!!.exact)
    }

    @Test
    fun aMovedRecordForgetsItsOldSpan() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val id = id()
        state.recordSpans(mapOf(id to setOf(12, 13)))

        state.insertSynced(mapOf(id to setOf(15)), today = 20, mayBeUpdates = true)

        assertEquals(1, state.weight(id))
    }

    @Test
    fun aRecordOnOneDayWeighsOne() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)

        assertEquals(1, state.weight(id()))
    }

    @Test
    fun onlyCoveredDaysOfARecordCount() {
        val state = DeletionIndexState(frontierDay = 13, targetDay = 10)
        val parent = id()
        state.recordSpans(mapOf(parent to setOf(12, 13)))

        assertEquals(1, state.weight(parent))
        assertEquals(1, state.expected(setOf(parent)))
    }

    @Test
    fun spansBeforeTheTargetAreDropped() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val parent = id()
        state.recordSpans(mapOf(parent to setOf(11, 12)))

        state.retarget(12)

        assertTrue(state.spans.isEmpty())
    }

    // Exact counts

    @Test
    fun newSyncedIdsKeepTheCountExact() {
        val bloom = DayBloom.withCapacity(1000)
        repeat(10) { bloom.insertUnchecked(id()) }

        assertTrue(bloom.exact)
        assertEquals(10, bloom.count)
    }

    @Test
    fun anIdSentAgainMakesTheCountInexact() {
        val bloom = DayBloom.withCapacity(1000)
        val id = id()
        bloom.insert(id)

        bloom.insertUnchecked(id)

        assertFalse(bloom.exact)
    }

    @Test
    fun aFilterSavedWithoutExactnessReadsBackInexact() {
        val bloom = DayBloom.withCapacity(50)
        bloom.insert(id())
        val saved = Json.parseToJsonElement(Json.encodeToString(bloom)).jsonObject
        val old = JsonObject(saved - "exact")

        assertFalse(Json.decodeFromString<DayBloom>(old.toString()).exact)
    }

    @Test
    fun aDayWithNothingMissingIsClean() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val ids = setOf(id(), id())
        state.replaceDay(12, ids, today = 20)

        assertEquals(DayCheck.Clean, state.check(12, ids, emptySet()))
    }

    @Test
    fun aDayCountsWhatIsMissing() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val ids = listOf(id(), id(), id())
        state.replaceDay(12, ids, today = 20)

        assertEquals(DayCheck.Missing(2), state.check(12, setOf(ids[0]), emptySet()))
    }

    @Test
    fun aRecordAddedSinceTheSyncDoesNotHideADeletion() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val deleted = id()
        val kept = id()
        val added = id()
        state.replaceDay(12, listOf(deleted, kept), today = 20)

        assertEquals(DayCheck.Missing(1), state.check(12, setOf(kept, added), setOf(added)))
    }

    @Test
    fun aRecordUpdatedSinceTheSyncMakesTheDayUnknown() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val deleted = id()
        val updated = id()
        state.replaceDay(12, listOf(deleted, updated), today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, setOf(updated), setOf(updated)))
    }

    @Test
    fun aRecordMovedOffTheDaySinceTheSyncMakesTheDayUnknown() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.replaceDay(12, listOf("x", "z"), today = 20)
        state.replaceDay(13, listOf("y"), today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, emptySet(), setOf("z")))
    }

    @Test
    fun aDayIsUnknownWithoutTheChangesSinceTheSync() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val ids = setOf(id())
        state.replaceDay(12, ids, today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, ids, null))
    }

    @Test
    fun aDayWithAnIdSentAgainIsUnknown() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val id = id()
        state.replaceDay(12, listOf(id), today = 20)

        state.insert(id, day = 12, today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, setOf(id), emptySet()))
    }

    @Test
    fun aRebuiltDayIsUnknownWhileItKeepsItsOldFilter() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val kept = id()
        state.replaceDay(12, listOf(id(), kept), today = 20)
        state.rebuildDay(12, listOf(kept), today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, setOf(kept), emptySet()))
    }

    @Test
    fun aDayHoldingMoreThanItsFilterKnowsIsUnknown() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        val id = id()
        state.replaceDay(12, listOf(id), today = 20)

        assertEquals(DayCheck.Unknown, state.check(12, setOf(id, id()), emptySet()))
    }

    // Resolution progress

    @Test
    fun newDeletionsKeepWhatIsAccountedButCheckDaysAgain() {
        val first = setOf(id(), id())
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.progress = DeletionProgress(accounted = 1, checkedDays = setOf(12, 13), pendingKey = DeletionProgress.key(first))

        assertEquals(setOf(12, 13), state.progress(first).checkedDays)
        val grown = state.progress(first + id())
        assertEquals(1, grown.accounted)
        assertEquals(emptySet(), grown.checkedDays)
    }

    @Test
    fun moreAccountedThanPendingStartsOver() {
        val ids = setOf(id())
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.progress = DeletionProgress(accounted = 2, checkedDays = setOf(12), pendingKey = DeletionProgress.key(ids))

        assertEquals(DeletionProgress(pendingKey = DeletionProgress.key(ids)), state.progress(ids))
    }

    @Test
    fun progressSurvivesEncoding() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.progress = DeletionProgress(accounted = 3, checkedDays = setOf(12), pendingKey = 7)

        assertEquals(state, Json.decodeFromString<DeletionIndexState>(Json.encodeToString(state)))
    }

    @Test
    fun movingTheTargetForwardDropsOlderDays() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.replaceDay(10, listOf(id()), today = 20)
        state.replaceDay(15, listOf(id()), today = 20)

        state.retarget(12)

        assertEquals(listOf(15), state.days.keys.sorted())
        assertTrue(state.isReady)
    }

    @Test
    fun aTargetMovedForwardAndBackRebuildsTheDroppedDays() {
        val state = DeletionIndexState(frontierDay = 100, targetDay = 100)
        state.replaceDay(105, listOf(id()), today = 120)

        state.retarget(110)
        state.retarget(100)

        assertEquals(110, state.frontierDay)
        assertFalse(state.isReady)
    }

    @Test
    fun aNewTargetStartsTheProgressOver() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)
        state.progress = DeletionProgress(accounted = 2, checkedDays = setOf(11), pendingKey = 1)

        state.retarget(10)
        assertEquals(2, state.progress?.accounted)

        state.retarget(12)
        assertNull(state.progress)
    }

    @Test
    fun movingTheTargetBackReopensTheBuild() {
        val state = DeletionIndexState(frontierDay = 10, targetDay = 10)

        state.retarget(5)

        assertFalse(state.isReady)
    }

    @Test
    fun daysAreUTC() {
        val lateEvening = Instant.parse("2026-12-15T23:59:59Z").toEpochMilli()
        val midnight = Instant.parse("2026-12-16T00:00:00Z").toEpochMilli()

        assertEquals(1, DeletionDay.number(midnight) - DeletionDay.number(lateEvening))
        assertEquals(Instant.parse("2026-12-15T00:00:00Z").toEpochMilli(), DeletionDay.start(DeletionDay.number(lateEvening)))
        assertEquals("2026-12-15", DeletionDay.label(DeletionDay.number(lateEvening)))
    }

    // Store

    @Test
    fun stateIsWrittenOnFlushAndReadBack() {
        val directory = temporaryDirectory()
        val id = id()
        val store = DeletionIndexStore(directory)
        store.update("heartRate", 10) { state ->
            state.frontierDay = 10
            state.replaceDay(11, listOf(id), today = 11)
        }
        store.flush()

        val reloaded = DeletionIndexStore(directory).state("heartRate", 10)

        assertEquals(listOf(11), reloaded.days(containing = id))
        assertTrue(reloaded.isReady)
    }

    @Test
    fun aStateReadFromTheStoreIsACopy() {
        val store = DeletionIndexStore(temporaryDirectory())
        store.update("steps", 10) { it.frontierDay = 10 }

        store.state("steps", 10).replaceDay(11, listOf(id()), today = 11)

        assertTrue(store.state("steps", 10).days.isEmpty())
    }

    @Test
    fun filesByteCountSumsOnlyTheFilterFiles() {
        val directory = temporaryDirectory()
        val store = DeletionIndexStore(directory)
        assertEquals(0L, store.filesByteCount())
        for (type in listOf("heartRate", "steps")) {
            store.update(type, 10) { it.replaceDay(11, listOf(id()), today = 11) }
        }
        assertTrue(store.addPending("steps", listOf(id())))
        store.flush()

        val filters = directory.listFiles()!!.filter { it.name != "pending.json" }

        assertEquals(2, filters.size)
        assertEquals(filters.sumOf { it.length() }, store.filesByteCount())
    }

    @Test
    fun pendingDeletionsSurviveARestart() {
        val directory = temporaryDirectory()
        val first = id()
        val second = id()
        val store = DeletionIndexStore(directory)
        assertTrue(store.addPending("steps", listOf(first, second, first)))
        store.removePending("steps", listOf(second))

        assertEquals(mapOf("steps" to setOf(first)), DeletionIndexStore(directory).pendingDeletions())
    }

    @Test
    fun unsavedDeletionsStayInMemoryAndAreSavedLater() {
        val directory = temporaryDirectory()
        directory.parentFile!!.mkdirs()
        directory.writeText("")
        val store = DeletionIndexStore(directory)
        val id = id()

        assertFalse(store.addPending("steps", listOf(id)))
        assertEquals(1, store.unsavedPendingCount())
        assertEquals(setOf(id), store.pendingDeletions()["steps"])

        directory.delete()
        store.flush()

        assertEquals(0, store.unsavedPendingCount())
        assertEquals(setOf(id), DeletionIndexStore(directory).pendingDeletions()["steps"])
    }

    @Test
    fun unsavedDeletionsReportWhetherTheyReachedDisk() {
        val directory = temporaryDirectory()
        directory.parentFile!!.mkdirs()
        directory.writeText("")
        val store = DeletionIndexStore(directory)
        store.addPending("steps", listOf(id()))

        assertFalse(store.savePendingIfUnsaved())

        directory.delete()

        assertTrue(store.savePendingIfUnsaved())
        assertEquals(0, store.unsavedPendingCount())
    }

    @Test
    fun aChangeTokenWaitsUntilItsDeletionsAreOnDisk() {
        val directory = temporaryDirectory()
        directory.parentFile!!.mkdirs()
        directory.writeText("")
        val store = DeletionIndexStore(directory)
        assertEquals("next", store.tokenToKeep("next", "held"))

        store.addPending("steps", listOf(id()))

        assertEquals("held", store.tokenToKeep("next", "held"))
        assertNull(store.tokenToKeep("next", null))

        directory.delete()

        assertEquals("next", store.tokenToKeep("next", "held"))
    }

    @Test
    fun aFailedFlushIsRetried() {
        val directory = temporaryDirectory()
        directory.parentFile!!.mkdirs()
        directory.writeText("")
        val store = DeletionIndexStore(directory)
        store.update("steps", 1) { it.frontierDay = 1 }
        store.flush()

        directory.delete()
        store.flush()

        assertTrue(DeletionIndexStore(directory).state("steps", 1).isReady)
    }

    @Test
    fun clearRemovesEverything() {
        val directory = temporaryDirectory()
        val store = DeletionIndexStore(directory)
        store.addPending("steps", listOf(id()))
        store.update("steps", 1) { it.frontierDay = 1 }
        store.setQuerySucceeded("steps", true)
        store.flush()

        store.clear()

        assertFalse(directory.exists())
        assertTrue(DeletionIndexStore(directory).pendingDeletions().isEmpty())
        assertFalse(store.state("steps", 1).isReady)
        assertFalse(store.querySucceeded("steps"))
    }

    @Test
    fun aRunStartedBeforeAClearWritesNothing() {
        val directory = temporaryDirectory()
        val store = DeletionIndexStore(directory)
        val epoch = DeletionIndexStore.epoch

        store.clear()
        store.update("steps", 1, epoch) { it.frontierDay = 1 }
        store.addPending("steps", listOf(id()), epoch)
        store.flush(epoch)

        assertFalse(directory.exists())
        assertFalse(store.state("steps", 1).isReady)
        assertTrue(store.pendingDeletions().isEmpty())
    }

    @Test
    fun signOutClearsTheUserUnderEveryProvider() {
        val root = temporaryDirectory()
        val google = DeletionIndexStore.shared(File(root, "google/user.a"))
        val samsung = DeletionIndexStore.shared(File(root, "samsung/user.a"))
        val other = DeletionIndexStore.shared(File(root, "google/user.b"))
        for (store in listOf(google, samsung, other)) {
            store.addPending("steps", listOf(id()))
            store.update("steps", 1) { it.frontierDay = 1 }
            store.flush()
        }

        DeletionIndexStore.clearAll(root, "user.a")

        assertFalse(File(root, "google/user.a").exists())
        assertFalse(File(root, "samsung/user.a").exists())
        assertTrue(File(root, "google/user.b").exists())
        assertTrue(DeletionIndexStore.shared(File(root, "google/user.a")) !== google)
        assertTrue(DeletionIndexStore.shared(File(root, "google/user.b")) === other)
    }

    @Test
    fun onlyAGoodQueryInThisProcessCountsAsReported() {
        val store = DeletionIndexStore(temporaryDirectory())
        assertFalse(store.querySucceeded("heartRate"))

        store.setQuerySucceeded("heartRate", true)
        assertTrue(store.querySucceeded("heartRate"))

        store.setQuerySucceeded("heartRate", false)
        assertFalse(store.querySucceeded("heartRate"))
    }

    @Test
    fun eachDirectoryHasOneSharedStore() {
        val directory = temporaryDirectory()

        assertTrue(DeletionIndexStore.shared(directory) === DeletionIndexStore.shared(File(directory.path)))
    }

    // Payload

    @Test
    fun replaceRangeNamesTypeAndBounds() {
        val start = Instant.parse("2026-12-15T00:00:00Z").toEpochMilli()

        assertEquals(
            mapOf("type" to "HEART_RATE", "start" to "2026-12-15T00:00:00Z", "end" to "2026-12-16T00:00:00Z"),
            ReplaceRange("HEART_RATE", start, start + DeletionDay.MILLIS).toMap(),
        )
    }

    @Test
    fun aSeriesSampleBelongsToItsParentRecord() {
        assertEquals("parent", sample("parent-s3", "parent", 0).providerRecordId)
        assertEquals("single", sample("single", null, 0).providerRecordId)
    }

    private fun sample(id: String, parentId: String?, time: Long): UnifiedRecord {
        val iso = UnifiedTimestamp.fromEpochMs(time)
        return UnifiedRecord(
            id, "HEART_RATE", iso, iso, null, UnifiedSource(null, null, null, null, null, null, null),
            60.0, "bpm", parentId, null,
        )
    }
}
