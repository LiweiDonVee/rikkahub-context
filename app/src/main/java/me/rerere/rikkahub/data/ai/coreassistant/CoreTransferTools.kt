package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.prepareContextCopy
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

internal fun coreTransferTool(
    service: ChatService,
    repo: ConversationRepository,
    conversationId: Uuid,
): Tool = coreTool(
    name = "rikka_transfer",
    description = "按来源顺序把选中的消息复制或移到另一会话。省略分支使用活动路径，指定目标分支会切入。move 保留来源原分支，在新分支移走已选消息。用 message_ids 指定若干条，或用 first_message_id 和 last_message_id 选闭区间，或用 entire_branch=true 选整条路径。工具调用和结果须成组选择。默认放在末尾。",
    properties = buildJsonObject {
        put("action", coreField(choices = listOf("copy", "move")))
        put("source_id", coreField())
        put("target_id", coreField())
        put("source_branch_id", coreField())
        put("target_branch_id", coreField())
        put("message_ids", coreField(type = "array"))
        put("first_message_id", coreField("所选范围的第一条消息 UUID"))
        put("last_message_id", coreField("所选范围的最后一条消息 UUID，含此条"))
        put("entire_branch", coreField("转移指定分支的全部消息，不包括旁支", "boolean"))
        put("before_message_id", coreField("放在目标消息之前，与 after_message_id 二选一"))
        put("after_message_id", coreField("放在目标消息之后"))
        put("position", coreField("无锚点时的位置", choices = listOf("start", "end")))
        put("mode", coreField("仅复制可指定纯文本或合并，默认原样", choices = listOf("original", "text", "merged")))
    },
    required = listOf("action", "source_id", "target_id"),
    needsApproval = { true },
) { args ->
    fun value(key: String) = args[key]?.jsonPrimitive?.contentOrNull
    val action = value("action")
    require(action == "copy" || action == "move")
    val from = Uuid.parse(requireNotNull(value("source_id")))
    val to = Uuid.parse(requireNotNull(value("target_id")))
    require(from != to) { "请指定不同的来源和目标会话" }
    require(to != conversationId && (from != conversationId || action == "copy")) { "不能改动正在运行的管理会话" }
    suspend fun branch(id: Uuid, requested: String?): String? {
        val branches = repo.getConversationTree(id).branches
        if (requested == null) return branches.singleOrNull { it.active }?.id
        require(branches.any { it.id == requested }) { "指定分支不存在" }
        return requested
    }
    val sourceBranch = branch(from, value("source_branch_id"))
    val targetBranch = branch(to, value("target_branch_id"))
    val ids = args["message_ids"]?.jsonArray
    val first = value("first_message_id")
    val last = value("last_message_id")
    val all = value("entire_branch") == "true"
    require(listOf(ids != null, first != null || last != null, all).count { it } == 1) {
        "请只选一种范围：消息列表、首尾消息或整条分支"
    }
    val source = if (action == "copy" || ids == null) {
        requireNotNull(if (sourceBranch == null) service.getConversation(from) else repo.getBranchConversation(from, sourceBranch)) {
            "来源会话或分支不存在"
        }
    } else null
    val selected = if (ids != null) {
        ids.mapTo(linkedSetOf()) { Uuid.parse(it.jsonPrimitive.content) }
    } else {
        val path = requireNotNull(source).currentMessages
        val range = if (all) path else {
            val start = path.indexOfFirst { it.id.toString() == first }
            val end = path.indexOfFirst { it.id.toString() == last }
            require(start >= 0 && end >= start) { "请按顺序指定同一来源分支的首尾消息" }
            path.subList(start, end + 1)
        }
        range.mapTo(linkedSetOf()) { it.id }
    }
    require(selected.isNotEmpty()) { "请先选择消息" }
    val before = value("before_message_id")
    val after = value("after_message_id")
    require(listOfNotNull(before, after, value("position")).size <= 1) { "请只指定一个插入位置" }
    val position = if (before != null || after != null) {
        val target = if (targetBranch == null) service.getConversation(to) else repo.getBranchConversation(to, targetBranch)
        val anchor = requireNotNull(target?.messageNodes?.find { it.currentMessage.id.toString() == (before ?: after) }) {
            "目标消息不在指定分支中"
        }
        if (before != null) ContextInsertionPosition.Before(anchor.id) else ContextInsertionPosition.After(anchor.id)
    } else when (value("position")) {
        "start" -> ContextInsertionPosition.Start
        "end", null -> ContextInsertionPosition.End
        else -> error("插入位置无效")
    }
    val mode = value("mode") ?: "original"
    var restoreBranch: String? = null
    var omitted = 0
    val nodes = if (action == "move") {
        require(mode == "original") { "移动需使用原样模式" }
        val (original, inserted) = service.moveContextMessages(from, sourceBranch, selected, to, targetBranch, position)
        restoreBranch = original
        inserted
    } else {
        val content = requireNotNull(source).prepareContextCopy(selected, mode)
        omitted = content.omittedToolItems
        service.saveContextCopy(to, targetBranch, position, content)
    }
    buildJsonObject {
        put("action", action)
        put("source_id", from.toString())
        put("target_id", to.toString())
        restoreBranch?.let { put("original_source_branch_id", it) }
        targetBranch?.let { put("target_branch_id", it) }
        put("inserted", nodes.size)
        put("inserted_node_ids", JsonArray(nodes.take(40).map { JsonPrimitive(it.toString()) }))
        if (nodes.size > 40) put("node_ids_truncated", true)
        put("omitted_incomplete_tool_parts", omitted)
    }
}
