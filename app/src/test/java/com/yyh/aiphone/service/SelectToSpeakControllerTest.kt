package com.yyh.aiphone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectToSpeakControllerTest {

    private val sst = SelectToSpeakController.component

    @Test
    fun `component points at the system select to speak service`() {
        assertEquals(
            "com.google.android.marvin.talkback/" +
                "com.google.android.accessibility.selecttospeak.SelectToSpeakService",
            sst,
        )
    }

    @Test
    fun `component matches enabled services case insensitively`() {
        val list = "com.yyh.aiphone/.service.TriggerAccessibilityService:" +
            "COM.GOOGLE.ANDROID.MARVIN.TALKBACK/" +
            "COM.GOOGLE.ANDROID.ACCESSIBILITY.SELECTTOSPEAK.SELECTTOSPEAKSERVICE"

        assertTrue(SelectToSpeakController.isComponentEnabled(list, sst))
        assertFalse(
            SelectToSpeakController.isComponentEnabled(
                "com.yyh.aiphone/.service.TriggerAccessibilityService",
                sst,
            ),
        )
    }

    @Test
    fun `relative class names expand to the package`() {
        assertTrue(
            SelectToSpeakController.isComponentEnabled(
                "com.example/.MainService",
                "com.example/com.example.MainService",
            ),
        )
        assertFalse(
            SelectToSpeakController.isComponentEnabled(
                "com.example/.MainService",
                "com.example/com.example.OtherService",
            ),
        )
    }

    @Test
    fun `does not match partial class names`() {
        assertFalse(
            SelectToSpeakController.isComponentEnabled(
                "com.google.android.marvin.talkback/" +
                    "com.google.android.accessibility.selecttospeak.OtherService",
                sst,
            ),
        )
    }

    @Test
    fun `append preserves existing order and whitespace entries`() {
        val current = " com.yyh.aiphone/.service.TriggerAccessibilityService : " +
            "com.example/.Other "

        val updated = SelectToSpeakController.appendComponent(current, sst)

        assertEquals(
            "com.yyh.aiphone/.service.TriggerAccessibilityService:com.example/.Other:$sst",
            updated,
        )
    }

    @Test
    fun `append does not duplicate an already enabled component`() {
        val current = "com.example/.Other:$sst"

        assertEquals(
            "com.example/.Other:$sst",
            SelectToSpeakController.appendComponent(current, sst),
        )
    }

    @Test
    fun `append handles a null or empty list`() {
        assertEquals(sst, SelectToSpeakController.appendComponent(null, sst))
        assertEquals(sst, SelectToSpeakController.appendComponent("   ", sst))
    }

    @Test
    fun `canonical component rejects malformed values`() {
        assertEquals(null, SelectToSpeakController.canonicalComponent(""))
        assertEquals(null, SelectToSpeakController.canonicalComponent("no-slash"))
        assertEquals(null, SelectToSpeakController.canonicalComponent("com.example/"))
        assertEquals(null, SelectToSpeakController.canonicalComponent("/Service"))
    }
}
