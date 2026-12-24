package me.rerere.rikkahub.ui.pages.extensions.skills

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.skillDocument
import java.io.File

internal fun skillLink(from: String, to: String): String {
    val relative = File(from).parentFile?.let { File(to).relativeTo(it).invariantSeparatorsPath } ?: to
    val destination = relative.replace("%", "%25").replace(" ", "%20")
        .replace("#", "%23").replace("?", "%3F").replace("(", "%28").replace(")", "%29")
        .replace("<", "%3C").replace(">", "%3E")
    val label = to.substringAfterLast('/').replace("[", "\\[").replace("]", "\\]")
    return "[$label]($destination)"
}

// Keep large drafts in the page's ViewModel, outside the Activity's saved-state Bundle.
internal class SkillDraft(
    val initialPath: String = "SKILL.md",
    val original: String? = null,
    val readOnly: Boolean = false,
) {
    val newSkill = original == null && initialPath == "SKILL.md"
    val newFile = original == null && !newSkill
    var path by mutableStateOf(initialPath)
    var name by mutableStateOf("")
    var description by mutableStateOf("")
    var content by mutableStateOf(TextFieldValue(original.orEmpty(), TextRange(original?.length ?: 0)))
    var form by mutableStateOf(newSkill)
        private set
    var preview by mutableStateOf(readOnly && initialPath.endsWith(".md", ignoreCase = true))
    var saving by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    private var rawSource = ""
    private var sourceName = ""
    private var sourceDescription = ""

    val dirty: Boolean
        get() = path != initialPath || document() != original.orEmpty()

    fun document(): String {
        if (!form) return content.text
        if (rawSource.isEmpty() && name.isEmpty() && description.isEmpty() && content.text.isEmpty()) return ""
        if (rawSource.isNotEmpty() && name == sourceName && description == sourceDescription) {
            // Preserve comments and exact formatting after a round trip through the form.
            val header = rawSource.removeSuffix(SkillFrontmatterParser.extractBody(rawSource))
            return if (content.text.isNotEmpty() && !header.endsWith('\n')) {
                header + "\n" + content.text
            } else {
                header + content.text
            }
        }
        return skillDocument(name, description, content.text)
    }

    fun switchMode() {
        error = null
        if (form) {
            val raw = document()
            content = TextFieldValue(raw, TextRange(raw.length))
        } else {
            val raw = content.text
            val metadata = SkillFrontmatterParser.parse(raw)
            val simple = metadata["name"] != null && metadata["description"] != null &&
                metadata.toMap().keys.all { it == "name" || it == "description" }
            if (raw.isNotEmpty() && !simple) {
                error = "表单仅支持名称和描述。请在源码中保留并编辑完整的 YAML。"
                return
            }
            rawSource = raw
            sourceName = metadata["name"].orEmpty()
            sourceDescription = metadata["description"].orEmpty()
            name = sourceName
            description = sourceDescription
            val body = SkillFrontmatterParser.extractBody(raw)
            content = TextFieldValue(body, TextRange(body.length))
        }
        form = !form
    }

    fun insert(text: String) {
        val selection = content.selection
        val next = content.text.replaceRange(selection.min, selection.max, text)
        content = TextFieldValue(next, TextRange(selection.min + text.length))
    }
}
