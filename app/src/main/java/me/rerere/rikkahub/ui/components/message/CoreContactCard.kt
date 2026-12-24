package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskManager
import me.rerere.rikkahub.data.ai.coreassistant.CORE_DELEGATION_PREFIX
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal data class CoreContact(
    val kind: String,
    val origin: Uuid?,
    val sourceTitle: String?,
    val task: String?,
    val returnedText: String?,
)

internal fun UIMessage.coreContact(): CoreContact? {
    val metadata = parts.firstOrNull()?.metadata ?: return null
    fun field(name: String) = (metadata[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
    val kind = field("core_contact_kind") ?: return null
    if (kind !in listOf("agent", "return", "message", "question")) return null
    return CoreContact(
        kind = kind,
        origin = field("core_origin_id")?.let { runCatching { Uuid.parse(it) }.getOrNull() },
        sourceTitle = field("core_origin_title"),
        task = field("core_task_title"),
        returnedText = field("core_return_display"),
    )
}

@Composable
internal fun CoreQuestionHint(tool: UIMessagePart.Tool) {
    val tasks by koinInject<CoreTaskManager>().tasks.collectAsStateWithLifecycle(emptyList())
    val task = remember(tasks, tool.toolCallId) { tasks.firstOrNull { it.waiting && tool.toolCallId in it.pending } }
    val enabled = LocalSettings.current.coreAssistant.enabled
    Text(
        text = when {
            !enabled || task == null -> "这次回复仅保存在当前会话。"
            task.origin != null -> "提交后，回答将发回来源会话。"
            else -> "提交后，由本会话的助手继续处理。"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun CoreContactHeader(contact: CoreContact) {
    val colors = MaterialTheme.colorScheme
    val returned = contact.kind == "return"
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (returned) HugeIcons.Message01 else HugeIcons.AiBrain01,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.primary,
            )
            Text(
                if (returned) "来自其他会话" else "来自核心助手",
                style = MaterialTheme.typography.labelLargeEmphasized,
                color = colors.primary,
            )
        }
        contact.origin?.let { OpenContactSource(it) }
    }
    contact.sourceTitle?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun OpenContactSource(id: Uuid) {
    val repository: ConversationRepository = koinInject()
    val navigator = LocalNavController.current
    val scope = rememberCoroutineScope()
    var opening by remember(id) { mutableStateOf(false) }
    var failure by remember(id) { mutableStateOf<String?>(null) }
    TextButton(
        enabled = !opening,
        onClick = {
            opening = true
            failure = null
            scope.launch {
                try {
                    if (repository.existsConversationById(id)) {
                        navigator.navigateToChat(Screen.Chat(id = id.toString()))
                    } else {
                        failure = "来源会话已删除"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failure = "暂时无法打开来源会话"
                } finally {
                    opening = false
                }
            }
        },
    ) {
        Text("打开来源会话")
    }
    failure?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

@Composable
internal fun CoreContactCard(
    contact: CoreContact,
    message: UIMessage,
    onRetry: (() -> Unit)?,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val display = LocalSettings.current.displaySetting
    val font = LocalChatFontFamily.current ?: rememberChatFontFamily(display)
    val raw = remember(message.parts) {
        message.parts.filterIsInstance<UIMessagePart.Notice>().joinToString("\n\n") { it.text }
    }
    val body = contact.returnedText ?: raw.removePrefix(CORE_DELEGATION_PREFIX)
    var details by rememberSaveable(message.id) { mutableStateOf(false) }
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    var clipped by remember(body) { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surfaceContainerHigh.copy(alpha = display.bubbleOpacity),
        contentColor = colors.onSurface,
    ) {
        Column(
            modifier = Modifier
                .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CoreContactHeader(contact)
            contact.task?.takeIf { it != body && !body.startsWith(it) }?.let {
                Text(it, style = MaterialTheme.typography.titleSmallEmphasized)
            }
            if (contact.kind == "agent") {
                Text("交由本会话的助手处理", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            }
            SelectionContainer {
                Text(
                    text = body,
                    style = LocalTextStyle.current.copy(
                        fontFamily = font,
                        fontSize = LocalTextStyle.current.fontSize * display.fontSizeRatio,
                        lineHeight = LocalTextStyle.current.lineHeight * display.fontSizeRatio,
                    ),
                    maxLines = if (expanded) Int.MAX_VALUE else 7,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow },
                )
            }
            if (details && raw != body) {
                SelectionContainer { Text(raw, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            ) {
                if (clipped || expanded) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起正文" else "展开全文")
                    }
                }
                if (onRetry != null) {
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_page_notice_retry)) }
                }
                TextButton(onClick = { details = !details }) {
                    Text(if (details) "收起" else if (raw != body) "查看原文" else "更多操作")
                }
                if (details) TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
            }
        }
    }
}
