package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.ai.withImportedImages
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.ui.*
import me.rerere.rikkahub.ui.pages.chat.ConversationBranchSheet
import me.rerere.rikkahub.ui.context.LocalSettings
import org.koin.compose.koinInject
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val ContextConversationSort.label: String get() = when (this) {
    ContextConversationSort.UPDATED_DESC -> "最近更新"
    ContextConversationSort.UPDATED_ASC -> "最早更新"
    ContextConversationSort.CREATED_DESC -> "最新创建"
    ContextConversationSort.CREATED_ASC -> "最早创建"
    ContextConversationSort.TITLE_ASC -> "标题 A → Z"
    ContextConversationSort.TITLE_DESC -> "标题 Z → A"
}

private fun contextMessageText(message: UIMessage, limit: Int = Int.MAX_VALUE): String {
    val text = message.parts.singleOrNull() as? UIMessagePart.Text
    if (text != null) return text.text.take(limit)
    return buildString {
        fun add(value: String) { append(value, 0, minOf(value.length, limit - length)) }
        for ((index, part) in message.parts.withIndex()) {
            if (length == limit) break
            if (index > 0) add(" · ")
            when (part) {
                is UIMessagePart.Text -> add(part.text)
                is UIMessagePart.Reasoning -> {
                    add("思考：")
                    add(part.reasoning)
                }
                is UIMessagePart.Tool -> {
                    add("工具 ${part.toolName} · 参数 ")
                    add(part.input)
                    add(" · 结果 ")
                    for ((outputIndex, output) in part.output.withIndex()) {
                        if (length == limit) break
                        if (outputIndex > 0) add(", ")
                        add(if (output is UIMessagePart.Text) output.text else contextPartLabel(output))
                    }
                }
                is UIMessagePart.Document -> add(part.fileName)
                else -> add(contextPartLabel(part))
            }
        }
    }
}

private fun contextMessageSummary(message: UIMessage) =
    contextMessageText(message, limit = 180).replace('\n', ' ').ifBlank { "空消息" }

// A recomposition or checkbox tap never formats the entire history. A new query immediately
// invalidates the previous result, including the set used by "select search results".
@Composable
private fun rememberMatchingRows(nodes: List<MessageNode>, query: String): IntArray? {
    if (query.isEmpty()) return remember(nodes.size) { IntArray(nodes.size) { it } }
    var matches by remember(nodes, query) { mutableStateOf<IntArray?>(null) }
    LaunchedEffect(nodes, query) {
        delay(140)
        matches = withContext(Dispatchers.Default) {
            val indices = IntArray(nodes.size)
            var size = 0
            nodes.forEachIndexed { index, node ->
                ensureActive()
                if (contextMessageText(node.currentMessage).contains(query, ignoreCase = true)) indices[size++] = index
            }
            indices.copyOf(size)
        }
    }
    return matches
}

private fun positionLabel(conversation: Conversation, position: ContextInsertionPosition): String = when (position) {
    ContextInsertionPosition.Start -> "会话开头"
    ContextInsertionPosition.End -> "会话结尾"
    is ContextInsertionPosition.Before, is ContextInsertionPosition.After -> {
        val id = if (position is ContextInsertionPosition.Before) position.nodeId else (position as ContextInsertionPosition.After).nodeId
        val index = conversation.messageNodes.indexOfFirst { it.id == id }
        val message = conversation.messageNodes.getOrNull(index)?.currentMessage
        if (message == null) "原位置已删除，请重新选择" else
            "第 ${index + 1} 条 · ${contextRoleLabel(message.role)}${if (position is ContextInsertionPosition.Before) "之前" else "之后"}\n${contextMessageSummary(message)}"
    }
}

@Composable
private fun ContextPickerHeader(title: String, onDismiss: () -> Unit, action: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "关闭$title") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        action()
    }
}

/** A shared lightweight, paged browser for both the source and the destination. */
@Composable
fun ContextConversationPicker(title: String, excludedId: Uuid?, onDismiss: () -> Unit, onSelect: (Conversation) -> Unit) {
    val repository: ConversationRepository = koinInject()
    val settings = LocalSettings.current
    var assistantId by remember { mutableStateOf<Uuid?>(null) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(ContextConversationSort.UPDATED_DESC) }
    var showAssistants by remember { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    LaunchedEffect(query) { delay(250); search = query }
    val flow = remember(assistantId, search, sort, excludedId) { repository.contextConversations(assistantId, search, sort, excludedId) }
    val conversations = flow.collectAsLazyPagingItems()
    ContextSheet(onDismiss) {
        ContextPickerHeader(title, onDismiss)
        TextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
            shape = MaterialTheme.shapes.extraLarge, placeholder = { Text("搜索会话标题") }, leadingIcon = { Icon(HugeIcons.Search01, null) })
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(modifier = Modifier.weight(1f, fill = false), selected = assistantId != null, onClick = { showAssistants = true }, label = { Text(settings.assistants.find { it.id == assistantId }?.name ?: "全部助手", maxLines = 1, overflow = TextOverflow.Ellipsis) })
            Box {
                FilterChip(selected = false, onClick = { showSort = true }, label = { Text(sort.label) })
                DropdownMenu(showSort, { showSort = false }) { ContextConversationSort.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(option.label) }, onClick = { sort = option; showSort = false })
                } }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (conversations.loadState.refresh is LoadState.Loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (conversations.loadState.refresh is LoadState.Error) item { TextButton(onClick = { conversations.retry() }) { Text("加载失败，重试") } }
            if (conversations.itemCount == 0 && conversations.loadState.refresh is LoadState.NotLoading) item { Text("没有匹配的会话") }
            items(conversations.itemCount, key = { conversations.peek(it)?.id?.toString() ?: "loading_$it" }) { index -> conversations[index]?.let { conversation ->
                CardGroup { item(onClick = { onSelect(conversation) }, leadingContent = { CardGroupIcon(HugeIcons.Message01) },
                    headlineContent = { Text(conversation.title.ifBlank { "未命名会话" }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        val date = if (sort == ContextConversationSort.CREATED_ASC || sort == ContextConversationSort.CREATED_DESC) conversation.createAt else conversation.updateAt
                        Text("${settings.assistants.find { it.id == conversation.assistantId }?.name ?: "已删除的助手"} · ${DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(date)}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }, trailingContent = { Icon(HugeIcons.ArrowRight01, null) }) }
            } }
            if (conversations.loadState.append is LoadState.Loading) item { CircularProgressIndicator(Modifier.size(24.dp)) }
            if (conversations.loadState.append is LoadState.Error) item { TextButton(onClick = { conversations.retry() }) { Text("加载更多，重试") } }
        }
    }
    if (showAssistants) ContextAssistantPicker("筛选助手", assistantId, { showAssistants = false },
        onSelect = { assistantId = it; showAssistants = false },
    ) {
        CardGroup { item(onClick = { assistantId = null; showAssistants = false }, headlineContent = { Text("全部助手") }) }
    }
}

@Composable
internal fun ContextAssistantPicker(
    title: String,
    assistantId: Uuid?,
    onDismiss: () -> Unit,
    onSelect: (Uuid) -> Unit,
    firstRow: @Composable () -> Unit,
) {
    val settings = LocalSettings.current
    var assistantQuery by remember { mutableStateOf("") }
    ContextSheet(onDismiss) {
        ContextPickerHeader(title, onDismiss)
        TextField(assistantQuery, { assistantQuery = it }, Modifier.fillMaxWidth().padding(16.dp), singleLine = true, shape = MaterialTheme.shapes.extraLarge, placeholder = { Text("搜索助手名称") }, leadingIcon = { Icon(HugeIcons.Search01, null) })
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item { firstRow() }
            items(settings.assistants.filter { it.name.contains(assistantQuery, ignoreCase = true) }.sortedBy { it.name.lowercase() }, key = { it.id }) { assistant ->
                CardGroup { item(onClick = { onSelect(assistant.id) }, headlineContent = { Text(assistant.name) }, trailingContent = { if (assistant.id == assistantId) Icon(HugeIcons.Tick01, null) }) }
            }
        }
    }
}

@Composable
fun ContextPositionPicker(conversation: Conversation, onDismiss: () -> Unit, onSelect: (ContextInsertionPosition) -> Unit) {
    var query by remember { mutableStateOf("") }
    val nodes = conversation.messageNodes
    val rows = rememberMatchingRows(nodes, query)
    ContextSheet(onDismiss) {
        ContextPickerHeader("选择插入位置", onDismiss)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(onClick = { onSelect(ContextInsertionPosition.Start) }) { Text("会话开头") }
            FilledTonalButton(onClick = { onSelect(ContextInsertionPosition.End) }) { Text("会话结尾") }
        }
        TextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp), singleLine = true, shape = MaterialTheme.shapes.extraLarge, placeholder = { Text("搜索位置附近的消息") }, leadingIcon = { Icon(HugeIcons.Search01, null) })
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (nodes.isEmpty()) item { Text("空会话，内容将从第一条开始") }
            else if (rows == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (rows.isEmpty()) item { Text("没有匹配的消息") }
            if (rows != null) items(rows.size, key = { nodes[rows[it]].id }) { row ->
                val index = rows[row]
                val node = nodes[index]
                CardGroup { item(headlineContent = { Text("第 ${index + 1} 条 · ${contextRoleLabel(node.currentMessage.role)}") }, supportingContent = { Text(contextMessageSummary(node.currentMessage), maxLines = 3, overflow = TextOverflow.Ellipsis) })
                    item { FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { onSelect(ContextInsertionPosition.Before(node.id)) }) { Text("插在第 ${index + 1} 条之前") }
                        TextButton(onClick = { onSelect(ContextInsertionPosition.After(node.id)) }) { Text("插在第 ${index + 1} 条之后") }
                    } }
                }
            }
        }
    }
}

@Composable
internal fun ContextMessagePicker(conversation: Conversation, selected: Set<Uuid>, onDismiss: () -> Unit, onSelect: (Set<Uuid>) -> Unit) {
    var selection by remember(conversation.id) { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    val nodes = conversation.messageNodes
    val visible = rememberMatchingRows(nodes, query)
    ContextSheet(onDismiss) {
        ContextPickerHeader("选择来源消息", onDismiss) { FilledTonalButton(onClick = { onSelect(selection) }) { Text("使用 ${selection.size} 条") } }
        TextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true, shape = MaterialTheme.shapes.extraLarge, placeholder = { Text("搜索消息内容") }, leadingIcon = { Icon(HugeIcons.Search01, null) })
        Row(Modifier.padding(horizontal = 16.dp)) {
            TextButton(
                enabled = visible != null && visible.isNotEmpty(),
                onClick = { if (visible != null) selection = selection + visible.map { nodes[it].currentMessage.id } },
            ) { Text(if (query.isEmpty()) "全选" else "选中搜索结果") }
            TextButton(onClick = { selection = emptySet() }) { Text("清空选择") }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (visible == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (visible.isEmpty()) item { Text("没有匹配的消息") }
            if (visible != null) items(visible.size, key = { nodes[visible[it]].currentMessage.id }) { row ->
                val message = nodes[visible[row]].currentMessage
                fun select() { selection = if (message.id in selection) selection - message.id else selection + message.id }
                CardGroup { item(onClick = { select() }, leadingContent = { Checkbox(message.id in selection, { select() }) },
                    headlineContent = { Text(contextRoleLabel(message.role)) }, supportingContent = { Text(contextMessageSummary(message), maxLines = 3, overflow = TextOverflow.Ellipsis) }) }
            }
        }
    }
}

private data class TransferPath(val conversation: Conversation, val branchId: String?, val number: Int?) {
    @Composable
    fun label() = number?.let { stringResource(R.string.chat_branch_tree_path, it) } ?: "当前路径"
}

private data class TransferPreview(
    val target: TransferPath,
    val position: ContextInsertionPosition,
    val content: ContextCopyContent,
    val localCopy: LocalContextCopy? = null,
)

/** The same controls support copying out of a source and importing into a fixed target position. */
@Composable
fun ContextTransferPanel(fixedSource: Conversation? = null, fixedTarget: Conversation? = null, initialMessageId: Uuid? = null,
    initialPosition: ContextInsertionPosition = ContextInsertionPosition.End, enabled: Boolean = true,
    onPositionChange: (ContextInsertionPosition) -> Unit = {}, onDone: (Uuid, List<Uuid>) -> Unit) {
    val service: ChatService = koinInject()
    val repository: ConversationRepository = koinInject()
    val scope = rememberCoroutineScope()
    var chosenSource by remember(fixedSource?.id) { mutableStateOf<TransferPath?>(null) }
    var chosenTarget by remember(fixedTarget?.id) { mutableStateOf<TransferPath?>(null) }
    val local = fixedSource != null && fixedSource.id == fixedTarget?.id
    val source = chosenSource?.conversation ?: fixedSource
    val target = chosenTarget?.conversation ?: fixedTarget
    var selected by remember(fixedSource?.id, initialMessageId) { mutableStateOf(setOfNotNull(initialMessageId)) }
    var position by remember(fixedTarget?.id) { mutableStateOf(initialPosition) }
    var picker by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf("original") }
    var modeMenu by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<TransferPreview?>(null) }

    suspend fun readPath(id: Uuid, branchId: String?): TransferPath {
        val tree = repository.getConversationTree(id)
        val branch = if (branchId == null) tree.branches.firstOrNull { it.active }
        else checkNotNull(tree.branches.firstOrNull { it.id == branchId }) { "所选分支已删除" }
        val conversation = if (branch == null) service.getConversation(id) else repository.getBranchConversation(id, branch.id)
        return TransferPath(checkNotNull(conversation) { "会话已删除" }, branch?.id, branch?.let { tree.branches.indexOf(it) + 1 })
    }

    fun perform(action: suspend () -> Unit) {
        if (working) return
        working = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "复制失败"
            } finally {
                working = false
            }
        }
    }

    fun load(id: Uuid, isSource: Boolean, branchId: String? = null) {
        perform {
            picker = null
            val path = readPath(id, branchId)
            if (isSource) {
                chosenSource = path
                selected = emptySet()
                picker = "messages"
            } else {
                if (chosenTarget?.conversation?.id != id || chosenTarget?.branchId != path.branchId) {
                    position = ContextInsertionPosition.End
                }
                chosenTarget = path
            }
        }
    }

    suspend fun save(draft: TransferPreview) {
        val id = draft.target.conversation.id
        val nodes = service.saveContextCopy(id, draft.target.branchId, draft.position, draft.content, draft.localCopy)
        preview = null
        onDone(id, nodes)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CardGroup {
            if (fixedSource == null) item(onClick = { picker = "source" }, leadingContent = { CardGroupIcon(HugeIcons.Search01) }, overlineContent = { Text("来源会话") }, headlineContent = { Text(source?.title?.ifBlank { "未命名会话" } ?: "查找来源会话") }, trailingContent = { Icon(HugeIcons.ArrowRight01, null) })
            if (source != null) item(
                onClick = { picker = "sourceBranch" },
                leadingContent = { CardGroupIcon(HugeIcons.GitFork) },
                headlineContent = { Text(stringResource(R.string.chat_branch_tree_source)) },
                supportingContent = { Text(chosenSource?.label() ?: "当前路径") },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
            item(onClick = { if (source != null) picker = "messages" }, leadingContent = { CardGroupIcon(HugeIcons.Message01) }, headlineContent = { Text("选择消息") }, supportingContent = { Text("已选 ${selected.size} 条 · 支持搜索和非连续选择") }, trailingContent = { Icon(HugeIcons.ArrowRight01, null) })
            if (fixedTarget == null) item(onClick = { picker = "target" }, leadingContent = { CardGroupIcon(HugeIcons.Search01) }, overlineContent = { Text("目标会话") }, headlineContent = { Text(target?.title?.ifBlank { "未命名会话" } ?: "查找目标会话") }, trailingContent = { Icon(HugeIcons.ArrowRight01, null) })
            if (chosenTarget != null) item(
                onClick = { picker = "targetBranch" },
                leadingContent = { CardGroupIcon(HugeIcons.GitFork) },
                headlineContent = { Text("选择目标分支") },
                supportingContent = { Text(chosenTarget?.label() ?: "当前路径") },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
            item(onClick = { if (target != null) picker = "position" }, leadingContent = { CardGroupIcon(HugeIcons.Add01) }, overlineContent = { Text("插入位置") }, headlineContent = { Text(target?.let { positionLabel(it, position) } ?: "先选择目标会话", maxLines = 3, overflow = TextOverflow.Ellipsis) }, trailingContent = { Icon(HugeIcons.ArrowRight01, null) })
        }
        Box {
            CardGroup { item(onClick = { modeMenu = true }, overlineContent = { Text("导入方式") }, headlineContent = { Text(when (mode) { "text" -> "转普通文本"; "merged" -> "合并为一条用户消息"; else -> "原样复制" }) }, trailingContent = { Icon(HugeIcons.ArrowDown01, null) }) }
            DropdownMenu(modeMenu, { modeMenu = false }) { listOf("original" to "原样复制", "text" to "转普通文本", "merged" to "合并为一条用户消息").forEach { (id, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { mode = id; modeMenu = false }) } }
        }
        if (working && preview == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (preview == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val ready = enabled && !working && source != null && target != null && selected.isNotEmpty()
        val directImport = fixedTarget != null && !local
        fun prepare(showPreview: Boolean) {
            perform {
                val from = checkNotNull(source)
                val to = checkNotNull(target)
                require(local || from.id != to.id)
                val path = if (local) TransferPath(to, repository.activeBranchId(to.id), null)
                else chosenTarget ?: readPath(to.id, null)
                val draft = TransferPreview(
                    path, position, from.prepareContextCopy(selected, mode),
                    if (local) LocalContextCopy(to, from, chosenSource?.branchId) else null,
                )
                if (showPreview) preview = draft else save(draft)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (directImport) TextButton(enabled = ready, onClick = { prepare(true) }) { Text("预览复制") }
            Button(enabled = ready, onClick = { prepare(!directImport) }) {
                Text(if (directImport) "导入到此位置" else "预览复制")
            }
        }
    }

    when (picker) {
        "source" -> fixedTarget?.let { ContextConversationPicker("选择来源会话", it.id, { picker = null }) { chosen -> load(chosen.id, true) } }
        "target" -> source?.let { ContextConversationPicker("选择目标会话", it.id, { picker = null }) { chosen -> load(chosen.id, false) } }
        "sourceBranch", "targetBranch" -> {
            val choosingSource = picker == "sourceBranch"
            val conversation = if (choosingSource) source else target
            if (conversation != null) ConversationBranchSheet(
                conversation = conversation,
                title = if (choosingSource) stringResource(R.string.chat_branch_tree_source) else "选择目标分支",
                onDismiss = { picker = null },
                loadTree = { repository.getConversationTree(conversation.id) },
                findMessages = { repository.searchConversationMessages(conversation.id, it) },
                onSelect = { branchId, _ -> load(conversation.id, choosingSource, branchId) },
            )
        }
        "messages" -> source?.let { ContextMessagePicker(it, selected, { picker = null }) { ids -> selected = ids; picker = null } }
        "position" -> target?.let { ContextPositionPicker(it, { picker = null }) { picked -> position = picked; onPositionChange(picked); picker = null } }
    }

    preview?.let { draft ->
        ContextCopyPreviewSheet(draft, working, error, fixedTarget != null, onDismiss = { if (!working) { preview = null; error = null } }) {
            perform { save(draft) }
        }
    }
}

@Composable
private fun ContextCopyPreviewSheet(
    preview: TransferPreview,
    working: Boolean,
    error: String?,
    fixedDestination: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val target = preview.target
    val contents = preview.content
    val settings = LocalSettings.current
    var inspect by remember(preview) { mutableStateOf<RequestDraft?>(null) }
    inspect?.let { request -> DraftRequestSheet(request, onDismiss = { inspect = null }) }
    ContextSheet(onDismiss) {
        ContextPickerHeader(if (preview.localCopy != null) "预览本会话复制" else "预览跨会话复制", onDismiss)
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(target.conversation.title.ifBlank { "未命名会话" }, style = MaterialTheme.typography.titleMedium)
                Text(target.label(), color = MaterialTheme.colorScheme.primary)
                Text(positionLabel(target.conversation, preview.position))
                TextButton(enabled = !working && contents.messages.isNotEmpty(), onClick = {
                    val chat = target.conversation
                    val rows = contents.preparedMessages
                    inspect = RequestDraft(
                        settings, chat, rows,
                        chat.insertContextNodes(preview.position, rows.map { MessageNode.of(it) }).currentMessages,
                        label = "复制片段", description = "按目标分支和插入位置预览，尚未写入目标会话。",
                    )
                }) { Text("查看请求") }
            }
            if (contents.omittedToolItems > 0) item {
                Text("已略过 ${contents.omittedToolItems} 项未配对或未结束的工具记录。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (contents.messages.isEmpty()) item { Text("没有可复制的内容") }
            items(contents.messages, key = { it.id }) { message ->
                CardGroup {
                    item(headlineContent = { Text(contextRoleLabel(message.role)) },
                        supportingContent = { Text(contextMessageText(message).ifBlank { "空消息" }) })
                }
            }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss, enabled = !working) { Text("取消预览") }
            Button(onClick = onSave, enabled = !working && contents.messages.isNotEmpty()) { Text(if (fixedDestination) "复制到此位置" else "复制并打开目标") }
        }
    }
}

@Composable
fun ContextInsertionSheet(conversation: Conversation, initialPosition: ContextInsertionPosition = ContextInsertionPosition.End,
    onDismiss: () -> Unit, onInserted: (List<Uuid>) -> Unit) {
    val service: ChatService = koinInject()
    var position by remember(conversation.id) { mutableStateOf(initialPosition) }
    var mode by remember { mutableStateOf("choose") }
    var choosingPosition by remember { mutableStateOf(false) }
    val settings = LocalSettings.current
    if (mode == "raw") {
        RawContextInsertion(conversation, position, onDismiss = { mode = "choose" }, onInserted = onInserted)
    } else if (mode == "new") {
        val draft = remember { UIMessage(role = MessageRole.USER, parts = emptyList()) }
        MessagePartsEditor(draft, { mode = "choose" }, title = "新建上下文", allowRoleChange = true, isNew = true,
            adjustmentContext = { edited -> conversation.insertContextNodes(position, listOf(MessageNode.of(edited))).currentMessages },
            requestDraft = { edited ->
                val rows = conversation.insertContextNodes(position, listOf(MessageNode.of(edited))).currentMessages
                RequestDraft(settings, conversation, listOf(edited), rows)
            },
            enabledSkills = LocalSettings.current.getAssistantOf(conversation).enabledSkills,
            toolHistory = conversation.currentMessages,
            loadTools = { service.authorizedContextTools(conversation.id) }, onSave = { edited, _ ->
                val nodes = service.insertContextMessages(conversation.id, position, listOf(edited)); onInserted(nodes)
            })
    } else ContextSheet(onDismiss) {
        ContextPickerHeader(if (mode == "import") "导入上下文" else "插入上下文", onDismiss)
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { Text(conversation.title.ifBlank { "当前会话" }, style = MaterialTheme.typography.titleMediumEmphasized) }
            if (mode == "choose") {
                item { CardGroup { item(onClick = { choosingPosition = true }, overlineContent = { Text("插入位置") }, headlineContent = { Text(positionLabel(conversation, position), maxLines = 3, overflow = TextOverflow.Ellipsis) }, trailingContent = { Icon(HugeIcons.ArrowDown01, null) }) } }
                item { CardGroup {
                    item(onClick = { mode = "new" }, leadingContent = { CardGroupIcon(HugeIcons.Add01) }, headlineContent = { Text("新建上下文") }, supportingContent = { Text("创建正文、思考、附件或工具内容") })
                    item(onClick = { mode = "raw" }, leadingContent = { CardGroupIcon(HugeIcons.Code) }, headlineContent = { Text("导入原始请求") }, supportingContent = { Text("从请求 JSON 中选取消息、思考和工具记录") })
                    item(onClick = { mode = "local" }, leadingContent = { CardGroupIcon(HugeIcons.GitFork) }, headlineContent = { Text("从本会话复制") }, supportingContent = { Text("从当前或其他分支多选消息，预览后插入副本") })
                    item(onClick = { mode = "import" }, leadingContent = { CardGroupIcon(HugeIcons.Copy01) }, headlineContent = { Text("从其他会话导入") }, supportingContent = { Text("按助手筛选和搜索来源，选择需要的消息") })
                } }
            } else {
                item {
                    ContextTransferPanel(
                        fixedSource = conversation.takeIf { mode == "local" },
                        fixedTarget = conversation,
                        initialPosition = position,
                        onPositionChange = { position = it },
                        onDone = { _, nodes -> onInserted(nodes) },
                    )
                }
                item { TextButton(onClick = { mode = "choose" }) { Text("返回插入方式") } }
            }
        }
    }
    if (choosingPosition) ContextPositionPicker(conversation, { choosingPosition = false }) { position = it; choosingPosition = false }
}

@Composable
internal fun RawContextInsertion(
    conversation: Conversation,
    initialPosition: ContextInsertionPosition,
    initialBody: String = "",
    onDismiss: () -> Unit,
    onInserted: (List<Uuid>) -> Unit,
) {
    val service: ChatService = koinInject()
    val storage: FilesManager = koinInject()
    val target = remember(conversation.id) { conversation }
    val settings = LocalSettings.current
    var inspect by remember { mutableStateOf<RequestDraft?>(null) }
    var position by remember { mutableStateOf(initialPosition) }
    var picking by remember { mutableStateOf(false) }
    var branch by remember { mutableStateOf<Result<String?>?>(null) }
    LaunchedEffect(target.id) {
        branch = try {
            Result.success(service.contextBranchId(target.id))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    RawRequestImportSheet(
        action = "插入所选消息",
        destination = target.title.ifBlank { "当前会话" } + " · 当前分支",
        initialBody = initialBody,
        onDismiss = onDismiss,
        extraAction = "查看插入后请求",
        onExtra = { rows ->
            inspect = RequestDraft(
                settings, target, rows,
                target.insertContextNodes(position, rows.map { MessageNode.of(it) }).currentMessages,
                label = "所选片段",
                description = "按目标分支和插入位置预览。尚未写入聊天或保存附件。",
                startFull = true,
            )
        },
        targetControl = {
            CardGroup {
                item(
                    onClick = { picking = true },
                    overlineContent = { Text("插入位置") },
                    headlineContent = { Text(positionLabel(target, position), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Icon(HugeIcons.ArrowDown01, null) },
                )
            }
        },
    ) { rows ->
        val snapshot = checkNotNull(branch) { "正在读取分支，请稍后重试" }
        check(snapshot.isSuccess) { "无法确认目标分支，请重新打开导入" }
        val nodes = storage.withImportedImages(rows) { owned, _ ->
            service.insertRawContext(target, snapshot.getOrNull(), position, owned)
        }
        onInserted(nodes)
    }
    inspect?.let { draft -> DraftRequestSheet(draft, onDismiss = { inspect = null }) }
    if (picking) ContextPositionPicker(target, { picking = false }) { position = it; picking = false }
}
