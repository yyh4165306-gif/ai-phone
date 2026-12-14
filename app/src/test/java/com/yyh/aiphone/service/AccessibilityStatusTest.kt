package com.yyh.aiphone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityStatusTest {

    @Test
    fun `matches the full component name used by Samsung settings`() {
        assertTrue(
            AccessibilityStatus.containsService(
                "com.yyh.aiphone/com.yyh.aiphone.service.TriggerAccessibilityService",
                "com.yyh.aiphone",
            ),
        )
    }

    @Test
    fun `matches short component names and colon-separated lists`() {
        val raw = "com.google.android.marvin.talkback/.TalkBackService:" +
            "com.yyh.aiphone/.service.TriggerAccessibilityService"
        assertTrue(AccessibilityStatus.containsService(raw, "com.yyh.aiphone"))
    }

    @Test
    fun `does not match another package or a package-only entry`() {
        assertFalse(
            AccessibilityStatus.containsService(
                "com.yyh.aiphone.other/com.yyh.aiphone.other.Service",
                "com.yyh.aiphone",
            ),
        )
        assertFalse(AccessibilityStatus.containsService("com.yyh.aiphone", "com.yyh.aiphone"))
        assertFalse(AccessibilityStatus.containsService("", "com.yyh.aiphone"))
    }
}
