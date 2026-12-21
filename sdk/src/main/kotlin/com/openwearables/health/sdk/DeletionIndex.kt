package com.openwearables.health.sdk

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/** Bloom filter over the record ids of one type on one UTC day. */
@Serializable
internal class DayBloom private constructor(
    @Serializable(with = Base64Bytes::class)
    private val bits: ByteArray,
    val hashCount: Int,
    val capacity: Int,
    @SerialName("count")
    private var counted: Int,
    /** `count` is exactly the number of distinct ids in the filter; an id that may already be in it ends that. */
    @SerialName("exact")
    private var exactCount: Boolean = false,
) {
    val count: Int get() = counted
    val exact: Boolean get() = exactCount
    val bitCount: Int get() = bits.size * 8
    val byteCount: Int get() = bits.size
    val isOverfull: Boolean get() = counted > capacity

    /** For an id known not to be in the filter yet. */
    fun insert(id: String) {
        val (h1, h2) = hashes(id)
        val m = bitCount.toULong()
        for (i in 0 until hashCount) {
            val bit = ((h1 + i.toULong() * h2) % m).toInt()
            bits[bit ushr 3] = (bits[bit ushr 3].toInt() or (1 shl (bit and 7))).toByte()
        }
        counted += 1
    }

    /** For an id that may already be in the filter: a record sent again, or read by the build before its sync. */
    fun insertUnchecked(id: String) {
        if (mightContain(id)) exactCount = false
        insert(id)
    }

    fun markInexact() {
        exactCount = false
    }

    fun mightContain(id: String): Boolean = mightContain(hashes(id))

    fun mightContain(hashes: Pair<ULong, ULong>): Boolean {
        val (h1, h2) = hashes
        val m = bitCount.toULong()
        for (i in 0 until hashCount) {
            val bit = ((h1 + i.toULong() * h2) % m).toInt()
            if (bits[bit ushr 3].toInt() and (1 shl (bit and 7)) == 0) return false
        }
        return true
    }

    fun snapshot(): DayBloom = DayBloom(bits.copyOf(), hashCount, capacity, counted, exactCount)

    override fun equals(other: Any?): Boolean =
        other is DayBloom && bits.contentEquals(other.bits) && hashCount == other.hashCount &&
            capacity == other.capacity && counted == other.counted && exactCount == other.exactCount

    override fun hashCode(): Int = bits.contentHashCode() * 31 + counted

    companion object {
        fun withCapacity(capacity: Int, falsePositiveRate: Double = 0.01): DayBloom {
            val n = max(capacity, 1).toDouble()
            val m = max(64, ceil(-n * ln(falsePositiveRate) / (ln(2.0) * ln(2.0))).toInt())
            val hashCount = max(1, (m / n * ln(2.0)).roundToInt())
            return DayBloom(ByteArray((m + 7) / 8), hashCount, max(capacity, 1), 0, true)
        }

        /** FNV-1a over the id, then mixed, so ids that differ in a few characters spread over the whole filter. */
        fun hashes(id: String): Pair<ULong, ULong> {
            var h = 0xcbf29ce484222325UL
            for (c in id) h = (h xor c.code.toULong()) * 0x100000001b3UL
            val h1 = splitMix(h)
            return h1 to (splitMix(h1) or 1UL)
        }

        private fun splitMix(value: ULong): ULong {
            var z = value + 0x9E3779B97F4A7C15UL
            z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9UL
            z = (z xor (z shr 27)) * 0x94D049BB133111EBUL
            return z xor (z shr 31)
        }
    }
}

internal object Base64Bytes : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Base64Bytes", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ByteArray) = encoder.encodeString(Base64.getEncoder().encodeToString(value))
    override fun deserialize(decoder: Decoder): ByteArray = Base64.getDecoder().decode(decoder.decodeString())
}

/**
 * Day filters of one type. Days from [frontierDay] on are covered: the build has read them from the provider and
 * synced records are added to them. The build walks back from today until it reaches [targetDay].
 */
@Serializable
internal data class DeletionIndexState(
    val days: MutableMap<Int, DayBloom> = mutableMapOf(),
    var frontierDay: Int? = null,
    var targetDay: Int,
    /** What rebuilt days held before, until the deletions reported since are resolved. */
    var retired: MutableMap<Int, DayBloom>? = null,
    var progress: DeletionProgress? = null,
    /** Records with samples on more than one day, and those days: a deletion of one is missing from each. */
    val spans: MutableMap<String, Set<Int>> = mutableMapOf(),
) {
    val isReady: Boolean get() = frontierDay?.let { it <= targetDay } ?: false

    fun covers(day: Int): Boolean {
        val frontier = frontierDay ?: return false
        return day >= frontier && day >= targetDay
    }

    fun days(containing: String): List<Int> {
        val found = sortedSetOf<Int>()
        for ((day, bloom) in days) if (bloom.mightContain(containing)) found.add(day)
        retired?.forEach { (day, bloom) -> if (bloom.mightContain(containing)) found.add(day) }
        return found.toList()
    }

    fun insert(id: String, day: Int, today: Int) {
        if (!covers(day)) return
        days.getOrPut(day) { DayBloom.withCapacity(capacity(forSamples = 0, day = day, today = today)) }.insertUnchecked(id)
    }

    fun replaceDay(day: Int, ids: Collection<String>, today: Int) {
        retired?.remove(day)
        if (ids.isEmpty()) {
            days.remove(day)
            return
        }
        val bloom = DayBloom.withCapacity(capacity(forSamples = ids.size, day = day, today = today))
        ids.forEach { bloom.insert(it) }
        days[day] = bloom
    }

    /** A record deleted between the sync's change query and this read is only in the old filter, so it is kept. */
    fun rebuildDay(day: Int, ids: Collection<String>, today: Int) {
        val old = days[day]
        replaceDay(day, ids, today)
        if (old != null) {
            val kept = retired ?: mutableMapOf()
            kept.putIfAbsent(day, old)
            retired = kept
        }
    }

    /**
     * An updated record may have moved: a day that may still count it, other than the days it is on now, can no
     * longer tell a deletion from the move, so its count stops being exact.
     */
    fun markMovedRecords(daysById: Map<String, Set<Int>>) {
        for ((id, recordDays) in daysById) {
            val hashes = DayBloom.hashes(id)
            for ((day, bloom) in days) if (day !in recordDays && bloom.mightContain(hashes)) bloom.markInexact()
            if (spans[id]?.let { it != recordDays } == true) spans.remove(id)
        }
    }

    fun recordSpans(daysById: Map<String, Set<Int>>) {
        for ((id, recordDays) in daysById) if (recordDays.size > 1) spans[id] = recordDays
    }

    /** How many day filters a deletion of [id] is missing from once those days are read again. */
    fun weight(id: String): Int = spans[id]?.count { covers(it) }?.coerceAtLeast(1) ?: 1

    /**
     * Moves the build target. Days older than the target are dropped; a target further back reopens the build.
     * Progress starts over: what the pending deletions are missing from changes with the days.
     */
    fun retarget(day: Int) {
        if (day != targetDay) progress = null
        frontierDay?.let { if (it < day) frontierDay = day }
        targetDay = day
        days.keys.removeAll { it < day }
        retired?.keys?.removeAll { it < day }
        val trimmed = spans.mapValues { (_, recordDays) -> recordDays.filter { it >= day }.toSet() }
        spans.clear()
        trimmed.forEach { (id, recordDays) -> if (recordDays.size > 1) spans[id] = recordDays }
    }

    val byteCount: Int get() = days.values.sumOf { it.byteCount } + (retired?.values?.sumOf { it.byteCount } ?: 0)

    /**
     * Compares a day read from the provider with its filter. [addedSinceSync] comes from a query run after the read,
     * so every record the read saw that the filter can't hold yet is in it.
     */
    fun check(day: Int, present: Set<String>, addedSinceSync: Set<String>?): DayCheck {
        val added = addedSinceSync ?: return DayCheck.Unknown
        if (retired?.get(day) != null) return DayCheck.Unknown
        val bloom = days[day]
        if (bloom != null && !bloom.exact) return DayCheck.Unknown
        // An updated record may already be counted here, whether it is still on the day or moved off it.
        if (bloom != null && added.any { bloom.mightContain(it) }) return DayCheck.Unknown
        val missing = (bloom?.count ?: 0) - present.count { it !in added }
        return when {
            missing < 0 -> DayCheck.Unknown
            missing == 0 -> DayCheck.Clean
            else -> DayCheck.Missing(missing)
        }
    }

    /** Progress kept for [ids]; checked days count only for the deletions they were checked for. */
    fun progress(ids: Set<String>): DeletionProgress {
        val key = DeletionProgress.key(ids)
        val kept = progress
        if (kept == null || kept.accounted > expected(ids)) return DeletionProgress(pendingKey = key)
        return if (kept.pendingKey != key) kept.copy(pendingKey = key, checkedDays = emptySet()) else kept
    }

    /** Day filters the deletions of [ids] are missing from, in total. */
    fun expected(ids: Set<String>): Int = ids.sumOf { weight(it) }

    fun snapshot(): DeletionIndexState = DeletionIndexState(
        days = days.mapValuesTo(mutableMapOf()) { it.value.snapshot() },
        frontierDay = frontierDay,
        targetDay = targetDay,
        retired = retired?.mapValuesTo(mutableMapOf()) { it.value.snapshot() },
        progress = progress,
        spans = spans.toMutableMap(),
    )

    companion object {
        fun capacity(forSamples: Int, day: Int, today: Int): Int =
            if (day >= today - 1) max(forSamples * 2, 512) else max(forSamples + forSamples / 4, 32)
    }
}

internal sealed class DayCheck {
    object Clean : DayCheck()
    data class Missing(val count: Int) : DayCheck()
    object Unknown : DayCheck()
}

/**
 * Resolution of the pending deletions of one type. [accounted] counts records found missing from exact filters;
 * each was reported deleted, so once it equals what the pending deletions are missing from, every one of them
 * had its days resent.
 */
@Serializable
internal data class DeletionProgress(
    val accounted: Int = 0,
    val checkedDays: Set<Int> = emptySet(),
    val pendingKey: Long,
) {
    companion object {
        fun key(ids: Set<String>): Long =
            ids.fold(ids.size.toULong()) { acc, id -> acc xor DayBloom.hashes(id).first }.toLong()
    }
}

internal object DeletionDay {
    const val MILLIS = 86_400_000L

    fun number(epochMs: Long): Int = Math.floorDiv(epochMs, MILLIS).toInt()
    fun start(day: Int): Long = day * MILLIS

    fun label(day: Int): String =
        DateTimeFormatter.ISO_LOCAL_DATE.format(Instant.ofEpochMilli(start(day)).atOffset(ZoneOffset.UTC))
}

/** On-disk day filters and the deletions still waiting for their day, for one user of one provider. */
internal class DeletionIndexStore(val directory: File) {
    private val lock = Any()
    private val states = HashMap<String, DeletionIndexState>()
    private val dirty = HashSet<String>()
    private var pending: MutableMap<String, MutableSet<String>>? = null
    private var pendingUnsaved = false
    private val goodQueries = HashSet<String>()

    private fun stateFile(typeId: String) = File(directory, "$typeId$STATE_SUFFIX")
    private val pendingFile get() = File(directory, PENDING_FILE)

    fun state(typeId: String, targetDay: Int): DeletionIndexState = synchronized(lock) {
        loadedState(typeId, targetDay).snapshot()
    }

    private fun loadedState(typeId: String, targetDay: Int): DeletionIndexState {
        states[typeId]?.let { cached ->
            if (cached.targetDay != targetDay) {
                cached.retarget(targetDay)
                dirty.add(typeId)
            }
            return cached
        }
        val state = try {
            json.decodeFromString<DeletionIndexState>(stateFile(typeId).readText())
        } catch (_: Exception) {
            null
        }?.also {
            if (it.targetDay != targetDay) {
                it.retarget(targetDay)
                dirty.add(typeId)
            }
        } ?: DeletionIndexState(targetDay = targetDay)
        states[typeId] = state
        return state
    }

    private fun isStale(epoch: Int?) = epoch != null && epoch != generation.get()

    /** A write tagged with an [epoch] from before the last [clear] is dropped, so a stale run can't bring files back. */
    fun update(typeId: String, targetDay: Int, epoch: Int? = null, body: (DeletionIndexState) -> Unit) =
        synchronized(lock) {
            if (isStale(epoch)) return@synchronized
            body(loadedState(typeId, targetDay))
            dirty.add(typeId)
        }

    fun flush(epoch: Int? = null) = synchronized(lock) {
        if (isStale(epoch)) return@synchronized
        if (pendingUnsaved) pending?.let { savePending(it) }
        if (dirty.isEmpty()) return@synchronized
        directory.mkdirs()
        for (typeId in dirty.toList()) {
            val state = states[typeId] ?: continue
            if (writeAtomically(stateFile(typeId), json.encodeToString(state))) dirty.remove(typeId)
        }
    }

    /** Size of the saved filter files of all types together. */
    fun filesByteCount(): Long =
        directory.listFiles()?.filter { it.name.endsWith(STATE_SUFFIX) }?.sumOf { it.length() } ?: 0L

    // Pending deletions

    private fun loadedPending(): MutableMap<String, MutableSet<String>> {
        pending?.let { return it }
        val loaded = try {
            json.decodeFromString<Map<String, List<String>>>(pendingFile.readText())
                .mapValuesTo(mutableMapOf()) { it.value.toMutableSet() }
        } catch (_: Exception) {
            mutableMapOf()
        }
        pending = loaded
        return loaded
    }

    private fun savePending(value: MutableMap<String, MutableSet<String>>): Boolean {
        pending = value
        val encoded = value.filterValues { it.isNotEmpty() }.mapValues { it.value.sorted() }
        directory.mkdirs()
        pendingUnsaved = !writeAtomically(pendingFile, json.encodeToString(encoded))
        return !pendingUnsaved
    }

    /** False when the file could not be written; the deletions stay in memory and the next write saves them. */
    fun addPending(typeId: String, ids: Collection<String>, epoch: Int? = null): Boolean {
        if (ids.isEmpty()) return true
        return synchronized(lock) {
            if (isStale(epoch)) return@synchronized true
            val value = loadedPending()
            value.getOrPut(typeId) { mutableSetOf() }.addAll(ids)
            savePending(value)
        }
    }

    fun removePending(typeId: String, ids: Collection<String>, epoch: Int? = null) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            if (isStale(epoch)) return@synchronized
            val value = loadedPending()
            value[typeId]?.removeAll(ids.toSet())
            savePending(value)
        }
    }

    /** Writes deletions held only in memory; false while they still can't be saved. */
    fun savePendingIfUnsaved(): Boolean = synchronized(lock) {
        val value = pending
        if (!pendingUnsaved || value == null) true else savePending(value)
    }

    /** Pending deletions held only in memory, lost if the app is killed before a write succeeds. */
    fun unsavedPendingCount(): Int = synchronized(lock) {
        if (pendingUnsaved) loadedPending().values.sumOf { it.size } else 0
    }

    fun pendingDeletions(): Map<String, Set<String>> = synchronized(lock) {
        loadedPending().filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() }
    }

    /**
     * Types whose last change query in this process succeeded, so every deletion up to it was reported.
     * Held in memory only: after a restart a type counts as unknown until its next good query.
     */
    fun setQuerySucceeded(typeId: String, succeeded: Boolean) = synchronized(lock) {
        if (succeeded) goodQueries.add(typeId) else goodQueries.remove(typeId)
    }

    fun querySucceeded(typeId: String): Boolean = synchronized(lock) { typeId in goodQueries }

    fun clear() = synchronized(lock) {
        generation.incrementAndGet()
        states.clear()
        dirty.clear()
        goodQueries.clear()
        pending = null
        pendingUnsaved = false
        directory.deleteRecursively()
    }

    private fun writeAtomically(file: File, text: String): Boolean = try {
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text)
        temp.renameTo(file) || run { temp.delete(); false }
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val STATE_SUFFIX = ".filters.json"
        private const val PENDING_FILE = "pending.json"
        private val json = Json { ignoreUnknownKeys = true }
        private val shared = HashMap<String, DeletionIndexStore>()
        private val generation = AtomicInteger()

        /** Taken when a run starts; its writes are dropped once a store is cleared. */
        val epoch: Int get() = generation.get()

        /** One store per directory in the process: workers build their own sync manager but share its filters. */
        fun shared(directory: File): DeletionIndexStore = synchronized(shared) {
            shared.getOrPut(directory.path) { DeletionIndexStore(directory) }
        }

        /** Clears the stores of [userKey] under every provider in [root] and forgets them. */
        fun clearAll(root: File, userKey: String) = synchronized(shared) {
            generation.incrementAndGet()
            val directories = root.listFiles().orEmpty().map { File(it, userKey).path } +
                shared.keys.filter { File(it).name == userKey && File(it).parentFile?.parentFile == root }
            for (path in directories.toSet()) {
                shared.remove(path)?.clear()
                File(path).deleteRecursively()
            }
        }
    }
}
