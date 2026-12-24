package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.context.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.RequestDifference
import me.rerere.ai.provider.diffRequests
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.RequestReviewGate
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentKind
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentTarget
import me.rerere.rikkahub.data.ai.coreassistant.adjustmentFields
import me.rerere.rikkahub.service.saveEditedParts
import me.rerere.rikkahub.data.ai.TAVERN_WORLD_INFO_SOURCE
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.data.db.entity.ContextRequestEntity
import me.rerere.rikkahub.data.db.entity.ContextRequestSummary
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.ui.*
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.toLocalDateTime
import java.time.Instant
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private class ContextAdjustmentSnapshot(
    val messages: List<UIMessage>,
    val focus: Uuid,
    val branchId: String?,
    val targets: List<CoreAdjustmentTarget>,
)

@Composable
fun ContextWorkbench(conversationId: Uuid, initialMessageId: Uuid, onDismiss: () -> Unit) {
    val service: ChatService = koinInject()
    val navigator = LocalNavController.current
    val settings = LocalSettings.current
    var rawInput by remember(conversationId) { mutableStateOf<String?>(null) }
    var inspect by remember(conversationId) { mutableStateOf<RequestDraft?>(null) }
    val scope = rememberCoroutineScope()
    val conversation by remember(conversationId) { service.getConversationFlow(conversationId) }.collectAsState()
    val job by remember(conversationId) { service.getGenerationJobStateFlow(conversationId) }.collectAsState(null)
    var messageId by remember { mutableStateOf(initialMessageId) }
    val visibleMessages = remember(conversation.messageNodes) { conversation.currentMessages }
    val message = remember(visibleMessages, messageId) { visibleMessages.find { it.id == messageId } }
    var error by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var editorMessage by remember { mutableStateOf<UIMessage?>(null) }
    var appendedPart by remember { mutableStateOf<UIMessagePart?>(null) }
    var insertionPosition by remember { mutableStateOf<ContextInsertionPosition?>(null) }
    var choosingMessage by remember { mutableStateOf(false) }
    var openCore by remember { mutableStateOf(false) }
    var adjustment by remember { mutableStateOf<ContextAdjustmentSnapshot?>(null) }
    var editorBranch by remember { mutableStateOf<String?>(null) }
    var focusPart by remember { mutableIntStateOf(0) }
    var picker by remember { mutableStateOf<ContextPicker?>(null) }
    var adding by remember { mutableStateOf(false) }
    var replayPart by remember { mutableStateOf<Int?>(null) }
    var reanswer by remember { mutableStateOf<AskUserHistoryAnchor?>(null) }
    var selection by remember { mutableStateOf(ContextSelection()) }
    LaunchedEffect(messageId) { selection = message?.contextState?.requestSelection ?: ContextSelection() }
    var createBranch by remember { mutableStateOf(false) }
    var newVariant by remember { mutableStateOf(false) }
    var gate by remember { mutableStateOf<RequestReviewGate?>(null) }
    val busy = working || job?.isActive == true
    fun perform(action: suspend () -> Unit) {
        scope.launch {
            working = true; error = null; feedback = null
            try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName }
            finally { working = false }
        }
    }
    fun edit(newPart: UIMessagePart? = null, index: Int = 0) {
        focusPart = if (newPart == null) index else message?.parts?.size ?: 0
        appendedPart = newPart
        val original = message ?: return
        perform {
            editorBranch = service.contextBranchId(conversationId)
            editorMessage = original
        }
    }
    fun adjust(partIndex: Int? = null) {
        val focus = message ?: return
        val messages = visibleMessages
        perform {
            val path = service.contextBranchId(conversationId)
            val fields = focus.adjustmentFields()
            val initial = if (partIndex != null) {
                fields.filter { it.partIndex == partIndex }
            } else {
                fields.filter { it.kind == CoreAdjustmentKind.Text && it.partIndex !in focus.contextState.excludedParts }
            }
            adjustment = ContextAdjustmentSnapshot(messages, focus.id, path, initial.map { CoreAdjustmentTarget(it) })
        }
    }
    fun insert(before: Boolean) {
        val node = conversation.getMessageNodeByMessageId(messageId)
        insertionPosition = if (node == null) ContextInsertionPosition.End else if (before) ContextInsertionPosition.Before(node.id) else ContextInsertionPosition.After(node.id)
    }
    fun preview(part: Int?, continueAfter: Boolean) = perform {
        gate = service.previewContextRequest(
            conversationId, messageId, part, continueAfter, selection, newVariant,
            branchOnConfirm = createBranch,
        )
    }
    WorkbenchWindow(onDismiss) { page ->
        Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            val ordered = if (page == 1) remember(visibleMessages, selection.messageOrder) {
                orderContextMessages(visibleMessages, selection.messageOrder, strict = false)
            } else emptyList()
            val inspector = if (page == 2) rememberRequestInspector(
                conversationId, messageId, service,
                onImport = { rawInput = it },
                onSkill = { name ->
                    onDismiss()
                    navigator.navigate(me.rerere.rikkahub.Screen.SkillDetail(name))
                },
                onSource = { source ->
                    perform {
                        val id = Uuid.parse(source.conversationId)
                        val sourceConversation = service.getConversation(id) ?: error("来源会话已删除")
                        val node = sourceConversation.getMessageNodeByMessageId(Uuid.parse(source.messageId)) ?: error("来源是运行时内容或已删除")
                        onDismiss()
                        navigateToChatPage(navigator, id, nodeId = node.id)
                    }
                },
            ) else null
            LazyColumn(
                Modifier.fillMaxSize().graphicsLayer(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(if (page == 1) 2.dp else 16.dp),
            ) {
                if (error != null || feedback != null || working) item {
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    feedback?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                }
                if (page != 3) item {
                    val label = message?.let { contextRoleLabel(it.role) } ?: "历史消息"
                    val preview = message?.let { partPreview(it.parts.firstOrNull()) }.orEmpty().ifBlank { "选择消息" }
                    val detail = "${message?.parts?.size ?: 0} 项内容 · 点按切换消息"
                    Row(
                        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier.weight(1f).clickable(role = Role.Button) { choosingMessage = true }
                                .clearAndSetSemantics { contentDescription = "$label，$preview，$detail" }
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CardGroupIcon(HugeIcons.Message01)
                            Column(Modifier.weight(1f)) {
                                Text(label, style = MaterialTheme.typography.labelMedium)
                                Text(preview, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (message != null) ItemActionMenu(listOf(
                                ItemAction("交给核心助手", HugeIcons.AiBrain01, enabled = !busy) { openCore = true },
                                ItemAction("插入消息之前", HugeIcons.Add01, enabled = !busy) { insert(true) },
                                ItemAction("插入消息之后", HugeIcons.Add01, enabled = !busy) { insert(false) },
                                ItemAction(stringResource(R.string.chat_branch_create_here), HugeIcons.Copy01, enabled = !busy) { perform {
                                    service.createConversationBranch(conversationId, messageId)
                                    onDismiss()
                                } },
                                ItemAction("恢复原始内容", HugeIcons.Refresh03, enabled = !busy && message.contextState.originalParts != null) { perform { service.restoreContextMessage(conversationId, message.id) } },
                            )) else Icon(HugeIcons.ArrowDown01, null)
                    }
                }
                when (page) {
                    0 -> {
                        item {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("消息内容", Modifier.weight(1f), style = MaterialTheme.typography.titleMediumEmphasized)
                                if (message != null && message.parts.size > 1) {
                                    TextButton(enabled = !busy, onClick = { picker = ContextPicker.Order; edit() }) {
                                        Icon(HugeIcons.Sorting01, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("排序")
                                    }
                                }
                                Box {
                                    FilledTonalIconButton(onClick = { adding = true }, enabled = !busy && message != null) { Icon(HugeIcons.Add01, "添加内容") }
                                    DropdownMenu(adding, { adding = false }) {
                                        DropdownMenuItem(text = { Text("正文") }, leadingIcon = { Icon(HugeIcons.Text, null) }, onClick = { adding = false; edit(UIMessagePart.Text("")) })
                                        DropdownMenuItem(text = { Text("思考") }, leadingIcon = { Icon(HugeIcons.Brain02, null) }, onClick = { adding = false; edit(UIMessagePart.Reasoning("").withUserReasoning("")) })
                                        DropdownMenuItem(text = { Text("工具调用") }, leadingIcon = { Icon(HugeIcons.Code, null) }, onClick = { adding = false; picker = ContextPicker.Tool; edit() })
                                        DropdownMenuItem(text = { Text("Skill 与参考资料") }, leadingIcon = { Icon(HugeIcons.MagicWand01, null) }, onClick = { adding = false; picker = ContextPicker.Skill; edit() })
                                    }
                                }
                            }
                            if (message != null) {
                                CardGroup {
                                    switchItem(checked = !message.contextState.excluded, enabled = !busy, onCheckedChange = { included -> perform { service.setContextExclusion(conversationId, message.id, excluded = !included) } }, headlineContent = { Text("下次请求包含此消息") })
                                }
                                Spacer(Modifier.height(12.dp))
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(onClick = { edit() }, enabled = !busy) {
                                        Icon(HugeIcons.Edit03, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("编辑完整内容")
                                    }
                                    FilledTonalButton(onClick = { adjust() }, enabled = !busy) {
                                        Icon(HugeIcons.AiBrain01, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("核心助手调整")
                                    }
                                    TextButton(onClick = {
                                        inspect = RequestDraft(settings, conversation, listOf(message), visibleMessages, selection)
                                    }) { Text("查看请求") }
                                    TextButton(onClick = { rawInput = "" }, enabled = !busy) { Text("导入原始请求") }
                                }
                            } else FilledTonalButton(onClick = { insert(false) }, enabled = !busy) { Text("插入消息") }
                        }
                        if (message != null) {
                            item {
                                val toolSteps = remember(message.parts) {
                                    message.parts.filterIsInstance<UIMessagePart.Tool>()
                                        .mapNotNull { it.toolBatchId }.distinct()
                                        .mapIndexed { index, id -> id to index + 1 }.toMap()
                                }
                                CardGroup {
                                    if (message.parts.isEmpty()) item(headlineContent = { Text("这条消息还没有内容") }, supportingContent = { Text("点按上方 + 添加正文或思考。") }, leadingContent = { CardGroupIcon(HugeIcons.Add01) })
                                    message.parts.forEachIndexed { index, part ->
                                        val search = part.webSearchSummary()
                                        item(onClick = {
                                            if (search != null) picker = ContextPicker.Search
                                            edit(index = index)
                                        }, leadingContent = {
                                            TypeButton(part, index, enabled = !busy) { picker = ContextPicker.Type; edit(index = index) }
                                        },
                                            headlineContent = {
                                                Text(if (search == null) contextPartLabel(part) else "编辑网页搜索")
                                            },
                                            overlineContent = {
                                                (part as? UIMessagePart.Tool)?.toolBatchId?.let(toolSteps::get)?.let { step ->
                                                    Text(stringResource(R.string.workbench_tool_step, step))
                                                }
                                            },
                                            supportingContent = { Text(search ?: partPreview(part).ifBlank { "空内容" }, maxLines = 4, overflow = TextOverflow.Ellipsis) },
                                            trailingContent = { Row(verticalAlignment = Alignment.CenterVertically) {
                                                Switch(index !in message.contextState.excludedParts, enabled = !busy, onCheckedChange = { included -> perform { service.setContextExclusion(conversationId, message.id, index, !included) } })
                                                ItemActionMenu(buildList {
                                                    add(ItemAction("编辑内容", HugeIcons.Edit03, enabled = !busy) { edit(index = index) })
                                                    if (part is UIMessagePart.Text || part is UIMessagePart.Reasoning ||
                                                        part is UIMessagePart.Tool && part.isExecuted || part is UIMessagePart.ServerTool && search != null
                                                    ) {
                                                        add(ItemAction("请核心助手调整此项", HugeIcons.AiBrain01, enabled = !busy) { adjust(index) })
                                                    }
                                                    add(ItemAction("更改类型", HugeIcons.ArrowDataTransferVertical, enabled = !busy) { picker = ContextPicker.Type; edit(index = index) })
                                                    add(ItemAction("从这里重新生成", HugeIcons.Refresh03, enabled = !busy) { preview(index, false) })
                                                    if (part is UIMessagePart.Tool) {
                                                        if (part.toolName == ASK_USER_TOOL_NAME) {
                                                            if (part.askUserQuestions().isNotEmpty()) {
                                                                add(ItemAction(stringResource(R.string.chat_message_tool_ask_reanswer), HugeIcons.BubbleChatQuestion, enabled = !busy) {
                                                                    reanswer = AskUserHistoryAnchor(message.id, index, part)
                                                                })
                                                            }
                                                        } else {
                                                            add(ItemAction("重新执行工具", HugeIcons.Play, enabled = !busy) { replayPart = index })
                                                        }
                                                        add(ItemAction("从结果继续", HugeIcons.ArrowRight01, enabled = !busy) { preview(index, true) })
                                                    }
                                                }, contentDescription = "${contextPartLabel(part)} · ${stringResource(R.string.more_options)}")
                                            } },
                                        )
                                    }
                                }
                                Text("编辑保存后保留后续消息；需要独立路径时可创建会话分支。", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (message.contextState.toolRuns.isNotEmpty()) item {
                                CardGroup(title = { Text("工具执行记录") }) {
                                    message.contextState.toolRuns.forEach { run -> formItem(headlineContent = { Text(run.tool.toolName) }, supportingContent = { Text(run.status) }, leadingContent = { CardGroupIcon(HugeIcons.Code) }) { JsonTree(JsonInstant.encodeToJsonElement(UIMessagePart.serializer(), run.tool), "执行结果") } }
                                }
                            }
                        }
                    }
                    1 -> {
                        item {
                            Spacer(Modifier.height(14.dp))
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("本次携带内容", Modifier.weight(1f).widthIn(min = 96.dp).semantics { heading() }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                                Button(onClick = { preview(null, false) }, enabled = message != null && !busy) { Text("预览重新生成") }
                                FilledTonalButton(onClick = { preview(null, true) }, enabled = message != null && !busy) { Text("预览继续") }
                            }
                            TextButton(enabled = message != null, onClick = {
                                val anchor = message ?: return@TextButton
                                val history = contextAtBreakpoint(visibleMessages, anchor.id, null, true, selection)
                                val ids = history.mapTo(HashSet()) { it.id.toString() }
                                inspect = RequestDraft(
                                    settings, conversation, history, history,
                                    selection.copy(messageOrder = selection.messageOrder.filter { it in ids }),
                                    label = "断点前文",
                                    description = "按「预览继续」组装到所选消息为止，后续消息不参与。",
                                    startFull = true,
                                    tavernGenerationType = if (anchor.role == MessageRole.ASSISTANT) "continue" else "normal",
                                )
                            }) { Text("查看请求") }
                            Spacer(Modifier.height(8.dp))
                            CardGroup {
                                switchItem(selection.includeReasoning, { selection = selection.copy(includeReasoning = it) }, leadingContent = { CardGroupIcon(HugeIcons.Brain02) }, headlineContent = { Text("历史 Thinking") })
                                switchItem(selection.includeSkills, { selection = selection.copy(includeSkills = it) }, leadingContent = { CardGroupIcon(HugeIcons.Code) }, headlineContent = { Text("Skills") })
                                switchItem(selection.includeToolCalls, { selection = selection.copy(includeToolCalls = it) }, headlineContent = { Text("历史 Tool Calls") })
                                switchItem(selection.includeToolResults, { selection = selection.copy(includeToolResults = it) }, supportingContent = { Text("调用与结果按协议成对携带。") }, headlineContent = { Text("历史 Tool Results") })
                            }
                            Spacer(Modifier.height(16.dp))
                            CardGroup(title = { Text("保留路径") }) {
                                switchItem(createBranch, { createBranch = it }, headlineContent = { Text("确认后创建会话分支") })
                                switchItem(newVariant, { newVariant = it }, headlineContent = { Text("保留为可切换的回复版本") })
                            }
                        }
                        item {
                            Text("消息与顺序", Modifier.padding(start = 4.dp, top = 22.dp, bottom = 6.dp),
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                        }
                        itemsIndexed(ordered, key = { _, row -> row.contextKey }, contentType = { _, _ -> "order" }) { index, row ->
                            val id = row.contextKey
                            ListItem(
                                modifier = Modifier.clip(cardGroupItemShape(index, ordered.size)),
                                colors = CustomColors.listItemColors,
                                leadingContent = {
                                    Checkbox(id !in selection.excludedMessages, { included ->
                                        val excluded = selection.excludedMessages
                                        selection = selection.copy(excludedMessages = if (included) excluded - id else excluded + id)
                                    })
                                },
                                content = { Text(contextRoleLabel(row.role)) },
                                supportingContent = {
                                    val text = remember(row.parts) { partPreview(row.parts.firstOrNull()) }
                                    Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                },
                                trailingContent = {
                                    ItemActionMenu(listOf(-1 to "上移", 1 to "下移").map { (delta, label) ->
                                        ItemAction(label, if (delta < 0) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, enabled = index + delta in ordered.indices) {
                                            val ids = ordered.mapTo(ArrayList(ordered.size)) { it.contextKey }
                                            ids.add(index + delta, ids.removeAt(index))
                                            selection = selection.copy(messageOrder = ids)
                                        }
                                    })
                                },
                            )
                        }
                    }
                    2 -> inspector?.invoke(this)
                    3 -> item { ContextTransferPanel(fixedSource = conversation, initialMessageId = messageId, enabled = !busy, onDone = { target, nodes -> onDismiss(); navigateToChatPage(navigator, target, nodeId = nodes.firstOrNull()) }) }
                }
            }
        }
    }
    if (choosingMessage) ContextSheet({ choosingMessage = false }) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("选择消息", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = { choosingMessage = false }) { Icon(HugeIcons.Cancel01, "关闭") }
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(visibleMessages, key = { it.id }) { selected -> CardGroup { item(onClick = { messageId = selected.id; choosingMessage = false }, headlineContent = { Text(contextRoleLabel(selected.role)) }, supportingContent = { Text(partPreview(selected.parts.firstOrNull()), maxLines = 3, overflow = TextOverflow.Ellipsis) }, leadingContent = { CardGroupIcon(HugeIcons.Message01) }) } }
        }
    }
    if (openCore) CoreAssistantSheet(subject = conversation, messageId = messageId, onNavigate = onDismiss) { openCore = false }
    adjustment?.let { frozen ->
        CoreAdjustmentSheet(
            messages = frozen.messages,
            focusedMessageId = frozen.focus,
            initialTargets = frozen.targets,
            onApply = { changes ->
                val saved = service.applyContextAdjustments(conversationId, frozen.branchId, frozen.messages, changes)
                messageId = saved[frozen.focus]?.id ?: frozen.focus
                feedback = "已更新 " + saved.size + " 条消息"
            },
            onDismiss = { adjustment = null },
        )
    }
    editorMessage?.let { original -> MessagePartsEditor(original, onDismiss = { editorMessage = null; appendedPart = null; picker = null }, initialNewPart = appendedPart,
        loadTools = { service.authorizedContextTools(conversationId) },
        enabledSkills = LocalSettings.current.getAssistantOf(conversation).enabledSkills,
        toolHistory = visibleMessages,
        requestDraft = { draft ->
            RequestDraft(settings, conversation, listOf(draft), visibleMessages.map { if (it.id == draft.id) draft else it }, selection)
        },
        initialPicker = picker,
        initialPartIndex = focusPart,
        adjustmentContext = { draft ->
            visibleMessages.map { if (it.id == draft.id) draft else it }
        },
        onSave = { edited, indices ->
            messageId = service.reviseContextOnPath(conversationId, editorBranch, original) {
                it.saveEditedParts(edited.parts, indices)
            }.id
        },
    ) }
    insertionPosition?.let { position -> ContextInsertionSheet(conversation, position, onDismiss = { insertionPosition = null }, onInserted = { nodes ->
        insertionPosition = null
        service.getConversationFlow(conversationId).value.messageNodes.firstOrNull { it.id == nodes.firstOrNull() }?.let { messageId = it.currentMessage.id }
    }) }
    inspect?.let { draft ->
        DraftRequestSheet(draft, onDismiss = { inspect = null }) { raw ->
            inspect = null
            rawInput = raw
        }
    }
    rawInput?.let { source ->
        val after = conversation.getMessageNodeByMessageId(messageId)?.let { ContextInsertionPosition.After(it.id) }
        RawContextInsertion(conversation, after ?: ContextInsertionPosition.End, source, onDismiss = { rawInput = null }) { nodes ->
            rawInput = null
            service.getConversationFlow(conversationId).value.messageNodes.firstOrNull { it.id == nodes.firstOrNull() }?.let {
                messageId = it.currentMessage.id
            }
            feedback = "已插入 ${nodes.size} 条消息"
        }
    }
    reanswer?.let { anchor ->
        AskUserReanswerSheet(
            conversationId = conversationId,
            anchor = anchor,
            onDismiss = { reanswer = null },
            onSaved = { messageId = it },
            onSend = onDismiss,
        )
    }
    replayPart?.let { index -> AlertDialog(onDismissRequest = { replayPart = null }, title = { Text("重新执行此工具？") }, text = { Text("使用已保存的参数运行所选工具。工具可能产生外部副作用。") }, confirmButton = { TextButton(onClick = { perform { service.rerunContextTool(conversationId, messageId, index, confirmedSideEffects = true); replayPart = null } }) { Text("执行工具") } }, dismissButton = { TextButton(onClick = { replayPart = null }) { Text("取消") } }) }
    gate?.let { active -> RequestPreviewDialog(active, onDismiss = { active.cancel(); gate = null }, onSend = { gate = null; onDismiss() }) }
}

private fun partPreview(part: UIMessagePart?): String = when (part) {
    is UIMessagePart.Text -> part.text
    is UIMessagePart.Reasoning -> part.reasoning
    is UIMessagePart.Tool -> (skillDisplayPath(part.toolName, part.input) ?: (part.toolName + "\n" + part.input)) +
        "\n" + part.output.joinToString("\n") { it.contextText() }
    is UIMessagePart.Document -> part.fileName
    is UIMessagePart.Image -> part.url
    null -> ""
    else -> part.contextText()
}.take(400)

private class ArchiveEntry(
    val record: ContextRequestEntity,
    val body: String,
    val response: String,
    val sources: List<ContextSource>,
    val worldInfo: List<String>,
    val tree: Result<JsonElement>,
)

private class ArchiveView(
    val snapshots: List<ContextRequestSummary>,
    val options: List<ContextRequestSummary>,
    val selected: ContextRequestSummary?,
    val entry: ArchiveEntry?,
)

@Composable
private fun rememberRequestInspector(
    conversationId: Uuid,
    messageId: Uuid,
    service: ChatService,
    onImport: (String) -> Unit,
    onSkill: (String) -> Unit,
    onSource: (ContextSource) -> Unit,
): LazyListScope.() -> Unit {
    val store = service.contextRequestStore
    var all by remember { mutableStateOf(false) }
    var selectedId by remember(messageId) { mutableStateOf<String?>(null) }
    var compareId by remember(messageId) { mutableStateOf<String?>(null) }
    var view by remember(conversationId, messageId, all, selectedId) { mutableStateOf<ArchiveView?>(null) }
    // Select, load and parse off the UI thread in one pass. No frame should expose a
    // previous selection's body under a new title or show an empty archive while loading.
    LaunchedEffect(conversationId, messageId, all, selectedId) {
        val focus = messageId.toString()
        val showAll = all
        val chosen = selectedId
        store.dao.observeSummaries(conversationId.toString()).distinctUntilChanged().collectLatest { snapshots ->
            val last = view?.entry
            view = withContext(Dispatchers.Default) {
                val options = if (showAll) snapshots else snapshots.filter { it.responseMessageId == focus }
                val selected = options.find { it.id == chosen } ?: options.firstOrNull()
                val entry = when {
                    selected == null -> null
                    last != null && last.record.id == selected.id &&
                        last.record.generationStatus == selected.generationStatus -> last
                    else -> store.dao.get(selected.id)?.let { record ->
                        val sources = JsonInstant.decodeFromString<List<ContextSource>>(record.sources)
                        val (worldInfo, messages) = sources.partition { it.kind == TAVERN_WORLD_INFO_SOURCE }
                        val body = store.body(record.id)
                        ArchiveEntry(
                            record, body, store.response(record.runId), messages,
                            worldInfo.map { it.description }, runCatching { JsonInstant.parseToJsonElement(body) },
                        )
                    }
                }
                ArchiveView(snapshots, options, selected, entry)
            }
        }
    }
    val snapshots = view?.snapshots.orEmpty()
    val options = view?.options.orEmpty()
    val selected = view?.selected
    val current = view?.entry
    val createdAt = remember(selected?.createdAt) {
        selected?.let { Instant.ofEpochMilli(it.createdAt).toLocalDateTime() }
    }
    val compared = snapshots.find { it.id == compareId && it.id != selected?.id }
    var requestChanges by remember(current, compared?.id) { mutableStateOf(emptyList<RequestDifference>()) }
    var responseChanges by remember(current, compared?.id, compared?.generationStatus) {
        mutableStateOf<List<RequestDifference>?>(null)
    }
    LaunchedEffect(current, compared?.id, compared?.generationStatus) {
        if (current == null || compared == null) return@LaunchedEffect
        suspend fun differences(before: String, after: String) = withContext(Dispatchers.Default) {
            diffRequests(before, after)
        }
        val before = store.body(compared.id)
        if (before.isNotEmpty() && current.body.isNotEmpty()) requestChanges = differences(before, current.body)
        val reply = store.response(compared.runId)
        if (reply.isNotEmpty() && current.response.isNotEmpty()) responseChanges = differences(reply, current.response)
    }
    return {
        if (selected != null && current != null) {
            val record = current.record
            item(key = "body-${record.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(current.record.model, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    Text("${record.endpoint}\n${selected.transportStatus} · ${selected.generationStatus} · attempts=${selected.attempts}", style = MaterialTheme.typography.bodySmall)
                    if (record.rawEdited) Text("发送前已编辑原始正文。来源关联表示构建来源，修改后的字段可能不再与来源一一对应。")
                    if (record.redactedPaths != "[]") Text("认证字段已隐藏：${record.redactedPaths}")
                    if (current.body.isNotEmpty()) {
                        RequestBodyView(current.body, readOnly = true, onChange = {}, tree = current.tree)
                        TextButton(onClick = { onImport(current.body) }) { Text("从此请求导入") }
                    }
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ContextToggle("查看本会话全部请求", all) { all = it }
                if (view == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (selected == null) Text("没有已记录请求。升级前的实际请求未知，不能从当前历史倒推出原始请求。")
                else ContextChoice("请求", "$createdAt · ${selected.protocol}", {
                    options.map { it.id to "${Instant.ofEpochMilli(it.createdAt).toLocalDateTime()} · ${it.protocol} · ${it.id.take(8)}" }
                }) { selectedId = it }
            }
        }
        if (selected != null && current == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (selected != null && current != null) {
            val record = current.record
            item(key = "record-${record.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TavernWorldInfoEvidence(current.worldInfo)
                    Text("正文 SHA-256：${record.bodySha256}", style = MaterialTheme.typography.labelSmall)
                    Text("本轮归档回复", style = MaterialTheme.typography.titleSmall)
                    Text("这是该轮结束时保存的回复或中断片段，同轮多个请求共享；不是服务商原始响应。后续直接编辑不会覆盖它。", style = MaterialTheme.typography.bodySmall)
                    if (current.response.isEmpty()) Text("未记录回复内容。")
                    else ParsedJsonTree(current.response, "归档回复")
                    Text("排除记录", style = MaterialTheme.typography.titleSmall)
                    ParsedJsonTree(record.exclusions, "未进入构建上下文")
                    Text("来源", style = MaterialTheme.typography.titleSmall)
                }
            }
            items(current.sources, contentType = { "request-source" }) { source ->
                TextButton(onClick = { onSource(source) }) { Text("${source.description} · ${source.messageId.take(8)}") }
                source.skillName?.let { name -> TextButton(onClick = { onSkill(name) }) { Text("Skill 来源：$name") } }
            }
            item {
                Text("Provider 未出现在正文中的内部状态为未知。结构视图展示实际正文，不能把历史中已保存的 Thinking 当作已发送。", style = MaterialTheme.typography.bodySmall)
                ContextChoice("对比另一次请求", compared?.id?.take(8) ?: "选择请求", {
                    snapshots.filter { it.id != record.id }.map { it.id to "${it.createdAt} · ${it.model} · ${it.id.take(8)}" }
                }) { compareId = it }
            }
            items(requestChanges) { RequestChange(it) }
            responseChanges?.let { changes ->
                item { Text("两轮归档回复差异", style = MaterialTheme.typography.titleSmall) }
                items(changes) { RequestChange(it) }
            }
        }
    }
}

@Composable
private fun RequestChange(difference: RequestDifference) {
    Text(difference.path, style = MaterialTheme.typography.titleSmall)
    difference.before?.let { JsonTree(it, "之前") }
    difference.after?.let { JsonTree(it, "之后") }
}

@Composable
fun RequestPreviewDialog(gate: RequestReviewGate, onDismiss: () -> Unit, onSend: () -> Unit) {
    val preview by gate.preview.collectAsState()
    val failure by gate.failure.collectAsState()
    var body by remember(preview) { mutableStateOf(preview?.body.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "取消预览") }
            Text(if (preview?.purpose == "ocr") "附件 OCR 请求预览" else "请求预览", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            FilledTonalButton(enabled = preview != null, onClick = {
                try {
                    val isOcr = preview?.purpose == "ocr"
                    gate.confirm(body)
                    if (!isOcr) onSend()
                } catch (e: Exception) { error = e.message }
            }) { Text(if (preview?.purpose == "ocr") "发送 OCR 请求" else "确认发送") }
        }
            Column(Modifier.weight(1f).fillMaxWidth().padding(16.dp).verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (preview == null) { if (failure == null) CircularProgressIndicator() else Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error) }
                else {
                    CardGroup { item(headlineContent = { Text(preview!!.protocol) }, supportingContent = { Text(preview!!.endpoint) }, leadingContent = { CardGroupIcon(HugeIcons.Code) }) }
                    TavernWorldInfoEvidence(preview!!.worldInfo)
                    if (preview!!.notices.isNotEmpty()) CardGroup(title = { Text("思考携带说明") }) {
                        preview!!.notices.forEach { notice -> item(headlineContent = { Text(notice) }, leadingContent = { CardGroupIcon(HugeIcons.Brain02) }) }
                    }
                    if (preview!!.purpose == "ocr") Text("此请求把附件发给已配置的 OCR 模型。完成后会继续展示聊天模型的最终请求。", style = MaterialTheme.typography.bodySmall)
                    Text("确认前不会发送此请求。粘贴或打开 JSON 可替换本次正文，地址与认证沿用当前配置。请先移除正文中的密钥。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    RequestBodyView(body, readOnly = false, onChange = { body = it })
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
    }
    DisposableEffect(gate) { onDispose { gate.cancel() } }
}

@Composable
private fun TavernWorldInfoEvidence(entries: List<String>) {
    if (entries.isEmpty()) return
    CardGroup(title = { Text("本次命中的世界书") }) {
        entries.forEach { entry -> item(headlineContent = { Text(entry) }) }
    }
}

/** Shared renderer for an unsent preview and the recorded wire body. */
@Composable
private fun RequestBodyTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        text = label,
        modifier = Modifier.clip(if (selected) MaterialTheme.shapes.medium else MaterialTheme.shapes.extraLarge)
            .background(if (selected) colors.primary else colors.surfaceContainerHigh)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .heightIn(min = 44.dp).wrapContentHeight().padding(horizontal = 16.dp, vertical = 8.dp),
        color = if (selected) colors.onPrimary else colors.onSurface,
        style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
internal fun RequestBodyView(
    body: String,
    readOnly: Boolean,
    onChange: (String) -> Unit,
    tree: Result<JsonElement>? = null,
    startRaw: Boolean = !readOnly,
    fileLabel: String = "request",
    readOnlyLabel: String = "原始正文",
) {
    var raw by remember { mutableStateOf(startRaw) }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RequestBodyTab(if (readOnly) readOnlyLabel else "编辑正文", raw) { raw = true }
            RequestBodyTab("结构视图", !raw) { raw = false }
        }
        RequestBodyActions(body, readOnly, fileLabel) { value ->
            onChange(value)
            raw = true
        }
    }
    if (raw) RequestTextField(body, readOnly, onChange)
    else if (tree == null) ParsedJsonTree(body, "Request")
    else tree.getOrNull()?.let { JsonTree(it, "Request") } ?: Text("JSON 格式有误")
}

@Composable
private fun ParsedJsonTree(raw: String, label: String) {
    var parsed by remember(raw) { mutableStateOf<Result<JsonElement>?>(null) }
    LaunchedEffect(raw) {
        parsed = withContext(Dispatchers.Default) { runCatching { JsonInstant.parseToJsonElement(raw) } }
    }
    val result = parsed
    if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else result.getOrNull()?.let { JsonTree(it, label) } ?: Text("JSON 格式有误")
}

@Composable
private fun JsonTree(value: JsonElement, label: String) {
    var expanded by remember(label, value) { mutableStateOf(false) }
    val count = when (value) {
        is JsonObject -> value.size
        is JsonArray -> value.size
        else -> 0
    }
    val preview = remember(value) {
        when {
            count > 0 -> "$count 项"
            value is JsonPrimitive && value.isString && value.content.length > 160 ->
                JsonPrimitive(value.content.take(160)).toString().take(160)
            else -> value.toString().take(160)
        }
    }
    Column(Modifier.padding(start = 8.dp, top = 4.dp)) {
        CardGroup { item(onClick = { expanded = !expanded }, headlineContent = { Text(label, style = MaterialTheme.typography.bodyMedium) }, supportingContent = { Text(preview, maxLines = 3, overflow = TextOverflow.Ellipsis) }, trailingContent = { Icon(if (expanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01, null) }) }
        if (expanded) {
            val groupSize = 40
            var start by remember(label, value) { mutableIntStateOf(0) }
            val end = minOf(count, start + groupSize)
            if (count > groupSize) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = start > 0, onClick = { start -= groupSize }) { Text("上一组") }
                    Text("${start + 1}–$end / $count", style = MaterialTheme.typography.labelMedium)
                    TextButton(enabled = end < count, onClick = { start = end }) { Text("下一组") }
                }
            }
            when {
                count == 0 -> {
                    val literal = remember(value) { value.toString() }
                    if (literal.length > 4096) RequestTextField(literal, readOnly = true, onChange = {})
                    else SelectionContainer { Text(literal, style = MaterialTheme.typography.bodySmall) }
                }
                value is JsonObject -> value.entries.asSequence().drop(start).take(groupSize).forEach { (key, child) ->
                    JsonTree(child, key)
                }
                value is JsonArray -> for (index in start until end) JsonTree(value[index], index.toString())
            }
        }
    }
}

@Composable
private fun ContextToggle(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    CardGroup { switchItem(checked, onChange, enabled = enabled, headlineContent = { Text(label) }) }
}

@Composable
private fun <T> ContextChoice(label: String, value: String, options: () -> List<Pair<T, String>>, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        CardGroup { item(onClick = { expanded = true }, overlineContent = { Text(label) }, headlineContent = { Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis) }, trailingContent = { Icon(HugeIcons.ArrowDown01, null) }) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options().forEach { (id, text) -> DropdownMenuItem(text = { Text(text) }, onClick = { expanded = false; onSelect(id) }) }
        }
    }
}

private fun partLabel(part: UIMessagePart): String = when (part) {
    is UIMessagePart.Text -> "Message"
    is UIMessagePart.Reasoning -> "Thinking"
    is UIMessagePart.Tool -> if (part.toolName == "use_skill") "Skill / Tool Call & Result" else "Tool Call & Result"
    is UIMessagePart.ServerTool -> "Provider Server Tool"
    else -> part.javaClass.simpleName
}
