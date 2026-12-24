package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.RequestReviewGate
import me.rerere.rikkahub.data.ai.tools.local.askUserAnswer
import me.rerere.rikkahub.data.ai.tools.local.askUserDraft
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.message.AskUserAnswerFields
import me.rerere.rikkahub.ui.components.message.hasAnswers
import me.rerere.rikkahub.ui.components.message.rememberAskUserDraft
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal data class AskUserHistoryAnchor(val messageId: Uuid, val partIndex: Int, val tool: UIMessagePart.Tool)

/** Edit an authored answer without calling the live chat or creating a branch. */
@Composable
internal fun ModeAnswerSheet(
    tool: UIMessagePart.Tool?,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    val questions = remember(tool) { tool?.askUserQuestions().orEmpty() }
    val previous = remember(tool) { tool?.askUserDraft(questions).orEmpty() }
    var draft by rememberAskUserDraft(questions, previous)
    ContextSheet(onDismiss) {
        Text("重新回答", Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (questions.isEmpty()) {
                Text("请在参数中填写 questions 数组，每题需要 id 和 question。也可以直接编辑工具结果。")
            } else AskUserAnswerFields(questions, draft) { draft = it }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().imePadding().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            FilledTonalButton(onClick = onDismiss) { Text("取消回答") }
            Button(enabled = questions.hasAnswers(draft), onClick = { onApply(questions.askUserAnswer(draft).answer) }) {
                Text("应用回答")
            }
        }
    }
}

@Composable
internal fun AskUserReanswerSheet(
    conversationId: Uuid,
    anchor: AskUserHistoryAnchor,
    onDismiss: () -> Unit,
    onSaved: (Uuid) -> Unit = {},
    onSend: () -> Unit = onDismiss,
) {
    val service: ChatService = koinInject()
    val scope = rememberCoroutineScope()
    val questions = remember(anchor) { anchor.tool.askUserQuestions() }
    val previous = remember(anchor) { anchor.tool.askUserDraft(questions) }
    var draft by rememberAskUserDraft(questions, previous)
    var saving by remember(anchor) { mutableStateOf(false) }
    var error by remember(anchor) { mutableStateOf<String?>(null) }
    var gate by remember(anchor) { mutableStateOf<RequestReviewGate?>(null) }
    val failedLabel = stringResource(R.string.chat_message_tool_ask_save_failed)
    val activeGate = gate
    if (activeGate != null) {
        RequestPreviewDialog(activeGate, onDismiss = {
            activeGate.cancel()
            onDismiss()
        }, onSend = onSend)
        return
    }

    fun save(preview: Boolean) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                val saved = service.reanswerAskUser(conversationId, anchor.messageId, anchor.partIndex, anchor.tool, questions.askUserAnswer(draft))
                onSaved(saved.id)
                if (preview) {
                    gate = service.previewContextRequest(conversationId, saved.id, anchor.partIndex, continueAfter = true)
                } else {
                    onDismiss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: failedLabel
            } finally {
                saving = false
            }
        }
    }

    ContextSheet(onDismiss = { if (!saving) onDismiss() }) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = !saving, onClick = onDismiss) {
                Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
            }
            Text(stringResource(R.string.chat_message_tool_ask_reanswer), style = MaterialTheme.typography.titleLarge)
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
        }
        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            AskUserAnswerFields(questions, draft) { draft = it }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().imePadding().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val enabled = !saving && questions.hasAnswers(draft)
            FilledTonalButton(enabled = enabled, onClick = { save(preview = false) }) {
                Text(stringResource(R.string.chat_message_tool_ask_save_branch))
            }
            Button(enabled = enabled, onClick = { save(preview = true) }) {
                Text(stringResource(R.string.chat_message_tool_ask_save_preview))
            }
        }
    }
}
