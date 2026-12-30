package com.openwearables.consumer

import android.app.Application
import com.openwearables.health.sdk.OpenWearablesHealthSDK

/** Not meant to run: CI builds it to check that the published SDK works in an app's release build. */
class ConsumerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        OpenWearablesHealthSDK.initialize(this)
    }
}
