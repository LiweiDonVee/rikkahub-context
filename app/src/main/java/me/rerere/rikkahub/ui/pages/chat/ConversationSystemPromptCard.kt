package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Setting07
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.context.RequestDraft
import me.rerere.rikkahub.ui.components.context.SystemPromptRequestActions
import me.rerere.rikkahub.ui.context.LocalSettings

@Composable
fun ConversationSystemPromptButton(
    conversation: Conversation,
    onSystemPromptChange: (String?) -> Unit,
) {
    val customSystemPrompt = conversation.customSystemPrompt
    var expanded by rememberSaveable(conversation.id.toString()) { mutableStateOf(false) }
    // 提示词可能很大，不放进 saved state 以免触发 TransactionTooLargeException
    var editText by remember(conversation.id, customSystemPrompt) {
        mutableStateOf(customSystemPrompt ?: "")
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TextButton(
            onClick = { expanded = !expanded },
        ) {
            Icon(
                imageVector = HugeIcons.Setting07,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = if (!customSystemPrompt.isNullOrBlank()) {
                    stringResource(R.string.chat_page_conversation_system_prompt) + " ✎"
                } else {
                    stringResource(R.string.chat_page_conversation_system_prompt)
                },
                style = MaterialTheme.typography.labelSmall,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.chat_page_conversation_system_prompt_hint)) },
                    minLines = 3,
                    maxLines = 8,
                )
                val settings = LocalSettings.current
                SystemPromptRequestActions(
                    destination = "本会话系统提示词 · 只提取指令，点保存后仅对当前会话生效",
                    readPrompt = { editText },
                    onChange = { editText = it },
                ) { prompt, fragment ->
                    RequestDraft(
                        settings = settings,
                        conversation = conversation.copy(customSystemPrompt = prompt.ifBlank { null }),
                        fragment = fragment,
                        history = conversation.currentMessages,
                        label = "会话提示词",
                        description = "按当前分支和未保存的会话提示词组装。留空时使用助手的默认提示词。",
                        startFull = true,
                        sample = true,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.align(Alignment.End),
                ) {
                    if (!customSystemPrompt.isNullOrBlank()) {
                        TextButton(
                            onClick = {
                                editText = ""
                                onSystemPromptChange(null)
                            },
                        ) {
                            Text(stringResource(R.string.chat_page_conversation_system_prompt_clear))
                        }
                    }
                    TextButton(
                        onClick = {
                            onSystemPromptChange(editText.ifBlank { null })
                            expanded = false
                        },
                    ) {
                        Text(stringResource(R.string.chat_page_conversation_system_prompt_save))
                    }
                }
            }
        }
    }
}
