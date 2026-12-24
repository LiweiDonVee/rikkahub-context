package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TranslationHistoryRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

internal fun coreManagementTools(
    service: ChatService,
    repo: ConversationRepository,
    store: SettingsStore,
    folders: FolderRepository,
    memory: MemoryRepository,
    favorites: FavoriteRepository,
    skills: SkillManager,
    media: MediaCreationRepository,
    translation: TranslationHistoryRepository,
    conversationId: Uuid,
    coreTasks: CoreTaskManager,
): List<Tool> = buildList {
    addAll(coreLibraryTools(service, repo, store, conversationId))
    addAll(coreContextTools(service, repo, conversationId))
    addAll(coreOrganizeTools(service, repo, store, folders, conversationId))
    add(coreTransferTool(service, repo, conversationId))
    addAll(coreSettingsTools(store))
    add(coreMemoryTool(store, memory))
    add(coreFavoriteTool(service, repo, favorites))
    add(coreSkillTool(skills, store, service))
    add(coreMediaTool(media, store))
    add(coreTranslationTool(translation))
    add(corePlanTool())
    add(coreFollowupTool(coreTasks, conversationId))
    add(coreSendTool(coreTasks, conversationId))
}.map { tool ->
    tool.copy(execute = { args ->
        // A conversation can be reassigned, or management switched off, during a streamed reply.
        val owner = checkNotNull(service.getConversation(conversationId)) { "管理会话已关闭" }
        check(store.awaitLoaded().isCoreConversation(owner)) { "此会话的核心助手权限已关闭" }
        tool.execute(args)
    })
}

internal fun coreMemoryTool(store: SettingsStore, repository: MemoryRepository): Tool = coreTool(
    name = "rikka_memory",
    description = "管理指定助手正在使用的记忆库（可能是全局共享库）。先 list 或 read 查询。修改需提供版本，自己的长期偏好直接用 memory_*。",
    properties = buildJsonObject {
        put("assistant_id", coreField())
        put("action", coreField(choices = listOf("list", "read", "write", "append", "str_replace", "delete")))
        put("path", coreField("记忆路径，list 时可选前缀"))
        put("if_version", coreField("新建用 new，其他写操作用读取的 version"))
        put("content", coreField("write 或 append 的正文"))
        put("old_str", coreField("原文中唯一的一段文字"))
        put("new_str", coreField("用于替换的文字"))
    },
    required = listOf("assistant_id", "action"),
    needsApproval = { it["action"]?.jsonPrimitive?.content !in setOf("list", "read") },
) { args ->
    val id = Uuid.parse(args.getValue("assistant_id").jsonPrimitive.content)
    val assistant = store.awaitLoaded().assistants.singleOrNull { it.id == id } ?: error("找不到该助手")
    val action = args.getValue("action").jsonPrimitive.content
    val target = buildMemoryTools(repository, assistant.memoryId).singleOrNull { it.name == "memory_$action" }
        ?: error("未知记忆操作")
    val input = if (action == "list") {
        buildJsonObject {
            args["path"]?.let { put("path_prefix", it) }
        }
    } else {
        JsonObject(args - setOf("assistant_id", "action"))
    }
    val result = target.execute(input).single() as UIMessagePart.Text
    buildJsonObject {
        put("assistant_id", id.toString())
        put("shared", assistant.useGlobalMemory)
        val response = Json.parseToJsonElement(result.text)
        put("result", response)
        (response as? JsonObject)?.get("error")?.let { put("error", it) }
    }
}
