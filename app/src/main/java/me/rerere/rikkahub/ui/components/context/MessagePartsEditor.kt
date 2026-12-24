package me.rerere.rikkahub.ui.components.context

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.context.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentTarget
import me.rerere.rikkahub.data.ai.coreassistant.adjustedParts
import me.rerere.rikkahub.data.ai.coreassistant.adjustmentFields
import me.rerere.rikkahub.data.ai.coreassistant.selectedRange
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.ai.withImportedImages
import me.rerere.rikkahub.ui.components.ui.*
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ui.components.Select
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

enum class ContextPicker { Tool, Skill, Result, Type, Order, Search, NewSearch, Answer }

/** A single content editor for history, insertions, assistant presets and mode templates. */
@Composable
internal fun MessagePartsEditor(
    message: UIMessage,
    onDismiss: () -> Unit,
    onSave: suspend (UIMessage, List<Int?>) -> Unit,
    title: String = "编辑消息",
    allowRoleChange: Boolean = false,
    isNew: Boolean = false,
    loadTools: suspend () -> List<Tool> = { emptyList() },
    initialNewPart: UIMessagePart? = null,
    initialPicker: ContextPicker? = null,
    initialPartIndex: Int = 0,
    enabledSkills: Set<String> = emptySet(),
    toolHistory: List<UIMessage> = emptyList(),
    roleOptions: List<MessageRole> = listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.SYSTEM),
    adjustmentContext: ((UIMessage) -> List<UIMessage>)? = null,
    isMode: Boolean = false,
    onCreatedFiles: (List<android.net.Uri>) -> Unit = {},
    requestDraft: ((UIMessage) -> RequestDraft)? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val files: FilesManager = koinInject()
    fun makeInput(draft: ContextPartDraft, pickedFile: Boolean = false) = PartInput(draft, pickedFile).apply {
        // A mode is authored history, never a request to dispatch a pending tool.
        if (isMode && draft.part is UIMessagePart.Tool) hasResult = true
    }
    var inputs by remember(message.id) { mutableStateOf((message.contextDraft() + listOfNotNull(initialNewPart?.let { ContextPartDraft(it) })).map { makeInput(it) }) }
    val history = remember(message.id) { mutableStateListOf<Pair<List<PartInput>, MessageRole?>>() }
    var rawInput by remember(message.id) { mutableStateOf<String?>(null) }
    var inspect by remember(message.id) { mutableStateOf<RequestDraft?>(null) }
    // New tool-only turns use the assistant role on the wire. Explicit choices always win.
    var explicitRole by remember(message.id) { mutableStateOf<MessageRole?>(null) }
    val role = explicitRole ?: if (isNew && allowRoleChange && message.role == MessageRole.USER &&
        MessageRole.ASSISTANT in roleOptions && inputs.any { it.draft.part is UIMessagePart.Tool }
    ) MessageRole.ASSISTANT else message.role
    var adding by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    fun change(next: List<PartInput>) {
        if (next == inputs) return
        history.add(inputs to explicitRole)
        inputs = next
        error = null
    }
    fun undo() {
        if (history.isNotEmpty()) {
            val (previous, previousRole) = history.removeAt(history.lastIndex)
            inputs = previous
            explicitRole = previousRole
        }
        error = null
    }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = if (initialPartIndex > 0) initialPartIndex + 1 else 0)
    var selection by remember(message.id) { mutableStateOf(initialPicker) }
    var target by remember(message.id) {
        mutableStateOf(
            if (initialPicker == ContextPicker.Type || initialPicker == ContextPicker.Search ||
                (isMode && initialPicker != null && initialPartIndex >= 0)
            ) inputs.getOrNull(initialPartIndex) else null
        )
    }
    var form by remember(message.id) { mutableStateOf<Tool?>(null) }
    var adjustment by remember(message.id) { mutableStateOf<DraftAdjustment?>(null) }

    var openedFromMode by remember(message.id) { mutableStateOf(isMode && initialPicker != null) }

    fun choose(kind: ContextPicker, replace: PartInput? = null) {
        openedFromMode = false
        target = replace
        selection = kind
        adding = false
    }

    fun closePicker() {
        if (openedFromMode && history.isEmpty()) onDismiss()
        else selection = null
    }

    fun fill(entries: List<ToolContent>) {
        val replace = target
        val index = replace?.let { inputs.indexOf(it) } ?: inputs.size
        if (index < 0 || entries.isEmpty()) return
        openedFromMode = false
        val original = replace?.draft?.part as? UIMessagePart.Tool
        val keepArguments = selection == ContextPicker.Result && replace != null
        val batch = original?.toolBatchId ?: if (isMode || entries.size > 1) Uuid.random() else null
        val rows = entries.mapIndexed { i, entry ->
            val part = UIMessagePart.Tool(
                toolCallId = original?.toolCallId?.takeIf { i == 0 } ?: Uuid.random().toString(),
                toolName = entry.name,
                input = if (keepArguments) replace.content.text.toString() else entry.input,
                output = entry.output,
                toolBatchId = batch,
            )
            val draft = if (i == 0 && replace != null) replace.draft.copy(part = part) else ContextPartDraft(part)
            makeInput(draft)
        }
        change(inputs.toMutableList().apply {
            if (replace != null) removeAt(index)
            addAll(index, rows)
        })
        selection = null
        target = null
        scope.launch { list.scrollToItem(index + 1) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val added = uris.map { uri ->
            val mime = context.contentResolver.getType(uri).orEmpty()
            val part = when {
                mime.startsWith("image/") -> UIMessagePart.Image(uri.toString())
                mime.startsWith("audio/") -> UIMessagePart.Audio(uri.toString())
                mime.startsWith("video/") -> UIMessagePart.Video(uri.toString())
                else -> UIMessagePart.Document(uri.toString(), uri.lastPathSegment ?: "附件", mime.ifBlank { "application/octet-stream" })
            }
            makeInput(ContextPartDraft(part), pickedFile = true)
        }
        if (added.isNotEmpty()) change(inputs + added)
    }
    ContextSheet(onDismiss = { if (!saving) onDismiss() }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss, enabled = !saving) { Icon(HugeIcons.Cancel01, "取消编辑") }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (history.isNotEmpty()) IconButton(onClick = ::undo, enabled = !saving) { Icon(HugeIcons.ArrowTurnBackward, "撤销上一步") }
            if (inputs.size > 1) TextButton(enabled = !saving, onClick = { choose(ContextPicker.Order) }) {
                Text("排序")
            }
            FilledTonalButton(enabled = !saving, onClick = {
                scope.launch {
                    saving = true
                    error = null
                    val created = mutableListOf<android.net.Uri>()
                    try {
                        var draft = inputs.map { it.compile() }
                        val changedTools = if (isMode) emptyList() else draft.map { it.part }.filterIsInstance<UIMessagePart.Tool>().filter { tool ->
                            message.getTools().none { it.toolCallId == tool.toolCallId && it.toolBatchId == tool.toolBatchId && it.toolName == tool.toolName && it.input == tool.input && !(it.isExecuted && !tool.isExecuted) }
                        }
                        if (changedTools.isNotEmpty()) {
                            draft = draft.map { entry ->
                                val call = entry.part as? UIMessagePart.Tool
                                if (call != null && changedTools.any { it.toolCallId == call.toolCallId && it.toolBatchId == call.toolBatchId }) entry.copy(part = call.copy(approvalState = ToolApprovalState.Pending)) else entry
                            }
                        }
                        draft = draft.mapIndexed { index, item ->
                            if (!inputs[index].pickedFile) item else {
                                val uri = attachmentUrl(item.part).toUri()
                                val owned = withContext(Dispatchers.IO) { files.createChatFilesByContents(listOf(uri)).single() }
                                created += owned
                                item.copy(part = item.part.withAttachmentUrl(owned.toString()))
                            }
                        }
                        val edited = message.saveContextDraft(draft).copy(role = role).let {
                            if (isNew) it.copy(contextState = it.contextState.copy(originalParts = null)) else it
                        }.let { if (changedTools.isNotEmpty()) it.copy(contextState = it.contextState.copy(manualToolExecution = true)) else it }
                        val indices = draft.map { it.originalIndex }
                        if (edited.parts.any { it.containsInlineImage() }) {
                            files.withImportedImages(listOf(edited)) { owned, uris ->
                                onSave(owned.single(), indices)
                                created.addAll(uris)
                            }
                        } else withContext(NonCancellable) { onSave(edited, indices) }
                        if (created.isNotEmpty()) onCreatedFiles(created.toList())
                        created.clear()
                        onDismiss()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        error = e.message ?: "保存失败"
                        list.scrollToItem(0)
                    }
                    finally {
                        if (created.isNotEmpty()) withContext(Dispatchers.IO) { files.deleteChatFiles(created) }
                        saving = false
                    }
                }
            }) {
                if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else { Icon(HugeIcons.Tick01, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("保存") }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item {
                if (isMode) Text(
                    "保存后回到模式草稿，点「确定」才会更新模式。工具和结果只作为历史发送，不会执行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !saving, onClick = { rawInput = "" }) {
                        Icon(HugeIcons.Code, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入原始请求")
                    }
                    if (requestDraft != null) TextButton(
                        enabled = !saving && inputs.isNotEmpty(),
                        onClick = {
                            try {
                                val draft = message.saveContextDraft(inputs.map { it.compile() }).copy(role = role)
                                inspect = requestDraft(draft)
                                error = null
                            } catch (_: Exception) {
                                error = "请检查正文、附件和工具参数，补全后再查看请求。"
                            }
                        },
                    ) { Text("查看请求") }
                }
                if (allowRoleChange) CardGroup {
                    formItem(headlineContent = { Text("消息角色") }, leadingContent = { CardGroupIcon(HugeIcons.Message01) }) {
                        val roles = (roleOptions + message.role).distinct()
                        Select(roles.map(::contextRoleLabel), contextRoleLabel(role), { selected -> explicitRole = roles.first { contextRoleLabel(it) == selected } }, modifier = Modifier.fillMaxWidth())
                    }
                }
                if (error != null) Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.large) {
                    Text(error.orEmpty(), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
            itemsIndexed(inputs, key = { _, input -> input.draft.key }) { index, input ->
                val skillPath = if (input.name.text.toString() == "use_skill") {
                    remember(input.content.text) { skillDisplayPath("use_skill", input.content.text.toString()) }
                } else null
                val search = when (val part = input.draft.part) {
                    is UIMessagePart.Tool -> input.name.text.toString() == "search_web"
                    is UIMessagePart.ServerTool -> remember(part) { part.webSearchSummary() != null }
                    else -> false
                }
                var adjustmentError by remember(input) { mutableStateOf<String?>(null) }
                CardGroup(Modifier.animateContentSize()) {
                    formItem(
                        headlineContent = {
                            Text(skillPath ?: contextPartLabel(input.draft.part), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        supportingContent = { Text("内容 ${index + 1}", style = MaterialTheme.typography.labelMedium) },
                        leadingContent = { TypeButton(input.draft.part, index, !saving) { choose(ContextPicker.Type, input) } },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (adjustmentContext != null) {
                                    DraftAdjustmentButton(input, index, !saving) { range ->
                                        val draft = message.copy(role = role, parts = inputs.map { it.adjustmentPart() })
                                        val targets = draft.adjustmentFields().filter { it.partIndex == index }.map {
                                            if (range.collapsed) CoreAdjustmentTarget(it)
                                            else it.selectedRange(range.min, range.max)
                                        }
                                        if (targets.isEmpty()) {
                                            adjustmentError = "请先补全此项的内容或 JSON"
                                        } else {
                                            try {
                                                val contextMessages = adjustmentContext(draft)
                                                require(contextMessages.any { it.id == draft.id }) { "原消息已移动，请重新打开编辑器" }
                                                adjustmentError = null
                                                adjustment = DraftAdjustment(draft, targets, contextMessages)
                                            } catch (e: IllegalArgumentException) {
                                                adjustmentError = e.message
                                            }
                                        }
                                    }
                                }
                                ItemActionMenu(listOf(
                                    ItemAction("更改类型", HugeIcons.ArrowDataTransferVertical, enabled = !saving) { choose(ContextPicker.Type, input) },
                                    ItemAction("调整顺序", HugeIcons.Sorting01, enabled = inputs.size > 1 && !saving) { choose(ContextPicker.Order) },
                                    ItemAction("删除内容", HugeIcons.Delete01, destructive = true, enabled = !saving) { change(inputs.filterIndexed { i, _ -> i != index }) },
                                ))
                            }
                        },
                    ) {
                        adjustmentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (search) {
                            val summary = remember(input, input.content.text) {
                                runCatching { input.compile().part.webSearchSummary() }.getOrNull()
                            }
                            if (!summary.isNullOrBlank() && summary != "search_web") {
                                Text(summary, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilledTonalButton(enabled = !saving, onClick = { choose(ContextPicker.Search, input) }) {
                                    Icon(HugeIcons.Search01, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("编辑网页搜索")
                                }
                                TextButton(onClick = { input.showSearchRaw = !input.showSearchRaw }, enabled = !saving) {
                                    Text(if (input.showSearchRaw) "收起原始内容" else "原始内容")
                                }
                            }
                        }
                        if (search && !input.showSearchRaw) return@formItem
                        if (input.draft.part is UIMessagePart.Tool) {
                            if (role != MessageRole.ASSISTANT) {
                                Text("部分接口仅发送助手消息里的工具调用。可在助手消息中添加，或新建一条助手消息。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            val name = input.name.text.toString()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(enabled = !saving, onClick = { choose(ContextPicker.Tool, input) }) {
                                    Icon(HugeIcons.Code, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("选择已授权工具")
                                }
                                if (isMode && name == ASK_USER_TOOL_NAME && !input.jsonOutput) {
                                    FilledTonalButton(enabled = !saving, onClick = { choose(ContextPicker.Answer, input) }) {
                                        Text("重新回答")
                                    }
                                }
                                if (name == "use_skill") {
                                    FilledTonalButton(enabled = !saving, onClick = { choose(ContextPicker.Skill, input) }) { Text("选择 Skill 与资料") }
                                } else if (name.isNotBlank()) {
                                    var loading by remember { mutableStateOf(false) }
                                    var formError by remember(name) { mutableStateOf<String?>(null) }
                                    FilledTonalButton(enabled = !saving && !loading, onClick = {
                                        scope.launch {
                                            loading = true
                                            formError = null
                                            try {
                                                val tool = withContext(Dispatchers.IO) { loadTools().firstOrNull { it.name == name } }
                                                if (tool == null) formError = "当前没有此工具的参数定义，可手写 JSON"
                                                else if (input in inputs && !saving && name == input.name.text.toString()) {
                                                    target = input
                                                    form = tool
                                                }
                                            } catch (e: CancellationException) { throw e }
                                            catch (e: Exception) { formError = e.message ?: "读取工具失败" }
                                            finally { loading = false }
                                        }
                                    }) { Text(if (loading) "正在读取…" else "按字段填写") }
                                    formError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                }
                            }
                            var raw by remember(input) { mutableStateOf(skillPath == null) }
                            if (skillPath != null) TextButton(enabled = !saving, onClick = { raw = !raw }) {
                                Icon(if (raw) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null, Modifier.size(16.dp))
                                Text(if (raw) "收起工具名和参数" else "编辑工具名和参数 JSON")
                            }
                            if (skillPath == null || raw) {
                                TextArea(input.name, label = "工具名称", minLines = 1, maxLines = 1, enabled = !saving)
                                TextArea(input.content, label = "参数 JSON", minLines = 3, maxLines = 8, enabled = !saving)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("已有工具结果", Modifier.weight(1f))
                                if (name.isNotBlank() && name != "use_skill" && toolHistory.isNotEmpty()) {
                                    TextButton(enabled = !saving, onClick = { choose(ContextPicker.Result, input) }) { Text("从记录选结果") }
                                }
                                if (!isMode) Switch(input.hasResult, { input.hasResult = it }, enabled = !saving)
                            }
                            if (input.hasResult) TextArea(input.output, label = if (input.jsonOutput) "结果内容部件 JSON" else "工具结果", minLines = 3, maxLines = 10, enabled = !saving)
                        } else {
                            TextArea(input.content, label = when (input.draft.part) {
                                is UIMessagePart.Text -> "正文"
                                is UIMessagePart.Reasoning -> "思考内容"
                                is UIMessagePart.Image -> "图片地址"
                                is UIMessagePart.Document -> "文档地址"
                                is UIMessagePart.Audio -> "音频地址"
                                is UIMessagePart.Video -> "视频地址"
                                else -> "内容部件 JSON"
                            }, minLines = 4, maxLines = 12, enabled = !saving && !(isMode && input.draft.part.isContextFile()))
                        }
                        if (input.draft.part is UIMessagePart.Reasoning) Text("这是可编辑的上下文文本。实际携带方式由协议决定，可在发送前预览。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                if (inputs.isEmpty()) CardGroup { item(headlineContent = { Text("消息还没有内容") }, supportingContent = { Text("添加正文、思考、工具调用或附件。") }, leadingContent = { CardGroupIcon(HugeIcons.Message01) }) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        FilledTonalButton(onClick = { adding = true }, enabled = !saving) {
                            Icon(HugeIcons.Add01, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("添加内容")
                        }
                        DropdownMenu(adding, { adding = false }) {
                            DropdownMenuItem(text = { Text("正文") }, leadingIcon = { Icon(HugeIcons.Text, null) }, onClick = { adding = false; change(inputs + PartInput(ContextPartDraft(UIMessagePart.Text("")))) })
                            DropdownMenuItem(text = { Text("思考") }, leadingIcon = { Icon(HugeIcons.Brain02, null) }, onClick = { adding = false; change(inputs + PartInput(ContextPartDraft(UIMessagePart.Reasoning("").withUserReasoning("")))) })
                            DropdownMenuItem(text = { Text("工具调用") }, leadingIcon = { Icon(HugeIcons.Code, null) }, onClick = { choose(ContextPicker.Tool) })
                            DropdownMenuItem(text = { Text("Skill 与参考资料") }, leadingIcon = { Icon(HugeIcons.MagicWand01, null) }, onClick = { choose(ContextPicker.Skill) })
                            DropdownMenuItem(text = { Text("附件") }, leadingIcon = { Icon(HugeIcons.Attachment01, null) }, onClick = { adding = false; picker.launch(arrayOf("*/*")) })
                        }
                    }
                    if (history.isNotEmpty()) TextButton(onClick = ::undo, enabled = !saving) { Text("撤销调整") }
                }
                Text("保存只更新内容，不请求模型或运行工具。", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    adjustment?.let { request ->
        CoreAdjustmentSheet(
            messages = request.messages,
            focusedMessageId = request.message.id,
            initialTargets = request.targets,
            draftMode = true,
            onApply = { changes ->
                val parts = request.message.adjustedParts(changes)
                change(inputs.mapIndexed { index, row ->
                    val before = request.message.parts[index]
                    val after = parts[index]
                    if (after == before) row else {
                        require(row.adjustmentPart() == before) { "草稿已变化，请重新选择" }
                        makeInput(row.draft.copy(part = after), row.pickedFile).also {
                            it.showSearchRaw = row.showSearchRaw
                            if (row.jsonOutput && it.jsonOutput && before is UIMessagePart.Tool &&
                                after is UIMessagePart.Tool && before.output == after.output
                            ) {
                                it.output.setTextAndPlaceCursorAtEnd(row.output.text.toString())
                            }
                        }
                    }
                })
            },
            onDismiss = { adjustment = null },
        )
    }
    when (selection) {
        ContextPicker.Tool, ContextPicker.Result -> ContextToolPicker(
            history = toolHistory,
            resultFor = if (selection == ContextPicker.Result) target?.name?.text?.toString() else null,
            loadTools = loadTools,
            onClose = ::closePicker,
            onSkill = { selection = ContextPicker.Skill },
            onSelect = { name ->
                val same = name == target?.name?.text?.toString()
                when {
                    name == "search_web" -> selection = if (same) ContextPicker.Search else ContextPicker.NewSearch
                    same || (name.isEmpty() && target != null) -> selection = null
                    else -> fill(listOf(ToolContent(name, "{}")))
                }
            },
            onApply = ::fill,
        )
        ContextPicker.Skill -> SkillContentPicker(
            enabled = enabledSkills,
            initialInput = target?.takeIf { it.name.text.toString() == "use_skill" }?.content?.text?.toString(),
            onClose = ::closePicker,
            onApply = ::fill,
        )
        ContextPicker.Order -> {
            val rows = remember(inputs) {
                val legacyGroup = Uuid.random()
                inputs.map { row ->
                    val part = row.draft.part
                    val name = row.name.text.toString()
                    val path = skillDisplayPath(name, row.content.text.toString())
                    PartOrderRow(
                        key = row.draft.key,
                        label = if (path == null) name.ifBlank { contextPartLabel(part) } else "Skill",
                        preview = path ?: row.content.text.take(140).toString().replace('\n', ' '),
                        batchId = if (part is UIMessagePart.Tool) part.toolBatchId ?: legacyGroup else null,
                    )
                }
            }
            ContextPartOrderSheet(rows, onDismiss = { selection = null }) { keys ->
                val byKey = inputs.associateBy { it.draft.key }
                change(keys.map(byKey::getValue))
                selection = null
            }
        }
        ContextPicker.NewSearch -> {
            val blank = remember { UIMessagePart.Tool(Uuid.random().toString(), "search_web", "{}") }
            WebSearchEditor(blank, onDismiss = {
                if (openedFromMode && initialPicker == ContextPicker.NewSearch) closePicker()
                else selection = ContextPicker.Tool
            }, onRaw = { selection = ContextPicker.Tool }) { edited ->
                val tool = edited as UIMessagePart.Tool
                fill(listOf(ToolContent(tool.toolName, tool.input, tool.output)))
            }
        }
        ContextPicker.Answer -> target?.let { row ->
            val tool = remember(row) { runCatching { row.compile().part as? UIMessagePart.Tool }.getOrNull() }
            ModeAnswerSheet(tool, onDismiss = ::closePicker) { answer ->
                if (tool != null) {
                    val next = tool.copy(output = listOf(UIMessagePart.Text(answer)))
                    if (next != tool) change(inputs.map { if (it === row) makeInput(row.draft.copy(part = next)) else it })
                }
                selection = null
                target = null
            }
        }
        ContextPicker.Search -> target?.let { row ->
            val part = remember(row) { runCatching { row.compile().part }.getOrNull() }
            fun raw() {
                row.showSearchRaw = true
                selection = null
            }
            if (part == null || part.webSearchSummary() == null) {
                AlertDialog(
                    onDismissRequest = { selection = null },
                    title = { Text("请检查搜索记录") },
                    text = { Text("当前内容无法按网页搜索格式读取，请在原始内容中编辑。") },
                    confirmButton = { TextButton(onClick = ::raw) { Text("编辑原始内容") } },
                )
            } else WebSearchEditor(part, onDismiss = { selection = null }, onRaw = ::raw) { edited ->
                if (edited != part) {
                    val replacement = makeInput(row.draft.copy(part = edited))
                    change(inputs.map { if (it === row) replacement else it })
                }
                selection = null
                target = null
            }
        }
        ContextPicker.Type -> target?.let { row ->
            val compiled = remember(row) { runCatching { row.compile().part } }
            val source = compiled.getOrNull()
            if (source == null) {
                AlertDialog(onDismissRequest = { selection = null },
                    title = { Text("请先修正内容") },
                    text = { Text(compiled.exceptionOrNull()?.message ?: "无法解析当前内容") },
                    confirmButton = { TextButton(onClick = { selection = null }) { Text("返回编辑") } })
            } else ContextPartTypeSheet(source, loadTools, isMode, onDismiss = { selection = null }) { converted ->
                val keepFile = row.pickedFile && converted.isContextFile()
                change(inputs.map { if (it === row) makeInput(row.draft.copy(part = converted), pickedFile = keepFile) else it })
                selection = null
                target = null
            }
        }
        null -> Unit
    }
    inspect?.let { request ->
        DraftRequestSheet(request, onDismiss = { inspect = null }) {
            inspect = null
            rawInput = it
        }
    }
    rawInput?.let { initial ->
        val hasContent = inputs.isNotEmpty() && !(inputs.size == 1 &&
            inputs.single().draft.part is UIMessagePart.Text && inputs.single().content.text.isEmpty())
        val roles = if (allowRoleChange) (roleOptions + message.role).toSet() else setOf(role)
        fun accept(rows: List<UIMessage>, append: Boolean) {
            val row = rows.single()
            require(!append || row.role == role) { "追加内容时请选择与当前消息相同的角色" }
            val next = row.parts.map { makeInput(ContextPartDraft(it)) }
            change(if (append) inputs + next else next)
            if (allowRoleChange && !append) explicitRole = row.role
            rawInput = null
            scope.launch { list.scrollToItem(0) }
        }
        RawRequestImportSheet(
            action = if (hasContent) "替换草稿内容" else "填入草稿",
            destination = "编辑当前消息 · 点「保存」后应用",
            onDismiss = { rawInput = null },
            initialBody = initial,
            single = true,
            allowedRoles = roles,
            extraAction = if (hasContent) "追加到末尾" else null,
            onExtra = { accept(it, append = true) },
        ) { accept(it, append = false) }
    }
    form?.let { tool ->
        val input = target ?: return@let
        ToolArgumentSheet(
            tool = tool,
            initialJson = input.content.text.toString(),
            onDismiss = { form = null },
            onApply = { json ->
                input.content.setTextAndPlaceCursorAtEnd(json)
                form = null
            },
        )
    }
}

@Composable
internal fun TypeButton(part: UIMessagePart, index: Int, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(contextPartIcon(part), "更改第 ${index + 1} 项类型", Modifier.size(18.dp))
            Icon(HugeIcons.ArrowDown01, null, Modifier.size(12.dp))
        }
    }
}

private fun UIMessagePart.containsInlineImage(): Boolean = when (this) {
    is UIMessagePart.Image -> url.startsWith("data:")
    is UIMessagePart.Tool -> output.any { it.containsInlineImage() }
    else -> false
}

private fun UIMessagePart.isContextFile() = this is UIMessagePart.Image || this is UIMessagePart.Video ||
    this is UIMessagePart.Audio || this is UIMessagePart.Document

@Composable
internal fun ContextSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false, dragHandle = null,
    ) { Column(Modifier.fillMaxSize(), content = content) }
}

private class DraftAdjustment(
    val message: UIMessage,
    val targets: List<CoreAdjustmentTarget>,
    val messages: List<UIMessage>,
)

@Composable
private fun DraftAdjustmentButton(input: PartInput, index: Int, enabled: Boolean, onAdjust: (TextRange) -> Unit) {
    val selectable = when (val part = input.draft.part) {
        is UIMessagePart.Text, is UIMessagePart.Reasoning -> true
        is UIMessagePart.Tool -> if (input.hasResult) false else return
        is UIMessagePart.ServerTool -> if (remember(part) { part.webSearchFields().isNotEmpty() }) false else return
        else -> return
    }
    fun range() = if (selectable) input.content.selection else TextRange.Zero
    var pressed by remember(input) { mutableStateOf<TextRange?>(null) }
    FilledTonalIconButton(
        enabled = enabled,
        onClick = { onAdjust(pressed ?: range()) },
        modifier = Modifier.pointerInput(input) {
            // Take the selection before focus/IME changes, without consuming the button's tap.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressed = range()
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
                pressed = null
            }
        },
    ) {
        val label = "核心助手调整第 ${index + 1} 项" + if (range().collapsed) "" else "选区"
        Icon(HugeIcons.MagicWand01, label, Modifier.size(18.dp))
    }
}

private class PartInput(val draft: ContextPartDraft, val pickedFile: Boolean = false) {
    val content = TextFieldState(when (val part = draft.part) {
        is UIMessagePart.Text -> part.text
        is UIMessagePart.Reasoning -> part.reasoning
        is UIMessagePart.Tool -> part.input
        is UIMessagePart.Image -> part.url
        is UIMessagePart.Document -> part.url
        is UIMessagePart.Audio -> part.url
        is UIMessagePart.Video -> part.url
        else -> JsonInstant.encodeToString(UIMessagePart.serializer(), part)
    })
    val name = TextFieldState((draft.part as? UIMessagePart.Tool)?.toolName.orEmpty())
    private val tool = draft.part as? UIMessagePart.Tool
    val jsonOutput = tool?.output?.let { it.isNotEmpty() && (it.size != 1 || it.firstOrNull() !is UIMessagePart.Text) } ?: false
    val output = TextFieldState(if (jsonOutput) JsonInstant.encodeToString(tool?.output.orEmpty()) else (tool?.output?.firstOrNull() as? UIMessagePart.Text)?.text.orEmpty())
    var hasResult by mutableStateOf(tool?.isExecuted == true)
    var showSearchRaw by mutableStateOf(false)
    // Keep indices stable while excluding unfinished JSON from the sheet's editable fields.
    fun adjustmentPart(): UIMessagePart = try {
        compile().part
    } catch (_: IllegalArgumentException) {
        when (val part = draft.part) {
            is UIMessagePart.Tool -> part.copy(toolName = name.text.toString(), input = content.text.toString(), output = emptyList())
            is UIMessagePart.ServerTool -> part.copy(input = null, output = null, metadata = null)
            else -> part // Legacy protocol parts have no adjustable fields.
        }
    }

    fun compile(): ContextPartDraft {
        val text = content.text.toString()
        val updated = when (val part = draft.part) {
            is UIMessagePart.Text -> part.copy(text = text)
            is UIMessagePart.Image -> part.copy(url = text)
            is UIMessagePart.Document -> part.copy(url = text)
            is UIMessagePart.Audio -> part.copy(url = text)
            is UIMessagePart.Video -> part.copy(url = text)
            is UIMessagePart.Reasoning -> if (text == part.reasoning) part else part.withUserReasoning(text)
            is UIMessagePart.Tool -> {
                require(JsonInstant.parseToJsonElement(text) is JsonObject) { "工具参数必须为 JSON 对象" }
                val result = if (!hasResult) emptyList() else if (jsonOutput) JsonInstant.decodeFromString<List<UIMessagePart>>(output.text.toString())
                else listOf((part.output.firstOrNull() as? UIMessagePart.Text)?.copy(text = output.text.toString()) ?: UIMessagePart.Text(output.text.toString()))
                part.copy(toolName = name.text.toString(), input = text, output = result)
            }
            else -> JsonInstant.decodeFromString(UIMessagePart.serializer(), text)
        }
        return draft.copy(part = updated)
    }
}

private fun attachmentUrl(part: UIMessagePart) = when (part) {
    is UIMessagePart.Image -> part.url
    is UIMessagePart.Document -> part.url
    is UIMessagePart.Audio -> part.url
    is UIMessagePart.Video -> part.url
    else -> error("Not an attachment")
}

private fun UIMessagePart.withAttachmentUrl(url: String): UIMessagePart = when (this) {
    is UIMessagePart.Image -> copy(url = url)
    is UIMessagePart.Document -> copy(url = url)
    is UIMessagePart.Audio -> copy(url = url)
    is UIMessagePart.Video -> copy(url = url)
    else -> this
}

internal fun contextRoleLabel(role: MessageRole) = when (role) { MessageRole.USER -> "用户"; MessageRole.ASSISTANT -> "助手"; MessageRole.SYSTEM -> "系统"; else -> role.name }
internal fun contextPartLabel(part: UIMessagePart) = when (part) {
    is UIMessagePart.Text -> "正文"
    is UIMessagePart.Reasoning -> "思考"
    is UIMessagePart.Tool -> if (part.toolName == "use_skill") "Skill" else "工具调用"
    is UIMessagePart.Image -> "图片"
    is UIMessagePart.Audio -> "音频"
    is UIMessagePart.Video -> "视频"
    is UIMessagePart.Document -> "文档"
    else -> "协议内容"
}
internal fun contextPartIcon(part: UIMessagePart) = when (part) {
    is UIMessagePart.Reasoning -> HugeIcons.Brain02
    is UIMessagePart.Tool -> HugeIcons.Code
    is UIMessagePart.Text -> HugeIcons.Text
    else -> HugeIcons.Attachment01
}

internal fun contextPartPreview(part: UIMessagePart): String = when (part) {
    is UIMessagePart.Text -> part.text
    is UIMessagePart.Reasoning -> part.reasoning
    is UIMessagePart.Tool -> "${part.toolName}\n${part.input}\n${part.output.joinToString("\n") { contextPartPreview(it) }}"
    is UIMessagePart.Document -> part.fileName
    is UIMessagePart.Image -> part.url
    is UIMessagePart.Audio -> part.url
    is UIMessagePart.Video -> part.url
    else -> contextPartLabel(part)
}

@Composable
fun MessagePartsSummary(message: UIMessage, onEdit: () -> Unit) {
    CardGroup {
        item(onClick = onEdit, leadingContent = { CardGroupIcon(HugeIcons.Edit03) },
            headlineContent = { Text(message.parts.joinToString(" · ") { contextPartLabel(it) }.ifEmpty { "添加消息内容" }) },
            supportingContent = { Text(message.parts.joinToString("\n") { contextPartPreview(it) }.take(240).ifBlank { "点按编辑，支持正文、思考和工具结果" }, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
        )
    }
}
