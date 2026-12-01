package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AskUserQuestion
import me.rerere.rikkahub.data.ai.tools.local.AskUserReply
import me.rerere.rikkahub.data.ai.tools.local.orEmpty
import me.rerere.rikkahub.utils.JsonInstant

private val AnswerDraftSaver = Saver<Map<String, AskUserReply>, String>(
    save = { JsonInstant.encodeToString(it) },
    restore = { JsonInstant.decodeFromString(it) },
)

@Composable
internal fun rememberAskUserDraft(
    questions: List<AskUserQuestion>,
    initial: Map<String, AskUserReply> = emptyMap(),
): MutableState<Map<String, AskUserReply>> =
    rememberSaveable(questions, stateSaver = AnswerDraftSaver) { mutableStateOf(initial) }

internal fun List<AskUserQuestion>.hasAnswers(draft: Map<String, AskUserReply>): Boolean =
    isNotEmpty() && all { draft[it.id].orEmpty().result(it).isNotBlank() }

@Composable
internal fun AskUserAnswerFields(
    questions: List<AskUserQuestion>,
    draft: Map<String, AskUserReply>,
    onChange: (Map<String, AskUserReply>) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        questions.forEach { question ->
            val answer = draft[question.id].orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(question.prompt, style = MaterialTheme.typography.bodyMedium)
                if (question.options.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        question.options.forEach { option ->
                            FilterChip(
                                selected = if (question.multi) option in answer.selections else answer.text == option,
                                onClick = { onChange(draft + (question.id to answer.toggle(question, option))) },
                                label = { Text(option) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = answer.text,
                    onValueChange = { text ->
                        onChange(draft + (question.id to answer.copy(text = text, legacyMultiText = false)))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(R.string.chat_message_tool_ask_answer)) },
                    supportingText = if (answer.legacyMultiText) {
                        { Text(stringResource(R.string.chat_message_tool_ask_legacy_options)) }
                    } else null,
                    minLines = 1,
                    maxLines = 3,
                )
            }
        }
    }
}
