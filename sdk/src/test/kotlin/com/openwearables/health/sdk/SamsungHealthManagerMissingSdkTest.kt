package com.openwearables.health.sdk

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Samsung can be the selected provider in an app without the AAR: it was stored earlier,
 * or neither store is available. No call may reach Samsung classes then.
 */
class SamsungHealthManagerMissingSdkTest {

    private val types = listOf("steps", "heartRate", "activeEnergy", "dietaryEnergyConsumed")
    private val manager = SamsungHealthManager(mockk<Context>(relaxed = true), null, DefaultDispatcherProvider()) {}

    @BeforeTest
    fun removeSamsungSdk() {
        mockkObject(SamsungHealthSdk)
        every { SamsungHealthSdk.isPresent } returns false
    }

    @AfterTest
    fun restoreSamsungSdk() {
        unmockkObject(SamsungHealthSdk)
    }

    @Test
    fun tracksNoTypes() {
        manager.setTrackedTypes(types)
        assertEquals(emptySet(), manager.getTrackedTypes())
    }

    @Test
    fun authorizationIsDenied() = runTest {
        assertFalse(manager.requestAuthorization(types))
    }

    @Test
    fun tracksNoChanges() {
        types.forEach { assertFalse(manager.canTrackChanges(it), it) }
    }
}
