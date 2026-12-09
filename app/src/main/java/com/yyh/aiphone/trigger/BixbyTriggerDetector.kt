package com.yyh.aiphone.trigger

import java.util.Locale

/**
 * Sanitized event metadata safe to write to the log. The raw event text is deliberately not part
 * of this signature so voice content never ends up in diagnostics.
 */
data class BixbyEventSignature(
    val packageName: String?,
    val className: String?,
    val eventType: Int,
    val hasText: Boolean,
) {
    fun format(): String =
        "pkg=${packageName ?: "-"} class=${className ?: "-"} " +
            "type=$eventType hasText=$hasText"
}

sealed interface BixbyEventVerdict {
    /** The event looks like Bixby's voice/listening surface. */
    data class VoiceUi(
        val matchedClass: Boolean,
        val matchedText: Boolean,
    ) : BixbyEventVerdict

    /** A main/settings/history/... class that must never be hijacked. */
    data object ExcludedClass : BixbyEventVerdict

    /** Neither the class nor any text hints at a voice prompt. */
    data object Ignored : BixbyEventVerdict
}

/**
 * Pure heuristics for deciding whether an accessibility event belongs to Bixby's voice UI.
 *
 * Bias: a missed hijack is harmless (the user can repeat), while hijacking Bixby's main UI or
 * settings page would be intrusive. Settings/history/routine/store/account always win; main/home
 * only win when the class has no voice hint. Unknown classes with no prompt text are ignored.
 */
object BixbyTriggerDetector {

    const val BIXBY_AGENT_PACKAGE = "com.samsung.android.bixby.agent"

    val BIXBY_PACKAGES: Set<String> = setOf(
        BIXBY_AGENT_PACKAGE,
        "com.samsung.android.bixby.service",
    )

    private val VOICE_CLASS_HINTS = listOf(
        "voice",
        "listening",
        "assistant",
        "overlay",
    )

    /** Always excluded, even when the class name also contains a voice hint. */
    private val HARD_EXCLUDED_CLASS_HINTS = listOf(
        "settings",
        "history",
        "routine",
        "store",
        "account",
    )

    /**
     * Excluded only when the class has no voice/listening/assistant/overlay hint. This keeps e.g.
     * `BixbyVoiceMainActivity` eligible while still rejecting plain main/home screens.
     */
    private val SOFT_EXCLUDED_CLASS_HINTS = listOf(
        "main",
        "home",
    )

    private val VOICE_TEXT_HINTS = listOf(
        "请说",
        "我在听",
        "聆听",
        "你可以说",
        "hi bixby",
        "listening",
    )

    fun isBixbyPackage(packageName: String?): Boolean =
        packageName != null && packageName in BIXBY_PACKAGES

    fun signatureOf(
        packageName: String?,
        className: String?,
        eventType: Int,
        texts: List<CharSequence?>,
    ): BixbyEventSignature = BixbyEventSignature(
        packageName = packageName,
        className = className,
        eventType = eventType,
        hasText = texts.any { !it.isNullOrBlank() },
    )

    fun inspect(
        className: String?,
        texts: List<CharSequence?>,
        allowUnknownAgentClass: Boolean = false,
    ): BixbyEventVerdict {
        val normalizedClass = className?.lowercase(Locale.ROOT).orEmpty()
        val classMatched = normalizedClass.isNotEmpty() &&
            VOICE_CLASS_HINTS.any { normalizedClass.contains(it) }

        if (normalizedClass.isNotEmpty() &&
            HARD_EXCLUDED_CLASS_HINTS.any { normalizedClass.contains(it) }
        ) {
            return BixbyEventVerdict.ExcludedClass
        }
        if (!classMatched &&
            normalizedClass.isNotEmpty() &&
            SOFT_EXCLUDED_CLASS_HINTS.any { normalizedClass.contains(it) }
        ) {
            return BixbyEventVerdict.ExcludedClass
        }

        val combinedText = texts
            .filterNotNull()
            .joinToString(separator = "\n")
            .lowercase(Locale.ROOT)
        val textMatched = combinedText.isNotEmpty() &&
            VOICE_TEXT_HINTS.any { combinedText.contains(it) }

        return when {
            classMatched || textMatched ->
                BixbyEventVerdict.VoiceUi(classMatched, textMatched)

            // Bixby agent ships new/obfuscated class names between versions. As a last resort, an
            // unknown but non-excluded agent-package class is treated as the voice surface. The
            // caller opts in only for com.samsung.android.bixby.agent.
            allowUnknownAgentClass && normalizedClass.isNotBlank() ->
                BixbyEventVerdict.VoiceUi(matchedClass = false, matchedText = false)

            else -> BixbyEventVerdict.Ignored
        }
    }
}
