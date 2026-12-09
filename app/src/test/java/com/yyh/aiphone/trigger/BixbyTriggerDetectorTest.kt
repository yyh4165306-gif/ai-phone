package com.yyh.aiphone.trigger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BixbyTriggerDetectorTest {

    @Test
    fun `voice class matches`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.VoiceInputActivity",
                emptyList(),
            ),
        )
    }

    @Test
    fun `overlay class matches case-insensitively`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.AssistantOverlayView",
                emptyList(),
            ),
        )
    }

    @Test
    fun `listening class still matches`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.ListeningActivity",
                emptyList(),
            ),
        )
    }

    @Test
    fun `assistant home and launcher classes are excluded`() {
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.assistanthome.AssistantHomeMainActivity",
                emptyList(),
            ),
        )
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.assistanthome.AssistantHomeLauncherActivity",
                emptyList(),
            ),
        )
    }

    @Test
    fun `known voice and listening classes still match after assistant removal`() {
        listOf(
            "com.samsung.android.bixby.agent.ForcedListeningActivity",
            "com.samsung.android.bixby.agent.MainVoiceInteractionService",
            "com.samsung.android.bixby.agent.QuickCommandVoiceInputActivity",
        ).forEach { className ->
            assertEquals(
                className,
                BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
                BixbyTriggerDetector.inspect(className, emptyList()),
            )
        }
    }

    @Test
    fun `prompt text matches even when the class is unknown`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = false, matchedText = true),
            BixbyTriggerDetector.inspect(
                "android.widget.FrameLayout",
                listOf("请说点什么"),
            ),
        )
    }

    @Test
    fun `english prompt matches case-insensitively`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = false, matchedText = true),
            BixbyTriggerDetector.inspect(
                null,
                listOf("Hi Bixby, I am listening"),
            ),
        )
    }

    @Test
    fun `main and settings classes are excluded even with prompt text`() {
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.BixbyMainActivity",
                listOf("请说"),
            ),
        )
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.settings.VoiceSettingsActivity",
                listOf("你可以说"),
            ),
        )
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.HistoryActivity",
                emptyList(),
            ),
        )
    }

    @Test
    fun `voice class containing main or home is not excluded`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.BixbyVoiceMainActivity",
                emptyList(),
            ),
        )
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = true, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.BixbyVoiceHomeActivity",
                emptyList(),
            ),
        )
    }

    @Test
    fun `unrelated class without text is ignored`() {
        assertEquals(
            BixbyEventVerdict.Ignored,
            BixbyTriggerDetector.inspect("android.widget.FrameLayout", emptyList()),
        )
        assertEquals(
            BixbyEventVerdict.Ignored,
            BixbyTriggerDetector.inspect(null, listOf("", null)),
        )
    }

    @Test
    fun `signature records metadata but not prompt text`() {
        val signature = BixbyTriggerDetector.signatureOf(
            packageName = "com.samsung.android.bixby.agent",
            className = "com.samsung.android.bixby.agent.VoiceInputActivity",
            eventType = 32,
            texts = listOf("请说：给张三发消息"),
        )

        assertTrue(signature.hasText)
        assertTrue(signature.format().contains("VoiceInputActivity"))
        assertFalse(signature.format().contains("给张三发消息"))
        assertFalse(signature.format().contains("请说"))
    }

    @Test
    fun `unknown agent class triggers only when fallback is enabled`() {
        assertEquals(
            BixbyEventVerdict.VoiceUi(matchedClass = false, matchedText = false),
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.UnknownActivity",
                emptyList(),
                allowUnknownAgentClass = true,
            ),
        )
        assertEquals(
            BixbyEventVerdict.Ignored,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.UnknownActivity",
                emptyList(),
                allowUnknownAgentClass = false,
            ),
        )
    }

    @Test
    fun `unknown bixby service class never triggers`() {
        assertEquals(
            BixbyEventVerdict.Ignored,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.service.UnknownActivity",
                emptyList(),
            ),
        )
        assertEquals(
            BixbyEventVerdict.Ignored,
            BixbyTriggerDetector.inspect(
                className = null,
                texts = emptyList(),
                allowUnknownAgentClass = true,
            ),
        )
    }

    @Test
    fun `unknown fallback still honors hard and soft exclusions`() {
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.BixbyMainActivity",
                emptyList(),
                allowUnknownAgentClass = true,
            ),
        )
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.SettingsActivity",
                emptyList(),
                allowUnknownAgentClass = true,
            ),
        )
        assertEquals(
            BixbyEventVerdict.ExcludedClass,
            BixbyTriggerDetector.inspect(
                "com.samsung.android.bixby.agent.HomeActivity",
                listOf("请说"),
                allowUnknownAgentClass = true,
            ),
        )
    }

    @Test
    fun `package whitelist is exact`() {
        assertTrue(
            BixbyTriggerDetector.isBixbyPackage("com.samsung.android.bixby.agent"),
        )
        assertTrue(
            BixbyTriggerDetector.isBixbyPackage("com.samsung.android.bixby.service"),
        )
        assertFalse(BixbyTriggerDetector.isBixbyPackage("com.samsung.android.bixby.agent.debug"))
        assertFalse(BixbyTriggerDetector.isBixbyPackage("com.tencent.mm"))
        assertFalse(BixbyTriggerDetector.isBixbyPackage(null))
    }
}
