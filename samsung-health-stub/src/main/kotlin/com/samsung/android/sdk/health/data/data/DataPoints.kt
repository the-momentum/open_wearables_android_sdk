package com.samsung.android.sdk.health.data.data

import android.os.Parcel
import android.os.Parcelable
import com.samsung.android.sdk.health.data.stub
import java.time.Instant
import java.time.ZoneOffset

interface DataPoint : Parcelable

class HealthDataPoint private constructor() : DataPoint {
    val uid: String get() = stub()
    val dataSource: DataSource? get() = stub()
    val startTime: Instant get() = stub()
    val endTime: Instant? get() = stub()
    val zoneOffset: ZoneOffset? get() = stub()
    override fun describeContents(): Int = stub()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = stub()
}

class DataSource private constructor() {
    val appId: String get() = stub()
    val deviceId: String get() = stub()
}

enum class ChangeType { UPSERT, DELETE }

class Change<T : DataPoint?> private constructor() : Parcelable {
    val changeType: ChangeType get() = stub()
    val upsertDataPoint: T get() = stub()
    val deleteDataUid: String? get() = stub()
    override fun describeContents(): Int = stub()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = stub()
}

class AggregatedData<T : Any> private constructor() : Parcelable {
    override fun describeContents(): Int = stub()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = stub()
}

class Field<T> private constructor()
