package com.openwearables.health.sdk

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Span of one tracked type the server already holds, trimmed by [SyncDefaults.RESTORE_OVERLAP_MS]
 * at both ends. A full export reads down to [heldUntil], then carries on from [heldFrom].
 */
@Serializable
data class RestoreWindow(val heldFrom: Long, val heldUntil: Long)

/** Reads the backend's `sync/status` into the spans a full export after sign-in can skip. */
internal object SyncRestore {

    private data class HeldType(
        val sdkTypes: Set<String>,
        val historicalSyncCompleted: Boolean?,
        val start: Long,
        val end: Long,
    )

    /**
     * Per tracked type, the span to skip. A type left out exports in full: the server holds
     * none of it, or the server is too old to name the SDK's types (`sdkTypes`).
     */
    fun windows(statusJson: String, trackedTypes: Collection<String>, overlapMs: Long): Map<String, RestoreWindow> {
        val held = parse(statusJson)
        return trackedTypes.mapNotNull { type -> windowFor(recordTypes(type), held, overlapMs)?.let { type to it } }
            .toMap()
    }

    private fun windowFor(names: Set<String>, held: List<HeldType>, overlapMs: Long): RestoreWindow? {
        val matched = held.filter { entry -> entry.sdkTypes.any(names::contains) }
        if (matched.isEmpty()) return null
        // Fed by other tracked types too: its span may reach past this type's own unless the export finished.
        if (matched.any { !names.containsAll(it.sdkTypes) && it.historicalSyncCompleted != true }) return null
        val from = matched.maxOf { it.start } + overlapMs
        val until = matched.minOf { it.end } - overlapMs
        return if (from < until) RestoreWindow(from, until) else null
    }

    private fun parse(statusJson: String): List<HeldType> {
        val dataTypes = Json.parseToJsonElement(statusJson).jsonObject["dataTypes"]?.jsonArray ?: return emptyList()
        return dataTypes.mapNotNull { element ->
            val entry = element.jsonObject
            val sdkTypes = entry["sdkTypes"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: return@mapNotNull null
            val covered = entry["coveredRange"] as? JsonObject ?: return@mapNotNull null
            val coveredStart = epochMs(covered, "startDate") ?: return@mapNotNull null
            val exportedStart = (entry["exportedRange"] as? JsonObject)?.let { epochMs(it, "startDate") }
            HeldType(
                sdkTypes = sdkTypes.toSet(),
                historicalSyncCompleted = entry["historicalSyncCompleted"]?.jsonPrimitive?.booleanOrNull,
                // The latest export may not have got as far back as older data reaches.
                start = maxOf(coveredStart, exportedStart ?: coveredStart),
                end = epochMs(covered, "endDate") ?: return@mapNotNull null,
            )
        }
    }

    private fun epochMs(range: JsonObject, key: String): Long? =
        range[key]?.jsonPrimitive?.contentOrNull?.let { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }

    /**
     * Record types a tracked type uploads, as `sdkTypes` names them. One read stream per tracked
     * type, exported newest first, so any name it emits stands for the whole stream.
     */
    fun recordTypes(typeId: String): Set<String> = when (typeId) {
        "steps" -> setOf("STEP_COUNT")
        "heartRate" -> setOf("HEART_RATE")
        "restingHeartRate" -> setOf("RESTING_HEART_RATE")
        "heartRateVariabilitySDNN" -> setOf("HEART_RATE_VARIABILITY")
        "oxygenSaturation" -> setOf("OXYGEN_SATURATION")
        "bloodPressure", "bloodPressureSystolic", "bloodPressureDiastolic" -> setOf("BLOOD_PRESSURE_SYSTOLIC")
        "bloodGlucose" -> setOf("BLOOD_GLUCOSE")
        "activeEnergy" -> setOf("ACTIVE_CALORIES_BURNED")
        "basalEnergy" -> setOf("BASAL_METABOLIC_RATE")
        "bodyTemperature" -> setOf("BODY_TEMPERATURE")
        "bodyMass" -> setOf("WEIGHT")
        "height" -> setOf("HEIGHT")
        "bodyFatPercentage" -> setOf("BODY_FAT")
        "leanBodyMass" -> setOf("LEAN_BODY_MASS")
        "bmi" -> setOf("BMI")
        "flightsClimbed" -> setOf("FLOORS_CLIMBED")
        "distanceWalkingRunning", "distanceCycling" -> setOf("DISTANCE")
        "water", "dietaryWater" -> setOf("HYDRATION")
        in NutritionPayload.trackedTypeIds -> setOf(NutritionPayload.FOOD)
        "vo2Max" -> setOf("VO2_MAX")
        "respiratoryRate" -> setOf("RESPIRATORY_RATE")
        "power", "cyclingPower", "runningPower" -> setOf("POWER")
        "speed", "cyclingSpeed", "runningSpeed" -> setOf("SPEED")
        "totalCaloriesBurned", "totalEnergy" -> setOf("TOTAL_CALORIES_BURNED")
        "cyclingPedalingCadence", "cyclingCadence" -> setOf("CYCLING_PEDALING_CADENCE")
        "menstrualFlow" -> setOf("MENSTRUAL_FLOW")
        "menstrualPeriod" -> setOf("MENSTRUAL_PERIOD")
        "intermenstrualBleeding" -> setOf("INTERMENSTRUAL_BLEEDING")
        "cervicalMucusQuality" -> setOf("CERVICAL_MUCUS")
        "ovulationTestResult" -> setOf("OVULATION_TEST")
        "sexualActivity" -> setOf("SEXUAL_ACTIVITY")
        "basalBodyTemperature" -> setOf("BASAL_BODY_TEMPERATURE")
        "workout" -> setOf("WORKOUT")
        "sleep" -> setOf("SLEEP")
        else -> emptySet()
    }
}
