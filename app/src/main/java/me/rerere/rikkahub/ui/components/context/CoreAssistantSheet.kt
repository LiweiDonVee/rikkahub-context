package me.rerere.rikkahub.ui.components.context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.coreassistant.CORE_ASSISTANT_ID
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskDraft
import me.rerere.rikkahub.data.ai.coreassistant.enableCoreAssistant
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.CoreTarget
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.components.ai.ModelListSheet
import me.rerere.rikkahub.ui.components.ai.rememberModelListState
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private enum class CoreSource(val label: String) { Prompt("系统提示词"), Injections("提示词注入") }

@Composable
internal fun CoreAssistantSheet(
    subject: Conversation? = null,
    messageId: Uuid? = null,
    onNavigate: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val store = koinInject<SettingsStore>()
    val drafts = koinInject<ChatDraftStore>()
    val repo = koinInject<ConversationRepository>()
    val settings = LocalSettings.current
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    val core = settings.getAssistantById(CORE_ASSISTANT_ID)
    val enabled = settings.coreAssistant.enabled
    var promptSource by remember { mutableStateOf(settings.coreAssistant.promptSourceId) }
    var injectionSource by remember { mutableStateOf(settings.coreAssistant.injectionSourceId) }
    var selectedModel by remember { mutableStateOf(core?.chatModelId) }
    val models = rememberModelListState(selectedModel ?: settings.chatModelId, settings.providers, ModelType.CHAT)
    var source by remember { mutableStateOf<CoreSource?>(null) }
    var showTasks by remember { mutableStateOf(false) }
    var pickTarget by remember { mutableStateOf(false) }
    var initialTask by remember { mutableStateOf<CoreTaskDraft?>(null) }
    val panelScroll = rememberScrollState()
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val dirty = promptSource != settings.coreAssistant.promptSourceId ||
        injectionSource != settings.coreAssistant.injectionSourceId || selectedModel != core?.chatModelId
    val previous by produceState<Conversation?>(null, core?.id) {
        if (core != null) value = repo.latestOtherChat(CORE_ASSISTANT_ID, subject?.id)
    }
    fun sourceName(id: Uuid?): String = id?.let { settings.getAssistantById(it)?.name?.ifBlank { "默认助手" } } ?: "不关联"
    fun leave() { onDismiss(); onNavigate() }
    fun openTaskChat(id: Uuid) {
        if (working) return
        working = true
        scope.launch {
            try {
                val target = checkNotNull(repo.getConversationById(id)) { "目标会话已删除" }
                check(store.awaitLoaded().getAssistantById(target.assistantId) != null) { "会话所属助手已删除" }
                leave()
                navigateToChatPage(nav, chatId = id, assistantId = target.assistantId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                showTasks = false
                error = failure.message ?: "暂时无法打开目标会话"
            } finally {
                working = false
            }
        }
    }
    fun applyChanges(open: Boolean = false, focus: Boolean = false, resumeId: Uuid? = null, disable: Boolean = false) {
        if (working) return
        working = true
        scope.launch {
            try {
                val chatId = resumeId ?: Uuid.random()
                if (focus && subject != null) {
                    check(repo.existsConversationById(subject.id)) { "这段聊天还没有保存" }
                    val branch = repo.getConversationTree(subject.id).branches.firstOrNull { it.active }
                    val label = buildString {
                        append(subject.title.ifBlank { "当前会话" })
                        if (messageId != null) {
                            val index = subject.messageNodes.indexOfFirst { it.currentMessage.id == messageId }
                            check(index >= 0) { "这条消息已不在当前分支" }
                            append(" · 第").append(index + 1).append("条消息")
                        }
                    }
                    drafts.save(chatId, ChatDraft(coreTarget = CoreTarget(subject.id, branch?.id, messageId, label)))
                }
                if (resumeId != null) check(repo.getConversationById(resumeId)?.assistantId == CORE_ASSISTANT_ID) {
                    "这段会话已移走或删除"
                }
                store.update { latest ->
                    if (disable) latest.copy(coreAssistant = latest.coreAssistant.copy(enabled = false))
                    else {
                        val next = latest.enableCoreAssistant(
                            latest.coreAssistant.copy(promptSourceId = promptSource, injectionSourceId = injectionSource),
                            select = open,
                        )
                        if (selectedModel == core?.chatModelId) next else next.copy(
                            assistants = next.assistants.map {
                                if (it.id == CORE_ASSISTANT_ID) it.copy(chatModelId = selectedModel) else it
                            }
                        )
                    }
                }
                if (open) {
                    leave()
                    navigateToChatPage(nav, chatId = chatId, assistantId = CORE_ASSISTANT_ID)
                } else onDismiss()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                showTasks = false
                error = failure.message ?: "暂时无法打开核心助手"
            } finally {
                working = false
            }
        }
    }

    fun back() {
        when {
            source != null -> source = null
            showTasks -> showTasks = false
            else -> onDismiss()
        }
    }
    ContextSheet(onDismiss = ::back) {
        if (showTasks && enabled) {
            BackHandler { showTasks = false }
            CoreTasksPanel(
                onBack = { showTasks = false },
                onOpen = ::openTaskChat,
                initialDraft = initialTask,
            )
            return@ContextSheet
        }
        val picking = source
        if (picking != null) {
            BackHandler { source = null }
            CoreSourcePicker(
                picking, settings.assistants.filterNot { it.id == CORE_ASSISTANT_ID },
                if (picking == CoreSource.Prompt) promptSource else injectionSource,
                back = { source = null },
            ) { id ->
                if (picking == CoreSource.Prompt) promptSource = id else injectionSource = id
                source = null
            }
            return@ContextSheet
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "关闭核心助手") }
            Text("核心助手", Modifier.weight(1f), style = MaterialTheme.typography.titleLargeEmphasized)
            if (enabled && dirty) {
                FilledTonalButton(onClick = { applyChanges() }, enabled = !working) { Text("保存设置") }
            }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(panelScroll).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (enabled) {
                val taskColors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                CardGroup {
                    item(
                        onClick = { pickTarget = true },
                        colors = taskColors,
                        leadingContent = {
                            CardGroupIcon(
                                HugeIcons.Forward02,
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary,
                            )
                        },
                        headlineContent = {
                            Text(
                                "发往其他会话",
                                style = MaterialTheme.typography.titleMediumEmphasized,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        },
                        supportingContent = { Text("委托助手、留言或请求回复", color = MaterialTheme.colorScheme.onSecondaryContainer) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, null, tint = MaterialTheme.colorScheme.onSecondaryContainer) },
                    )
                    item(
                        onClick = { initialTask = null; showTasks = true },
                        leadingContent = { CardGroupIcon(HugeIcons.Notification01) },
                        headlineContent = { Text("主动任务", style = MaterialTheme.typography.titleMediumEmphasized) },
                        supportingContent = { Text(coreTasksSummary()) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                    )
                }
            } else {
                CoreIntroduction()
            }
            val latest = previous
            val focus = subject?.takeIf { it.messageNodes.isNotEmpty() }
            if (focus != null || latest != null) CardGroup {
                if (focus != null) item(
                    onClick = { applyChanges(open = true, focus = true) },
                    leadingContent = { CardGroupIcon(HugeIcons.AiEditing) },
                    headlineContent = { Text((if (enabled) "" else "启用并") + if (messageId == null) "处理当前会话" else "处理这条消息") },
                    supportingContent = { Text("仅引用位置 · " + focus.title.ifBlank { "当前会话" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                )
                if (latest != null) item(
                    onClick = { applyChanges(open = true, resumeId = latest.id) },
                    leadingContent = { CardGroupIcon(HugeIcons.TransactionHistory) },
                    headlineContent = { Text(if (enabled) "继续上次对话" else "重新启用并继续上次对话") },
                    supportingContent = { Text(latest.title.ifBlank { "未命名会话" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                )
            }
            val preferences: @Composable () -> Unit = {
                if (core != null) CorePreferences(
                    core = core,
                    memory = { leave(); nav.navigate(Screen.AssistantMemory(CORE_ASSISTANT_ID.toString())) },
                    settings = { leave(); nav.navigate(Screen.AssistantDetail(CORE_ASSISTANT_ID.toString())) },
                )
            }
            if (enabled) preferences()
            CardGroup(title = { Text("新对话使用的模型") }) {
                val model = models.currentModel
                item(
                    onClick = models::open,
                    leadingContent = { CardGroupIcon(HugeIcons.Sparkles) },
                    headlineContent = { Text(model?.displayName?.ifBlank { model.modelId } ?: "选择聊天模型", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(if (model == null || ModelAbility.TOOL !in model.abilities) "管理操作需要支持工具调用的模型" else if (selectedModel == null) "跟随默认模型 · 支持工具调用" else "支持工具调用") },
                    trailingContent = {
                        if (selectedModel != null) TextButton(onClick = { selectedModel = null }) { Text("用默认") }
                        else Icon(HugeIcons.ArrowRight01, null)
                    },
                )
            }
            CardGroup(title = { Text("沿用已有助手的提示词") }) {
                CoreSource.entries.forEach { field ->
                    val prompt = field == CoreSource.Prompt
                    val id = if (prompt) promptSource else injectionSource
                    item(
                        onClick = { source = field },
                        leadingContent = { CardGroupIcon(if (prompt) HugeIcons.Message01 else HugeIcons.Book02) },
                        headlineContent = { Text(field.label) },
                        supportingContent = { Text(sourceName(id), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                    )
                }
            }
            Text(
                "每轮使用来源助手最新的提示词、模式或世界书。核心助手保留自己的设定和记忆。",
                Modifier.padding(horizontal = 6.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!enabled) preferences()
            if (enabled) TextButton(onClick = { applyChanges(disable = true) }, enabled = !working, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("关闭管理能力，保留会话与记忆") }
            Spacer(Modifier.height(6.dp))
        }
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = { applyChanges(open = true) }, enabled = !working,
            modifier = Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 50.dp),
        ) {
            Icon(HugeIcons.MessageAdd01, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (enabled) "开启新对话" else "启用并开始对话")
        }
    }
    if (pickTarget) {
        TaskTargetPicker(onDismiss = { pickTarget = false }) { id, label ->
            pickTarget = false
            initialTask = CoreTaskDraft("", "", targetId = id, targetLabel = label)
            showTasks = true
        }
    }
    ModelListSheet(models) { selectedModel = it.id }
}

@Composable
private fun CoreIntroduction() {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(HugeIcons.AiBrain01, null, Modifier.size(24.dp))
                Text("跨会话记住偏好，整理你的聊天", style = MaterialTheme.typography.titleMediumEmphasized)
            }
            Text(
                "核心助手可以整理聊天、编辑上下文、管理助手，也能向其他会话留言、提问或交办工作。跨会话发送前可以核对目标和内容。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "按需读取的内容会发给聊天模型。自动整理记忆时，相关内容会发给记忆设置中的模型。",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun CorePreferences(core: Assistant, memory: () -> Unit, settings: () -> Unit) {
    CardGroup(title = { Text("长期记忆与设置") }) {
        item(
            onClick = memory,
            leadingContent = { CardGroupIcon(HugeIcons.Brain02) },
            headlineContent = { Text("查看与编辑记忆") },
            supportingContent = {
                Text(
                    when {
                        !core.enableMemory -> "记忆已关闭"
                        core.useGlobalMemory -> "使用全局共享记忆"
                        core.autoConsolidateMemory -> "独立记忆 · 自动整理"
                        else -> "独立记忆 · 仅在对话中维护"
                    }
                )
            },
            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
        )
        item(
            onClick = settings,
            leadingContent = { CardGroupIcon(HugeIcons.Settings03) },
            headlineContent = { Text("助手设置") },
            supportingContent = { Text("自己的提示词、工具和记忆选项") },
            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
        )
    }
}

@Composable
private fun ColumnScope.CoreSourcePicker(
    source: CoreSource,
    assistants: List<Assistant>,
    selected: Uuid?,
    back: () -> Unit,
    choose: (Uuid?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val matches = remember(assistants, query, selected) {
        assistants.filter { it.name.ifBlank { "默认助手" }.contains(query.trim(), ignoreCase = true) }
            .sortedByDescending { it.id == selected }
    }
    LaunchedEffect(query) { list.scrollToItem(0) }
    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(HugeIcons.ArrowLeft01, "返回") }
        Text("选择" + source.label + "来源", style = MaterialTheme.typography.titleLargeEmphasized)
    }
    OutlinedTextField(
        value = query, onValueChange = { query = it }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        leadingIcon = { Icon(HugeIcons.Search01, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(HugeIcons.Cancel01, "清空搜索") }
        },
        placeholder = { Text("搜索助手") },
    )
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth().selectableGroup(),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item(key = "none") {
            ListItem(
                modifier = Modifier.clip(cardGroupItemShape(0, 1))
                    .selectable(selected == null, role = Role.RadioButton) { choose(null) },
                colors = CustomColors.listItemColors,
                leadingContent = { CardGroupIcon(HugeIcons.AiBrain01) },
                headlineContent = { Text("不关联") },
                supportingContent = { Text("只使用核心助手自己的设定") },
                trailingContent = { RadioButton(selected == null, null) },
            )
            Spacer(Modifier.height(10.dp))
        }
        if (matches.isEmpty()) {
            item {
                Text(
                    if (query.isBlank()) "暂无其他助手" else "没有找到匹配的助手",
                    modifier = Modifier.padding(8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        itemsIndexed(matches, key = { _, assistant -> assistant.id.toString() }) { index, assistant ->
            val name = assistant.name.ifBlank { "默认助手" }
            val checked = selected == assistant.id
            ListItem(
                modifier = Modifier.clip(cardGroupItemShape(index, matches.size))
                    .selectable(checked, role = Role.RadioButton) { choose(assistant.id) },
                colors = CustomColors.listItemColors,
                leadingContent = { UIAvatar(name, assistant.avatar, Modifier.size(40.dp)) },
                headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Text(
                        if (source == CoreSource.Prompt) assistant.systemPrompt.trim().ifBlank { "尚未设置系统提示词" }
                        else "${assistant.modeInjectionIds.size} 个模式 · ${assistant.lorebookIds.size} 本世界书",
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingContent = { RadioButton(checked, null) },
            )
        }
    }
}
