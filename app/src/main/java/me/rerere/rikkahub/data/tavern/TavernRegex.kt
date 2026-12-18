package me.rerere.rikkahub.data.tavern

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal enum class TavernRegexPhase { STORED, PROMPT, DISPLAY }

internal enum class TavernRegexPlacement(val id: Int) { USER_INPUT(1), AI_OUTPUT(2), WORLD_INFO(5), REASONING(6) }

internal data class TavernRegexText(
    val text: String,
    val placement: TavernRegexPlacement,
    val depth: Int? = null,
)

/** Runs ECMAScript replacements in the bundled runtime with no host capabilities. */
internal class TavernRegex(
    fields: TavernCharacterFields,
    preset: TavernPreset,
    private val macros: TavernMacros,
) {
    private val rules = preset.document.tavernObject("extensions")?.tavernObjects("regex_scripts").orEmpty() +
        fields.extensions?.tavernObjects("regex_scripts").orEmpty()
    val hasRules: Boolean get() = rules.isNotEmpty()
    private val failures = linkedSetOf<String>()
    val failedScripts: Set<String> get() = failures.toSet()

    suspend fun apply(
        targets: List<TavernRegexText>,
        phase: TavernRegexPhase,
        isEdit: Boolean = false,
    ): List<String> {
        val result = targets.map { it.text }.toMutableList()
        for (rule in rules) {
            val find = rule.tavernString("findRegex").orEmpty()
            if (find.isEmpty() || rule.tavernBool("disabled") == true || !rule.activeIn(phase, isEdit)) continue
            val ruleId = rule.tavernString("scriptName") ?: rule.tavernString("id") ?: "Regex rule"
            val placements = rule.placements()
            val minDepth = rule.tavernInt("minDepth")?.takeIf { it >= -1 }
            val maxDepth = rule.tavernInt("maxDepth")?.takeIf { it >= 0 }
            val indices = targets.indices.filter { index ->
                val target = targets[index]
                val depth = target.depth
                result[index].isNotEmpty() && target.placement.id in placements &&
                    (depth == null || (minDepth == null || depth >= minDepth) && (maxDepth == null || depth <= maxDepth))
            }
            if (indices.isEmpty()) continue
            val source = when (rule.tavernInt("substituteRegex")) {
                1 -> macros.expand(find)
                2 -> macros.expand(find, escapeValue = ::escapeRegexValue)
                else -> find
            }
            val replacement = rule.tavernString("replaceString").orEmpty()
            val trims = rule.tavernStrings("trimStrings").map { macros.expand(it) }
            for (chunk in indices.chunked(64)) {
                val output = execute(source, replacement, trims, chunk.map(result::get))
                if (output == null) {
                    failures += ruleId
                    break
                }
                chunk.zip(output).forEach { (index, text) -> result[index] = text }
            }
        }
        return result
    }

    private suspend fun execute(
        source: String,
        replacement: String,
        trimStrings: List<String>,
        inputs: List<String>,
    ): List<String>? {
        val slash = source.lastIndexOf('/')
        val delimited = source.startsWith('/') && slash > 0 && source.substring(slash + 1).all { it in 'a'..'z' }
        val pattern = if (delimited) source.substring(1, slash) else source
        val flags = if (delimited) source.substring(slash + 1) else ""
        val replacementWithRefs = replacement.replace(matchMacro) { "$0" }
        return try {
            quickJs(Dispatchers.Default) {
                memoryLimit = 64L * 1024 * 1024
                maxStackSize = 256L * 1024
                evaluationTimeoutMillis = 300L
                function("__tavernExpand") { args -> macros.expand(args[0] as String) }
                val output = evaluate<String>(
                    """
                    (() => {
                        const rule = new RegExp(${JsonPrimitive(pattern)}, ${JsonPrimitive(flags)});
                        const replacement = ${JsonPrimitive(replacementWithRefs)};
                        const trims = ${JsonArray(trimStrings.map(::JsonPrimitive))};
                        return JSON.stringify(${JsonArray(inputs.map(::JsonPrimitive))}.map(text => {
                            rule.lastIndex = 0;
                            return text.replace(rule, (...args) => {
                                const groups = args[args.length - 1];
                                const filled = replacement.replace(/\$(\d+)|\$<([^>]+)>/g, (_, n, name) => {
                                    let value = n === undefined
                                        ? (groups && typeof groups === 'object' ? groups[name] : '')
                                        : args[Number(n)];
                                    if (!value) return '';
                                    value = String(value);
                                    for (const trim of trims) value = value.replaceAll(trim, '');
                                    return value;
                                });
                                return filled.includes('{{') || filled.includes('<') ? __tavernExpand(filled) : filled;
                            });
                        }));
                    })()
                    """.trimIndent()
                )
                (Json.parseToJsonElement(output) as JsonArray).map { (it as JsonPrimitive).content }
            }
        } catch (_: QuickJsInterruptedException) {
            null
        } catch (_: QuickJsException) {
            null
        }
    }

    private fun JsonObject.placements(): Set<Int> = (get("placement") as? JsonArray).orEmpty()
        .mapNotNullTo(mutableSetOf()) { (it as? JsonPrimitive)?.intOrNull }

    private fun JsonObject.activeIn(phase: TavernRegexPhase, edit: Boolean): Boolean {
        if (edit && tavernBool("runOnEdit") != true) return false
        val prompt = tavernBool("promptOnly") == true
        val display = tavernBool("markdownOnly") == true
        return when (phase) {
            TavernRegexPhase.STORED -> !prompt && !display
            TavernRegexPhase.PROMPT -> prompt
            TavernRegexPhase.DISPLAY -> display
        }
    }

    companion object {
        private val matchMacro = Regex("""\{\{match\}\}""", RegexOption.IGNORE_CASE)

        private fun escapeRegexValue(value: String): String = buildString {
            for (character in value) {
                append(
                    when (character) {
                        '\n' -> "\\n"
                        '\r' -> "\\r"
                        '\t' -> "\\t"
                        '\u000b' -> "\\v"
                        '\u000c' -> "\\f"
                        '\u0000' -> "\\0"
                        in ".^$*+?{}[]\\/|()" -> "\\" + character
                        else -> character
                    }
                )
            }
        }
    }
}
