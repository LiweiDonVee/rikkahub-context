package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextPartDraft
import me.rerere.ai.context.contextDraft
import me.rerere.ai.context.restoreContextOriginal
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.saveEditedParts
import me.rerere.rikkahub.service.withContextExclusion
import kotlin.uuid.Uuid

internal fun coreContextTools(
    service: ChatService,
    repo: ConversationRepository,
    conversationId: Uuid,
): List<Tool> = listOf(
    coreTool(
        name = "rikka_edit",
        description = "先用 rikka_read 定位另一会话当前分支。局部改字用 replace_text 和 old_text + text，完整重写用 part_index + text。保存历史，不生成、不执行工具。每次只改一处，移序后重新读取。若其他分支共享原消息，则为当前路径创建独立版本，后续用回执中的新 message_id。",
        properties = buildJsonObject {
            put("conversation_id", coreField("要编辑的会话 UUID"))
            put("branch_id", coreField("可选，校验当前活动分支，不切换"))
            put("message_id", coreField("当前路径消息 UUID。insert_message 插在它之后，省略则插在开头；其他操作必填"))
            put("action", coreField(
                "replace_text 改正文或思考；insert_part 新增；convert_part 正文与思考互转；remove_part 移除一个片段；edit_tool 改调用或结果；move_part 移序；exclude/include 排除或恢复参与上下文；insert_message 新增消息；restore 恢复整条原始内容并清除部件排除",
                choices = listOf("replace_text", "insert_part", "convert_part", "remove_part", "edit_tool", "move_part", "exclude", "include", "insert_message", "restore"),
            ))
            put("part_index", coreField("从 0 起。insert_part 在此处前插，省略追加；exclude/include 省略作用整条", "integer"))
            put("to_index", coreField("move_part 移动后的下标，从 0 起", "integer"))
            put("part_type", coreField("convert_part 选 text 或 reasoning。insert_part 默认 text，tool 需同时提供名称、参数和结果", choices = listOf("text", "reasoning", "tool")))
            put("role", coreField("insert_message 必填角色", choices = listOf("user", "assistant", "system")))
            put("old_text", coreField("replace_text 局部替换的原文，须唯一匹配，可用 part_index 限定范围。未传则覆盖整个指定片段"))
            put("text", coreField("有 old_text 时仅传替换文字，否则传完整的新正文、思考或搜索字段"))
            put("tool_name", coreField("本地工具名称，编辑时省略则不变"))
            put("tool_input", coreField("本地工具参数，JSON 对象字符串，编辑时省略则不变"))
            put("tool_result", coreField("本地工具的一个文本结果，编辑时省略则保留已有结果"))
            put("result_index", coreField("多段结果中要替换的文本下标，从 0 起", "integer"))
            put("field_index", coreField("服务端网页搜索用 edit_tool + field_index + text 修改单个字段，从 0 起", "integer"))
        },
        required = listOf("conversation_id", "action"),
        needsApproval = { true },
    ) { args ->
        val target = Uuid.parse(args.requiredString("conversation_id"))
        require(target != conversationId) { "不能修改正在执行的核心助手会话" }
        val branch = repo.getConversationTree(target).branches.singleOrNull { it.active }?.id
        args.optionalString("branch_id")?.let { require(it == branch) { "目标分支不在活动路径，请先切换后重读" } }
        val current = requireNotNull(service.getConversation(target)) { "目标会话不存在" }
        val node = args.optionalString("message_id")?.let { id ->
            val uuid = Uuid.parse(id)
            requireNotNull(current.messageNodes.singleOrNull { it.currentMessage.id == uuid }) { "目标消息不在当前路径" }
        }
        val action = args.requiredString("action")
        val index = args.index("part_index")
        val fieldIndex = args.index("field_index")
        val resultIndex = args.index("result_index")
        require((fieldIndex == null && resultIndex == null) || action == "edit_tool") { "只有 edit_tool 支持字段或结果下标" }
        val message: UIMessage
        val nodeId: Uuid
        var savedIndex = index
        if (action == "insert_message") {
            require(index == null) { "插入消息只接受消息级锚点" }
            val role = when (args.requiredString("role")) {
                "user" -> MessageRole.USER
                "assistant" -> MessageRole.ASSISTANT
                "system" -> MessageRole.SYSTEM
                else -> error("无效的消息角色")
            }
            message = UIMessage(role = role, parts = listOf(UIMessagePart.Text(args.requiredString("text"))))
            nodeId = service.insertContextMessages(target, node?.currentMessage?.id, listOf(message)).single()
        } else {
            requireNotNull(node) { "需要 message_id" }
            nodeId = node.id
            message = service.reviseContextOnPath(target, branch, node.currentMessage) { original ->
                when (action) {
                    "exclude", "include" -> original.withContextExclusion(index, action == "exclude")
                    "restore" -> {
                        require(index == null) { "restore 只能恢复整条消息" }
                        require(original.contextState.originalParts != null) { "没有可恢复的原始内容" }
                        original.restoreContextOriginal()
                    }
                    else -> {
                        val draft = original.coreEditedParts(args)
                        savedIndex = when (action) {
                            "replace_text" -> index ?: draft.indices.firstOrNull { draft[it].part != original.parts[it] }
                            "move_part" -> args.index("to_index")
                            "remove_part" -> null
                            "insert_part" -> index ?: draft.lastIndex
                            else -> index
                        }
                        original.saveEditedParts(draft.map { it.part }, draft.map { it.originalIndex })
                    }
                }
            }
        }
        buildJsonObject {
            put("saved", true)
            put("action", action)
            put("conversation_id", target.toString())
            branch?.let { put("branch_id", it) }
            put("node_id", nodeId.toString())
            put("message_id", message.id.toString())
            savedIndex?.let { put("part_index", it) }
            fieldIndex?.let { put("field_index", it) }
            resultIndex?.let { put("result_index", it) }
        }
    },
)

private fun JsonObject.optionalString(name: String): String? {
    val value = get(name)?.takeUnless { it == JsonNull } ?: return null
    require(value is JsonPrimitive && value.isString) { "$name 必须是字符串" }
    return value.content
}

private fun JsonObject.requiredString(name: String): String =
    requireNotNull(optionalString(name)?.takeIf { it.isNotBlank() }) { "缺少 $name" }

private fun JsonObject.index(name: String): Int? {
    val value = get(name)?.takeUnless { it == JsonNull } ?: return null
    require(value is JsonPrimitive && !value.isString) { "$name 必须是整数" }
    return requireNotNull(value.intOrNull?.takeIf { it >= 0 }) { "$name 必须是非负整数" }
}

// Resolve a literal change against the current part. Preview and commit use the same operation.
// The original arguments remain in the tool history, so a stale edit cannot turn into a full overwrite.
internal fun UIMessage.resolveCoreReplacement(args: JsonObject): JsonObject {
    val old = args.optionalString("old_text") ?: return args
    require(args.requiredString("action") == "replace_text" && old.isNotEmpty()) { "局部替换须提供非空原文" }
    val replacement = requireNotNull(args.optionalString("text")) { "缺少替换文字 text" }
    val requested = args.index("part_index")
    val matches = parts.mapIndexedNotNull { i, part ->
        if (requested != null && i != requested) return@mapIndexedNotNull null
        val before = when (part) {
            is UIMessagePart.Text -> part.text
            is UIMessagePart.Reasoning -> part.reasoning
            else -> return@mapIndexedNotNull null
        }
        val offset = before.indexOf(old)
        if (offset < 0) return@mapIndexedNotNull null
        require(offset == before.lastIndexOf(old)) { "片段内有多处相同原文，请带上前后文字" }
        i to before
    }
    val (index, before) = requireNotNull(matches.singleOrNull()) {
        if (matches.isEmpty()) "原文已变化或未找到，请重新读取" else "多个片段包含相同原文，请指定 part_index"
    }
    val after = before.replaceFirst(old, replacement)
    require(after.isNotBlank()) { "替换后片段为空，移除片段请用 remove_part" }
    return JsonObject(args - "old_text" + mapOf("part_index" to JsonPrimitive(index), "text" to JsonPrimitive(after)))
}

internal fun UIMessage.coreEditedParts(input: JsonObject): List<ContextPartDraft> {
    val args = resolveCoreReplacement(input)
    val draft = contextDraft().toMutableList()
    val action = args.requiredString("action")
    val index = args.index("part_index")
    if (action == "insert_part") {
        val position = index ?: draft.size
        require(position <= draft.size) { "插入位置越界" }
        val part = when (args.optionalString("part_type") ?: "text") {
            "text" -> UIMessagePart.Text(args.requiredString("text"))
            "reasoning" -> UIMessagePart.Reasoning(args.requiredString("text"))
            "tool" -> args.localTool(null)
            else -> error("无效的部件类型")
        }
        require(role == MessageRole.ASSISTANT || part is UIMessagePart.Text) { "只能给助手消息添加思考或工具" }
        draft.add(position, ContextPartDraft(part))
        return draft
    }
    require(index != null && index in parts.indices) { "需要有效的 part_index" }
    val original = parts[index]
    when (action) {
        "move_part" -> {
            val to = args.index("to_index")
            require(to != null && to in parts.indices) { "需要有效的 to_index" }
            draft.add(to, draft.removeAt(index))
        }
        "remove_part" -> {
            require(draft.size > 1) { "最后一个片段可用 exclude 排除整条消息" }
            draft.removeAt(index)
        }
        "convert_part" -> {
            val replacement = when (args.requiredString("part_type")) {
                "text" -> {
                    require(original is UIMessagePart.Reasoning) { "请选择思考片段转为正文" }
                    UIMessagePart.Text(original.reasoning)
                }
                "reasoning" -> {
                    require(role == MessageRole.ASSISTANT && original is UIMessagePart.Text) { "请选择助手正文转为思考" }
                    UIMessagePart.Reasoning(original.text)
                }
                else -> error("只支持正文与思考互转")
            }
            draft[index] = draft[index].copy(part = replacement)
        }
        "replace_text" -> {
            val text = args.requiredString("text")
            val replacement = when (original) {
                is UIMessagePart.Text -> UIMessagePart.Text(text)
                is UIMessagePart.Reasoning -> UIMessagePart.Reasoning(text)
                else -> error("replace_text 只适用于正文和思考")
            }
            draft[index] = draft[index].copy(part = replacement)
        }
        "edit_tool" -> {
            val replacement = when (original) {
                is UIMessagePart.Tool -> args.localTool(original)
                is UIMessagePart.ServerTool -> {
                    require(args.index("result_index") == null && listOf("tool_input", "tool_name", "tool_result").none {
                        args.optionalString(it) != null
                    }) { "网页搜索只支持通过 field_index 和 text 编辑" }
                    val fields = original.webSearchFields().map { it.value }.toMutableList()
                    val field = args.index("field_index")
                    require(field != null && field in fields.indices) { "请选择有效的网页搜索字段" }
                    fields[field] = args.requiredString("text")
                    original.withWebSearchValues(fields)
                }
                else -> error("需要一个工具部件")
            }
            draft[index] = draft[index].copy(part = replacement)
        }
        else -> error("未知的编辑操作")
    }
    return draft
}

private fun JsonObject.localTool(original: UIMessagePart.Tool?): UIMessagePart.Tool {
    val name = optionalString("tool_name")
    val input = optionalString("tool_input")
    val result = optionalString("tool_result")
    val resultIndex = index("result_index")
    require(name != null || input != null || result != null) { "需要工具名称、参数或结果" }
    require(index("field_index") == null && (resultIndex == null || result != null)) { "请检查工具结果下标" }
    val toolName = requireNotNull(name ?: original?.toolName) { "缺少 tool_name" }.trim()
    require(toolName.isNotEmpty() && toolName.none { it.isWhitespace() }) { "需要有效的工具名称" }
    val arguments = requireNotNull(input ?: original?.input) { "缺少 tool_input" }
    require(runCatching { Json.parseToJsonElement(arguments) is JsonObject }.getOrDefault(false)) { "tool_input 必须是 JSON 对象字符串" }
    val output = original?.output.orEmpty().toMutableList()
    if (result != null) {
        val position = resultIndex ?: 0
        require(resultIndex != null || output.size <= 1) { "多段工具结果需要 result_index" }
        if (output.isEmpty() && position == 0) {
            output.add(UIMessagePart.Text(result))
        } else {
            require(output.getOrNull(position) is UIMessagePart.Text) { "只能替换已有文本结果" }
            output[position] = UIMessagePart.Text(result)
        }
    }
    require(output.isNotEmpty()) { "缺少工具结果，无法保存成对历史" }
    return UIMessagePart.Tool(
        toolCallId = original?.toolCallId ?: "ctx_${Uuid.random()}",
        toolName = toolName,
        input = arguments,
        output = output,
        approvalState = ToolApprovalState.Pending,
        toolBatchId = if (original == null) Uuid.random() else original.toolBatchId,
    )
}
