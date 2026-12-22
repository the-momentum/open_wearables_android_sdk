package com.openwearables.health.sdk

import kotlin.test.Test
import kotlin.test.assertEquals

class SamplePageTest {

    @Test
    fun testRecordsStopBeforeTheBudgetIsExceeded() {
        assertEquals(6, SamplePage.recordsWithin(List(2000) { 300 }, budget = 2000))
        assertEquals(3, SamplePage.recordsWithin(listOf(1, 1, 1), budget = 2000))
    }

    @Test
    fun testOneRecordLargerThanTheBudgetIsStillKept() {
        assertEquals(1, SamplePage.recordsWithin(listOf(5000, 1), budget = 2000))
    }

    @Test
    fun testPageSizeFollowsSamplesPerRecord() {
        assertEquals(6, SamplePage.pageSize(2000, samplesPerRecord = 300.0))
        assertEquals(2000, SamplePage.pageSize(2000, samplesPerRecord = 1.0))
        assertEquals(1, SamplePage.pageSize(10, samplesPerRecord = 300.0))
    }
}
