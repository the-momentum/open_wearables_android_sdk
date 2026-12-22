package com.openwearables.health.sdk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.ZoneOffset
import java.util.*
import kotlin.reflect.KClass

class HealthConnectManager(
    private val context: Context,
    activity: Activity?,
    private val dispatchers: DispatcherProvider,
    private val logger: (String) -> Unit
) : HealthDataProvider {

    override val providerId = ProviderIds.GOOGLE
    override val providerName = ProviderDisplayNames.HEALTH_CONNECT

    private var client: HealthConnectClient? = null
    private var trackedTypeIds: Set<String> = emptySet()
    private var permissionLauncher: ActivityResultLauncher<Set<String>>? = null
    /** Pre-Android 14 Health Connect app screen. Used when the platform dialog returns instantly with nothing. */
    private var appPermissionLauncher: ActivityResultLauncher<Set<String>>? = null
    private var appPermissionContract: ActivityResultContract<Set<String>, Set<String>>? = null

    /** Set when this authorize call is the one that first obtains history read. */
    private var historyReadJustGranted = false
    private var pendingPermissionResult: CompletableDeferred<Set<String>>? = null
    private var launcherRegistered = false
    private var activityRef: WeakReference<Activity>? = activity?.let { WeakReference(it) }

    /** Metrics that returned SecurityException. Cleared on [connect]. */
    private val deniedWorkoutMetrics = mutableSetOf<String>()

    /** Skip workout side-queries until this time after a Health Connect rate limit. */
    @Volatile
    private var workoutMetricsPausedUntilMs: Long = 0L

    /** Average samples per record on each series type's last page, which sizes its next page. */
    private val samplesPerRecord = java.util.concurrent.ConcurrentHashMap<String, Double>()

    /**
     * Tolerance for future clock skew when validating provider timestamps (see #25).
     * Public var so hosts can tighten/loosen it; applied in [readRecordType], [readWorkouts] and [readSleep].
     */
    var futureSkewToleranceMs: Long = TimestampSanity.DEFAULT_FUTURE_SKEW_MS

    // -----------------------------------------------------------------------
    // HealthDataProvider interface
    // -----------------------------------------------------------------------

    /**
     * Provide the current Activity. The permission launcher is registered here.
     *
     * IMPORTANT: For best reliability, call this during or before Activity.onCreate().
     * Android's ActivityResultRegistry strongly recommends registering launchers
     * unconditionally during the creation flow. Registering after onStart can cause
     * crashes or state loss if the process is killed while a permission dialog is open.
     */
    override fun setActivity(activity: Activity?) {
        this.activityRef = activity?.let { WeakReference(it) }
        registerPermissionLauncher()
    }

    private fun registerPermissionLauncher() {
        val act = activityRef?.get() as? ComponentActivity
        if (act == null || launcherRegistered) return

        try {
            val onResult: (Set<String>) -> Unit = { granted ->
                pendingPermissionResult?.complete(granted)
            }
            permissionLauncher = act.activityResultRegistry.register(
                "health_connect_permissions",
                PermissionController.createRequestPermissionResultContract(),
                onResult
            )
            healthConnectAppContract()?.let { contract ->
                appPermissionContract = contract
                appPermissionLauncher = act.activityResultRegistry.register(
                    "health_connect_permissions_app",
                    contract,
                    onResult
                )
            }
            launcherRegistered = true
            logger("Health Connect permission launcher registered")
        } catch (e: Exception) {
            logger("Failed to register HC permission launcher: ${e.message}")
        }
    }

    /**
     * The Health Connect app screen contract is not a public type. Android 14+
     * normally uses the platform permission dialog, which can return immediately
     * with no grants; this is the fallback screen.
     */
    @Suppress("UNCHECKED_CAST")
    private fun healthConnectAppContract(): ActivityResultContract<Set<String>, Set<String>>? {
        return try {
            val clazz = Class.forName(
                "androidx.health.connect.client.permission.HealthPermissionsRequestAppContract"
            )
            clazz.getDeclaredConstructor().newInstance() as ActivityResultContract<Set<String>, Set<String>>
        } catch (e: Exception) {
            logger("Health Connect app permission screen unavailable: ${e.message}")
            null
        }
    }

    fun unregisterPermissionLauncher() {
        permissionLauncher?.unregister()
        appPermissionLauncher?.unregister()
        permissionLauncher = null
        appPermissionLauncher = null
        appPermissionContract = null
        launcherRegistered = false
    }

    override fun setTrackedTypes(typeIds: List<String>) {
        rememberTrackedTypes(typeIds)
    }

    /**
     * Several requested ids read one Health Connect record and emit the same
     * samples (`distanceWalkingRunning` / `distanceCycling`, the three blood
     * pressure ids, speed / power / hydration aliases). Keeping all of them
     * re-reads and re-uploads that record on every page.
     */
    private fun rememberTrackedTypes(typeIds: List<String>) {
        val collapsed = collapseHealthConnectTypeIds(typeIds)
        val readable = typeIds.count { mapToRecordClass(it) != null }
        trackedTypeIds = collapsed.toSet()
        logger("Tracking ${trackedTypeIds.size} Health Connect types (out of ${typeIds.size} requested)")
        val dropped = readable - collapsed.size
        if (dropped > 0) {
            logger("Reading each Health Connect record once ($dropped alias type(s) share a record with another requested type)")
        }
    }

    /** Keep only types whose Health Connect read permission is actually granted. */
    private fun retainGrantedTypes(grantedPermissions: Set<String>) {
        val kept = trackedTypeIds.filter { id ->
            val recordClass = mapToRecordClass(id) ?: return@filter false
            HealthPermission.getReadPermission(recordClass) in grantedPermissions
        }.toSet()
        val skipped = trackedTypeIds.size - kept.size
        trackedTypeIds = kept
        if (skipped > 0) {
            logger("Skipping $skipped Health Connect type(s) the user did not grant")
        }
    }

    private fun collapseHealthConnectTypeIds(typeIds: List<String>): List<String> {
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        for (id in typeIds) {
            val key = mapToRecordClass(id)?.qualifiedName ?: continue
            if (seen.add(key)) kept.add(id)
        }
        return kept
    }

    override fun getTrackedTypes(): Set<String> = trackedTypeIds

    override fun isAvailable(): Boolean {
        return try {
            HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
        } catch (e: Exception) {
            logger("Health Connect availability check failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    override suspend fun connect(): Boolean {
        if (!isAvailable()) {
            logger("Health Connect not available on this device")
            return false
        }
        return try {
            client = HealthConnectClient.getOrCreate(context)
            deniedWorkoutMetrics.clear()
            logger("Connected to Health Connect")
            true
        } catch (e: Exception) {
            logger("Failed to connect to Health Connect: ${e.message}")
            false
        }
    }

    override fun disconnect() {
        client = null
    }

    override suspend fun requestAuthorization(typeIds: List<String>): Boolean {
        rememberTrackedTypes(typeIds)

        val permissions = typeIds.mapNotNull { typeId ->
            mapToRecordClass(typeId)?.let { HealthPermission.getReadPermission(it) }
        }.toSet()

        if (permissions.isEmpty()) {
            logger("No valid Health Connect types to authorize")
            return false
        }

        val dataPermissions: Set<String> = permissions

        if (client == null && !connect()) return false
        val hcClient = client ?: return false

        val alreadyGranted = hcClient.permissionController.getGrantedPermissions()
        val missingData = dataPermissions - alreadyGranted
        if (missingData.isEmpty()) {
            historyReadJustGranted = false
            retainGrantedTypes(alreadyGranted)
            logger("All Health Connect data permissions already granted — skipping permission dialog")
            return trackedTypeIds.isNotEmpty()
        }

        val neededData = dataPermissions - alreadyGranted
        val launcher = permissionLauncher
        if (launcher == null) {
            logger("Permission launcher not registered — cannot request HC permissions")
            return false
        }

        return try {
            val fromDataDialog = launchPermissionRequest(launcher, neededData)
            var totalGranted = alreadyGranted + fromDataDialog + hcClient.permissionController.getGrantedPermissions()
            logger(
                "Health Connect data permission result: dialog=${fromDataDialog.size}, controller=${totalGranted.size}"
            )
            retainGrantedTypes(totalGranted)
            if (trackedTypeIds.isEmpty()) {
                logger("Health Connect granted 0/${dataPermissions.size} data type(s)")
                return false
            }

            val backgroundSupported = isFeatureAvailable(hcClient, HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)
            val historySupported = isFeatureAvailable(hcClient, HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)
            val missingOptional = HealthConnectPermissionPolicy.optionalPermissionsToRequest(
                backgroundSupported = backgroundSupported,
                historySupported = historySupported,
                granted = totalGranted,
            )
            if (missingOptional.isNotEmpty()) {
                // Data types are granted at this point. Nothing below may turn that into a failure.
                val fromOptionalDialog = HealthConnectPermissionPolicy.requestOptional(missingOptional, logger) {
                    launchPermissionRequest(launcher, it)
                }
                val controllerGranted = try {
                    hcClient.permissionController.getGrantedPermissions()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger("Health Connect granted permissions re-check failed: ${e.message}")
                    emptySet()
                }
                totalGranted = totalGranted + fromOptionalDialog + controllerGranted
            }

            val bgGranted = HealthConnectPermissionPolicy.BACKGROUND in totalGranted
            val historyGranted = HealthConnectPermissionPolicy.HISTORY in totalGranted
            val historyBefore = HealthConnectPermissionPolicy.HISTORY in alreadyGranted
            historyReadJustGranted = historyGranted && !historyBefore
            retainGrantedTypes(totalGranted)
            logger(
                "Health Connect granted ${trackedTypeIds.size}/${dataPermissions.size} type(s), " +
                    "background read: ${optionalStatus(bgGranted, backgroundSupported)}, " +
                    "history read: ${optionalStatus(historyGranted, historySupported)}" +
                    if (historyGranted) "" else " (only the last 30 days are readable)"
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("Health Connect permission request failed: ${e.message}")
            pendingPermissionResult = null
            historyReadJustGranted = false
            false
        }
    }

    /**
     * Data permissions and the background/history permissions cannot share one
     * request on Android 14+. The platform returns every toggle as denied and
     * never keeps the grants. An empty [permissions] set skips the screen.
     *
     * [getGrantedPermissions] resumes on a binder thread. Launching the screen
     * from that thread makes Android cancel the request in the same frame and
     * report zero grants, so the launch always hops back to the main thread.
     */
    private suspend fun launchPermissionRequest(
        launcher: ActivityResultLauncher<Set<String>>,
        permissions: Set<String>,
    ): Set<String> {
        if (permissions.isEmpty()) return emptySet()
        val startedAt = SystemClock.elapsedRealtime()
        val granted = launchPermissionRequestOnMain(launcher, permissions)
        val instantCancel = HealthConnectPermissionPolicy.isInstantCancel(
            granted, SystemClock.elapsedRealtime() - startedAt
        )
        if (!instantCancel || Build.VERSION.SDK_INT < HealthConnectPermissionPolicy.HEALTH_CONNECT_MODULE_SDK) {
            return granted
        }
        val appLauncher = appPermissionLauncher?.takeIf { it !== launcher }
        val resolvable = appLauncher != null && canOpenAppScreen(permissions)
        if (!HealthConnectPermissionPolicy.shouldOpenAppScreen(instantCancel, Build.VERSION.SDK_INT, resolvable)) {
            logger("Platform permission dialog returned immediately with no grants. Health Connect app screen is not installed, keeping the result.")
            return granted
        }
        logger("Platform permission dialog returned immediately with no grants. Opening the Health Connect app screen.")
        return try {
            launchPermissionRequestOnMain(appLauncher!!, permissions)
        } catch (e: ActivityNotFoundException) {
            logger("Health Connect app screen could not be opened: ${e.message}")
            granted
        }
    }

    /** True when an installed activity handles the Health Connect app permission screen intent. */
    private fun canOpenAppScreen(permissions: Set<String>): Boolean {
        val contract = appPermissionContract ?: return false
        return try {
            val intent = contract.createIntent(context, permissions)
            @Suppress("DEPRECATION")
            context.packageManager.resolveActivity(intent, 0) != null
        } catch (e: Exception) {
            logger("Health Connect app screen lookup failed: ${e.message}")
            false
        }
    }

    private fun isFeatureAvailable(hcClient: HealthConnectClient, feature: Int): Boolean = try {
        hcClient.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    } catch (e: Exception) {
        logger("Health Connect feature $feature status check failed: ${e.message}")
        false
    }

    private fun optionalStatus(granted: Boolean, supported: Boolean): String = when {
        granted -> "granted"
        !supported -> "not supported by this Health Connect version"
        else -> "NOT granted"
    }

    private suspend fun launchPermissionRequestOnMain(
        launcher: ActivityResultLauncher<Set<String>>,
        permissions: Set<String>,
    ): Set<String> {
        val deferred = CompletableDeferred<Set<String>>()
        pendingPermissionResult = deferred
        logger(
            "Launching Health Connect permission dialog for ${permissions.size} permissions (api ${Build.VERSION.SDK_INT})"
        )
        try {
            withContext(Dispatchers.Main.immediate) {
                launcher.launch(permissions)
            }
            return deferred.await()
        } finally {
            if (pendingPermissionResult === deferred) pendingPermissionResult = null
        }
    }

    /**
     * True once, after [requestAuthorization] is the call that first received
     * history read. The finished export minted change tokens at "now", so
     * incremental sync would never walk back into the newly visible window.
     */
    fun consumeHistoryReadJustGranted(): Boolean {
        val granted = historyReadJustGranted
        historyReadJustGranted = false
        return granted
    }

    // -----------------------------------------------------------------------
    // Unified read methods (deduplicated)
    // -----------------------------------------------------------------------

    override suspend fun readData(
        typeId: String,
        sinceTimestamp: Long?,
        limit: Int
    ): ProviderReadResult = readRecordsInternal(
        typeId = typeId,
        sinceTimestamp = sinceTimestamp,
        olderThanTimestamp = null,
        limit = limit,
        ascending = true
    )

    override suspend fun readDataDescending(
        typeId: String,
        olderThanTimestamp: Long?,
        limit: Int
    ): ProviderReadResult = readRecordsInternal(
        typeId = typeId,
        sinceTimestamp = null,
        olderThanTimestamp = olderThanTimestamp,
        limit = limit,
        ascending = false
    )

    private suspend fun readRecordsInternal(
        typeId: String,
        sinceTimestamp: Long?,
        olderThanTimestamp: Long?,
        limit: Int,
        ascending: Boolean
    ): ProviderReadResult = withContext(dispatchers.io) {
        if (client == null) withContext(dispatchers.main) { connect() }
        val hcClient = client ?: return@withContext ProviderReadResult(UnifiedHealthData(), null, null)

        try {
            when (typeId) {
                "steps" -> readRecordType<StepsRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertSteps(it) }
                "heartRate" -> readRecordType<HeartRateRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertHeartRate(it) }
                "restingHeartRate" -> readRecordType<RestingHeartRateRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertRestingHeartRate(it) }
                "heartRateVariabilitySDNN" -> readRecordType<HeartRateVariabilityRmssdRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertHrv(it) }
                "oxygenSaturation" -> readRecordType<OxygenSaturationRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertOxygenSaturation(it) }
                "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> readRecordType<BloodPressureRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBloodPressure(it) }
                "bloodGlucose" -> readRecordType<BloodGlucoseRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBloodGlucose(it) }
                "activeEnergy" -> readRecordType<ActiveCaloriesBurnedRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertActiveCalories(it) }
                "basalEnergy" -> readRecordType<BasalMetabolicRateRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBasalCalories(it) }
                "bodyTemperature" -> readRecordType<BodyTemperatureRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBodyTemperature(it) }
                "bodyMass" -> readRecordType<WeightRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertWeight(it) }
                "height" -> readRecordType<HeightRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertHeight(it) }
                "bodyFatPercentage" -> readRecordType<BodyFatRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBodyFat(it) }
                "leanBodyMass" -> readRecordType<LeanBodyMassRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertLeanBodyMass(it) }
                "flightsClimbed" -> readRecordType<FloorsClimbedRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertFloors(it) }
                "distanceWalkingRunning" -> readRecordType<DistanceRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertDistance(it) }
                "water", "dietaryWater" -> readRecordType<HydrationRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertHydration(it) }
                in NutritionPayload.trackedTypeIds -> readRecordType<NutritionRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertNutrition(it) }
                "vo2Max" -> readRecordType<Vo2MaxRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertVo2Max(it) }
                "respiratoryRate" -> readRecordType<RespiratoryRateRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertRespiratoryRate(it) }
                "distanceCycling" -> readRecordType<DistanceRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertDistance(it) }
                // Time-series metrics written by third-party HC exporters during
                // workouts (Peloton, Strava, Zwift, cycling computers …). Prior
                // to these additions the SDK silently dropped them on the floor,
                // so downstream data_point_series never saw power/speed/calorie/
                // cadence samples from HC sources.
                "power", "cyclingPower", "runningPower" -> readRecordType<PowerRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertPower(it) }
                "speed", "cyclingSpeed", "runningSpeed" -> readRecordType<SpeedRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertSpeed(it) }
                "totalCaloriesBurned", "totalEnergy" -> readRecordType<TotalCaloriesBurnedRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertTotalCalories(it) }
                "cyclingPedalingCadence", "cyclingCadence" -> readRecordType<CyclingPedalingCadenceRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertCyclingCadence(it) }
                "menstrualFlow" -> readRecordType<MenstruationFlowRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertMenstrualFlow(it) }
                "menstrualPeriod" -> readRecordType<MenstruationPeriodRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertMenstrualPeriod(it) }
                "intermenstrualBleeding" -> readRecordType<IntermenstrualBleedingRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertIntermenstrualBleeding(it) }
                "cervicalMucusQuality" -> readRecordType<CervicalMucusRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertCervicalMucus(it) }
                "ovulationTestResult" -> readRecordType<OvulationTestRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertOvulationTest(it) }
                "sexualActivity" -> readRecordType<SexualActivityRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertSexualActivity(it) }
                "basalBodyTemperature" -> readRecordType<BasalBodyTemperatureRecord>(hcClient, typeId, sinceTimestamp, limit, ascending, olderThanTimestamp) { convertBasalBodyTemperature(it) }
                "workout" -> readWorkouts(hcClient, sinceTimestamp, limit, ascending, olderThanTimestamp)
                "sleep" -> readSleep(hcClient, sinceTimestamp, limit, ascending, olderThanTimestamp)
                else -> ProviderReadResult(UnifiedHealthData(), null, null)
            }
        } catch (e: SecurityException) {
            logger("  $typeId: missing permission, skipping")
            ProviderReadResult(UnifiedHealthData(), null, null)
        } catch (e: Exception) {
            if (isHealthConnectQuotaExceeded(e)) {
                logger("  $typeId: Health Connect rate limit — pausing reads")
                return@withContext ProviderReadResult(
                    UnifiedHealthData(), null, null, quotaExceeded = true,
                )
            }
            logger("Failed to read $typeId from Health Connect: ${e.javaClass.simpleName}: ${e.message}")
            ProviderReadResult(UnifiedHealthData(), null, null)
        }
    }

    override fun supportsChangeTracking(): Boolean = true

    override fun supportsParallelReads(): Boolean = true

    override fun canTrackChanges(typeId: String): Boolean = mapToRecordClass(typeId) != null

    override suspend fun mintChangeToken(typeId: String): String? = withContext(dispatchers.io) {
        if (client == null) withContext(dispatchers.main) { connect() }
        val hcClient = client ?: return@withContext null
        val recordClass = mapToRecordClass(typeId) ?: return@withContext null
        try {
            hcClient.getChangesToken(ChangesTokenRequest(setOf(recordClass)))
        } catch (e: Exception) {
            if (isHealthConnectQuotaExceeded(e)) {
                SyncManager.quotaBackoffPending.set(true)
            }
            logger("  $typeId: mintChangeToken failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    override suspend fun readChanges(typeId: String, token: String): ChangeReadResult =
        withContext(dispatchers.io) {
            if (client == null) withContext(dispatchers.main) { connect() }
            val hcClient = client ?: return@withContext ChangeReadResult.unavailable()
            try {
                var current = token
                var upserts = mutableListOf<Record>()
                val deleted = mutableListOf<String>()
                var hasMore: Boolean
                do {
                    val response = hcClient.getChanges(current)
                    for (change in response.changes) {
                        when (change) {
                            is UpsertionChange -> upserts.add(change.record)
                            is DeletionChange -> deleted.add(change.recordId)
                        }
                    }
                    current = response.nextChangesToken
                    hasMore = response.hasMore
                } while (hasMore && upserts.isEmpty())

                if (upserts.isEmpty()) {
                    return@withContext ChangeReadResult(
                        nextToken = current,
                        hasMore = hasMore,
                        deletedCount = deleted.size,
                        deletedIds = deleted,
                    )
                }

                val converted = convertChangeRecords(hcClient, typeId, upserts)
                ChangeReadResult(
                    data = converted.data,
                    nextToken = current,
                    hasMore = hasMore,
                    upsertCount = upserts.size,
                    deletedCount = deleted.size,
                    deletedIds = deleted,
                )
            } catch (e: SecurityException) {
                logger("  $typeId: missing permission, skipping changes")
                ChangeReadResult.unavailable()
            } catch (e: Exception) {
                if (isChangesTokenExpired(e)) {
                    logger("  $typeId: change token expired")
                    return@withContext ChangeReadResult.expired()
                }
                logger("  $typeId: readChanges failed: ${e.javaClass.simpleName}: ${e.message}")
                ChangeReadResult.unavailable()
            }
        }

    /** Series types only: the backend removes food and water by id, shares POWER and maps no TOTAL_CALORIES_BURNED. */
    override fun deletionReplaceTypes(typeId: String): List<String> = when (typeId) {
        "steps" -> listOf("STEP_COUNT")
        "heartRate" -> listOf("HEART_RATE")
        "restingHeartRate" -> listOf("RESTING_HEART_RATE")
        "heartRateVariabilitySDNN" -> listOf("HEART_RATE_VARIABILITY")
        "oxygenSaturation" -> listOf("OXYGEN_SATURATION")
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" ->
            listOf("BLOOD_PRESSURE_SYSTOLIC", "BLOOD_PRESSURE_DIASTOLIC")
        "bloodGlucose" -> listOf("BLOOD_GLUCOSE")
        "activeEnergy" -> listOf("ACTIVE_CALORIES_BURNED")
        "basalEnergy" -> listOf("BASAL_METABOLIC_RATE")
        "bodyTemperature" -> listOf("BODY_TEMPERATURE")
        "bodyMass" -> listOf("WEIGHT")
        "height" -> listOf("HEIGHT")
        "bodyFatPercentage" -> listOf("BODY_FAT")
        "leanBodyMass" -> listOf("LEAN_BODY_MASS")
        "flightsClimbed" -> listOf("FLOORS_CLIMBED")
        "distanceWalkingRunning", "distanceCycling" -> listOf("DISTANCE")
        "vo2Max" -> listOf("VO2_MAX")
        "respiratoryRate" -> listOf("RESPIRATORY_RATE")
        "speed", "cyclingSpeed", "runningSpeed" -> listOf("SPEED")
        "cyclingPedalingCadence", "cyclingCadence" -> listOf("CYCLING_PEDALING_CADENCE")
        "basalBodyTemperature" -> listOf("BASAL_BODY_TEMPERATURE")
        else -> emptyList()
    }

    override suspend fun readDeletionWindow(
        typeId: String,
        startMs: Long,
        endMs: Long,
        onPage: (UnifiedHealthData) -> Unit,
    ): Boolean = withContext(dispatchers.io) {
        if (client == null) withContext(dispatchers.main) { connect() }
        val hcClient = client ?: return@withContext false
        @Suppress("UNCHECKED_CAST")
        val recordClass = mapToRecordClass(typeId) as? KClass<Record> ?: return@withContext false
        try {
            val readableSince = deletionReadableSinceMs()
            if (readableSince != null && startMs < readableSince) {
                logger("  $typeId: deletion read before the readable history refused")
                return@withContext false
            }
            var pageToken: String? = null
            do {
                val response = hcClient.readRecords(
                    ReadRecordsRequest(
                        recordType = recordClass,
                        timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs)),
                        pageSize = DELETION_READ_PAGE_SIZE,
                        pageToken = pageToken,
                    )
                )
                if (response.records.isNotEmpty()) onPage(convertChangeRecords(hcClient, typeId, response.records).data)
                pageToken = response.pageToken
            } while (pageToken != null)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isHealthConnectQuotaExceeded(e)) SyncManager.quotaBackoffPending.set(true)
            logger("  $typeId: deletion read failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * Without the history permission Health Connect leaves out records older than 30 days before the first grant
     * and gives no way to read that date, so the last 30 days are the readable part.
     */
    override suspend fun deletionReadableSinceMs(): Long? = withContext(dispatchers.io) {
        if (client == null) withContext(dispatchers.main) { connect() }
        val granted = try {
            client?.permissionController?.getGrantedPermissions().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("Health Connect history permission check failed: ${e.message}")
            emptySet()
        }
        if (HealthConnectPermissionPolicy.HISTORY in granted) null else System.currentTimeMillis() - HISTORY_LIMIT_MS
    }

    override suspend fun changesSince(typeId: String, token: String): DeletionChanges? = withContext(dispatchers.io) {
        if (client == null) withContext(dispatchers.main) { connect() }
        val hcClient = client ?: return@withContext null
        try {
            val added = HashSet<String>()
            val deleted = ArrayList<String>()
            var current = token
            var pages = 0
            do {
                if (++pages > DELETION_CHANGE_PAGES) return@withContext null
                val response = hcClient.getChanges(current)
                if (response.changesTokenExpired) return@withContext null
                for (change in response.changes) {
                    when (change) {
                        is UpsertionChange -> added.add(change.record.metadata.id)
                        is DeletionChange -> deleted.add(change.recordId)
                    }
                }
                current = response.nextChangesToken
            } while (response.hasMore)
            DeletionChanges(added, deleted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isHealthConnectQuotaExceeded(e)) SyncManager.quotaBackoffPending.set(true)
            logger("  $typeId: changes since sync failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun isChangesTokenExpired(error: Throwable): Boolean {
        var e: Throwable? = error
        while (e != null) {
            val name = e.javaClass.simpleName
            val message = e.message.orEmpty()
            if (name.contains("ChangesTokenExpired", ignoreCase = true)) return true
            if (message.contains("token", ignoreCase = true) && message.contains("expir", ignoreCase = true)) return true
            e = e.cause
        }
        return false
    }

    private suspend fun convertChangeRecords(
        client: HealthConnectClient,
        typeId: String,
        records: List<Record>,
    ): ProviderReadResult {
        return when (typeId) {
            "steps" -> convertFiltered(typeId, records.filterIsInstance<StepsRecord>()) { convertSteps(it) }
            "heartRate" -> convertFiltered(typeId, records.filterIsInstance<HeartRateRecord>()) { convertHeartRate(it) }
            "restingHeartRate" -> convertFiltered(typeId, records.filterIsInstance<RestingHeartRateRecord>()) { convertRestingHeartRate(it) }
            "heartRateVariabilitySDNN" -> convertFiltered(typeId, records.filterIsInstance<HeartRateVariabilityRmssdRecord>()) { convertHrv(it) }
            "oxygenSaturation" -> convertFiltered(typeId, records.filterIsInstance<OxygenSaturationRecord>()) { convertOxygenSaturation(it) }
            "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" ->
                convertFiltered(typeId, records.filterIsInstance<BloodPressureRecord>()) { convertBloodPressure(it) }
            "bloodGlucose" -> convertFiltered(typeId, records.filterIsInstance<BloodGlucoseRecord>()) { convertBloodGlucose(it) }
            "activeEnergy" -> convertFiltered(typeId, records.filterIsInstance<ActiveCaloriesBurnedRecord>()) { convertActiveCalories(it) }
            "basalEnergy" -> convertFiltered(typeId, records.filterIsInstance<BasalMetabolicRateRecord>()) { convertBasalCalories(it) }
            "bodyTemperature" -> convertFiltered(typeId, records.filterIsInstance<BodyTemperatureRecord>()) { convertBodyTemperature(it) }
            "bodyMass" -> convertFiltered(typeId, records.filterIsInstance<WeightRecord>()) { convertWeight(it) }
            "height" -> convertFiltered(typeId, records.filterIsInstance<HeightRecord>()) { convertHeight(it) }
            "bodyFatPercentage" -> convertFiltered(typeId, records.filterIsInstance<BodyFatRecord>()) { convertBodyFat(it) }
            "leanBodyMass" -> convertFiltered(typeId, records.filterIsInstance<LeanBodyMassRecord>()) { convertLeanBodyMass(it) }
            "flightsClimbed" -> convertFiltered(typeId, records.filterIsInstance<FloorsClimbedRecord>()) { convertFloors(it) }
            "distanceWalkingRunning", "distanceCycling" ->
                convertFiltered(typeId, records.filterIsInstance<DistanceRecord>()) { convertDistance(it) }
            "water", "dietaryWater" -> convertFiltered(typeId, records.filterIsInstance<HydrationRecord>()) { convertHydration(it) }
            in NutritionPayload.trackedTypeIds -> convertFiltered(typeId, records.filterIsInstance<NutritionRecord>()) { convertNutrition(it) }
            "vo2Max" -> convertFiltered(typeId, records.filterIsInstance<Vo2MaxRecord>()) { convertVo2Max(it) }
            "respiratoryRate" -> convertFiltered(typeId, records.filterIsInstance<RespiratoryRateRecord>()) { convertRespiratoryRate(it) }
            "power", "cyclingPower", "runningPower" ->
                convertFiltered(typeId, records.filterIsInstance<PowerRecord>()) { convertPower(it) }
            "speed", "cyclingSpeed", "runningSpeed" ->
                convertFiltered(typeId, records.filterIsInstance<SpeedRecord>()) { convertSpeed(it) }
            "totalCaloriesBurned", "totalEnergy" ->
                convertFiltered(typeId, records.filterIsInstance<TotalCaloriesBurnedRecord>()) { convertTotalCalories(it) }
            "cyclingPedalingCadence", "cyclingCadence" ->
                convertFiltered(typeId, records.filterIsInstance<CyclingPedalingCadenceRecord>()) { convertCyclingCadence(it) }
            "menstrualFlow" -> convertFiltered(typeId, records.filterIsInstance<MenstruationFlowRecord>()) { convertMenstrualFlow(it) }
            "menstrualPeriod" -> convertFiltered(typeId, records.filterIsInstance<MenstruationPeriodRecord>()) { convertMenstrualPeriod(it) }
            "intermenstrualBleeding" -> convertFiltered(typeId, records.filterIsInstance<IntermenstrualBleedingRecord>()) { convertIntermenstrualBleeding(it) }
            "cervicalMucusQuality" -> convertFiltered(typeId, records.filterIsInstance<CervicalMucusRecord>()) { convertCervicalMucus(it) }
            "ovulationTestResult" -> convertFiltered(typeId, records.filterIsInstance<OvulationTestRecord>()) { convertOvulationTest(it) }
            "sexualActivity" -> convertFiltered(typeId, records.filterIsInstance<SexualActivityRecord>()) { convertSexualActivity(it) }
            "basalBodyTemperature" -> convertFiltered(typeId, records.filterIsInstance<BasalBodyTemperatureRecord>()) { convertBasalBodyTemperature(it) }
            "workout" -> {
                val sessions = records.filterIsInstance<ExerciseSessionRecord>()
                val (plausible, _) = filterRecordsWithImplausibleTimestamps("workout", sessions)
                if (plausible.isEmpty()) ProviderReadResult(UnifiedHealthData(), null, null)
                else convertWorkoutRecords(client, plausible, ascending = true)
            }
            "sleep" -> {
                val sessions = records.filterIsInstance<SleepSessionRecord>()
                val (plausible, _) = filterRecordsWithImplausibleTimestamps("sleep", sessions)
                if (plausible.isEmpty()) ProviderReadResult(UnifiedHealthData(), null, null)
                else convertSleepRecords(plausible, ascending = true)
            }
            else -> ProviderReadResult(UnifiedHealthData(), null, null)
        }
    }

    // -----------------------------------------------------------------------
    // Generic reader
    // -----------------------------------------------------------------------

    private suspend inline fun <reified T : Record> readRecordType(
        client: HealthConnectClient,
        typeId: String,
        sinceTimestamp: Long?,
        limit: Int,
        ascending: Boolean = true,
        olderThanTimestamp: Long? = null,
        crossinline convert: (List<T>) -> ProviderReadResult
    ): ProviderReadResult {
        val timeFilter = when {
            !ascending && olderThanTimestamp != null ->
                TimeRangeFilter.before(Instant.ofEpochMilli(olderThanTimestamp))
            sinceTimestamp != null ->
                TimeRangeFilter.after(Instant.ofEpochMilli(sinceTimestamp + 1))
            else ->
                TimeRangeFilter.before(Instant.now())
        }

        // For a series type `limit` counts samples: the page asks for as many records as fit.
        val series = T::class in seriesRecordTypes
        val pageSize = if (series) {
            SamplePage.pageSize(limit, samplesPerRecord[typeId] ?: SamplePage.INITIAL_SAMPLES_PER_RECORD)
        } else limit

        val request = ReadRecordsRequest(
            recordType = T::class,
            timeRangeFilter = timeFilter,
            ascendingOrder = ascending,
            pageSize = pageSize
        )

        val response = client.readRecords(request)
        if (response.records.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)
        val fullPage = response.records.size >= pageSize

        val (plausibleRecords, rejectedCount) = filterRecordsWithImplausibleTimestamps(typeId, response.records)
        if (plausibleRecords.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)

        var records = plausibleRecords
        if (series) {
            val counts = plausibleRecords.map { maxOf(1, sampleCount(it)) }
            samplesPerRecord[typeId] = counts.sum().toDouble() / counts.size
            records = plausibleRecords.take(SamplePage.recordsWithin(counts, limit))
        }
        val truncated = records.size < plausibleRecords.size

        logger("Read ${records.size} ${T::class.simpleName} records${if (!ascending) " (newest first)" else ""}${if (truncated) ", ${plausibleRecords.size - records.size} left for the next page" else ""}")
        val result = convert(records)

        val minTs = if (!ascending && records.isNotEmpty()) {
            // Use startTime (minus 1ms) rather than endTime so the next
            // descending page's `before(cursor)` strictly excludes this
            // record. HC's before() filter tests against startTime, so a
            // SeriesRecord like PowerRecord with [start, end] gets re-included
            // when cursor = end and start < end.
            getRecordStartMillis(records.last())?.minus(1)
        } else null

        return ProviderReadResult(result.data, result.maxTimestamp, minTs, hasMore = fullPage || truncated)
    }

    private val seriesRecordTypes: Set<KClass<out Record>> = setOf(
        HeartRateRecord::class, PowerRecord::class, SpeedRecord::class, CyclingPedalingCadenceRecord::class,
    )

    private fun sampleCount(record: Record): Int = when (record) {
        is HeartRateRecord -> record.samples.size
        is PowerRecord -> record.samples.size
        is SpeedRecord -> record.samples.size
        is CyclingPedalingCadenceRecord -> record.samples.size
        else -> 1
    }

    private fun getRecordStartMillis(record: Record): Long? = when (record) {
        is StepsRecord -> record.startTime.toEpochMilli()
        is HeartRateRecord -> record.startTime.toEpochMilli()
        is RestingHeartRateRecord -> record.time.toEpochMilli()
        is HeartRateVariabilityRmssdRecord -> record.time.toEpochMilli()
        is OxygenSaturationRecord -> record.time.toEpochMilli()
        is BloodPressureRecord -> record.time.toEpochMilli()
        is BloodGlucoseRecord -> record.time.toEpochMilli()
        is ActiveCaloriesBurnedRecord -> record.startTime.toEpochMilli()
        is BasalMetabolicRateRecord -> record.time.toEpochMilli()
        is BodyTemperatureRecord -> record.time.toEpochMilli()
        is WeightRecord -> record.time.toEpochMilli()
        is HeightRecord -> record.time.toEpochMilli()
        is BodyFatRecord -> record.time.toEpochMilli()
        is LeanBodyMassRecord -> record.time.toEpochMilli()
        is FloorsClimbedRecord -> record.startTime.toEpochMilli()
        is DistanceRecord -> record.startTime.toEpochMilli()
        is HydrationRecord -> record.startTime.toEpochMilli()
        is NutritionRecord -> record.startTime.toEpochMilli()
        is Vo2MaxRecord -> record.time.toEpochMilli()
        is RespiratoryRateRecord -> record.time.toEpochMilli()
        is PowerRecord -> record.startTime.toEpochMilli()
        is SpeedRecord -> record.startTime.toEpochMilli()
        is TotalCaloriesBurnedRecord -> record.startTime.toEpochMilli()
        is CyclingPedalingCadenceRecord -> record.startTime.toEpochMilli()
        is ExerciseSessionRecord -> record.startTime.toEpochMilli()
        is SleepSessionRecord -> record.startTime.toEpochMilli()
        else -> null
    }

    private fun getRecordTimestamp(record: Record): Long? = when (record) {
        is StepsRecord -> record.endTime.toEpochMilli()
        is HeartRateRecord -> record.endTime.toEpochMilli()
        is RestingHeartRateRecord -> record.time.toEpochMilli()
        is HeartRateVariabilityRmssdRecord -> record.time.toEpochMilli()
        is OxygenSaturationRecord -> record.time.toEpochMilli()
        is BloodPressureRecord -> record.time.toEpochMilli()
        is BloodGlucoseRecord -> record.time.toEpochMilli()
        is ActiveCaloriesBurnedRecord -> record.endTime.toEpochMilli()
        is BasalMetabolicRateRecord -> record.time.toEpochMilli()
        is BodyTemperatureRecord -> record.time.toEpochMilli()
        is WeightRecord -> record.time.toEpochMilli()
        is HeightRecord -> record.time.toEpochMilli()
        is BodyFatRecord -> record.time.toEpochMilli()
        is LeanBodyMassRecord -> record.time.toEpochMilli()
        is FloorsClimbedRecord -> record.endTime.toEpochMilli()
        is DistanceRecord -> record.endTime.toEpochMilli()
        is HydrationRecord -> record.endTime.toEpochMilli()
        is NutritionRecord -> record.endTime.toEpochMilli()
        is Vo2MaxRecord -> record.time.toEpochMilli()
        is RespiratoryRateRecord -> record.time.toEpochMilli()
        // HC time-series metrics added alongside the Peloton fix: needed so
        // the generic pagination anchor tracking works for side-queries.
        is PowerRecord -> record.endTime.toEpochMilli()
        is SpeedRecord -> record.endTime.toEpochMilli()
        is TotalCaloriesBurnedRecord -> record.endTime.toEpochMilli()
        is CyclingPedalingCadenceRecord -> record.endTime.toEpochMilli()
        is ExerciseSessionRecord -> record.endTime.toEpochMilli()
        is SleepSessionRecord -> record.endTime.toEpochMilli()
        else -> null
    }

    private fun <T : Record> convertFiltered(
        typeId: String,
        records: List<T>,
        convert: (List<T>) -> ProviderReadResult,
    ): ProviderReadResult {
        val (plausible, _) = filterRecordsWithImplausibleTimestamps(typeId, records)
        if (plausible.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)
        return convert(plausible)
    }

    private fun <T : Record> filterRecordsWithImplausibleTimestamps(
        typeId: String,
        records: List<T>
    ): Pair<List<T>, Int> {
        val now = System.currentTimeMillis()
        val plausible = records.filter { r ->
            val ts = getRecordTimestamp(r)
            ts == null || !TimestampSanity.isImplausible(ts, now, futureSkewToleranceMs)
        }
        val rejected = records.size - plausible.size
        if (rejected > 0) {
            logger("[$typeId] dropped $rejected record(s) with implausible timestamps (future beyond ${futureSkewToleranceMs}ms tolerance or negative)")
        }
        return plausible to rejected
    }

    // -----------------------------------------------------------------------
    // Record converters
    // -----------------------------------------------------------------------

    private fun buildSource(metadata: Metadata): UnifiedSource {
        val device = metadata.device
        return UnifiedSource(
            appId = metadata.dataOrigin.packageName,
            deviceId = null,
            deviceName = null,
            deviceManufacturer = device?.manufacturer,
            deviceModel = device?.model,
            deviceType = device?.type?.let { DeviceTypeMapper.fromHealthConnectDeviceType(it) },
            recordingMethod = metadata.recordingMethod.let { DeviceTypeMapper.fromHealthConnectRecordingMethod(it) }
        )
    }

    private fun zoneStr(offset: ZoneOffset?): String? = offset?.toString()

    private fun instantToIso(instant: Instant): String = UnifiedTimestamp.fromEpochMs(instant.toEpochMilli())

    private fun convertSteps(records: List<StepsRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "STEP_COUNT", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.count.toDouble(), "count", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertHeartRate(records: List<HeartRateRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val parentId = r.metadata.id
            val source = buildSource(r.metadata)
            val zo = zoneStr(r.startZoneOffset)
            for ((idx, sample) in r.samples.withIndex()) {
                val ts = sample.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
                val iso = instantToIso(sample.time)
                unified.add(UnifiedRecord("$parentId-s$idx", "HEART_RATE", iso, iso, zo, source,
                    sample.beatsPerMinute.toDouble(), "bpm", parentId, null))
            }
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertRestingHeartRate(records: List<RestingHeartRateRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "RESTING_HEART_RATE", iso, iso, zoneStr(r.zoneOffset), buildSource(r.metadata),
                r.beatsPerMinute.toDouble(), "bpm", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertHrv(records: List<HeartRateVariabilityRmssdRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "HEART_RATE_VARIABILITY", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.heartRateVariabilityMillis, "ms", null, mapOf("method" to "rmssd"))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertOxygenSaturation(records: List<OxygenSaturationRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "OXYGEN_SATURATION", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.percentage.value, "%", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertBloodPressure(records: List<BloodPressureRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            val src = buildSource(r.metadata)
            val zo = zoneStr(r.zoneOffset)
            val parentId = r.metadata.id
            val meta = mutableMapOf<String, Any?>()
            if (r.bodyPosition != BloodPressureRecord.BODY_POSITION_UNKNOWN)
                meta["bodyPosition"] = mapBodyPosition(r.bodyPosition)
            if (r.measurementLocation != BloodPressureRecord.MEASUREMENT_LOCATION_UNKNOWN)
                meta["measurementLocation"] = mapMeasurementLocation(r.measurementLocation)

            unified.add(UnifiedRecord("$parentId-sys", "BLOOD_PRESSURE_SYSTOLIC", iso, iso, zo, src,
                r.systolic.inMillimetersOfMercury, "mmHg", parentId, meta.ifEmpty { null }))
            unified.add(UnifiedRecord("$parentId-dia", "BLOOD_PRESSURE_DIASTOLIC", iso, iso, zo, src,
                r.diastolic.inMillimetersOfMercury, "mmHg", parentId, meta.ifEmpty { null }))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun mapBodyPosition(pos: Int): String = when (pos) {
        BloodPressureRecord.BODY_POSITION_STANDING_UP -> "standing"
        BloodPressureRecord.BODY_POSITION_SITTING_DOWN -> "sitting"
        BloodPressureRecord.BODY_POSITION_LYING_DOWN -> "lying_down"
        BloodPressureRecord.BODY_POSITION_RECLINING -> "reclining"
        else -> "unknown"
    }

    private fun mapMeasurementLocation(loc: Int): String = when (loc) {
        BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_WRIST -> "left_wrist"
        BloodPressureRecord.MEASUREMENT_LOCATION_RIGHT_WRIST -> "right_wrist"
        BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_UPPER_ARM -> "left_upper_arm"
        BloodPressureRecord.MEASUREMENT_LOCATION_RIGHT_UPPER_ARM -> "right_upper_arm"
        else -> "unknown"
    }

    private fun convertBloodGlucose(records: List<BloodGlucoseRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            val meta = mutableMapOf<String, Any?>()
            if (r.specimenSource != BloodGlucoseRecord.SPECIMEN_SOURCE_UNKNOWN)
                meta["specimenSource"] = mapSpecimenSource(r.specimenSource)
            if (r.relationToMeal != BloodGlucoseRecord.RELATION_TO_MEAL_UNKNOWN)
                meta["relationToMeal"] = mapRelationToMeal(r.relationToMeal)
            UnifiedRecord(r.metadata.id, "BLOOD_GLUCOSE", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.level.inMillimolesPerLiter, "mmol/L", null, meta.ifEmpty { null })
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun mapSpecimenSource(src: Int): String = when (src) {
        BloodGlucoseRecord.SPECIMEN_SOURCE_INTERSTITIAL_FLUID -> "interstitial_fluid"
        BloodGlucoseRecord.SPECIMEN_SOURCE_CAPILLARY_BLOOD -> "capillary_blood"
        BloodGlucoseRecord.SPECIMEN_SOURCE_WHOLE_BLOOD -> "whole_blood"
        BloodGlucoseRecord.SPECIMEN_SOURCE_PLASMA -> "plasma"
        BloodGlucoseRecord.SPECIMEN_SOURCE_SERUM -> "serum"
        BloodGlucoseRecord.SPECIMEN_SOURCE_TEARS -> "tears"
        else -> "unknown"
    }

    private fun mapRelationToMeal(rel: Int): String = when (rel) {
        BloodGlucoseRecord.RELATION_TO_MEAL_FASTING -> "fasting"
        BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL -> "before_meal"
        BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL -> "after_meal"
        BloodGlucoseRecord.RELATION_TO_MEAL_GENERAL -> "general"
        else -> "unknown"
    }

    private fun convertActiveCalories(records: List<ActiveCaloriesBurnedRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "ACTIVE_CALORIES_BURNED", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.energy.inKilocalories, "kcal", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertBasalCalories(records: List<BasalMetabolicRateRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "BASAL_METABOLIC_RATE", iso, iso,
                zoneStr(r.zoneOffset), buildSource(r.metadata), r.basalMetabolicRate.inKilocaloriesPerDay, "kcal/day", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertMenstrualFlow(records: List<MenstruationFlowRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            instantaneousRecord(r.metadata, r.time, r.zoneOffset, "MENSTRUAL_FLOW", r.flow.toDouble(),
                mapOf("flow" to categoryName(MenstruationFlowRecord.FLOW_TYPE_INT_TO_STRING_MAP, r.flow)))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertMenstrualPeriod(records: List<MenstruationPeriodRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.endTime.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            UnifiedRecord(
                r.metadata.id, "MENSTRUAL_PERIOD",
                instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata),
                1.0, null, null, null,
            )
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertIntermenstrualBleeding(records: List<IntermenstrualBleedingRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            instantaneousRecord(r.metadata, r.time, r.zoneOffset, "INTERMENSTRUAL_BLEEDING", 1.0, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertCervicalMucus(records: List<CervicalMucusRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            instantaneousRecord(r.metadata, r.time, r.zoneOffset, "CERVICAL_MUCUS", r.appearance.toDouble(),
                mapOf(
                    "appearance" to categoryName(CervicalMucusRecord.APPEARANCE_INT_TO_STRING_MAP, r.appearance),
                    "sensation" to categoryName(CervicalMucusRecord.SENSATION_INT_TO_STRING_MAP, r.sensation),
                ))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertOvulationTest(records: List<OvulationTestRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            instantaneousRecord(r.metadata, r.time, r.zoneOffset, "OVULATION_TEST", r.result.toDouble(),
                mapOf("result" to categoryName(OvulationTestRecord.RESULT_INT_TO_STRING_MAP, r.result)))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertSexualActivity(records: List<SexualActivityRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            instantaneousRecord(r.metadata, r.time, r.zoneOffset, "SEXUAL_ACTIVITY", r.protectionUsed.toDouble(),
                mapOf("protectionUsed" to categoryName(SexualActivityRecord.PROTECTION_USED_INT_TO_STRING_MAP, r.protectionUsed)))
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertBasalBodyTemperature(records: List<BasalBodyTemperatureRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val meta = if (r.measurementLocation != 0)
                mapOf("measurementLocation" to mapTempLocation(r.measurementLocation)) else null
            UnifiedRecord(
                r.metadata.id, "BASAL_BODY_TEMPERATURE",
                instantToIso(r.time), instantToIso(r.time),
                zoneStr(r.zoneOffset), buildSource(r.metadata),
                r.temperature.inCelsius, "°C", null, meta,
            )
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun instantaneousRecord(
        metadata: Metadata,
        time: Instant,
        zoneOffset: ZoneOffset?,
        type: String,
        value: Double,
        extra: Map<String, Any?>?,
    ): UnifiedRecord {
        val iso = instantToIso(time)
        return UnifiedRecord(
            metadata.id, type, iso, iso, zoneStr(zoneOffset), buildSource(metadata),
            value, null, null, extra,
        )
    }

    private fun categoryName(labels: Map<Int, String>, value: Int): String = labels[value] ?: "unknown"

    private fun convertBodyTemperature(records: List<BodyTemperatureRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            val meta = if (r.measurementLocation != 0)
                mapOf("measurementLocation" to mapTempLocation(r.measurementLocation)) else null
            UnifiedRecord(r.metadata.id, "BODY_TEMPERATURE", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.temperature.inCelsius, "°C", null, meta)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun mapTempLocation(loc: Int): String = when (loc) {
        1 -> "armpit"; 2 -> "finger"; 3 -> "forehead"; 4 -> "mouth"; 5 -> "rectum"
        6 -> "temporal_artery"; 7 -> "toe"; 8 -> "ear"; 9 -> "wrist"; 10 -> "vagina"
        else -> "unknown"
    }

    private fun convertWeight(records: List<WeightRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "WEIGHT", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.weight.inKilograms, "kg", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertHeight(records: List<HeightRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "HEIGHT", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.height.inMeters, "m", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertBodyFat(records: List<BodyFatRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "BODY_FAT", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.percentage.value, "%", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertLeanBodyMass(records: List<LeanBodyMassRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "LEAN_BODY_MASS", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.mass.inKilograms, "kg", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertFloors(records: List<FloorsClimbedRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "FLOORS_CLIMBED", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.floors, "count", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertDistance(records: List<DistanceRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "DISTANCE", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.distance.inMeters, "m", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertHydration(records: List<HydrationRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "HYDRATION", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.volume.inLiters * 1000.0, "mL", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertNutrition(records: List<NutritionRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val end = r.endTime.toEpochMilli()
            if (maxTs == null || end > maxTs) maxTs = end
            unified += NutritionPayload.records(
                id = r.metadata.id,
                startDate = instantToIso(r.startTime),
                endDate = instantToIso(r.endTime),
                zoneOffset = zoneStr(r.startZoneOffset),
                source = buildSource(r.metadata),
                title = r.name,
                mealType = healthConnectMealType(r.mealType),
                nutrients = healthConnectNutrients(r),
            )
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun healthConnectMealType(mealType: Int): String? = when (mealType) {
        MealType.MEAL_TYPE_BREAKFAST -> "breakfast"
        MealType.MEAL_TYPE_LUNCH -> "lunch"
        MealType.MEAL_TYPE_DINNER -> "dinner"
        MealType.MEAL_TYPE_SNACK -> "snack"
        else -> null
    }

    private fun healthConnectNutrients(r: NutritionRecord): List<NutritionPayload.Nutrient> {
        val out = ArrayList<NutritionPayload.Nutrient>()
        fun add(suffix: String, type: String, value: Double?, unit: String) {
            if (value != null && value.isFinite()) {
                out += NutritionPayload.Nutrient(suffix, type, value, unit)
            }
        }
        add("energy", "DIETARY_ENERGY", r.energy?.inKilocalories, "kcal")
        add("energy-from-fat", "DIETARY_ENERGY_FROM_FAT", r.energyFromFat?.inKilocalories, "kcal")
        add("protein", "DIETARY_PROTEIN", r.protein?.inGrams, "g")
        add("carbohydrate", "DIETARY_CARBOHYDRATE", r.totalCarbohydrate?.inGrams, "g")
        add("fiber", "DIETARY_FIBER", r.dietaryFiber?.inGrams, "g")
        add("sugar", "DIETARY_SUGAR", r.sugar?.inGrams, "g")
        add("total-fat", "DIETARY_TOTAL_FAT", r.totalFat?.inGrams, "g")
        add("saturated-fat", "DIETARY_SATURATED_FAT", r.saturatedFat?.inGrams, "g")
        add("monounsaturated-fat", "DIETARY_MONOUNSATURATED_FAT", r.monounsaturatedFat?.inGrams, "g")
        add("polyunsaturated-fat", "DIETARY_POLYUNSATURATED_FAT", r.polyunsaturatedFat?.inGrams, "g")
        add("trans-fat", "DIETARY_TRANS_FAT", r.transFat?.inGrams, "g")
        add("unsaturated-fat", "DIETARY_UNSATURATED_FAT", r.unsaturatedFat?.inGrams, "g")
        add("cholesterol", "DIETARY_CHOLESTEROL", r.cholesterol?.inMilligrams, "mg")
        add("sodium", "DIETARY_SODIUM", r.sodium?.inMilligrams, "mg")
        add("potassium", "DIETARY_POTASSIUM", r.potassium?.inMilligrams, "mg")
        add("chloride", "DIETARY_CHLORIDE", r.chloride?.inMilligrams, "mg")
        add("caffeine", "DIETARY_CAFFEINE", r.caffeine?.inMilligrams, "mg")
        add("calcium", "DIETARY_CALCIUM", r.calcium?.inMilligrams, "mg")
        add("iron", "DIETARY_IRON", r.iron?.inMilligrams, "mg")
        add("magnesium", "DIETARY_MAGNESIUM", r.magnesium?.inMilligrams, "mg")
        add("phosphorus", "DIETARY_PHOSPHORUS", r.phosphorus?.inMilligrams, "mg")
        add("zinc", "DIETARY_ZINC", r.zinc?.inMilligrams, "mg")
        add("copper", "DIETARY_COPPER", r.copper?.inMilligrams, "mg")
        add("manganese", "DIETARY_MANGANESE", r.manganese?.inMilligrams, "mg")
        add("selenium", "DIETARY_SELENIUM", r.selenium?.inMicrograms, "mcg")
        add("chromium", "DIETARY_CHROMIUM", r.chromium?.inMicrograms, "mcg")
        add("molybdenum", "DIETARY_MOLYBDENUM", r.molybdenum?.inMicrograms, "mcg")
        add("iodine", "DIETARY_IODINE", r.iodine?.inMicrograms, "mcg")
        add("vitamin-a", "DIETARY_VITAMIN_A", r.vitaminA?.inMicrograms, "mcg")
        add("vitamin-b6", "DIETARY_VITAMIN_B6", r.vitaminB6?.inMilligrams, "mg")
        add("vitamin-b12", "DIETARY_VITAMIN_B12", r.vitaminB12?.inMicrograms, "mcg")
        add("vitamin-c", "DIETARY_VITAMIN_C", r.vitaminC?.inMilligrams, "mg")
        add("vitamin-d", "DIETARY_VITAMIN_D", r.vitaminD?.inMicrograms, "mcg")
        add("vitamin-e", "DIETARY_VITAMIN_E", r.vitaminE?.inMilligrams, "mg")
        add("vitamin-k", "DIETARY_VITAMIN_K", r.vitaminK?.inMicrograms, "mcg")
        add("thiamin", "DIETARY_THIAMIN", r.thiamin?.inMilligrams, "mg")
        add("riboflavin", "DIETARY_RIBOFLAVIN", r.riboflavin?.inMilligrams, "mg")
        add("niacin", "DIETARY_NIACIN", r.niacin?.inMilligrams, "mg")
        add("folate", "DIETARY_FOLATE", r.folate?.inMicrograms, "mcg")
        add("folic-acid", "DIETARY_FOLIC_ACID", r.folicAcid?.inMicrograms, "mcg")
        add("biotin", "DIETARY_BIOTIN", r.biotin?.inMicrograms, "mcg")
        add("pantothenic-acid", "DIETARY_PANTOTHENIC_ACID", r.pantothenicAcid?.inMilligrams, "mg")
        return out
    }

    // Flatten a PowerRecord (which, like HeartRateRecord, carries a list of
    // per-instant samples inside each record) into one UnifiedRecord per
    // sample keyed to the sample's timestamp. The emitted ``type`` is the
    // HC-native "POWER" string; the backend's SDKMetricType.ANDROID_POWER
    // entry maps this onto SeriesType.power.
    private fun convertPower(records: List<PowerRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val parentId = r.metadata.id
            val source = buildSource(r.metadata)
            val zo = zoneStr(r.startZoneOffset)
            for ((idx, sample) in r.samples.withIndex()) {
                val ts = sample.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
                val iso = instantToIso(sample.time)
                unified.add(UnifiedRecord("$parentId-p$idx", "POWER", iso, iso, zo, source,
                    sample.power.inWatts, "W", parentId, null))
            }
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    // Same shape as convertPower: SpeedRecord.samples is a list of instantaneous
    // Velocity readings. Emitted as SeriesType.speed on the backend.
    private fun convertSpeed(records: List<SpeedRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val parentId = r.metadata.id
            val source = buildSource(r.metadata)
            val zo = zoneStr(r.startZoneOffset)
            for ((idx, sample) in r.samples.withIndex()) {
                val ts = sample.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
                val iso = instantToIso(sample.time)
                unified.add(UnifiedRecord("$parentId-v$idx", "SPEED", iso, iso, zo, source,
                    sample.speed.inMetersPerSecond, "m/s", parentId, null))
            }
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    // TotalCaloriesBurnedRecord is a single-value interval record (not a
    // sample list), so we emit one UnifiedRecord per record keyed to the
    // end time. Backed by SDKMetricType.ANDROID_TOTAL_CALORIES_BURNED →
    // SeriesType.energy on the backend.
    private fun convertTotalCalories(records: List<TotalCaloriesBurnedRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            UnifiedRecord(r.metadata.id, "TOTAL_CALORIES_BURNED", instantToIso(r.startTime), instantToIso(r.endTime),
                zoneStr(r.startZoneOffset), buildSource(r.metadata), r.energy.inKilocalories, "kcal", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    // CyclingPedalingCadenceRecord carries per-instant samples like PowerRecord.
    // Mapped to SeriesType.cadence on the backend.
    private fun convertCyclingCadence(records: List<CyclingPedalingCadenceRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = mutableListOf<UnifiedRecord>()
        for (r in records) {
            val parentId = r.metadata.id
            val source = buildSource(r.metadata)
            val zo = zoneStr(r.startZoneOffset)
            for ((idx, sample) in r.samples.withIndex()) {
                val ts = sample.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
                val iso = instantToIso(sample.time)
                unified.add(UnifiedRecord("$parentId-c$idx", "CYCLING_PEDALING_CADENCE", iso, iso, zo, source,
                    sample.revolutionsPerMinute, "rpm", parentId, null))
            }
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertRespiratoryRate(records: List<RespiratoryRateRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "RESPIRATORY_RATE", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.rate, "breaths/min", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    private fun convertVo2Max(records: List<Vo2MaxRecord>): ProviderReadResult {
        var maxTs: Long? = null
        val unified = records.map { r ->
            val ts = r.time.toEpochMilli(); if (maxTs == null || ts > maxTs!!) maxTs = ts
            val iso = instantToIso(r.time)
            UnifiedRecord(r.metadata.id, "VO2_MAX", iso, iso, zoneStr(r.zoneOffset),
                buildSource(r.metadata), r.vo2MillilitersPerMinuteKilogram, "mL/kg/min", null, null)
        }
        return ProviderReadResult(UnifiedHealthData(records = unified), maxTs)
    }

    // -----------------------------------------------------------------------
    // Workouts
    // -----------------------------------------------------------------------

    private suspend fun readWorkouts(
        client: HealthConnectClient,
        sinceTimestamp: Long?,
        limit: Int,
        ascending: Boolean = true,
        olderThanTimestamp: Long? = null
    ): ProviderReadResult {
        val timeFilter = when {
            !ascending && olderThanTimestamp != null ->
                TimeRangeFilter.before(Instant.ofEpochMilli(olderThanTimestamp))
            sinceTimestamp != null ->
                TimeRangeFilter.after(Instant.ofEpochMilli(sinceTimestamp + 1))
            else ->
                TimeRangeFilter.before(Instant.now())
        }

        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = ExerciseSessionRecord::class,
                timeRangeFilter = timeFilter,
                ascendingOrder = ascending,
                pageSize = limit
            )
        )
        if (response.records.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)

        val (plausibleRecords, rejectedCount) = filterRecordsWithImplausibleTimestamps("workout", response.records)
        if (plausibleRecords.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)

        return convertWorkoutRecords(client, plausibleRecords, ascending)
    }

    private suspend fun convertWorkoutRecords(
        client: HealthConnectClient,
        plausibleRecords: List<ExerciseSessionRecord>,
        ascending: Boolean,
    ): ProviderReadResult {
        var maxTs: Long? = null
        val sideQueryBudget = intArrayOf(WORKOUT_SIDE_QUERIES_PER_PAGE)
        val workouts = plausibleRecords.map { r ->
            val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
            val source = buildSource(r.metadata)
            val zo = zoneStr(r.startZoneOffset)
            val duration = java.time.Duration.between(r.startTime, r.endTime).seconds.toDouble()

            val values = mutableListOf<Map<String, Any>>(
                mapOf("type" to "duration", "value" to duration, "unit" to "s")
            )

            // Side-query the linked time-series records bounded to this
            // exercise session so the backend receives aggregate
            // heart-rate / power / speed / distance / calorie metrics for
            // the workout. Prior to this change ``readWorkouts`` left
            // ``samples = null`` and ``values`` only contained the
            // duration, so ``workout_details`` rows landed completely
            // empty for every HC-sourced workout. See Bug 1 in the
            // Peloton upstream issue for details.
            attachLinkedWorkoutMetrics(client, r, values, sideQueryBudget)

            val segments = r.segments.map { seg ->
                mapOf<String, Any?>(
                    "startDate" to instantToIso(seg.startTime),
                    "endDate" to instantToIso(seg.endTime),
                    "type" to mapSegmentType(seg.segmentType),
                    "repetitions" to seg.repetitions
                )
            }

            val laps = r.laps.map { lap ->
                mapOf<String, Any?>(
                    "startDate" to instantToIso(lap.startTime),
                    "endDate" to instantToIso(lap.endTime),
                    "distanceM" to lap.length?.inMeters
                )
            }

            val route: List<Map<String, Any?>>? = try {
                val routeResult = r.exerciseRouteResult
                if (routeResult is ExerciseRouteResult.Data) {
                    routeResult.exerciseRoute.route.map { loc ->
                        mapOf<String, Any?>(
                            "timestamp" to instantToIso(loc.time),
                            "latitude" to loc.latitude,
                            "longitude" to loc.longitude,
                            "altitudeM" to loc.altitude?.inMeters,
                            "horizontalAccuracyM" to loc.horizontalAccuracy?.inMeters,
                            "verticalAccuracyM" to loc.verticalAccuracy?.inMeters
                        )
                    }
                } else null
            } catch (_: Exception) { null }

            UnifiedWorkout(
                id = r.metadata.id,
                parentId = null,
                type = mapExerciseType(r.exerciseType),
                startDate = instantToIso(r.startTime),
                endDate = instantToIso(r.endTime),
                zoneOffset = zo,
                source = source,
                title = r.title,
                notes = r.notes,
                values = values.ifEmpty { null },
                segments = segments.ifEmpty { null },
                laps = laps.ifEmpty { null },
                route = route?.ifEmpty { null },
                samples = null,
                metadata = if (r.exerciseRouteResult is ExerciseRouteResult.Data) mapOf("hasRoute" to true) else null
            )
        }

        val minTs = if (!ascending && plausibleRecords.isNotEmpty()) {
            plausibleRecords.last().endTime.toEpochMilli()
        } else null

        return ProviderReadResult(UnifiedHealthData(workouts = workouts), maxTs, minTs)
    }

    /**
     * For an ``ExerciseSessionRecord``, issue bounded ``readRecords<T>``
     * calls for each linked time-series type HC supports for workouts —
     * HeartRate, Power, Speed, TotalCaloriesBurned, Distance — and emit
     * aggregate ``WorkoutStatistic``-shaped entries into ``values``. The
     * keys mirror [WorkoutStatisticType] on the backend so the existing
     * ``_extract_metrics_from_workout_stats`` pipeline picks them up
     * without any backend change.
     *
     * Every side-query is wrapped so a missing permission or empty result
     * for one type never aborts the workout itself. A missing permission
     * is remembered for the rest of this connection. A rate-limit pauses
     * every remaining side-query so the quota is left for the actual
     * record reads and uploads.
     */
    private suspend fun attachLinkedWorkoutMetrics(
        client: HealthConnectClient,
        session: ExerciseSessionRecord,
        values: MutableList<Map<String, Any>>,
        sideQueryBudget: IntArray,
    ) {
        if (System.currentTimeMillis() < workoutMetricsPausedUntilMs) return
        if (sideQueryBudget[0] <= 0) return

        val window = TimeRangeFilter.between(session.startTime, session.endTime)
        val sessionPackage = session.metadata.dataOrigin.packageName
        fun sameWriter(meta: Metadata): Boolean =
            sessionPackage.isNotEmpty() && meta.dataOrigin.packageName == sessionPackage

        suspend fun <T : Record> readMetric(
            key: String,
            recordType: KClass<T>,
            label: String,
            consume: (List<T>) -> Unit,
        ) {
            if (key in deniedWorkoutMetrics) return
            if (System.currentTimeMillis() < workoutMetricsPausedUntilMs) return
            if (sideQueryBudget[0] <= 0) return
            sideQueryBudget[0]--
            try {
                val response = client.readRecords(
                    ReadRecordsRequest(recordType = recordType, timeRangeFilter = window)
                )
                consume(response.records)
            } catch (e: Exception) {
                when {
                    e is SecurityException -> {
                        if (deniedWorkoutMetrics.add(key)) {
                            logger("readWorkouts: skipping $label aggregates (missing permission): ${e.message}")
                        }
                    }
                    isHealthConnectQuotaExceeded(e) -> {
                        workoutMetricsPausedUntilMs =
                            System.currentTimeMillis() + WORKOUT_METRICS_COOLDOWN_MS
                        logger("readWorkouts: pausing session aggregates for 15 min — Health Connect rate limit")
                    }
                    else -> logger("readWorkouts: skipping $label aggregates: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }

        readMetric("heartRate", HeartRateRecord::class, "HeartRate") { records ->
            val samples = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .flatMap { it.samples }
            if (samples.isNotEmpty()) {
                val minBpm = samples.minOf { it.beatsPerMinute }.toDouble()
                val maxBpm = samples.maxOf { it.beatsPerMinute }.toDouble()
                val avgBpm = samples.sumOf { it.beatsPerMinute.toDouble() } / samples.size
                values += mapOf("type" to "minHeartRate", "value" to minBpm, "unit" to "bpm")
                values += mapOf("type" to "averageHeartRate", "value" to avgBpm, "unit" to "bpm")
                values += mapOf("type" to "maxHeartRate", "value" to maxBpm, "unit" to "bpm")
            }
        }

        // averageRunningPower: the backend keys on this name to populate
        // average_watts for any workout type, not just running.
        readMetric("power", PowerRecord::class, "Power") { records ->
            val samples = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .flatMap { it.samples }
            if (samples.isNotEmpty()) {
                val avgW = samples.sumOf { it.power.inWatts } / samples.size
                values += mapOf("type" to "averageRunningPower", "value" to avgW, "unit" to "W")
            }
        }

        readMetric("speed", SpeedRecord::class, "Speed") { records ->
            val samples = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .flatMap { it.samples }
            if (samples.isNotEmpty()) {
                val avg = samples.sumOf { it.speed.inMetersPerSecond } / samples.size
                val max = samples.maxOf { it.speed.inMetersPerSecond }
                values += mapOf("type" to "averageSpeed", "value" to avg, "unit" to "m/s")
                values += mapOf("type" to "maxSpeed", "value" to max, "unit" to "m/s")
            }
        }

        readMetric("distance", DistanceRecord::class, "Distance") { records ->
            val totalM = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .sumOf { it.distance.inMeters }
            if (totalM > 0) {
                values += mapOf("type" to "distance", "value" to totalM, "unit" to "m")
            }
        }

        readMetric("totalCalories", TotalCaloriesBurnedRecord::class, "TotalCalories") { records ->
            val totalKcal = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .sumOf { it.energy.inKilocalories }
            if (totalKcal > 0) {
                values += mapOf("type" to "totalCalories", "value" to totalKcal, "unit" to "kcal")
            }
        }

        readMetric("cadence", CyclingPedalingCadenceRecord::class, "Cadence") { records ->
            val samples = records
                .filter { sessionPackage.isEmpty() || sameWriter(it.metadata) }
                .flatMap { it.samples }
            if (samples.isNotEmpty()) {
                val avgRpm = samples.sumOf { it.revolutionsPerMinute } / samples.size
                values += mapOf("type" to "meanCadence", "value" to avgRpm, "unit" to "rpm")
            }
        }
    }

    private fun isHealthConnectQuotaExceeded(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            val message = current.message.orEmpty()
            if (message.contains("Rate limited", ignoreCase = true) ||
                message.contains("quota", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun mapSegmentType(type: Int): String = when (type) {
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_RUNNING -> "running"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_WALKING -> "walking"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_STRETCHING -> "stretching"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_OPEN_WATER,
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_POOL -> "swimming"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_BIKING -> "cycling"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_BENCH_PRESS -> "bench_press"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_SQUAT -> "squat"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_DEADLIFT -> "deadlift"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_PLANK -> "plank"
        ExerciseSegment.EXERCISE_SEGMENT_TYPE_REST -> "rest"
        else -> "other_$type"
    }

    private fun mapExerciseType(type: Int): String = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON -> "BADMINTON"
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL -> "BASEBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "BASKETBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "CYCLING"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "CYCLING_STATIONARY"
        ExerciseSessionRecord.EXERCISE_TYPE_BOOT_CAMP -> "BOOT_CAMP"
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING -> "BOXING"
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "CALISTHENICS"
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET -> "CRICKET"
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "DANCING"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "ELLIPTICAL"
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS -> "EXERCISE_CLASS"
        ExerciseSessionRecord.EXERCISE_TYPE_FENCING -> "FENCING"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN -> "FOOTBALL_AMERICAN"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN -> "FOOTBALL_AUSTRALIAN"
        ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC -> "FRISBEE_DISC"
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF -> "GOLF"
        ExerciseSessionRecord.EXERCISE_TYPE_GUIDED_BREATHING -> "GUIDED_BREATHING"
        ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS -> "GYMNASTICS"
        ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL -> "HANDBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "HIIT"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "HIKING"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY -> "ICE_HOCKEY"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING -> "ICE_SKATING"
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "MARTIAL_ARTS"
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING -> "PADDLING"
        ExerciseSessionRecord.EXERCISE_TYPE_PARAGLIDING -> "PARAGLIDING"
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "PILATES"
        ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL -> "RACQUETBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING -> "ROCK_CLIMBING"
        ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY -> "ROLLER_HOCKEY"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING -> "ROWING"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "ROWING_MACHINE"
        ExerciseSessionRecord.EXERCISE_TYPE_RUGBY -> "RUGBY"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "RUNNING"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "RUNNING_TREADMILL"
        ExerciseSessionRecord.EXERCISE_TYPE_SAILING -> "SAILING"
        ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING -> "SCUBA_DIVING"
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING -> "SKATING"
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING -> "SKIING"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING -> "SNOWBOARDING"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING -> "SNOWSHOEING"
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "SOCCER"
        ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL -> "SOFTBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_SQUASH -> "SQUASH"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "STAIR_CLIMBING"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "STAIR_CLIMBING_MACHINE"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "STRENGTH_TRAINING"
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "STRETCHING"
        ExerciseSessionRecord.EXERCISE_TYPE_SURFING -> "SURFING"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "SWIMMING_OPEN_WATER"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "SWIMMING_POOL"
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS -> "TABLE_TENNIS"
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "TENNIS"
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL -> "VOLLEYBALL"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "WALKING"
        ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO -> "WATER_POLO"
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "WEIGHTLIFTING"
        ExerciseSessionRecord.EXERCISE_TYPE_WHEELCHAIR -> "WHEELCHAIR"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "YOGA"
        ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT -> "OTHER"
        else -> "UNKNOWN_$type"
    }

    // -----------------------------------------------------------------------
    // Sleep
    // -----------------------------------------------------------------------

    private suspend fun readSleep(
        client: HealthConnectClient,
        sinceTimestamp: Long?,
        limit: Int,
        ascending: Boolean = true,
        olderThanTimestamp: Long? = null
    ): ProviderReadResult {
        val timeFilter = when {
            !ascending && olderThanTimestamp != null ->
                TimeRangeFilter.before(Instant.ofEpochMilli(olderThanTimestamp))
            sinceTimestamp != null ->
                TimeRangeFilter.after(Instant.ofEpochMilli(sinceTimestamp + 1))
            else ->
                TimeRangeFilter.before(Instant.now())
        }

        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = SleepSessionRecord::class,
                timeRangeFilter = timeFilter,
                ascendingOrder = ascending,
                pageSize = limit
            )
        )
        if (response.records.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)

        val (plausibleRecords, rejectedCount) = filterRecordsWithImplausibleTimestamps("sleep", response.records)
        if (plausibleRecords.isEmpty()) return ProviderReadResult(UnifiedHealthData(), null, null)

        return convertSleepRecords(plausibleRecords, ascending)
    }

    private fun convertSleepRecords(
        plausibleRecords: List<SleepSessionRecord>,
        ascending: Boolean,
    ): ProviderReadResult {
        var maxTs: Long? = null
        val sleepEntries = mutableListOf<UnifiedSleep>()

        for (r in plausibleRecords) {
            try {
                val end = r.endTime.toEpochMilli(); if (maxTs == null || end > maxTs!!) maxTs = end
                val source = buildSource(r.metadata)
                val zo = zoneStr(r.startZoneOffset)
                val parentId = r.metadata.id

                val stages = try { r.stages } catch (e: Exception) {
                    logger("  Failed to read stages for $parentId: ${e.message}")
                    emptyList()
                }

                if (stages.isEmpty()) {
                    sleepEntries.add(UnifiedSleep(
                        parentId, null, "sleeping",
                        instantToIso(r.startTime), instantToIso(r.endTime),
                        zo, source, null, null
                    ))
                } else {
                    for ((idx, stage) in stages.withIndex()) {
                        sleepEntries.add(UnifiedSleep(
                            id = "$parentId-s$idx",
                            parentId = parentId,
                            stage = mapSleepStage(stage.stage),
                            startDate = instantToIso(stage.startTime),
                            endDate = instantToIso(stage.endTime),
                            zoneOffset = zo,
                            source = source,
                            values = null,
                            metadata = null
                        ))
                    }
                }
            } catch (e: Exception) {
                logger("  Failed to process sleep session: ${e.message}")
            }
        }

        val minTs = if (!ascending && plausibleRecords.isNotEmpty()) {
            plausibleRecords.last().endTime.toEpochMilli()
        } else null

        return ProviderReadResult(UnifiedHealthData(sleep = sleepEntries), maxTs, minTs)
    }

    private fun mapSleepStage(stage: Int): String = when (stage) {
        SleepSessionRecord.STAGE_TYPE_AWAKE -> "awake"
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> "in_bed"
        SleepSessionRecord.STAGE_TYPE_SLEEPING -> "sleeping"
        SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
        SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
        SleepSessionRecord.STAGE_TYPE_REM -> "rem"
        else -> "unknown"
    }

    // -----------------------------------------------------------------------
    // Type mapping
    // -----------------------------------------------------------------------

    private fun mapToRecordClass(typeId: String): KClass<out Record>? = when (typeId) {
        "steps" -> StepsRecord::class
        "heartRate" -> HeartRateRecord::class
        "restingHeartRate" -> RestingHeartRateRecord::class
        "heartRateVariabilitySDNN" -> HeartRateVariabilityRmssdRecord::class
        "oxygenSaturation" -> OxygenSaturationRecord::class
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> BloodPressureRecord::class
        "bloodGlucose" -> BloodGlucoseRecord::class
        "activeEnergy" -> ActiveCaloriesBurnedRecord::class
        "basalEnergy" -> BasalMetabolicRateRecord::class
        "bodyTemperature" -> BodyTemperatureRecord::class
        "bodyMass" -> WeightRecord::class
        "height" -> HeightRecord::class
        "bodyFatPercentage" -> BodyFatRecord::class
        "leanBodyMass" -> LeanBodyMassRecord::class
        "flightsClimbed" -> FloorsClimbedRecord::class
        "distanceWalkingRunning" -> DistanceRecord::class
        "water", "dietaryWater" -> HydrationRecord::class
        in NutritionPayload.trackedTypeIds -> NutritionRecord::class
        "vo2Max" -> Vo2MaxRecord::class
        "respiratoryRate" -> RespiratoryRateRecord::class
        "distanceCycling" -> DistanceRecord::class
        // Time-series metrics written by third-party HC exporters (Peloton,
        // Strava, Zwift, cycling computers, ...). These were previously
        // absent from the read-type set, so the SDK never requested them
        // even when HC had the data and the app had asked for them.
        "power", "cyclingPower", "runningPower" -> PowerRecord::class
        "speed", "cyclingSpeed", "runningSpeed" -> SpeedRecord::class
        "totalCaloriesBurned", "totalEnergy" -> TotalCaloriesBurnedRecord::class
        "cyclingPedalingCadence", "cyclingCadence" -> CyclingPedalingCadenceRecord::class
        "menstrualFlow" -> MenstruationFlowRecord::class
        "menstrualPeriod" -> MenstruationPeriodRecord::class
        "intermenstrualBleeding" -> IntermenstrualBleedingRecord::class
        "cervicalMucusQuality" -> CervicalMucusRecord::class
        "ovulationTestResult" -> OvulationTestRecord::class
        "sexualActivity" -> SexualActivityRecord::class
        "basalBodyTemperature" -> BasalBodyTemperatureRecord::class
        "workout" -> ExerciseSessionRecord::class
        "sleep" -> SleepSessionRecord::class
        else -> null
    }

    private companion object {
        /** Matches the periodic sync interval so the next run can retry aggregates. */
        private const val WORKOUT_METRICS_COOLDOWN_MS = 15L * 60L * 1000L

        /** Caps per-session side-queries so one workout page cannot exhaust the quota. */
        private const val WORKOUT_SIDE_QUERIES_PER_PAGE = 24

        private const val DELETION_READ_PAGE_SIZE = 5000
        private const val HISTORY_LIMIT_MS = 30 * 86_400_000L

        /** A day check that needs more change pages than this is resent instead. */
        private const val DELETION_CHANGE_PAGES = 20
    }
}
