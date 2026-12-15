package com.yyh.aiphone.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One compact action emitted by the model. The parser is intentionally forgiving about the
 * surrounding text (Markdown fences, short explanations) but strict about required fields, so a
 * malformed reply returns `null` instead of throwing.
 */
sealed interface AgentAction {

    data class Tap(val id: Int?) : AgentAction
    data class TapXy(val xNorm: Int, val yNorm: Int) : AgentAction
    data class Input(
        val id: Int?,
        val text: String,
        /** true forces pinyin conversion, false forbids it; null lets the executor decide. */
        val pinyin: Boolean? = null,
    ) : AgentAction
    data class Choose(val ids: List<Int>, val reason: String) : AgentAction
    data class Swipe(
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int,
    ) : AgentAction

    data object Back : AgentAction
    data object Home : AgentAction
    data class OpenApp(val pkg: String) : AgentAction
    data class Wait(val ms: Int) : AgentAction
    data class AskHuman(val reason: String) : AgentAction
    data class Done(val summary: String) : AgentAction

    companion object {

        private const val MIN_CHOICES = 2
        private const val MAX_CHOICES = 4

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * Repairs a common small-model typo such as `{"action":"tap","id":13"}` where the number
         * is followed by a stray quote. Without this the quote opens an unterminated string and
         * the brace scanner never finds the object, even though the intent is unambiguous.
         */
        private val NUMBER_TRAILING_QUOTE = Regex(
            """("(?:id|x|y|ms)"\s*:\s*-?\d+)"(?=\s*[},])""",
        )

        private fun sanitize(raw: String): String =
            NUMBER_TRAILING_QUOTE.replace(raw, "$1")

        /**
         * Scans every balanced `{…}` block in the reply and returns the first one that parses to a
         * valid action. This tolerates models that wrap the action in prose or show a few example
         * objects before the real answer.
         *
         * Unknown action names, missing required fields, non-numeric coordinates, blank text and
         * blank packages all return null. Coordinates are clamped to 0..999.
         */
        fun parse(raw: String): AgentAction? {
            if (raw.isBlank()) return null
            val text = sanitize(raw)
            var start = text.indexOf('{')
            while (start >= 0) {
                val end = matchingBrace(text, start)
                if (end > start) {
                    val root = runCatching {
                        json.parseToJsonElement(text.substring(start, end + 1))
                    }.getOrNull() as? JsonObject
                    if (root != null) {
                        parseObject(root)?.let { return it }
                    }
                }
                start = text.indexOf('{', start + 1)
            }
            return null
        }

        private fun matchingBrace(text: String, start: Int): Int {
            var depth = 0
            var inString = false
            var escaped = false
            for (index in start until text.length) {
                val char = text[index]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                } else {
                    when (char) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return index
                        }
                    }
                }
            }
            return -1
        }

        private fun parseObject(root: JsonObject): AgentAction? {
            val name = root.string("action")?.trim()?.lowercase() ?: return null
            return when (name) {
                "tap" -> {
                    val id = root.int("id")?.takeIf { it > 0 } ?: return null
                    Tap(id)
                }

                "tap_xy", "tapxy" -> {
                    val x = root.int("x") ?: return null
                    val y = root.int("y") ?: return null
                    TapXy(coerceCoordinate(x), coerceCoordinate(y))
                }

                "input" -> {
                    val id = root.int("id")?.takeIf { it > 0 }
                    val text = root.string("text")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val pinyin = when (root.string("pinyin")?.trim()?.lowercase()) {
                        "true", "1" -> true
                        "false", "0" -> false
                        else -> null
                    }
                    Input(id, text, pinyin)
                }

                "choose" -> {
                    val array = root["ids"] as? JsonArray ?: return null
                    val ids = array.mapNotNull { element ->
                        (element as? JsonPrimitive)?.contentOrNull
                            ?.trim()
                            ?.toIntOrNull()
                            ?.takeIf { it > 0 }
                    }.distinct()
                    if (ids.size !in MIN_CHOICES..MAX_CHOICES) return null
                    Choose(
                        ids = ids,
                        reason = root.string("reason")?.trim().orEmpty(),
                    )
                }

                "swipe" -> {
                    val from = root.point("from") ?: return null
                    val to = root.point("to") ?: return null
                    Swipe(from.first, from.second, to.first, to.second)
                }

                "back" -> Back
                "home" -> Home

                "open_app" -> {
                    val pkg = (root.string("package") ?: root.string("pkg"))
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: return null
                    OpenApp(pkg)
                }

                "wait" -> {
                    val ms = root.int("ms")?.takeIf { it > 0 } ?: return null
                    Wait(ms)
                }

                "ask_human" -> {
                    val reason = root.string("reason")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return null
                    AskHuman(reason)
                }

                "done" -> {
                    val summary = root.string("summary")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return null
                    Done(summary)
                }

                else -> null
            }
        }

        private fun coerceCoordinate(value: Int): Int = value.coerceIn(0, 999)

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int? =
            string(key)?.trim()?.toIntOrNull()

        private fun JsonObject.point(key: String): Pair<Int, Int>? {
            val array = this[key] as? JsonArray ?: return null
            if (array.size < 2) return null
            val x = (array[0] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
                ?: return null
            val y = (array[1] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
                ?: return null
            return coerceCoordinate(x) to coerceCoordinate(y)
        }
    }
}
