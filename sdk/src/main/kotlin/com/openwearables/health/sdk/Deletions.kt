package com.openwearables.health.sdk

import java.time.Instant
import kotlin.math.max

/** Ids a change query returned, read without moving its token. */
data class DeletionChanges(val added: Set<String>, val deleted: List<String>)

/** A range of one payload type whose stored samples the batch replaces. */
internal data class ReplaceRange(val type: String, val startMs: Long, val endMs: Long) {
    fun toMap(): Map<String, String> = mapOf(
        "type" to type,
        "start" to UnifiedTimestamp.fromEpochMs(startMs),
        "end" to UnifiedTimestamp.fromEpochMs(endMs),
    )
}

/** The provider record a unified sample came from: a series sample carries it as its parent. */
internal val UnifiedRecord.providerRecordId: String get() = parentId ?: id

internal fun UnifiedRecord.startMillis(): Long? = try {
    Instant.parse(startDate).toEpochMilli()
} catch (_: Exception) {
    null
}

/** UTC days each record has a sample on. */
internal fun daysByRecord(records: List<UnifiedRecord>): Map<String, Set<Int>> {
    val byRecord = HashMap<String, MutableSet<Int>>()
    for (record in records) {
        val start = record.startMillis() ?: continue
        byRecord.getOrPut(record.providerRecordId) { HashSet() }.add(DeletionDay.number(start))
    }
    return byRecord
}

/** A change token moves past reported deletions only once they are on disk; until then [held] stays. */
internal fun DeletionIndexStore.tokenToKeep(next: String, held: String?): String? =
    if (savePendingIfUnsaved()) next else held

/**
 * The oldest day the index covers: a year back, not before the sync start, and only days the provider returns
 * whole, the day before included, since reads take a day more on each side.
 */
internal fun deletionIndexTarget(nowMs: Long, syncStartMs: Long?, readableSinceMs: Long?): Int {
    var day = DeletionDay.number(nowMs) - DeletionMaintenance.RETENTION_DAYS
    if (syncStartMs != null) day = max(day, DeletionDay.number(syncStartMs))
    if (readableSinceMs != null) day = max(day, DeletionDay.number(readableSinceMs) + 2)
    return day
}

internal fun DeletionIndexState.insertSynced(daysById: Map<String, Set<Int>>, today: Int, mayBeUpdates: Boolean = false) {
    if (frontierDay == null) return
    if (mayBeUpdates) markMovedRecords(daysById)
    for ((id, recordDays) in daysById) recordDays.forEach { insert(id, it, today) }
    recordSpans(daysById)
}

/**
 * Health Connect and Samsung Health report a deletion with the record id only. Each type keeps a Bloom filter of
 * its record ids per UTC day for a year, so a deleted id leads back to its days. Those days are read again and
 * sent whole with `data.replaceRanges`, and the backend replaces what it holds in the range.
 */
internal class DeletionMaintenance(
    private val provider: HealthDataProvider,
    private val store: DeletionIndexStore,
    private val types: List<String>,
    private val targetDay: () -> Int,
    private val syncStartMs: Long?,
    private val changeToken: (String) -> String?,
    private val upload: suspend (UnifiedHealthData, List<ReplaceRange>) -> Boolean,
    private val deadlineMs: Long,
    private val isCancelled: suspend () -> Boolean,
    private val logger: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val epoch: Int = DeletionIndexStore.epoch,
) {
    class Report {
        var windowsBuilt = 0
        var samplesIndexed = 0
        var daysChecked = 0
        var daysResent = 0
        var deletionsResolved = 0
        var deletionsUnresolved = 0
        var daysRebuilt = 0
        val notFoundByType = HashMap<String, Int>()
    }

    val report = Report()

    private suspend fun hasTime(): Boolean = !isCancelled() && epoch == DeletionIndexStore.epoch && now() < deadlineMs

    private fun today(): Int = DeletionDay.number(now())

    /** Sends days with pending deletions, builds filters back in time, then rebuilds days that outgrew their filter. */
    suspend fun run() {
        resolvePendingDeletions()
        buildIndex()
        rebuildOverfullDays()
    }

    // Pending deletions

    private suspend fun resolvePendingDeletions() {
        val pending = store.pendingDeletions()
        for (type in types.filter { pending[it] != null }) {
            if (!hasTime()) return
            checkDays(type, daysToCheck(type))
        }
    }

    /**
     * Settles the type when every pending deletion is accounted for or every day it may be in is checked;
     * otherwise returns the days still to check, those most deletions point to first.
     */
    private fun daysToCheck(type: String): List<Int> {
        val target = targetDay()
        var ids = store.pendingDeletions()[type] ?: return emptyList()
        val state = store.state(type, target)
        val exhaustive = ids.size <= MATCH_LIMIT
        val matches = HashMap<Int, Int>()
        val unmatched = ArrayList<String>()
        for (id in if (exhaustive) ids else ids.take(MATCH_LIMIT)) {
            val days = state.days(containing = id)
            if (days.isEmpty()) unmatched.add(id)
            days.forEach { matches[it] = (matches[it] ?: 0) + 1 }
        }
        if (exhaustive && state.isReady && unmatched.isNotEmpty() && (state.progress?.accounted ?: 0) == 0) {
            report.deletionsUnresolved += unmatched.size
            report.notFoundByType[type] = (report.notFoundByType[type] ?: 0) + unmatched.size
            store.removePending(type, unmatched, epoch)
            ids = ids - unmatched.toSet()
            logger("$type: ${unmatched.size} deletions not in the day filters, ignored")
        }
        if (ids.isEmpty()) {
            store.update(type, target, epoch) { it.progress = null }
            return emptyList()
        }

        val progress = state.progress(ids)
        val candidates = if (exhaustive) matches.keys else state.days.keys + (state.retired?.keys ?: emptySet())
        val remaining = candidates - progress.checkedDays
        if (progress.accounted == state.expected(ids) || (remaining.isEmpty() && state.isReady)) {
            settleDeletions(type, ids)
            return emptyList()
        }
        store.update(type, target, epoch) { it.progress = progress }
        return remaining.sortedWith(compareByDescending<Int> { matches[it] ?: 0 }.thenByDescending { it })
    }

    /** Progress goes to disk before the deletions leave, so a kill in between only checks them again. */
    private fun settleDeletions(type: String, ids: Set<String>) {
        store.update(type, targetDay(), epoch) { state ->
            state.progress = null
            state.spans.keys.removeAll(ids)
        }
        store.flush(epoch)
        store.removePending(type, ids, epoch)
        report.deletionsResolved += ids.size
    }

    /**
     * Reads a day, then asks the provider what changed since the sync. A day whose exact filter shows nothing
     * missing is not sent; any other day is resent whole. New deletions end the type for this run.
     */
    private suspend fun checkDays(type: String, days: List<Int>) {
        for (day in days) {
            if (!hasTime()) return
            val records = readDay(type, day) ?: return
            if (!hasTime()) return
            val changes = changeToken(type)?.let { provider.changesSince(type, it) }
            if (changes != null && changes.deleted.isNotEmpty()) {
                store.addPending(type, changes.deleted, epoch)
                return
            }
            if (!hasTime()) return
            val target = targetDay()
            val present = records.mapTo(HashSet()) { it.providerRecordId }
            val check = store.state(type, target).check(day, present, changes?.added)
            report.daysChecked++
            if (check == DayCheck.Clean) {
                store.update(type, target, epoch) { it.progress = it.progress?.let { p -> p.copy(checkedDays = p.checkedDays + day) } }
                continue
            }
            if (!resendDay(type, day, records, check)) continue
            val today = today()
            store.update(type, targetDay(), epoch) { state ->
                state.replaceDay(day, present, today)
                state.progress = state.progress?.let { p ->
                    p.copy(
                        checkedDays = p.checkedDays + day,
                        accounted = p.accounted + ((check as? DayCheck.Missing)?.count ?: 0),
                    )
                }
            }
            store.flush(epoch)
            report.daysResent++
            val state = store.state(type, target)
            val pending = store.pendingDeletions()[type]
            if (pending != null && (state.progress?.accounted ?: 0) == state.expected(pending)) {
                settleDeletions(type, pending)
                return
            }
        }
        if (days.isNotEmpty()) daysToCheck(type)
    }

    private suspend fun resendDay(type: String, day: Int, records: List<UnifiedRecord>, check: DayCheck): Boolean {
        val dayStart = DeletionDay.start(day)
        val rangeStart = max(dayStart, syncStartMs ?: dayStart)
        val rangeEnd = DeletionDay.start(day + 1)
        val replaced = provider.deletionReplaceTypes(type)
        val companions = ArrayList<UnifiedRecord>()
        for (companion in provider.deletionCompanionTypes(type)) {
            val read = readDay(companion, day) ?: return false
            read.filterTo(companions) { it.type in replaced }
        }
        val sent = (records + companions).filter { (it.startMillis() ?: Long.MIN_VALUE) >= rangeStart }
        val ranges = replaced.map { ReplaceRange(it, rangeStart, rangeEnd) }
        val missing = (check as? DayCheck.Missing)?.let { "${it.count} missing" } ?: "missing unknown"
        logger("  $type: resending ${sent.size} samples of day ${DeletionDay.label(day)}, $missing")
        if (!hasTime()) return false
        return upload(UnifiedHealthData(records = sent), ranges)
    }

    // Build

    private suspend fun buildIndex() {
        for (type in types) {
            while (true) {
                if (!hasTime()) return
                val target = targetDay()
                val today = today()
                val state = store.state(type, target)
                if (state.isReady) break
                val endDay = state.frontierDay ?: (today + 2)
                val startDay = max(target, endDay - WINDOW_DAYS)
                val window = readWindow(type, startDay, endDay) ?: return
                if (isCancelled()) return
                store.update(type, target, epoch) { s ->
                    for ((day, ids) in window.idsByDay) s.replaceDay(day, ids, today)
                    s.recordSpans(window.daysById)
                    s.frontierDay = startDay
                }
                report.windowsBuilt++
                report.samplesIndexed += window.samples
            }
        }
    }

    // Overfull days

    /**
     * A day a pending deletion still maps to is left as it is: rebuilt from the provider it would lose that id.
     * Old filters of rebuilt days go once a type has no pending deletion and a change query in this process
     * succeeded: it reported every deletion since their rebuild.
     */
    private suspend fun rebuildOverfullDays() {
        val target = targetDay()
        val pending = store.pendingDeletions()
        val overfull = ArrayList<Pair<String, Int>>()
        for (type in types) {
            var state = store.state(type, target)
            val ids = pending[type].orEmpty()
            if (ids.isEmpty() && state.retired != null && store.querySucceeded(type)) {
                store.update(type, target, epoch) { it.retired = null }
                state = store.state(type, target)
            }
            val owed = ids.flatMapTo(HashSet()) { state.days(containing = it) }
            state.days
                .filter { (day, bloom) -> bloom.isOverfull && day !in owed && state.retired?.get(day) == null }
                .keys.sorted().forEach { overfull.add(type to it) }
        }
        for ((type, day) in overfull) {
            if (!hasTime()) return
            val window = readWindow(type, day, day + 1) ?: return
            if (isCancelled()) return
            val today = today()
            store.update(type, targetDay(), epoch) { state ->
                state.rebuildDay(day, window.idsByDay[day].orEmpty(), today)
                state.recordSpans(window.daysById)
            }
            report.daysRebuilt++
        }
    }

    // Provider reads

    private class Window(val idsByDay: Map<Int, Set<String>>, val daysById: Map<String, Set<Int>>, val samples: Int)

    /**
     * Records with a sample in `[startDay, endDay)`. A record can start the day before or end the day after, so
     * the provider is asked for a day more on each side and the samples are kept by their own time.
     */
    private suspend fun readWindow(type: String, startDay: Int, endDay: Int): Window? {
        val start = DeletionDay.start(startDay)
        val end = DeletionDay.start(endDay)
        val idsByDay = HashMap<Int, MutableSet<String>>()
        val daysById = HashMap<String, MutableSet<Int>>()
        var samples = 0
        val ok = provider.readDeletionWindow(type, start - DeletionDay.MILLIS, end + DeletionDay.MILLIS) { page ->
            val inWindow = HashSet<String>()
            val pageDays = HashMap<String, MutableSet<Int>>()
            for (record in page.records) {
                val time = record.startMillis() ?: continue
                val id = record.providerRecordId
                val day = DeletionDay.number(time)
                pageDays.getOrPut(id) { HashSet() }.add(day)
                if (time < start || time >= end) continue
                inWindow.add(id)
                idsByDay.getOrPut(day) { HashSet() }.add(id)
                samples++
            }
            for (id in inWindow) daysById.getOrPut(id) { HashSet() }.addAll(pageDays.getValue(id))
        }
        if (!ok) {
            logger("$type: deletion index read failed")
            return null
        }
        return Window(idsByDay, daysById, samples)
    }

    private suspend fun readDay(type: String, day: Int): List<UnifiedRecord>? {
        val start = DeletionDay.start(day)
        val end = DeletionDay.start(day + 1)
        val records = ArrayList<UnifiedRecord>()
        val ok = provider.readDeletionWindow(type, start - DeletionDay.MILLIS, end + DeletionDay.MILLIS) { page ->
            for (record in page.records) {
                val time = record.startMillis() ?: continue
                if (time in start until end) records.add(record)
            }
        }
        if (!ok) {
            logger("$type: deletion index read failed")
            return null
        }
        return records
    }

    companion object {
        const val RETENTION_DAYS = 365
        const val WINDOW_DAYS = 7
        /** Above this many pending deletions of a type, days are ordered by a sample of them and all days are checked. */
        const val MATCH_LIMIT = 2000
        const val FOREGROUND_BUDGET_MS = 20_000L
        const val BACKGROUND_BUDGET_MS = 15_000L
    }
}
