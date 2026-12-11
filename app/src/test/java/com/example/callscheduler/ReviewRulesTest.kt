package com.example.callscheduler

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ReviewRulesTest {
    @Test fun optInRequired() { assertFalse(ReviewRules.mayStartMonitoringAtBoot(false, true, 36, 34)) }
    @Test fun keyRequired() { assertFalse(ReviewRules.mayStartMonitoringAtBoot(true, false, 36, 34)) }
    @Test fun legacyTargetCanRequestBootStart() { assertTrue(ReviewRules.mayStartMonitoringAtBoot(true, true, 36, 34)) }
    @Test fun newTargetDoesNotRequestRestrictedService() { assertFalse(ReviewRules.mayStartMonitoringAtBoot(true, true, 36, 35)) }
    @Test fun validExplicitTime() {
        assertEquals(Instant.parse("2026-12-13T05:00:00Z").toEpochMilli(),
            ReviewRules.parseStart("2026-12-13 14:00", ZoneId.of("Asia/Seoul")))
    }
    @Test fun invalidOrUnspecifiedTimeRemainsUnknown() {
        assertNull(ReviewRules.parseStart("", ZoneId.of("Asia/Seoul")))
        assertNull(ReviewRules.parseStart("2026-02-30 14:00", ZoneId.of("Asia/Seoul")))
    }
    @Test fun noCalendarStartAndReversedRangeAreRejected() {
        assertNotNull(ReviewRules.eventTimeError(null, null))
        assertNotNull(ReviewRules.eventTimeError(100, 90))
        assertNull(ReviewRules.eventTimeError(100, null))
        assertNull(ReviewRules.eventTimeError(100, 101))
    }
}
