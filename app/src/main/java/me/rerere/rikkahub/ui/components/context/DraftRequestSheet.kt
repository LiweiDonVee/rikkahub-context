package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.renderRequestBody
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.DraftPreviewException
import me.rerere.rikkahub.data.ai.RequestReview
import me.rerere.rikkahub.data.ai.draftReview
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import org.koin.compose.koinInject

/** A point-in-time copy. The live assistant, conversation bindings and history never receive preview changes. */
internal class RequestDraft(
    val settings: Settings,
    val conversation: Conversation,
    val fragment: List<UIMessage>,
    val history: List<UIMessage>,
    val selection: ContextSelection = ContextSelection(),
    val label: String = "当前消息",
    val description: String = "使用当前分支、助手设置和请求范围。预览内容不会保存或发送。",
    val sample: Boolean = false,
    val startFull: Boolean = false,
    val tavernGenerationType: String = "normal",
)

private enum class Format(val label: String) {
    Current("跟随模型"),
    Chat("Chat Completions"),
    Responses("Responses"),
    Claude("Claude Messages"),
    Gemini("Gemini"),
    Interactions("Interactions"),
}

private suspend fun RequestDraft.renderFragment(manager: ProviderManager, format: Format): RequestReview {
    val active = settings.getChatModelOf(conversation)
    val configured = active?.findProvider(settings.providers)
    val choice = when (format) {
        Format.Current -> configured ?: ProviderSetting.OpenAI()
        Format.Chat -> ProviderSetting.OpenAI()
        Format.Responses -> ProviderSetting.OpenAI(useResponseApi = true)
        Format.Claude -> ProviderSetting.Claude()
        Format.Gemini -> ProviderSetting.Google()
        Format.Interactions -> ProviderSetting.Google(useInteractionsApi = true)
    }
    val assistant = settings.getAssistantOf(conversation)
    val model = active ?: Model(modelId = "", abilities = listOf(ModelAbility.TOOL))
    val notices = if (format == Format.Current && configured == null) {
        listOf("尚未选择模型，片段默认按 Chat Completions 显示。")
    } else emptyList()
    val request = manager.renderRequestBody(
        choice,
        fragment,
        TextGenerationParams(
            model = model.copy(tools = emptySet()),
            sessionId = null,
            reasoningLevel = assistant.reasoningLevel,
            includeHistoryReasoning = true,
            orderedSystemMessages = fragment.count { it.role == MessageRole.SYSTEM } > 1 ||
                fragment.drop(1).any { it.role == MessageRole.SYSTEM },
        ),
        stream = assistant.streamOutput,
    )
    return request.draftReview(fragment, notices, emptyList())
}

private fun protocolTitle(protocol: String) = when (protocol) {
    "openai_chat_completions" -> "Chat Completions"
    "openai_responses" -> "Responses"
    "google_generate_content" -> "Gemini"
    "google_interactions" -> "Interactions"
    "anthropic_messages" -> "Claude Messages"
    else -> protocol
}

@Composable
internal fun DraftRequestSheet(
    draft: RequestDraft,
    onDismiss: () -> Unit,
    onImport: ((String) -> Unit)? = null,
) {
    val manager: ProviderManager = koinInject()
    val factory: ChatRequestFactory = koinInject()
    var full by remember(draft) { mutableStateOf(draft.startFull) }
    var format by remember(draft) { mutableStateOf(Format.Current) }
    var choosing by remember { mutableStateOf(false) }
    var sample by remember(draft) {
        mutableStateOf(if (draft.sample && draft.history.none { it.role == MessageRole.USER }) "示例问题" else "")
    }
    var applied by remember(draft) { mutableStateOf(sample) }
    var result by remember(draft, full, format, applied) { mutableStateOf<RequestReview?>(null) }
    var failure by remember(draft, full, format, applied) { mutableStateOf<String?>(null) }
    LaunchedEffect(draft, full, format, applied) {
        val requestedFull = full
        val selected = format
        val user = applied
        try {
            result = withContext(Dispatchers.Default) {
                if (!requestedFull) {
                    if (draft.fragment.isEmpty()) throw DraftPreviewException("还没有可预览的内容")
                    draft.renderFragment(manager, selected)
                } else {
                    if (draft.settings.getChatModelOf(draft.conversation) == null) {
                        throw DraftPreviewException("请先为助手选择聊天模型。也可以切换到片段，直接查看不同协议的格式。")
                    }
                    val history = if (!draft.sample || user.isBlank()) draft.history else draft.history + UIMessage.user(user)
                    factory.previewDraftRequest(
                        draft.settings, draft.conversation, history, draft.selection, draft.tavernGenerationType,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DraftPreviewException) {
            failure = e.message
        } catch (_: Exception) {
            failure = "无法按所选协议构建请求，请检查消息、附件或模型配置。"
        }
    }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "关闭请求") }
            Text("查看请求", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            val body = result?.body
            if (onImport != null && body != null && (!full || sample == applied)) {
                TextButton(onClick = { onImport(body) }) { Text("用此正文导入") }
            }
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ConnectedChoiceButtons(options = listOf(false, true), selected = full, onSelect = { full = it }) { value, active ->
                ConnectedChoiceLabel(if (value) "完整请求" else draft.label, active)
            }
            if (!full) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("片段格式", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Box {
                        FilledTonalButton(onClick = { choosing = true }) {
                            Text(if (format == Format.Current && result != null) "跟随模型 · ${protocolTitle(result!!.protocol)}" else format.label)
                        }
                        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                            Format.entries.forEach { option ->
                                DropdownMenuItem(text = { Text(option.label) }, onClick = { format = option; choosing = false })
                            }
                        }
                    }
                }
                Text(
                    "只转换所选内容，保留模板变量。切换格式不会修改模型或会话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text("发送前预览 · 尚未发送", style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
                Text(draft.description, style = MaterialTheme.typography.bodySmall)
                if (draft.sample) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            sample, { sample = it }, Modifier.weight(1f), label = { Text("试填下一条用户消息（可留空）") },
                            maxLines = 4,
                        )
                        FilledTonalButton(onClick = { applied = sample }, enabled = sample != applied) { Text("更新") }
                    }
                }
            }
            val view = result
            when {
                full && applied != sample -> Text("点「更新」预览新的输入。")
                failure != null -> Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
                view == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> {
                    if (full) Text(protocolTitle(view.protocol), style = MaterialTheme.typography.titleSmall)
                    if (view.notices.isNotEmpty()) Text(view.notices.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                    if (view.worldInfo.isNotEmpty()) Text(view.worldInfo.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                    key(view) {
                        RequestBodyView(view.body, readOnly = true, onChange = {}, startRaw = true, fileLabel = if (full) "request" else "fragment")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
