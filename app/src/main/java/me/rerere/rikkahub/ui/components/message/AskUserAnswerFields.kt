package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.intl.Locale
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
    val chinese = Locale.current.language == "zh"
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxWidth()) {
        questions.forEach { question ->
            val answer = draft[question.id].orEmpty()
            val options = question.options.filter { it.isNotBlank() }
            // A preset single choice already appears in its row. Keep typed text visible
            // even when the user happens to type an exact match for an option.
            var typed by rememberSaveable(question.id) { mutableStateOf(false) }
            val preset = !question.multi && !typed && answer.text in options
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(question.prompt, style = MaterialTheme.typography.titleSmallEmphasized)
                if (options.isNotEmpty()) {
                    Column(
                        modifier = if (question.multi) Modifier else Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        options.forEach { option ->
                            val selected = if (question.multi) option in answer.selections else preset && answer.text == option
                            val choose = {
                                typed = false
                                onChange(draft + (question.id to answer.toggle(question, option)))
                            }
                            val action = if (question.multi) {
                                Modifier.toggleable(selected, role = Role.Checkbox) { choose() }
                            } else {
                                Modifier.selectable(selected, role = Role.RadioButton, onClick = choose)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.large)
                                    .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
                                    .then(action)
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (question.multi) {
                                    Checkbox(
                                        checked = selected,
                                        onCheckedChange = null,
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = colors.onSecondaryContainer,
                                            checkmarkColor = colors.secondaryContainer,
                                        ),
                                    )
                                } else {
                                    RadioButton(
                                        selected = selected,
                                        onClick = null,
                                        colors = RadioButtonDefaults.colors(selectedColor = colors.onSecondaryContainer),
                                    )
                                }
                                Text(
                                    text = option,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = if (preset) "" else answer.text,
                    onValueChange = { text ->
                        typed = true
                        onChange(draft + (question.id to answer.copy(text = text, legacyMultiText = false)))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(R.string.chat_message_tool_ask_answer)) },
                    placeholder = if (options.isEmpty()) null else {
                        {
                            Text(
                                when {
                                    question.multi -> if (chinese) "可多选，也可补充回答" else "Select several or add a reply"
                                    else -> if (chinese) "单选或自行填写" else "Pick one or type a reply"
                                },
                            )
                        }
                    },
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
