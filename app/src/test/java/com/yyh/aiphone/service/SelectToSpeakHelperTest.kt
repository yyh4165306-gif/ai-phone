package com.yyh.aiphone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectToSpeakHelperTest {

    @Test
    fun matchesGoogleTalkBackAndSelectToSpeakServices() {
        assertTrue(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService",
            ),
        )
        assertTrue(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.google.android.marvin.talkback/" +
                    "com.google.android.marvin.talkback.SelectToSpeakService",
            ),
        )
    }

    @Test
    fun matchesSelectToSpeakMarkersCaseInsensitively() {
        assertTrue(SelectToSpeakHelper.isSelectToSpeak("com.example/.SelectToSpeakService"))
        assertTrue(SelectToSpeakHelper.isSelectToSpeak("com.example/.Select_To_Speak_Service"))
        assertTrue(SelectToSpeakHelper.isSelectToSpeak("com.example/.Select-To-Speak-Service"))
        assertTrue(SelectToSpeakHelper.isSelectToSpeak("com.example/.Select to Speak Service"))
    }

    @Test
    fun matchesSamsungAccessibilitySelectSpeakOrTalkBackClasses() {
        assertTrue(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.samsung.accessibility/" +
                    "com.samsung.accessibility.selecttospeak.SelectToSpeakService",
            ),
        )
        assertTrue(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.samsung.accessibility/com.samsung.accessibility.talkback.TalkBackService",
            ),
        )
        assertFalse(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.samsung.accessibility/com.samsung.accessibility.screenreader.ScreenReaderService",
            ),
        )
    }

    @Test
    fun matchesAnyClassNamedTalkBackService() {
        assertTrue(SelectToSpeakHelper.isSelectToSpeak("com.other/.TalkBackService"))
    }

    @Test
    fun ignoresUnrelatedAccessibilityServices() {
        assertFalse(
            SelectToSpeakHelper.isSelectToSpeak(
                "com.yyh.aiphone/.service.TriggerAccessibilityService",
            ),
        )
        assertFalse(SelectToSpeakHelper.isSelectToSpeak(""))
    }
}
