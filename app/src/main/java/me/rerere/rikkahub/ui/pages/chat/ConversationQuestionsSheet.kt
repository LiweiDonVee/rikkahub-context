package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.ConversationQuestion
import me.rerere.rikkahub.ui.components.context.ContextSheet

@Composable
internal fun ConversationQuestionsSheet(
    onDismiss: () -> Unit,
    loadQuestions: suspend () -> List<ConversationQuestion>,
    onLocate: (ConversationQuestion) -> Unit,
) {
    var questions by remember { mutableStateOf<List<ConversationQuestion>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<ConversationQuestion?>(null) }
    LaunchedEffect(Unit) {
        try {
            questions = loadQuestions()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        }
    }
    val visible = remember(questions, query) {
        questions.orEmpty().filter { it.matches(query.trim()) }
    }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected == null) {
                IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, stringResource(R.string.cancel)) }
            } else {
                IconButton(onClick = { selected = null }) {
                    Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back))
                }
            }
            Text(stringResource(R.string.chat_questions_title), style = MaterialTheme.typography.titleLarge)
        }
        val entry = selected
        if (entry == null) {
            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = MaterialTheme.shapes.extraLarge,
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.chat_questions_search), maxLines = 1) },
                leadingIcon = { Icon(HugeIcons.Search01, null) },
            )
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().imePadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (questions == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                error?.let { message -> item {
                    Text(message.ifBlank { stringResource(R.string.chat_branch_tree_error) }, color = MaterialTheme.colorScheme.error)
                } }
                if (questions != null && visible.isEmpty()) item {
                    Text(stringResource(if (query.isBlank()) R.string.chat_questions_empty else R.string.search_page_no_results))
                }
                items(visible, key = { "${it.messageId}:${it.partIndex}:${it.question.id}" }) { question ->
                    Surface(
                        onClick = { selected = question },
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.large,
                    ) {
                        Row(
                            Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    question.sourceLabel(),
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Text(question.question.prompt, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Text(
                                    question.answer ?: stringResource(R.string.chat_questions_no_answer),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Icon(HugeIcons.ArrowRight01, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SelectionContainer {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(entry.sourceLabel(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                                Text(entry.question.prompt, style = MaterialTheme.typography.titleMedium)
                                entry.question.options.forEach { option -> Text("• $option") }
                            }
                        }
                    }
                }
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SelectionContainer {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(R.string.chat_message_tool_ask_answer), style = MaterialTheme.typography.labelLarge)
                                Text(entry.answer ?: stringResource(R.string.chat_questions_no_answer))
                            }
                        }
                    }
                }
                if (entry.canLocate) item {
                    FilledTonalButton(onClick = { onLocate(entry) }) {
                        Text(stringResource(R.string.chat_questions_locate))
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversationQuestion.sourceLabel(): String = when {
    active -> stringResource(R.string.chat_branch_tree_active)
    branchNumber != null -> stringResource(R.string.chat_branch_tree_path, branchNumber)
    else -> stringResource(R.string.chat_questions_saved_version)
}
