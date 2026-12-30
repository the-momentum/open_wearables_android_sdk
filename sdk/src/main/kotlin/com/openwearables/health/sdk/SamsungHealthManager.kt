package com.openwearables.health.sdk

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.DeviceManager
import com.samsung.android.sdk.health.data.data.ChangeType
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.data.DataSource
import com.samsung.android.sdk.health.data.device.Device
import com.samsung.android.sdk.health.data.device.DeviceGroup
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.InstantTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.Ordering
import com.samsung.android.sdk.health.data.request.AggregateRequest
import com.samsung.android.sdk.health.data.request.ReadDataRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.*

class SamsungHealthManager(
    private val context: Context,
    activity: Activity?,
    private val dispatchers: DispatcherProvider,
    private val logger: (String) -> Unit
) : HealthDataProvider {

    override val providerId = ProviderIds.SAMSUNG
    override val providerName = ProviderDisplayNames.SAMSUNG_HEALTH

    private var healthDataStore: HealthDataStore? = null
    private var deviceManager: DeviceManager? = null
    private var trackedTypeIds: Set<String> = emptySet()
    private var deviceCache: MutableMap<String, CachedSamsungDevice> = mutableMapOf()
    private var activityRef: WeakReference<Activity>? = activity?.let { WeakReference(it) }

    /**
     * Tolerance for future clock skew when validating provider timestamps (see #25).
     * Public var so hosts can tighten/loosen it; applied in [readData] and [readDataDescending].
     */
    var futureSkewToleranceMs: Long = TimestampSanity.DEFAULT_FUTURE_SKEW_MS

    companion object {
        private const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
        private const val MIN_SAMSUNG_HEALTH_VERSION = 6030002
        private const val CHANGE_CURSOR_PREFIX = "sht:"
        private const val CHANGE_PAGE_PREFIX = "shp:"
        private const val CHANGE_PAGE_SIZE = 1000
        private const val DELETION_READ_PAGES = 50

        /** A day check that needs more change pages than this is resent instead. */
        private const val DELETION_CHANGE_PAGES = 20
    }

    // -----------------------------------------------------------------------
    // HealthDataProvider interface
    // -----------------------------------------------------------------------

    override fun setActivity(activity: Activity?) {
        this.activityRef = activity?.let { WeakReference(it) }
    }

    override fun setTrackedTypes(typeIds: List<String>) {
        rememberTrackedTypes(typeIds)
    }

    /**
     * Several requested ids read one Samsung record and emit the same samples
     * (the three blood-pressure ids, the body-composition ids). Keeping all of
     * them re-reads and re-uploads that record on every page.
     */
    private fun rememberTrackedTypes(typeIds: List<String>) {
        val collapsed = collapseSamsungTypeIds(typeIds)
        val readable = typeIds.count { isSupportedType(it) }
        trackedTypeIds = collapsed.toSet()
        logger("Tracking ${trackedTypeIds.size} Samsung Health types: ${trackedTypeIds.joinToString()}")
        val dropped = readable - collapsed.size
        if (dropped > 0) {
            logger("Reading each Samsung Health record once ($dropped alias type(s) share a record with another requested type)")
        }
    }

    /** Keep only types whose Samsung Health read permission is actually granted. */
    private fun retainGrantedTypes(granted: Set<Permission>) {
        val kept = trackedTypeIds.filter { id ->
            val dataType = mapToDataType(id) ?: return@filter false
            Permission.of(dataType, AccessType.READ) in granted
        }.toSet()
        val skipped = trackedTypeIds.size - kept.size
        trackedTypeIds = kept
        if (skipped > 0) {
            logger("Skipping $skipped Samsung Health type(s) the user did not grant")
        }
    }

    private fun collapseSamsungTypeIds(typeIds: List<String>): List<String> {
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        for (id in typeIds) {
            if (!isSupportedType(id)) continue
            val key = (mapToDataType(id) ?: getAggregateConfig(id)?.dataType)?.javaClass?.name ?: continue
            if (seen.add(key)) kept.add(id)
        }
        return kept
    }

    private fun isSupportedType(typeId: String): Boolean =
        mapToDataType(typeId) != null || getAggregateConfig(typeId) != null

    override fun getTrackedTypes(): Set<String> = trackedTypeIds

    override fun isAvailable(): Boolean {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(SAMSUNG_HEALTH_PACKAGE, 0)
            @Suppress("DEPRECATION")
            val versionCode = packageInfo.versionCode
            versionCode >= MIN_SAMSUNG_HEALTH_VERSION
        } catch (e: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            logger("Samsung Health availability check failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * Returns detailed availability info with error reporting via [Outcome].
     */
    fun isAvailableDetailed(): Outcome<Boolean> {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(SAMSUNG_HEALTH_PACKAGE, 0)
            @Suppress("DEPRECATION")
            val versionCode = packageInfo.versionCode
            if (versionCode >= MIN_SAMSUNG_HEALTH_VERSION) {
                Outcome.Success(true)
            } else {
                Outcome.Error(
                    IllegalStateException("Samsung Health version $versionCode < $MIN_SAMSUNG_HEALTH_VERSION"),
                    "Samsung Health version too old"
                )
            }
        } catch (e: PackageManager.NameNotFoundException) {
            Outcome.Success(false)
        } catch (e: Exception) {
            Outcome.Error(e, "Failed to check Samsung Health availability")
        }
    }

    override suspend fun connect(): Boolean = withContext(dispatchers.io) {
        if (!isAvailable()) {
            logger("Samsung Health not available on this device")
            return@withContext false
        }
        try {
            val store = HealthDataService.getStore(context)
            healthDataStore = store
            deviceManager = store.getDeviceManager()
            loadConnectedDevices()
            logger("Connected to Samsung Health")
            true
        } catch (e: Exception) {
            logger("Failed to connect to Samsung Health: ${e.message}")
            false
        }
    }

    override fun disconnect() {
        healthDataStore = null
        deviceManager = null
    }

    override fun supportsChangeTracking(): Boolean = true

    override fun canTrackChanges(typeId: String): Boolean =
        mapToDataType(typeId) is DataType.ChangeReadable<*>

    override suspend fun mintChangeToken(typeId: String): String? {
        if (!canTrackChanges(typeId)) return null
        return "$CHANGE_CURSOR_PREFIX${System.currentTimeMillis()}"
    }

    /**
     * Changes are filtered by when Samsung wrote them, not by the sample's
     * start time, so a backfill with an older date is still returned.
     * The stored cursor is that write-time. A page in progress keeps the
     * Samsung page token inside the same window.
     */
    override suspend fun readChanges(typeId: String, token: String): ChangeReadResult =
        withContext(dispatchers.io) {
            val readable = mapToDataType(typeId) as? DataType.ChangeReadable<*>
                ?: return@withContext ChangeReadResult.unavailable()
            val cursor = parseSamsungChangeCursor(token)
                ?: return@withContext ChangeReadResult.expired()
            if (healthDataStore == null) connect()
            val store = healthDataStore ?: return@withContext ChangeReadResult.unavailable()

            val startMs = cursor.startMs
            val endMs = cursor.endMs ?: System.currentTimeMillis()
            if (cursor.pageToken == null && startMs >= endMs) {
                return@withContext ChangeReadResult(nextToken = "$CHANGE_CURSOR_PREFIX$endMs")
            }

            var pageToken = cursor.pageToken
            val deleted = mutableListOf<String>()
            val points = mutableListOf<HealthDataPoint>()
            var hasMore = false
            try {
                var guard = 0
                while (guard++ < 50) {
                    val builder = readable.changedDataRequestBuilder
                    builder.setChangeTimeFilter(
                        InstantTimeFilter.of(Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs))
                    )
                    builder.setPageSize(CHANGE_PAGE_SIZE)
                    if (pageToken != null) builder.setPageToken(pageToken)
                    val response = store.readChanges(builder.build())
                    for (change in response.dataList) {
                        when (change.changeType) {
                            ChangeType.DELETE -> change.deleteDataUid?.let { deleted.add(it) }
                            ChangeType.UPSERT -> (change.upsertDataPoint as? HealthDataPoint)?.let { points.add(it) }
                        }
                    }
                    val nextPage = response.pageToken
                    if (points.isNotEmpty() || nextPage == null) {
                        hasMore = nextPage != null
                        pageToken = nextPage
                        break
                    }
                    pageToken = nextPage
                }
                if (guard >= 50 && pageToken != null && points.isEmpty()) hasMore = true
            } catch (e: Exception) {
                logger("  $typeId: readChanges failed: ${e.javaClass.simpleName}: ${e.message}")
                return@withContext ChangeReadResult.unavailable()
            }

            val nextToken = if (hasMore && pageToken != null) {
                "$CHANGE_PAGE_PREFIX$startMs:$endMs:$pageToken"
            } else {
                "$CHANGE_CURSOR_PREFIX$endMs"
            }
            if (points.isEmpty()) {
                return@withContext ChangeReadResult(
                    nextToken = nextToken, hasMore = hasMore, deletedCount = deleted.size, deletedIds = deleted,
                )
            }
            val raw = points.mapNotNull { parseDataPoint(typeId, it) }
            val converted = convertToUnified(typeId, filterImplausibleTimestamps(typeId, raw))
            ChangeReadResult(
                data = converted.data,
                nextToken = nextToken,
                hasMore = hasMore,
                upsertCount = points.size,
                deletedCount = deleted.size,
                deletedIds = deleted,
            )
        }

    /** Types with data point uids and a change stream; steps and active calories are hourly aggregates. */
    override fun deletionReplaceTypes(typeId: String): List<String> = when (typeId) {
        "heartRate" -> listOf("HEART_RATE")
        "oxygenSaturation" -> listOf("OXYGEN_SATURATION")
        "bloodGlucose" -> listOf("BLOOD_GLUCOSE")
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" ->
            listOf("BLOOD_PRESSURE_SYSTOLIC", "BLOOD_PRESSURE_DIASTOLIC")
        "bodyTemperature" -> listOf("BODY_TEMPERATURE")
        "flightsClimbed" -> listOf("FLOORS_CLIMBED")
        "bodyMass", "bodyFatPercentage", "leanBodyMass", "height", "bmi" -> listOf(
            "WEIGHT", "HEIGHT", "BODY_FAT", "BODY_FAT_MASS", "LEAN_BODY_MASS", "SKELETAL_MUSCLE_MASS", "BMI",
            "BASAL_METABOLIC_RATE",
        )
        else -> emptyList()
    }

    /** Blood pressure pulse is uploaded as `HEART_RATE`, so a resent heart-rate day carries it too. */
    override fun deletionCompanionTypes(typeId: String): List<String> =
        if (typeId == "heartRate") trackedTypeIds.filter { mapToDataType(it) == DataTypes.BLOOD_PRESSURE } else emptyList()

    override suspend fun readDeletionWindow(
        typeId: String,
        startMs: Long,
        endMs: Long,
        onPage: (UnifiedHealthData) -> Unit,
    ): Boolean = withContext(dispatchers.io) {
        val readable = mapToDataType(typeId) as? DataType.Readable<*, *> ?: return@withContext false
        if (healthDataStore == null) connect()
        val store = healthDataStore ?: return@withContext false
        try {
            var pageToken: String? = null
            var pages = 0
            do {
                @Suppress("UNCHECKED_CAST")
                val builder = readable.readDataRequestBuilder as? ReadDataRequest.DualTimeBuilder<HealthDataPoint>
                    ?: return@withContext false
                builder.setInstantTimeFilter(InstantTimeFilter.of(Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs)))
                builder.setPageSize(CHANGE_PAGE_SIZE)
                pageToken?.let { builder.setPageToken(it) }
                val response = store.readData(builder.build())
                val raw = response.dataList.mapNotNull { parseDataPoint(typeId, it) }
                if (raw.isNotEmpty()) onPage(convertToUnified(typeId, filterImplausibleTimestamps(typeId, raw)).data)
                pageToken = response.pageToken
            } while (pageToken != null && ++pages < DELETION_READ_PAGES)
            pageToken == null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("  $typeId: deletion read failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** Reads `[cursor start, now)`: a superset of what the sync has not seen yet is safe for the day check. */
    override suspend fun changesSince(typeId: String, token: String): DeletionChanges? = withContext(dispatchers.io) {
        val readable = mapToDataType(typeId) as? DataType.ChangeReadable<*> ?: return@withContext null
        val cursor = parseSamsungChangeCursor(token) ?: return@withContext null
        if (healthDataStore == null) connect()
        val store = healthDataStore ?: return@withContext null
        val endMs = System.currentTimeMillis()
        if (cursor.startMs >= endMs) return@withContext DeletionChanges(emptySet(), emptyList())
        try {
            val added = HashSet<String>()
            val deleted = ArrayList<String>()
            var pageToken: String? = null
            var pages = 0
            do {
                if (++pages > DELETION_CHANGE_PAGES) return@withContext null
                val builder = readable.changedDataRequestBuilder
                builder.setChangeTimeFilter(InstantTimeFilter.of(Instant.ofEpochMilli(cursor.startMs), Instant.ofEpochMilli(endMs)))
                builder.setPageSize(CHANGE_PAGE_SIZE)
                pageToken?.let { builder.setPageToken(it) }
                val response = store.readChanges(builder.build())
                for (change in response.dataList) {
                    when (change.changeType) {
                        ChangeType.DELETE -> change.deleteDataUid?.let { deleted.add(it) }
                        ChangeType.UPSERT -> (change.upsertDataPoint as? HealthDataPoint)?.uid?.let { added.add(it) }
                    }
                }
                pageToken = response.pageToken
            } while (pageToken != null)
            DeletionChanges(added, deleted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("  $typeId: changes since sync failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private data class SamsungChangeCursor(val startMs: Long, val endMs: Long?, val pageToken: String?)

    private fun parseSamsungChangeCursor(token: String): SamsungChangeCursor? {
        if (token.startsWith(CHANGE_PAGE_PREFIX)) {
            val parts = token.removePrefix(CHANGE_PAGE_PREFIX).split(":", limit = 3)
            if (parts.size < 3) return null
            val start = parts[0].toLongOrNull() ?: return null
            val end = parts[1].toLongOrNull() ?: return null
            return SamsungChangeCursor(start, end, parts[2])
        }
        if (token.startsWith(CHANGE_CURSOR_PREFIX)) {
            val start = token.removePrefix(CHANGE_CURSOR_PREFIX).toLongOrNull() ?: return null
            return SamsungChangeCursor(start, null, null)
        }
        return null
    }

    override suspend fun requestAuthorization(typeIds: List<String>): Boolean {
        rememberTrackedTypes(typeIds)
        val dataTypes = typeIds.mapNotNull { mapToDataType(it) }.toSet()
        if (dataTypes.isEmpty()) {
            logger("No valid Samsung Health types to authorize")
            return false
        }
        if (healthDataStore == null && !connect()) return false

        val store = healthDataStore ?: return false
        val act = activityRef?.get() ?: run {
            logger("Activity not available for permission request")
            return false
        }

        return withContext(dispatchers.main) {
            try {
                val permissions = dataTypes.map { Permission.of(it, AccessType.READ) }.toSet()
                val alreadyGranted = store.getGrantedPermissions(permissions)
                if (alreadyGranted.containsAll(permissions)) {
                    retainGrantedTypes(alreadyGranted)
                    logger("All Samsung Health permissions already granted — skipping permission dialog")
                    return@withContext trackedTypeIds.isNotEmpty()
                }
                logger("Requesting ${permissions.size} Samsung Health permissions...")
                val granted = alreadyGranted + store.requestPermissions(permissions, act)
                retainGrantedTypes(granted)
                logger("Granted ${trackedTypeIds.size}/${permissions.size} Samsung Health type(s)")
                trackedTypeIds.isNotEmpty()
            } catch (e: Exception) {
                logger("Permission request failed: ${e.message}")
                false
            }
        }
    }

    /**
     * Reads raw Samsung data for [typeId] and converts it to unified format.
     */
    override suspend fun readData(
        typeId: String,
        sinceTimestamp: Long?,
        limit: Int
    ): ProviderReadResult {
        val rawRecords = readRawData(typeId, sinceTimestamp, limit)
        return toProviderResult(typeId, rawRecords)
    }

    override suspend fun readDataDescending(
        typeId: String,
        olderThanTimestamp: Long?,
        limit: Int
    ): ProviderReadResult {
        val rawRecords = readRawDataDescending(typeId, olderThanTimestamp, limit)
        return toProviderResult(typeId, rawRecords)
    }

    /**
     * Aggregate reads already return the whole window (the page limit does not
     * apply). Mark them exhaustive so the sync loop does not ask for another
     * page and re-read the same hours forever.
     */
    private fun toProviderResult(typeId: String, rawRecords: List<HealthDataRecord>): ProviderReadResult {
        val aggregate = getAggregateConfig(typeId) != null
        val records = if (aggregate) dedupeAggregateHours(rawRecords) else rawRecords
        if (records.isEmpty()) {
            return ProviderReadResult(UnifiedHealthData(), null, exhaustive = aggregate)
        }
        val converted = convertToUnified(typeId, filterImplausibleTimestamps(typeId, records))
        return if (aggregate) converted.copy(exhaustive = true) else converted
    }

    private fun dedupeAggregateHours(records: List<HealthDataRecord>): List<HealthDataRecord> {
        if (records.size < 2) return records
        val byHour = LinkedHashMap<Long, HealthDataRecord>()
        for (record in records) {
            val previous = byHour[record.startTime]
            if (previous == null || (record.endTime ?: 0L) >= (previous.endTime ?: 0L)) {
                byHour[record.startTime] = record
            }
        }
        return byHour.values.toList()
    }

    /**
     * Drops records whose start/end timestamps are implausible (negative or beyond the
     * future-skew tolerance) BEFORE they can reach payloads, min/max cursors or sync
     * anchors. Logs a PII-free count so the corruption stays observable. See #25.
     */
    private fun filterImplausibleTimestamps(typeId: String, records: List<HealthDataRecord>): List<HealthDataRecord> {
        val (plausible, rejected) = TimestampSanity.partition(records, futureSkewMs = futureSkewToleranceMs)
        if (rejected.isNotEmpty()) {
            logger("[$typeId] dropped ${rejected.size} record(s) with implausible timestamps (future beyond ${futureSkewToleranceMs}ms tolerance or negative)")
        }
        return plausible
    }

    // -----------------------------------------------------------------------
    // Raw data reading (Samsung SDK)
    // -----------------------------------------------------------------------

    private suspend fun readRawData(
        typeId: String,
        sinceTimestamp: Long?,
        limit: Int
    ): List<HealthDataRecord> = withContext(dispatchers.io) {
        val aggregateConfig = getAggregateConfig(typeId)
        if (aggregateConfig != null) {
            return@withContext readAggregateData(typeId, aggregateConfig, sinceTimestamp, limit)
        }

        val dataType = mapToDataType(typeId)
        if (dataType == null) {
            logger("[$typeId] mapToDataType returned null — unknown type")
            return@withContext emptyList()
        }
        if (healthDataStore == null) withContext(dispatchers.io) { connect() }
        val store = healthDataStore
        if (store == null) {
            logger("[$typeId] healthDataStore is null after connect attempt")
            return@withContext emptyList()
        }

        try {
            val request = buildReadRequest(dataType, sinceTimestamp, limit)
            if (request == null) {
                logger("[$typeId] Failed to build read request")
                return@withContext emptyList()
            }
            val response = store.readData(request)
            val records = response.dataList.mapNotNull { dp ->
                parseDataPoint(typeId, dp as HealthDataPoint)
            }
            records
        } catch (e: Exception) {
            logger("[$typeId] Failed to read: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    private suspend fun readRawDataDescending(
        typeId: String,
        olderThanTimestamp: Long?,
        limit: Int
    ): List<HealthDataRecord> = withContext(dispatchers.io) {
        val aggregateConfig = getAggregateConfig(typeId)
        if (aggregateConfig != null) {
            return@withContext readAggregateDataDescending(typeId, aggregateConfig, olderThanTimestamp, limit)
        }

        val dataType = mapToDataType(typeId)
        if (dataType == null) {
            logger("[$typeId] mapToDataType returned null — unknown type")
            return@withContext emptyList()
        }
        if (healthDataStore == null) withContext(dispatchers.io) { connect() }
        val store = healthDataStore
        if (store == null) {
            logger("[$typeId] healthDataStore is null after connect attempt")
            return@withContext emptyList()
        }

        try {
            val request = buildReadRequestDescending(dataType, olderThanTimestamp, limit)
            if (request == null) {
                logger("[$typeId] Failed to build descending read request")
                return@withContext emptyList()
            }
            val response = store.readData(request)
            val records = response.dataList.mapNotNull { dp ->
                parseDataPoint(typeId, dp as HealthDataPoint)
            }
            records
        } catch (e: Exception) {
            logger("[$typeId] Failed to read (desc): ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    private data class AggregateConfig(
        val dataType: DataType,
        val fieldName: String,
        val aggregateOpName: String
    )

    private fun getAggregateConfig(typeId: String): AggregateConfig? = when (typeId) {
        "steps" -> AggregateConfig(DataTypes.STEPS, "TOTAL", "TOTAL")
        // fieldName is the local map key convertRecords reads. The Samsung
        // operation is active calories. TOTAL_CALORIES is not an ActivitySummary
        // operation, so the old lookup missed and a fallback uploaded distance as kcal.
        "activeEnergy" -> AggregateConfig(DataTypes.ACTIVITY_SUMMARY, "TOTAL_CALORIES", "TOTAL_ACTIVE_CALORIES_BURNED")
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun readAggregateData(
        typeId: String,
        config: AggregateConfig,
        sinceTimestamp: Long?,
        limit: Int
    ): List<HealthDataRecord> {
        if (healthDataStore == null) withContext(dispatchers.io) { connect() }
        val store = healthDataStore
        if (store == null) {
            logger("[$typeId] healthDataStore is null")
            return emptyList()
        }

        try {
            val aggregateOp = findAggregateOp(typeId, config.dataType, config.aggregateOpName)
            if (aggregateOp == null) {
                logger("[$typeId] Could not find aggregate operation '${config.aggregateOpName}'")
                return emptyList()
            }

            val builderGetter = aggregateOp.javaClass.methods.find {
                it.name == "getRequestBuilder" || it.name == "requestBuilder"
            } ?: return emptyList()
            val builder = builderGetter.invoke(aggregateOp) ?: return emptyList()
            val builderClass = builder.javaClass

            val zone = ZoneId.systemDefault()
            val startTime = SamsungAggregateWindow.windowStart(sinceTimestamp, LocalDateTime.now(), zone)
            val endTime = LocalDateTime.now()
            if (sinceTimestamp != null) {
                logger("[$typeId] re-reading aggregate hours from $startTime (48h lookback, hour aligned)")
            }
            val timeFilter = LocalTimeFilter.of(startTime, endTime)

            var hasGrouping = false
            try {
                val groupClass = Class.forName("com.samsung.android.sdk.health.data.request.LocalTimeGroup")
                val groupUnitClass = Class.forName("com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit")
                val hourlyUnit = groupUnitClass.enumConstants?.find { (it as Enum<*>).name == "HOURLY" }
                if (hourlyUnit != null) {
                    val groupOfMethod = groupClass.getMethod("of", groupUnitClass, Int::class.java)
                    val timeGroup = groupOfMethod.invoke(null, hourlyUnit, 1)
                    builderClass.getMethod("setLocalTimeFilterWithGroup", LocalTimeFilter::class.java, groupClass)
                        .invoke(builder, timeFilter, timeGroup)
                    hasGrouping = true
                }
            } catch (_: Exception) {}

            if (!hasGrouping) {
                try {
                    builderClass.getMethod("setLocalTimeFilter", LocalTimeFilter::class.java)
                        .invoke(builder, timeFilter)
                } catch (_: Exception) {}
            }

            try {
                builderClass.getMethod("setOrdering", Ordering::class.java).invoke(builder, Ordering.ASC)
            } catch (_: Exception) {}

            val request = builderClass.getMethod("build").invoke(builder) as AggregateRequest<Any>
            val response = store.aggregateData(request)
            val dataList = response.dataList

            return dataList.mapNotNull { item -> parseAggregateItem(typeId, config.fieldName, item as Any) }
        } catch (e: Exception) {
            logger("[$typeId] Aggregate read failed: ${e.javaClass.simpleName}: ${e.message}")
            return emptyList()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun readAggregateDataDescending(
        typeId: String,
        config: AggregateConfig,
        olderThanTimestamp: Long?,
        limit: Int
    ): List<HealthDataRecord> {
        if (healthDataStore == null) withContext(dispatchers.io) { connect() }
        val store = healthDataStore
        if (store == null) {
            logger("[$typeId] healthDataStore is null")
            return emptyList()
        }

        try {
            val aggregateOp = findAggregateOp(typeId, config.dataType, config.aggregateOpName) ?: return emptyList()

            val builderGetter = aggregateOp.javaClass.methods.find {
                it.name == "getRequestBuilder" || it.name == "requestBuilder"
            } ?: return emptyList()
            val builder = builderGetter.invoke(aggregateOp) ?: return emptyList()
            val builderClass = builder.javaClass

            val zone = ZoneId.systemDefault()
            val endTime = if (olderThanTimestamp != null) {
                LocalDateTime.ofInstant(Instant.ofEpochMilli(olderThanTimestamp), zone)
            } else {
                LocalDateTime.now()
            }
            val startTime = SamsungAggregateWindow.windowStart(null, LocalDateTime.now(), zone)
            val timeFilter = LocalTimeFilter.of(startTime, endTime)

            var hasGrouping = false
            try {
                val groupClass = Class.forName("com.samsung.android.sdk.health.data.request.LocalTimeGroup")
                val groupUnitClass = Class.forName("com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit")
                val hourlyUnit = groupUnitClass.enumConstants?.find { (it as Enum<*>).name == "HOURLY" }
                if (hourlyUnit != null) {
                    val groupOfMethod = groupClass.getMethod("of", groupUnitClass, Int::class.java)
                    val timeGroup = groupOfMethod.invoke(null, hourlyUnit, 1)
                    builderClass.getMethod("setLocalTimeFilterWithGroup", LocalTimeFilter::class.java, groupClass)
                        .invoke(builder, timeFilter, timeGroup)
                    hasGrouping = true
                }
            } catch (_: Exception) {}

            if (!hasGrouping) {
                try {
                    builderClass.getMethod("setLocalTimeFilter", LocalTimeFilter::class.java)
                        .invoke(builder, timeFilter)
                } catch (_: Exception) {}
            }

            try {
                builderClass.getMethod("setOrdering", Ordering::class.java).invoke(builder, Ordering.DESC)
            } catch (_: Exception) {}

            val request = builderClass.getMethod("build").invoke(builder) as AggregateRequest<Any>
            val response = store.aggregateData(request)
            val dataList = response.dataList

            return dataList.mapNotNull { item -> parseAggregateItem(typeId, config.fieldName, item as Any) }
        } catch (e: Exception) {
            logger("[$typeId] Aggregate read (desc) failed: ${e.javaClass.simpleName}: ${e.message}")
            return emptyList()
        }
    }

    private fun findAggregateOp(typeId: String, dataType: DataType, opName: String): Any? {
        try {
            val companionField = dataType.javaClass.getField("Companion")
            val companion = companionField.get(dataType)
            val getter = companion.javaClass.methods.find { it.name == "get$opName" }
            if (getter != null) {
                val op = getter.invoke(companion)
                if (op != null) return op
            }
        } catch (_: Exception) {}

        try {
            val field = dataType.javaClass.getField(opName)
            val op = field.get(dataType)
            if (op != null) return op
        } catch (_: Exception) {}

        try {
            val allOps = dataType.javaClass.getMethod("getAllAggregateOperations").invoke(dataType)
            if (allOps is Collection<*> && allOps.isNotEmpty()) {
                val names = ArrayList<String>()
                for (op in allOps) {
                    val name = aggregateOperationName(op)
                    if (name != null) names.add(name)
                    if (name != null && name.equals(opName, ignoreCase = true)) return op
                }
                logger("[$typeId] Aggregate operation '$opName' not found. Available: ${names.joinToString()}")
                return null
            }
        } catch (_: Exception) {}

        logger("[$typeId] Aggregate operation '$opName' not found")
        return null
    }

    /** Samsung exposes the operation id as `getOperationName()`, not `getName()`. */
    private fun aggregateOperationName(op: Any?): String? {
        if (op == null) return null
        for (method in listOf("getOperationName", "getName")) {
            try {
                val value = op.javaClass.getMethod(method).invoke(op)?.toString()
                if (!value.isNullOrBlank()) return value
            } catch (_: Exception) {}
        }
        return null
    }

    private fun parseAggregateItem(typeId: String, fieldName: String, item: Any?): HealthDataRecord? {
        if (item == null) return null
        try {
            val methods = item.javaClass.methods.associate { it.name to it }

            val startTime = (methods["getStartTime"] ?: methods["getStartLocalDateTime"])?.invoke(item)
            val endTime = (methods["getEndTime"] ?: methods["getEndLocalDateTime"])?.invoke(item)

            val startMs = when (startTime) {
                is java.time.Instant -> startTime.toEpochMilli()
                is LocalDateTime -> startTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                is Number -> startTime.toLong()
                else -> null
            }
            val endMs = when (endTime) {
                is java.time.Instant -> endTime.toEpochMilli()
                is LocalDateTime -> endTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                is Number -> endTime.toLong()
                else -> null
            }

            val value = methods["getValue"]?.invoke(item)
            val numericValue = when (value) {
                is Number -> value.toDouble()
                else -> null
            }

            if (startMs == null || numericValue == null || numericValue == 0.0) return null

            val zone = ZoneId.systemDefault()
            val hourStart = SamsungAggregateWindow.floorToHour(startMs, zone)
            val now = System.currentTimeMillis()
            // The open hour can end on the next clock hour, which is still in
            // the future. Clamping keeps that bucket instead of dropping it.
            var end = endMs ?: hourStart
            if (end > now) end = now
            if (end < hourStart) end = hourStart

            return HealthDataRecord(
                uid = "$typeId-$hourStart",
                dataType = typeId.uppercase(),
                startTime = hourStart,
                endTime = end,
                zoneOffset = null,
                dataSource = RawDataSource(null, null),
                device = DeviceInfo(
                    deviceId = null, manufacturer = Build.MANUFACTURER, model = Build.MODEL,
                    name = Build.DEVICE, brand = Build.BRAND, product = Build.PRODUCT,
                    osType = "Android", osVersion = Build.VERSION.RELEASE,
                    sdkVersion = Build.VERSION.SDK_INT, deviceType = "MOBILE", isSourceDevice = false
                ),
                fields = mapOf(fieldName to numericValue)
            )
        } catch (e: Exception) {
            logger("[$typeId] Failed to parse aggregate item: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
    }

    // -----------------------------------------------------------------------
    // Samsung → Unified conversion
    // -----------------------------------------------------------------------

    private fun convertToUnified(typeId: String, rawRecords: List<HealthDataRecord>): ProviderReadResult {
        val records = mutableListOf<UnifiedRecord>()
        val workouts = mutableListOf<UnifiedWorkout>()
        val sleepEntries = mutableListOf<UnifiedSleep>()
        var maxTimestamp: Long? = null
        var minTimestamp: Long? = null

        for (raw in rawRecords) {
            val ts = raw.endTime ?: raw.startTime
            if (maxTimestamp == null || ts > maxTimestamp) maxTimestamp = ts
            if (minTimestamp == null || ts < minTimestamp) minTimestamp = ts

            when (typeId) {
                "workout" -> convertWorkout(raw)?.let { workouts.addAll(it) }
                "sleep" -> convertSleep(raw)?.let { sleepEntries.addAll(it) }
                else -> convertRecords(typeId, raw)?.let { records.addAll(it) }
            }
        }

        return ProviderReadResult(
            data = UnifiedHealthData(records, workouts, sleepEntries),
            maxTimestamp = maxTimestamp,
            minTimestamp = minTimestamp
        )
    }

    // ---- records ----

    private fun convertRecords(typeId: String, raw: HealthDataRecord): List<UnifiedRecord>? {
        val source = buildUnifiedSource(raw)
        val zoneOffset = raw.zoneOffset
        val startDate = UnifiedTimestamp.fromEpochMs(raw.startTime)
        val endDate = UnifiedTimestamp.fromEpochMs(raw.endTime ?: raw.startTime)

        return when (typeId) {
            "heartRate" -> {
                val hr = (raw.fields["HEART_RATE"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "HEART_RATE", startDate, endDate, zoneOffset, source, hr, "bpm", null, null))
            }
            "steps" -> {
                val total = (raw.fields["TOTAL"] as? Number)?.toDouble()
                if (total == null) return null
                listOf(UnifiedRecord(raw.uid, "STEP_COUNT", startDate, endDate, zoneOffset, source, total, "count", null, null))
            }
            "oxygenSaturation" -> {
                val spo2 = (raw.fields["OXYGEN_SATURATION"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "OXYGEN_SATURATION", startDate, endDate, zoneOffset, source, spo2, "%", null, null))
            }
            "bloodGlucose" -> convertSamsungBloodGlucose(raw, startDate, endDate, zoneOffset, source)
            "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> {
                val results = mutableListOf<UnifiedRecord>()
                (raw.fields["SYSTOLIC"] as? Number)?.let {
                    results.add(UnifiedRecord("${raw.uid}-sys", "BLOOD_PRESSURE_SYSTOLIC", startDate, endDate, zoneOffset, source, it.toDouble(), "mmHg", raw.uid, null))
                }
                (raw.fields["DIASTOLIC"] as? Number)?.let {
                    results.add(UnifiedRecord("${raw.uid}-dia", "BLOOD_PRESSURE_DIASTOLIC", startDate, endDate, zoneOffset, source, it.toDouble(), "mmHg", raw.uid, null))
                }
                (raw.fields["PULSE"] as? Number)?.let {
                    results.add(UnifiedRecord("${raw.uid}-pulse", "HEART_RATE", startDate, endDate, zoneOffset, source, it.toDouble(), "bpm", raw.uid, null))
                }
                results.ifEmpty { null }
            }
            "bodyTemperature" -> {
                val temp = (raw.fields["TEMPERATURE"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "BODY_TEMPERATURE", startDate, endDate, zoneOffset, source, temp, "°C", null, null))
            }
            "flightsClimbed" -> {
                val floors = (raw.fields["FLOORS"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "FLOORS_CLIMBED", startDate, endDate, zoneOffset, source, floors, "count", null, null))
            }
            "bodyMass", "bodyFatPercentage", "leanBodyMass", "height", "bmi" -> convertBodyComposition(raw, source, startDate, endDate, zoneOffset)
            "water" -> {
                val vol = (raw.fields["VOLUME"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "HYDRATION", startDate, endDate, zoneOffset, source, vol, "mL", null, null))
            }
            in NutritionPayload.trackedTypeIds -> NutritionPayload.fromSamsungFields(
                raw.uid, startDate, endDate, zoneOffset, source, raw.fields,
            ).ifEmpty { null }
            "activeEnergy" -> {
                val cal = (raw.fields["TOTAL_CALORIES"] as? Number)?.toDouble() ?: return null
                listOf(UnifiedRecord(raw.uid, "ACTIVE_CALORIES_BURNED", startDate, endDate, zoneOffset, source, cal, "kcal", null, null))
            }
            else -> null
        }
    }

    private fun convertBodyComposition(
        raw: HealthDataRecord,
        source: UnifiedSource,
        startDate: String,
        endDate: String,
        zoneOffset: String?
    ): List<UnifiedRecord> {
        val results = mutableListOf<UnifiedRecord>()
        val parentId = raw.uid

        (raw.fields["WEIGHT"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-weight", "WEIGHT", startDate, endDate, zoneOffset, source, it.toDouble(), "kg", parentId, null))
        }
        (raw.fields["HEIGHT"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-height", "HEIGHT", startDate, endDate, zoneOffset, source, it.toDouble() / 100.0, "m", parentId, null))
        }
        (raw.fields["BODY_FAT"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-bf", "BODY_FAT", startDate, endDate, zoneOffset, source, it.toDouble(), "%", parentId, null))
        }
        (raw.fields["BODY_FAT_MASS"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-bfm", "BODY_FAT_MASS", startDate, endDate, zoneOffset, source, it.toDouble(), "kg", parentId, null))
        }
        (raw.fields["FAT_FREE_MASS"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-ffm", "LEAN_BODY_MASS", startDate, endDate, zoneOffset, source, it.toDouble(), "kg", parentId, null))
        }
        (raw.fields["SKELETAL_MUSCLE_MASS"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-smm", "SKELETAL_MUSCLE_MASS", startDate, endDate, zoneOffset, source, it.toDouble(), "kg", parentId, null))
        }
        (raw.fields["BMI"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-bmi", "BMI", startDate, endDate, zoneOffset, source, it.toDouble(), "kg/m²", parentId, null))
        }
        (raw.fields["BASAL_METABOLIC_RATE"] as? Number)?.let {
            results.add(UnifiedRecord("$parentId-bmr", "BASAL_METABOLIC_RATE", startDate, endDate, zoneOffset, source, it.toDouble(), "kcal/day", parentId, null))
        }
        return results
    }

    // ---- workouts ----

    @Suppress("UNCHECKED_CAST")
    private fun convertWorkout(raw: HealthDataRecord): List<UnifiedWorkout>? {
        val source = buildUnifiedSource(raw)
        val zoneOffset = raw.zoneOffset
        val exerciseType = SamsungExerciseType.toPayloadType(raw.fields["EXERCISE_TYPE"])

        val sessions = raw.fields["SESSIONS"] as? List<Map<String, Any?>> ?: emptyList()
        if (sessions.isEmpty()) {
            return listOf(buildWorkoutFromRaw(raw.uid, null, raw, source, zoneOffset, exerciseType, raw.fields))
        }

        return sessions.mapIndexed { idx, session ->
            val sessionStart = (session["startTime"] as? Number)?.toLong() ?: raw.startTime
            val sessionEnd = (session["endTime"] as? Number)?.toLong() ?: raw.endTime ?: raw.startTime
            val comment = session["comment"] as? String

            val workoutValues = mutableListOf<Map<String, Any>>()
            val samplesList = mutableListOf<Map<String, Any?>>()
            val routeList = mutableListOf<Map<String, Any?>>()

            for ((key, value) in session) {
                when (key) {
                    "startTime", "endTime", "comment", "swimmingLog" -> {}
                    "route" -> {
                        (value as? List<Map<String, Any?>>)?.forEach { pt ->
                            routeList.add(mapOf(
                                "timestamp" to (pt["timestamp"] as? Number)?.let { UnifiedTimestamp.fromEpochMs(it.toLong()) },
                                "latitude" to pt["latitude"],
                                "longitude" to pt["longitude"],
                                "altitudeM" to pt["altitude"],
                                "horizontalAccuracyM" to pt["accuracy"],
                                "verticalAccuracyM" to null
                            ))
                        }
                    }
                    "log" -> {
                        (value as? List<Map<String, Any?>>)?.forEach { entry ->
                            val ts = (entry["timestamp"] as? Number)?.let { UnifiedTimestamp.fromEpochMs(it.toLong()) }
                            entry["heartRate"]?.let { samplesList.add(mapOf("timestamp" to ts, "type" to "heartRate", "value" to it, "unit" to "bpm")) }
                            entry["cadence"]?.let { samplesList.add(mapOf("timestamp" to ts, "type" to "cadence", "value" to it, "unit" to "spm")) }
                            entry["speed"]?.let { samplesList.add(mapOf("timestamp" to ts, "type" to "speed", "value" to it, "unit" to "m/s")) }
                            entry["power"]?.let { samplesList.add(mapOf("timestamp" to ts, "type" to "power", "value" to it, "unit" to "W")) }
                        }
                    }
                    else -> {
                        if (value is Number) {
                            workoutValues.add(mapOf("type" to key, "value" to value, "unit" to inferWorkoutValueUnit(key)))
                        }
                    }
                }
            }

            UnifiedWorkout(
                id = "${raw.uid}-s$idx",
                parentId = raw.uid,
                type = exerciseType,
                startDate = UnifiedTimestamp.fromEpochMs(sessionStart),
                endDate = UnifiedTimestamp.fromEpochMs(sessionEnd),
                zoneOffset = zoneOffset,
                source = source,
                title = raw.fields["CUSTOM_TITLE"] as? String,
                notes = comment,
                values = workoutValues.ifEmpty { null },
                segments = null,
                laps = null,
                route = routeList.ifEmpty { null },
                samples = samplesList.ifEmpty { null },
                metadata = null
            )
        }
    }

    private fun buildWorkoutFromRaw(
        id: String,
        parentId: String?,
        raw: HealthDataRecord,
        source: UnifiedSource,
        zoneOffset: String?,
        exerciseType: String,
        fields: Map<String, Any?>
    ): UnifiedWorkout {
        val values = fields
            .filter { it.key != "SESSIONS" && it.key != "EXERCISE_TYPE" && it.key != "CUSTOM_TITLE" && it.value is Number }
            .map { (k, v) -> mapOf("type" to k, "value" to v as Any, "unit" to inferWorkoutValueUnit(k)) }

        return UnifiedWorkout(
            id = id,
            parentId = parentId,
            type = exerciseType,
            startDate = UnifiedTimestamp.fromEpochMs(raw.startTime),
            endDate = UnifiedTimestamp.fromEpochMs(raw.endTime ?: raw.startTime),
            zoneOffset = zoneOffset,
            source = source,
            title = fields["CUSTOM_TITLE"] as? String,
            notes = null,
            values = values.ifEmpty { null },
            segments = null,
            laps = null,
            route = null,
            samples = null,
            metadata = null
        )
    }

    private fun inferWorkoutValueUnit(key: String): String = when (key.lowercase()) {
        "calories", "totalcalories" -> "kcal"
        "distance" -> "m"
        "duration", "totalduration" -> "ms"
        "meanheartrate", "maxheartrate", "minheartrate" -> "bpm"
        "meanspeed", "maxspeed" -> "m/s"
        "meancadence", "maxcadence" -> "spm"
        "altitudegain", "altitudeloss", "maxaltitude", "minaltitude" -> "m"
        "vo2max" -> "mL/kg/min"
        else -> ""
    }

    // ---- sleep ----

    @Suppress("UNCHECKED_CAST")
    private fun convertSleep(raw: HealthDataRecord): List<UnifiedSleep>? {
        val source = buildUnifiedSource(raw)
        val zoneOffset = raw.zoneOffset
        val sleepScore = raw.fields["SLEEP_SCORE"] as? Number
        val scoreValues = sleepScore?.let { listOf(mapOf("type" to "sleepScore", "value" to it, "unit" to "score")) }

        val sessions = raw.fields["SESSIONS"] as? List<Map<String, Any?>> ?: emptyList()
        if (sessions.isEmpty()) {
            val stage = (raw.fields["STAGE"]?.toString() ?: "UNKNOWN").let { mapSamsungSleepStage(it) }
            return listOf(UnifiedSleep(
                id = raw.uid,
                parentId = null,
                stage = stage,
                startDate = UnifiedTimestamp.fromEpochMs(raw.startTime),
                endDate = UnifiedTimestamp.fromEpochMs(raw.endTime ?: raw.startTime),
                zoneOffset = zoneOffset,
                source = source,
                values = scoreValues,
                metadata = null
            ))
        }

        val results = mutableListOf<UnifiedSleep>()
        for ((sIdx, session) in sessions.withIndex()) {
            val stages = (session["sleepStages"] ?: session["stages"]) as? List<Map<String, Any?>>
            if (stages == null) {
                val sessStart = (session["startTime"] as? Number)?.toLong() ?: raw.startTime
                val sessEnd = (session["endTime"] as? Number)?.toLong() ?: raw.endTime ?: raw.startTime
                results.add(UnifiedSleep(
                    id = "${raw.uid}-s$sIdx",
                    parentId = raw.uid,
                    stage = "sleeping",
                    startDate = UnifiedTimestamp.fromEpochMs(sessStart),
                    endDate = UnifiedTimestamp.fromEpochMs(sessEnd),
                    zoneOffset = zoneOffset,
                    source = source,
                    values = scoreValues,
                    metadata = null
                ))
                continue
            }
            for ((stIdx, stageMap) in stages.withIndex()) {
                val stageName = mapSamsungSleepStage(stageMap["stage"]?.toString() ?: "UNKNOWN")
                val stStart = (stageMap["startTime"] as? Number)?.toLong()
                val stEnd = (stageMap["endTime"] as? Number)?.toLong()
                if (stStart == null || stEnd == null) continue

                results.add(UnifiedSleep(
                    id = "${raw.uid}-s$sIdx-$stIdx",
                    parentId = raw.uid,
                    stage = stageName,
                    startDate = UnifiedTimestamp.fromEpochMs(stStart),
                    endDate = UnifiedTimestamp.fromEpochMs(stEnd),
                    zoneOffset = zoneOffset,
                    source = source,
                    values = scoreValues,
                    metadata = null
                ))
            }
        }
        return results.ifEmpty { null }
    }

    private fun mapSamsungSleepStage(stage: String): String = when (stage.uppercase()) {
        "AWAKE" -> "awake"
        "LIGHT" -> "light"
        "DEEP" -> "deep"
        "REM" -> "rem"
        else -> "unknown"
    }

    // ---- source helper ----

    private fun buildUnifiedSource(raw: HealthDataRecord): UnifiedSource = UnifiedSource(
        appId = raw.dataSource.appId,
        deviceId = raw.dataSource.deviceId,
        deviceName = raw.device.name,
        deviceManufacturer = raw.device.manufacturer,
        deviceModel = raw.device.model,
        deviceType = DeviceTypeMapper.fromSamsungDeviceType(
            raw.device.deviceType,
            raw.device.name,
            raw.device.model,
        ),
        recordingMethod = null
    )

    // -----------------------------------------------------------------------
    // Samsung SDK internals
    // -----------------------------------------------------------------------

    private fun mapToDataType(typeId: String): DataType? {
        if (NutritionPayload.isTrackedType(typeId)) return DataTypes.NUTRITION
        return try {
            when (typeId) {
                "steps" -> DataTypes.STEPS
                "heartRate" -> DataTypes.HEART_RATE
                "sleep" -> DataTypes.SLEEP
                "workout" -> DataTypes.EXERCISE
                "oxygenSaturation" -> DataTypes.BLOOD_OXYGEN
                "bloodGlucose" -> DataTypes.BLOOD_GLUCOSE
                "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> DataTypes.BLOOD_PRESSURE
                "flightsClimbed" -> DataTypes.FLOORS_CLIMBED
                "bodyTemperature" -> DataTypes.BODY_TEMPERATURE
                "bodyMass", "bodyFatPercentage", "leanBodyMass", "height", "bmi" -> DataTypes.BODY_COMPOSITION
                "activeEnergy" -> DataTypes.ACTIVITY_SUMMARY
                "water" -> DataTypes.WATER_INTAKE
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun loadConnectedDevices() {
        val dm = deviceManager ?: return
        try {
            for (group in listOf(DeviceGroup.MOBILE, DeviceGroup.WATCH, DeviceGroup.RING, DeviceGroup.BAND, DeviceGroup.ACCESSORY)) {
                try {
                    dm.getDevices(group).forEach { device ->
                        val id = device.id ?: return@forEach
                        val existing = deviceCache[id]
                        if (existing == null || samsungGroupRank(group) >= samsungGroupRank(existing.group)) {
                            deviceCache[id] = CachedSamsungDevice(device, group)
                        }
                    }
                } catch (_: Exception) {}
            }
            logger("Loaded ${deviceCache.size} devices from Samsung Health")
        } catch (e: Exception) {
            logger("Error loading devices: ${e.message}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildReadRequest(dataType: DataType, sinceTimestamp: Long?, limit: Int): ReadDataRequest<HealthDataPoint>? {
        val builder = getRequestBuilder(dataType, limit) ?: return null
        val builderClass = builder.javaClass

        try { builderClass.getMethod("setLimit", Int::class.java).invoke(builder, limit) } catch (_: Exception) {}
        try { builderClass.getMethod("setOrdering", Ordering::class.java).invoke(builder, Ordering.ASC) } catch (_: Exception) {}

        if (sinceTimestamp != null) {
            try {
                val startTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(sinceTimestamp + 1), ZoneId.systemDefault())
                val filter = LocalTimeFilter.since(startTime)
                builderClass.getMethod("setLocalTimeFilter", LocalTimeFilter::class.java).invoke(builder, filter)
            } catch (_: Exception) {}
        }

        return try {
            builderClass.getMethod("build").invoke(builder) as? ReadDataRequest<HealthDataPoint>
        } catch (e: Exception) {
            logger("Failed to build read request for ${dataType.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildReadRequestDescending(dataType: DataType, olderThanTimestamp: Long?, limit: Int): ReadDataRequest<HealthDataPoint>? {
        val builder = getRequestBuilder(dataType, limit) ?: return null
        val builderClass = builder.javaClass

        try { builderClass.getMethod("setLimit", Int::class.java).invoke(builder, limit) } catch (_: Exception) {}
        try { builderClass.getMethod("setOrdering", Ordering::class.java).invoke(builder, Ordering.DESC) } catch (_: Exception) {}

        if (olderThanTimestamp != null) {
            try {
                val endTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(olderThanTimestamp), ZoneId.systemDefault())
                val farPast = LocalDateTime.of(2000, 1, 1, 0, 0)
                val filter = LocalTimeFilter.of(farPast, endTime)
                builderClass.getMethod("setLocalTimeFilter", LocalTimeFilter::class.java).invoke(builder, filter)
            } catch (_: Exception) {}
        }

        return try {
            builderClass.getMethod("build").invoke(builder) as? ReadDataRequest<HealthDataPoint>
        } catch (e: Exception) {
            logger("Failed to build descending read request: ${e.message}")
            null
        }
    }

    private fun getRequestBuilder(dataType: DataType, limit: Int): Any? {
        try {
            val builderMethod = dataType.javaClass.getMethod("getReadDataRequestBuilder")
            val builder = builderMethod.invoke(dataType)
            if (builder != null) return builder
        } catch (_: NoSuchMethodException) {
        } catch (_: Exception) {}

        return try {
            val rdClass = ReadDataRequest::class.java
            val builderClasses = (rdClass.declaredClasses + rdClass.classes)
                .filter { !it.isInterface && it.simpleName != "Companion" }
                .distinctBy { it.simpleName }

            val localDateBuilder = builderClasses.find { it.simpleName == "LocalDateBuilder" }
            if (localDateBuilder != null) {
                val constructor = localDateBuilder.constructors.firstOrNull()
                if (constructor != null) {
                    constructor.isAccessible = true
                    val paramTypes = constructor.parameterTypes
                    val args = paramTypes.map { pType ->
                        when {
                            DataType::class.java.isAssignableFrom(pType) -> dataType
                            pType == Int::class.java || pType == Integer::class.java -> limit
                            pType == Ordering::class.java -> Ordering.ASC
                            else -> null
                        }
                    }.toTypedArray()
                    return constructor.newInstance(*args)
                }
            }

            logger("Could not create request builder for ${dataType.javaClass.simpleName}")
            null
        } catch (e: Exception) {
            logger("Failed to create request builder: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun parseDataPoint(typeId: String, dataPoint: HealthDataPoint): HealthDataRecord? {
        return try {
            val uid = dataPoint.uid ?: UUID.randomUUID().toString()
            val source = dataPoint.dataSource
            HealthDataRecord(
                uid = uid,
                dataType = getDataTypeName(typeId),
                startTime = dataPoint.startTime.toEpochMilli(),
                endTime = dataPoint.endTime?.toEpochMilli(),
                zoneOffset = dataPoint.zoneOffset?.toString(),
                dataSource = RawDataSource(source?.appId, source?.deviceId),
                device = getDeviceInfo(source),
                fields = extractFieldsForType(typeId, dataPoint)
            )
        } catch (e: Exception) {
            logger("Failed to parse $typeId record: ${e.message}")
            null
        }
    }

    private fun getDeviceInfo(source: DataSource?): DeviceInfo {
        val deviceId = source?.deviceId
        val cached = deviceId?.let { deviceCache[it] }

        if (cached != null) {
            val cachedDevice = cached.device
            return DeviceInfo(
                deviceId = deviceId,
                manufacturer = cachedDevice.manufacturer ?: "Unknown",
                model = cachedDevice.model ?: "Unknown",
                name = cachedDevice.name ?: cachedDevice.model ?: "Unknown",
                brand = cachedDevice.manufacturer ?: "Unknown",
                product = cachedDevice.model ?: "Unknown",
                osType = "Android",
                osVersion = "",
                sdkVersion = 0,
                deviceType = cached.group.name,
                isSourceDevice = true
            )
        }

        return DeviceInfo(
            deviceId = deviceId,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            name = Build.DEVICE,
            brand = Build.BRAND,
            product = Build.PRODUCT,
            osType = "Android",
            osVersion = Build.VERSION.RELEASE,
            sdkVersion = Build.VERSION.SDK_INT,
            deviceType = "MOBILE",
            isSourceDevice = false
        )
    }

    /** Prefer a wearable query group over MOBILE when the same id appears in both. */
    private fun samsungGroupRank(group: DeviceGroup): Int = when (group) {
        DeviceGroup.WATCH, DeviceGroup.RING, DeviceGroup.BAND -> 3
        DeviceGroup.ACCESSORY -> 2
        DeviceGroup.MOBILE -> 1
        else -> 0
    }

    private fun getDataTypeName(typeId: String): String = when (typeId) {
        "steps" -> "STEPS"
        "heartRate" -> "HEART_RATE"
        "oxygenSaturation" -> "BLOOD_OXYGEN"
        "bloodGlucose" -> "BLOOD_GLUCOSE"
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> "BLOOD_PRESSURE"
        "bodyTemperature" -> "BODY_TEMPERATURE"
        "flightsClimbed" -> "FLOORS_CLIMBED"
        "bodyMass", "bodyFatPercentage", "leanBodyMass", "height", "bmi" -> "BODY_COMPOSITION"
        "activeEnergy" -> "ACTIVITY_SUMMARY"
        "water" -> "WATER_INTAKE"
        in NutritionPayload.trackedTypeIds -> "NUTRITION"
        "sleep" -> "SLEEP"
        "workout" -> "EXERCISE"
        else -> typeId.uppercase()
    }

    private fun extractFieldsForType(typeId: String, dataPoint: HealthDataPoint): Map<String, Any?> = when (typeId) {
        "heartRate" -> extractHeartRateFields(dataPoint)
        "steps" -> extractStepsFields(dataPoint)
        "oxygenSaturation" -> extractBloodOxygenFields(dataPoint)
        "bloodGlucose" -> extractBloodGlucoseFields(dataPoint)
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> extractBloodPressureFields(dataPoint)
        "bodyTemperature" -> extractBodyTemperatureFields(dataPoint)
        "flightsClimbed" -> extractFloorsClimbedFields(dataPoint)
        "bodyMass", "bodyFatPercentage", "leanBodyMass", "height", "bmi" -> extractBodyCompositionFields(dataPoint)
        "water" -> extractWaterIntakeFields(dataPoint)
        in NutritionPayload.trackedTypeIds -> extractNutritionFields(dataPoint)
        "workout" -> extractExerciseFields(dataPoint)
        "sleep" -> extractSleepFields(dataPoint)
        else -> emptyMap()
    }

    // ---- field extractors (using direct SDK field access where possible) ----

    private fun extractHeartRateFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Float>(DataTypes.HEART_RATE, "HEART_RATE", dp)?.let { fields["HEART_RATE"] = it }
        getFieldValue<Any>(DataTypes.HEART_RATE, "HEART_RATE_STATUS", dp)?.let { fields["HEART_RATE_STATUS"] = if (it is Enum<*>) it.name else it.toString() }
        return fields
    }

    private fun extractStepsFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        val totalLong = getFieldValue<Long>(DataTypes.STEPS, "TOTAL", dp)
        val totalAny = getFieldValue<Any>(DataTypes.STEPS, "TOTAL", dp)
        if (totalLong != null) {
            fields["TOTAL"] = totalLong
        } else if (totalAny is Number) {
            fields["TOTAL"] = totalAny.toLong()
        }
        return fields
    }

    private fun extractBloodOxygenFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Float>(DataTypes.BLOOD_OXYGEN, "OXYGEN_SATURATION", dp)?.let { fields["OXYGEN_SATURATION"] = it }
        return fields
    }

    private fun extractBloodGlucoseFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        try {
            dp.getValue(DataType.BloodGlucoseType.GLUCOSE_LEVEL)?.let { fields["GLUCOSE_LEVEL"] = it }
        } catch (_: Exception) {}
        try {
            val series = dp.getValue(DataType.BloodGlucoseType.SERIES_DATA)
            if (!series.isNullOrEmpty()) {
                fields["SERIES_DATA"] = series.map { entry ->
                    mapOf(
                        "glucose" to entry.glucose.toDouble(),
                        "timestampMs" to entry.timestamp.toEpochMilli()
                    )
                }
            }
        } catch (_: Exception) {}
        try {
            dp.getValue(DataType.BloodGlucoseType.MEAL_STATUS)?.let { fields["MEAL_STATUS"] = it.name }
        } catch (_: Exception) {}
        try {
            dp.getValue(DataType.BloodGlucoseType.MEASUREMENT_TYPE)?.let { fields["MEASUREMENT_TYPE"] = it.name }
        } catch (_: Exception) {}
        try {
            dp.getValue(DataType.BloodGlucoseType.SAMPLE_SOURCE_TYPE)?.let { fields["SAMPLE_SOURCE_TYPE"] = it.name }
        } catch (_: Exception) {}
        return fields
    }

    private fun extractBloodPressureFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Float>(DataTypes.BLOOD_PRESSURE, "SYSTOLIC", dp)?.let { fields["SYSTOLIC"] = it }
        getFieldValue<Float>(DataTypes.BLOOD_PRESSURE, "DIASTOLIC", dp)?.let { fields["DIASTOLIC"] = it }
        getFieldValue<Float>(DataTypes.BLOOD_PRESSURE, "PULSE", dp)?.let { fields["PULSE"] = it }
        return fields
    }

    private fun extractBodyTemperatureFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Float>(DataTypes.BODY_TEMPERATURE, "TEMPERATURE", dp)?.let { fields["TEMPERATURE"] = it }
        return fields
    }

    private fun extractFloorsClimbedFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Int>(DataTypes.FLOORS_CLIMBED, "FLOORS", dp)?.let { fields["FLOORS"] = it }
        return fields
    }

    private fun extractBodyCompositionFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        // Samsung returns these as Integer or Float. A Float-only read throws
        // and parseDataPoint drops the whole record (#26).
        listOf(
            "WEIGHT", "HEIGHT", "BODY_FAT", "BODY_FAT_MASS",
            "FAT_FREE_MASS", "SKELETAL_MUSCLE_MASS", "BMI", "BASAL_METABOLIC_RATE",
        ).forEach { name ->
            getNumberField(DataTypes.BODY_COMPOSITION, name, dp)?.let { fields[name] = it }
        }
        return fields
    }

    private fun extractNutritionFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<String>(DataTypes.NUTRITION, "TITLE", dp)?.let { fields["TITLE"] = it }
        getFieldValue<Any>(DataTypes.NUTRITION, "MEAL_TYPE", dp)?.let {
            fields["MEAL_TYPE"] = if (it is Enum<*>) it.name else it.toString()
        }
        val numeric = listOf(
            "CALORIES", "PROTEIN", "CARBOHYDRATE", "DIETARY_FIBER", "SUGAR",
            "TOTAL_FAT", "SATURATED_FAT", "MONOSATURATED_FAT", "POLYSATURATED_FAT", "TRANS_FAT",
            "CHOLESTEROL", "SODIUM", "POTASSIUM", "VITAMIN_A", "VITAMIN_C", "CALCIUM", "IRON",
        )
        for (name in numeric) {
            getNumberField(DataTypes.NUTRITION, name, dp)?.let { fields[name] = it }
        }
        return fields
    }

    private fun extractWaterIntakeFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Float>(DataTypes.WATER_INTAKE, "VOLUME", dp)?.let { fields["VOLUME"] = it }
        return fields
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractExerciseFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Any>(DataTypes.EXERCISE, "EXERCISE_TYPE", dp)?.let {
            fields["EXERCISE_TYPE"] = SamsungExerciseType.toPayloadType(it)
        }
        getFieldValue<Float>(DataTypes.EXERCISE, "TOTAL_CALORIES", dp)?.let { fields["TOTAL_CALORIES"] = it }
        getFieldValue<Long>(DataTypes.EXERCISE, "TOTAL_DURATION", dp)?.let { fields["TOTAL_DURATION"] = it }
        getFieldValue<String>(DataTypes.EXERCISE, "CUSTOM_TITLE", dp)?.let { fields["CUSTOM_TITLE"] = it }
        getFieldValue<List<*>>(DataTypes.EXERCISE, "SESSIONS", dp)?.let { sessions ->
            fields["SESSIONS"] = sessions.mapNotNull { extractObjectFields(it) }
        }
        return fields
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractSleepFields(dp: HealthDataPoint): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        getFieldValue<Any>(DataTypes.SLEEP, "STAGE", dp)?.let { fields["STAGE"] = if (it is Enum<*>) it.name else it.toString() }
        getFieldValue<Float>(DataTypes.SLEEP, "EFFICIENCY", dp)?.let { fields["EFFICIENCY"] = it }
        getFieldValue<Int>(DataTypes.SLEEP, "SLEEP_SCORE", dp)?.let { fields["SLEEP_SCORE"] = it }
        getFieldValue<List<*>>(DataTypes.SLEEP, "SESSIONS", dp)?.let { sessions ->
            fields["SESSIONS"] = sessions.mapNotNull { extractSleepSessionFields(it) }
        }
        return fields
    }

    /**
     * Generic getter-based extraction for Samsung SDK objects.
     * Consolidates the previously duplicated extractSession/extractSleepSession/extractSleepStage methods.
     */
    private fun extractObjectFields(obj: Any?): Map<String, Any?>? {
        if (obj == null) return null
        val data = mutableMapOf<String, Any?>()
        try {
            obj.javaClass.methods
                .filter { it.parameterCount == 0 && it.name.startsWith("get") && it.name != "getClass" }
                .forEach { method ->
                    try {
                        val value = method.invoke(obj) ?: return@forEach
                        val key = method.name.removePrefix("get").let { it.first().lowercase() + it.drop(1) }
                        when (value) {
                            is Number -> data[key] = value
                            is String -> if (value.isNotEmpty()) data[key] = value
                            is Boolean -> data[key] = value
                            is Enum<*> -> data[key] = value.name
                            is java.time.Instant -> data[key] = value.toEpochMilli()
                            is java.time.Duration -> data[key] = value.toMillis()
                        }
                    } catch (_: Exception) {}
                }
        } catch (_: Exception) {}
        return data.ifEmpty { null }
    }

    private fun extractSleepSessionFields(session: Any?): Map<String, Any?>? {
        if (session == null) return null
        val data = mutableMapOf<String, Any?>()
        try {
            session.javaClass.methods
                .filter { it.parameterCount == 0 && it.name.startsWith("get") && it.name != "getClass" }
                .forEach { method ->
                    try {
                        val value = method.invoke(session) ?: return@forEach
                        val key = method.name.removePrefix("get").let { it.first().lowercase() + it.drop(1) }
                        when (value) {
                            is Number -> data[key] = value
                            is String -> if (value.isNotEmpty()) data[key] = value
                            is Boolean -> data[key] = value
                            is Enum<*> -> data[key] = value.name
                            is java.time.Instant -> data[key] = value.toEpochMilli()
                            is java.time.Duration -> data[key] = value.toMillis()
                            is List<*> -> {
                                val stages = value.mapNotNull { extractObjectFields(it) }
                                if (stages.isNotEmpty()) data[key] = stages
                            }
                        }
                    } catch (_: Exception) {}
                }
        } catch (_: Exception) {}
        return data.ifEmpty { null }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getFieldValue(dataType: DataType, fieldName: String, dataPoint: HealthDataPoint): T? {
        return try {
            val field = dataType.javaClass.getField(fieldName).get(dataType)
            val getValueMethod = dataPoint.javaClass.getMethod("getValue", com.samsung.android.sdk.health.data.data.Field::class.java)
            getValueMethod.invoke(dataPoint, field) as? T
        } catch (_: Exception) { null }
    }

    /** Integer, Float, Double, and Long are all valid Samsung numeric fields. */
    private fun getNumberField(dataType: DataType, fieldName: String, dataPoint: HealthDataPoint): Number? =
        getFieldValue<Any>(dataType, fieldName, dataPoint) as? Number
}

private data class CachedSamsungDevice(
    val device: Device,
    val group: DeviceGroup,
)

/**
 * Converts a Samsung Health [DataTypes.BLOOD_GLUCOSE] record into unified `BLOOD_GLUCOSE` samples.
 *
 * Samsung Health Data SDK reports glucose in `mmol/L` (SI unit) on both
 * [DataType.BloodGlucoseType.GLUCOSE_LEVEL] (discrete readings) and
 * [DataType.BloodGlucoseType.SERIES_DATA] (CGM series entries).
 * When `SERIES_DATA` contains valid entries, each entry is emitted at its own
 * timestamp with `parentId = raw.uid` to avoid duplicating a summary reading.
 */
internal fun convertSamsungBloodGlucose(
    raw: HealthDataRecord,
    startDate: String,
    endDate: String,
    zoneOffset: String?,
    source: UnifiedSource,
): List<UnifiedRecord>? {
    val meta = mutableMapOf<String, Any?>()
    raw.fields["MEAL_STATUS"]?.let { meta["mealStatus"] = it.toString() }
    raw.fields["MEASUREMENT_TYPE"]?.let { meta["measurementType"] = it.toString() }
    raw.fields["SAMPLE_SOURCE_TYPE"]?.let { meta["sampleSourceType"] = it.toString() }
    val metadata = meta.ifEmpty { null }

    fun roundMmol(value: Double): Double? {
        if (!value.isFinite() || value <= 0.0) return null
        return Math.round(value * 100.0) / 100.0
    }

    val series = raw.fields["SERIES_DATA"] as? List<*>
    if (!series.isNullOrEmpty()) {
        val results = mutableListOf<UnifiedRecord>()
        for (item in series) {
            val map = item as? Map<*, *> ?: continue
            val mmol = (map["glucose"] as? Number)?.toDouble()?.let(::roundMmol) ?: continue
            val tsMs = (map["timestampMs"] as? Number)?.toLong() ?: raw.startTime
            val ts = UnifiedTimestamp.fromEpochMs(tsMs)
            results.add(
                UnifiedRecord(
                    id = "${raw.uid}-$tsMs",
                    type = "BLOOD_GLUCOSE",
                    startDate = ts,
                    endDate = ts,
                    zoneOffset = zoneOffset,
                    source = source,
                    value = mmol,
                    unit = "mmol/L",
                    parentId = raw.uid,
                    metadata = metadata,
                )
            )
        }
        if (results.isNotEmpty()) return results
    }

    val mmol = (raw.fields["GLUCOSE_LEVEL"] as? Number)?.toDouble()?.let(::roundMmol) ?: return null
    return listOf(
        UnifiedRecord(
            id = raw.uid,
            type = "BLOOD_GLUCOSE",
            startDate = startDate,
            endDate = endDate,
            zoneOffset = zoneOffset,
            source = source,
            value = mmol,
            unit = "mmol/L",
            parentId = null,
            metadata = metadata,
        )
    )
}
