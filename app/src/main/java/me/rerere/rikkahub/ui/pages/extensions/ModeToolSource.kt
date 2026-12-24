package me.rerere.rikkahub.ui.pages.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.coreassistant.isCoreConversation
import me.rerere.rikkahub.data.ai.coreassistant.withCoreInjections
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.ui.components.context.RequestDraft
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.context.ContextAssistantPicker
import me.rerere.rikkahub.ui.components.context.ContextConversationPicker
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.chat.ConversationBranchSheet
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal class ModeToolSource(
    val label: String,
    val assistantId: Uuid?,
    val chooseAssistant: (Uuid) -> Unit,
    val chooseConversation: (Uuid, String?) -> Unit,
    val conversation: Conversation?,
    val enabledSkills: Set<String>,
    val history: List<UIMessage>,
    val loadTools: suspend () -> List<Tool>,
    val ready: Boolean,
)

/** Simulate this one binding without changing the source conversation or global assistant. */
internal fun ModeToolSource.requestDraft(
    settings: Settings,
    mode: PromptInjection.ModeInjection,
    fragment: List<UIMessage>,
): RequestDraft {
    val enabled = mode.copy(enabled = true)
    val definitions = if (settings.modeInjections.any { it.id == mode.id }) {
        settings.modeInjections.map { if (it.id == mode.id) enabled else it }
    } else settings.modeInjections + enabled
    val previewSettings = settings.copy(modeInjections = definitions)
    val chat = conversation ?: Conversation(
        assistantId = assistantId ?: settings.assistantId,
        messageNodes = emptyList(),
    )
    val bound = chat.bindConfig(previewSettings)
    return RequestDraft(
        settings = previewSettings,
        conversation = bound.copy(modeInjectionIds = bound.modeInjectionIds + mode.id),
        fragment = fragment,
        history = history,
        label = "模式片段",
        description = "按「$label」的上下文临时启用此草稿，保留其他已绑定模式。试填内容只用于预览。",
        sample = true,
    )
}

private class SourceChoice(val assistantId: Uuid? = null, val conversationId: Uuid? = null, val branchId: String? = null)

@Composable
internal fun rememberModeToolSource(): ModeToolSource {
    val settings = LocalSettings.current
    val nav = LocalNavController.current
    val service: ChatService = koinInject()
    val factory: ChatToolFactory = koinInject()
    val repository: ConversationRepository = koinInject()
    var choice by remember {
        mutableStateOf(when (val from = nav.previousScreen) {
            is Screen.Chat -> SourceChoice(conversationId = Uuid.parseOrNull(from.id))
            is Screen.AssistantInjections -> SourceChoice(assistantId = Uuid.parseOrNull(from.id))
            else -> SourceChoice(assistantId = if (settings.assistants.isEmpty()) null else settings.getCurrentAssistant().id)
        })
    }
    val selected = choice
    // An assistant-only source uses the same resolver with no overrides and is never persisted.
    var chat by remember(selected) {
        mutableStateOf(selected.assistantId?.let { Conversation(assistantId = it, messageNodes = emptyList()) })
    }
    var failed by remember(selected) { mutableStateOf(false) }
    var branchNumber by remember(selected) { mutableStateOf<Int?>(null) }
    LaunchedEffect(selected) {
        val id = selected.conversationId ?: return@LaunchedEffect
        try {
            val branch = selected.branchId
            if (branch == null) {
                chat = withContext(Dispatchers.IO) { service.getConversation(id) }
            } else {
                val index = repository.getConversationTree(id).branches.indexOfFirst { it.id == branch }
                check(index >= 0)
                branchNumber = index + 1
                chat = withContext(Dispatchers.IO) { repository.getBranchConversation(id, branch) }
            }
            failed = chat == null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val source = chat
    return remember(selected, source, failed, settings, factory, branchNumber) {
        // getAssistantOf falls back to the global assistant for deleted owners. Don't borrow its tools.
        val available = source?.takeIf { settings.getAssistantById(it.assistantId) != null }
        val core = available != null && settings.isCoreConversation(available)
        val assistant = available?.let { settings.getAssistantOf(it) }
            ?.let { if (core) settings.withCoreInjections(it) else it }
        val label = when {
            failed -> "会话读取失败，请重新选择"
            selected.conversationId != null && source == null -> "正在读取会话…"
            source == null || assistant == null -> "助手不可用，请重新选择"
            selected.conversationId != null -> "会话 · ${source.title.ifBlank { "未命名会话" }}" +
                (branchNumber?.let { " · 分支 $it" } ?: "")
            else -> "助手 · ${assistant.name.ifBlank { "未命名助手" }}"
        }
        ModeToolSource(
            label = label,
            assistantId = selected.assistantId,
            chooseAssistant = { choice = SourceChoice(assistantId = it) },
            chooseConversation = { id, branch -> choice = SourceChoice(conversationId = id, branchId = branch) },
            conversation = available?.takeIf { selected.conversationId != null },
            enabledSkills = assistant?.enabledSkills.orEmpty(),
            history = if (selected.conversationId != null) available?.currentMessages.orEmpty()
                else assistant?.presetMessages.orEmpty(),
            loadTools = {
                check(available != null && assistant != null) { label }
                factory.createTools(
                    settings, assistant, settings.getChatModelOf(available), available.id,
                    workspaceCwd = available.workspaceCwd, allowCoreTools = core,
                )
            },
            ready = assistant != null,
        )
    }
}

@Composable
internal fun ModeToolSourcePicker(source: ModeToolSource, onPickMessages: (Conversation) -> Unit) {
    var showSources by remember { mutableStateOf(false) }
    var showChats by remember { mutableStateOf(false) }
    CardGroup {
        item(
            onClick = { showSources = true },
            overlineContent = { Text("工具来源") },
            headlineContent = { Text(source.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingContent = { Text("切换", color = MaterialTheme.colorScheme.primary) },
        )
    }
    source.conversation?.let { chat ->
        var showBranches by remember(chat.id) { mutableStateOf(false) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!chat.newConversation) {
                TextButton(onClick = { showBranches = true }) { Text("选择来源分支") }
            }
            TextButton(enabled = chat.messageNodes.isNotEmpty(), onClick = { onPickMessages(chat) }) {
                Text("从会话选消息")
            }
        }
        if (showBranches) {
            val repo: ConversationRepository = koinInject()
            ConversationBranchSheet(
                conversation = chat,
                title = "选择来源分支",
                onDismiss = { showBranches = false },
                loadTree = { repo.getConversationTree(chat.id) },
                findMessages = { repo.searchConversationMessages(chat.id, it) },
                onSelect = { id, _ ->
                    showBranches = false
                    source.chooseConversation(chat.id, id)
                },
            )
        }
    }
    if (showSources) ContextAssistantPicker(
        "选择工具来源", source.assistantId, onDismiss = { showSources = false },
        onSelect = { source.chooseAssistant(it); showSources = false },
    ) {
        CardGroup {
            item(
                onClick = { showSources = false; showChats = true },
                leadingContent = { CardGroupIcon(HugeIcons.Message01) },
                headlineContent = { Text("从已有会话选择") },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
        }
    }
    if (showChats) ContextConversationPicker("选择来源会话", null, { showChats = false }) {
        source.chooseConversation(it.id, null)
        showChats = false
    }
}
