package com.openwearables.health.sdk

import com.samsung.android.sdk.health.data.data.Field
import com.samsung.android.sdk.health.data.request.DataTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Verifies Samsung Health [DataTypes.BLOOD_GLUCOSE] field contracts and
 * conversion of discrete (`GLUCOSE_LEVEL`) and CGM (`SERIES_DATA`) records.
 */
class SamsungBloodGlucoseTest {

    private val source = UnifiedSource(
        appId = "com.sinocare.ican",
        deviceId = "dev-1",
        deviceName = null,
        deviceManufacturer = "vivo",
        deviceModel = "V2302A",
        deviceType = "phone",
        recordingMethod = null,
    )

    private val rawSource = RawDataSource(appId = "com.sinocare.ican", deviceId = "dev-1")
    private val deviceInfo = DeviceInfo(
        deviceId = "dev-1",
        manufacturer = "vivo",
        model = "V2302A",
        name = "V2302A",
        brand = "vivo",
        product = "V2302A",
        osType = "Android",
        osVersion = "16",
        sdkVersion = 36,
        deviceType = "phone",
    )

    private fun record(
        uid: String,
        startTime: Long,
        endTime: Long? = startTime,
        zoneOffset: String? = "+08:00",
        fields: Map<String, Any?>,
    ) = HealthDataRecord(
        uid = uid,
        dataType = "BLOOD_GLUCOSE",
        startTime = startTime,
        endTime = endTime,
        zoneOffset = zoneOffset,
        dataSource = rawSource,
        device = deviceInfo,
        fields = fields,
    )

    @Test
    fun samsungBloodGlucoseFieldsExistAndLegacyLevelNameDoesNot() {
        val dataType = DataTypes.BLOOD_GLUCOSE
        assertNotNull(dataType.javaClass.getField("GLUCOSE_LEVEL").get(dataType) as? Field<*>)
        assertNotNull(dataType.javaClass.getField("SERIES_DATA").get(dataType) as? Field<*>)
        assertNotNull(dataType.javaClass.getField("MEAL_STATUS").get(dataType) as? Field<*>)
        assertNotNull(dataType.javaClass.getField("MEASUREMENT_TYPE").get(dataType) as? Field<*>)
        assertNotNull(dataType.javaClass.getField("SAMPLE_SOURCE_TYPE").get(dataType) as? Field<*>)

        assertFailsWith<NoSuchFieldException> {
            dataType.javaClass.getField("LEVEL")
        }
    }

    @Test
    fun discreteGlucoseLevelKeepsMmolValueWithoutDoubleConversion() {
        val raw = record(
            uid = "bg-discrete-1",
            startTime = 1796678236000L,
            fields = mapOf(
                "GLUCOSE_LEVEL" to 5.6f,
                "MEAL_STATUS" to "FASTING",
                "MEASUREMENT_TYPE" to "WHOLE_BLOOD",
                "SAMPLE_SOURCE_TYPE" to "CAPILLARY",
            ),
        )

        val records = convertSamsungBloodGlucose(
            raw = raw,
            startDate = "2026-12-08T05:17:16Z",
            endDate = "2026-12-08T05:17:16Z",
            zoneOffset = "+08:00",
            source = source,
        )

        assertNotNull(records)
        assertEquals(1, records.size)
        val rec = records[0]
        assertEquals("bg-discrete-1", rec.id)
        assertEquals("BLOOD_GLUCOSE", rec.type)
        assertEquals(5.6, rec.value)
        assertEquals("mmol/L", rec.unit)
        assertNull(rec.parentId)
        assertEquals("FASTING", rec.metadata?.get("mealStatus"))
        assertEquals("WHOLE_BLOOD", rec.metadata?.get("measurementType"))
        assertEquals("CAPILLARY", rec.metadata?.get("sampleSourceType"))
    }

    @Test
    fun cgmSeriesDataExpandsIntoPerSampleRecords() {
        val t1 = 1796678236000L
        val t2 = 1796678416000L
        val raw = record(
            uid = "bg-cgm-batch-1",
            startTime = t1,
            endTime = t2,
            fields = mapOf(
                "GLUCOSE_LEVEL" to 6.6f,
                "MEAL_STATUS" to "GENERAL",
                "SERIES_DATA" to listOf(
                    mapOf("glucose" to 6.6, "timestampMs" to t1),
                    mapOf("glucose" to 6.4, "timestampMs" to t2),
                ),
            ),
        )

        val records = convertSamsungBloodGlucose(
            raw = raw,
            startDate = UnifiedTimestamp.fromEpochMs(t1),
            endDate = UnifiedTimestamp.fromEpochMs(t2),
            zoneOffset = "+08:00",
            source = source,
        )

        assertNotNull(records)
        assertEquals(2, records.size)
        assertEquals("bg-cgm-batch-1-$t1", records[0].id)
        assertEquals(6.6, records[0].value)
        assertEquals("mmol/L", records[0].unit)
        assertEquals("bg-cgm-batch-1", records[0].parentId)
        assertEquals(UnifiedTimestamp.fromEpochMs(t1), records[0].startDate)
        assertEquals("GENERAL", records[0].metadata?.get("mealStatus"))

        assertEquals("bg-cgm-batch-1-$t2", records[1].id)
        assertEquals(6.4, records[1].value)
        assertEquals(UnifiedTimestamp.fromEpochMs(t2), records[1].startDate)
    }

    @Test
    fun invalidOrMissingGlucoseValuesAreDropped() {
        val missing = record(
            uid = "bg-empty",
            startTime = 1796678236000L,
            zoneOffset = null,
            fields = mapOf("MEAL_STATUS" to "GENERAL"),
        )
        assertNull(
            convertSamsungBloodGlucose(missing, "2026-12-08T05:17:16Z", "2026-12-08T05:17:16Z", null, source)
        )

        val zeroAndNan = record(
            uid = "bg-invalid",
            startTime = 1796678236000L,
            zoneOffset = null,
            fields = mapOf(
                "SERIES_DATA" to listOf(
                    mapOf("glucose" to 0.0, "timestampMs" to 1796678236000L),
                    mapOf("glucose" to Double.NaN, "timestampMs" to 1796678416000L),
                ),
                "GLUCOSE_LEVEL" to -1.0f,
            ),
        )
        assertNull(
            convertSamsungBloodGlucose(zeroAndNan, "2026-12-08T05:17:16Z", "2026-12-08T05:17:16Z", null, source)
        )
    }
}
