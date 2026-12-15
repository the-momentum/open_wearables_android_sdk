package com.samsung.android.sdk.health.data.response

import android.os.Parcel
import android.os.Parcelable
import com.samsung.android.sdk.health.data.stub

class DataResponse<T : Parcelable> private constructor() : Parcelable {
    val pageToken: String? get() = stub()
    val dataList: List<T> get() = stub()
    override fun describeContents(): Int = stub()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = stub()
}
