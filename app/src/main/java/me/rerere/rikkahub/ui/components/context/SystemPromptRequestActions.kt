package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Composable
internal fun SystemPromptRequestActions(
    destination: String,
    readPrompt: () -> String,
    onChange: (String) -> Unit,
    buildDraft: (String, List<UIMessage>) -> RequestDraft,
) {
    var input by remember { mutableStateOf<String?>(null) }
    var inspect by remember { mutableStateOf<RequestDraft?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { input = "" }) { Text("从请求提取指令") }
        TextButton(onClick = {
            val prompt = readPrompt()
            val fragment = if (prompt.isBlank()) emptyList() else listOf(UIMessage.system(prompt))
            inspect = buildDraft(prompt, fragment)
        }) { Text("查看完整请求") }
    }
    inspect?.let { draft ->
        DraftRequestSheet(draft, onDismiss = { inspect = null }) { body ->
            inspect = null
            input = body
        }
    }
    input?.let { body ->
        val hasPrompt = readPrompt().isNotBlank()
        fun apply(rows: List<UIMessage>, append: Boolean) {
            val text = rows.joinToString("\n\n") { row ->
                row.parts.joinToString("\n") { part ->
                    require(part is UIMessagePart.Text) { "系统提示词只能包含文字" }
                    part.text
                }
            }
            onChange(if (append) "${readPrompt()}\n\n$text" else text)
            input = null
        }
        RawRequestImportSheet(
            action = if (hasPrompt) "追加到提示词" else "填入提示词",
            destination = destination,
            initialBody = body,
            allowedRoles = setOf(MessageRole.SYSTEM),
            extraAction = if (hasPrompt) "替换提示词" else null,
            onExtra = { apply(it, append = false) },
            onDismiss = { input = null },
        ) { apply(it, append = hasPrompt) }
    }
}
