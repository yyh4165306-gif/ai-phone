package com.yyh.aiphone.ui.meeting

import org.junit.Assert.assertEquals
import org.junit.Test

class MeetingFormatTest {

    @Test
    fun formatsDurationsUnderOneHour() {
        assertEquals("00:00", formatMeetingDuration(0))
        assertEquals("00:09", formatMeetingDuration(9_999))
        assertEquals("01:01", formatMeetingDuration(61_000))
    }

    @Test
    fun formatsDurationsOverOneHour() {
        assertEquals("1:01:01", formatMeetingDuration(3_661_000))
    }

    @Test
    fun formatsFileSizes() {
        assertEquals("0 MB", formatMeetingSize(0))
        assertEquals("512 B", formatMeetingSize(512))
        assertEquals("1 KB", formatMeetingSize(1_024))
        assertEquals("1.5 MB", formatMeetingSize(1_572_864))
    }
}
