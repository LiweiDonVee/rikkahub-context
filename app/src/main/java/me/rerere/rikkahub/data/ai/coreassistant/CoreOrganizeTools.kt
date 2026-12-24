package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.takeWithoutSplittingSurrogates
import kotlin.uuid.Uuid

private val manageActions = listOf(
    "list_folders", "create_folder", "rename_folder", "dissolve_folder",
    "create_chat", "rename", "set_pinned", "move", "unfile",
    "create_branch", "switch_branch", "fork", "set_prompt", "configure",
)

private fun uuidArrayField(description: String) = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", coreField())
}

internal fun coreOrganizeTools(
    service: ChatService,
    repo: ConversationRepository,
    store: SettingsStore,
    folders: FolderRepository,
    conversationId: Uuid,
): List<Tool> = listOf(
    coreTool(
        name = "rikka_manage",
        description = """
            管理本地会话，不发消息。list_folders / create_folder 需 assistant_id，rename_folder / dissolve_folder 需 folder_id。
            解散只移出会话，保留聊天。create_chat 在指定 assistant_id 下按原助手预填充和开场白新建会话，可选 folder_id。新建和改名需 title。
            其余操作需 conversation_id。move 传目标 assistant_id 和/或 folder_id，换助手默认移出原文件夹，unfile 移出文件夹。
            同一目标的 move 或 unfile 可用 conversation_ids 代替 conversation_id 一次提交，按回执逐项核对。
            create_branch 从活动路径的 message_id 建分支并切入；switch_branch 用 branch_id 切换；fork 从当前选中消息独立分叉。
            不可给当前运行会话换助手或切换路径。set_prompt 和 configure 只改会话，configure 只传要替换的字段。
        """.trimIndent(),
        properties = buildJsonObject {
            put("action", coreField(choices = manageActions))
            put("conversation_id", coreField("已保存的会话 UUID"))
            put("conversation_ids", uuidArrayField("仅 move 和 unfile 支持，明确列出要操作的会话"))
            put("assistant_id", coreField())
            put("folder_id", coreField("文件夹 UUID，须属于目标助手"))
            put("title", coreField("会话标题或文件夹名"))
            put("pinned", coreField("set_pinned 的目标状态", "boolean"))
            put("message_id", coreField("分支或分叉的截止消息 UUID，含该消息"))
            put("branch_id", coreField("切换目标分支 ID；create_branch / fork 可选，用于校验活动路径"))
            put("system_prompt", coreField("set_prompt 的会话自定义提示词，空串清除"))
            put("model_id", coreField())
            put("mode_injection_ids", uuidArrayField("替换模式注入列表，[] 清空"))
            put("lorebook_ids", uuidArrayField("替换世界书列表，[] 清空"))
        },
        required = listOf("action"),
        needsApproval = { it["action"] != JsonPrimitive("list_folders") },
    ) { args ->
        val action = args.string("action")
        require(action in manageActions) { "Unknown action" }
        val batch = args["conversation_ids"]?.jsonArray
        require(batch == null || (action in setOf("move", "unfile") && "conversation_id" !in args)) {
            "批量移动只传 conversation_ids，其他操作请逐条进行"
        }
        val settings = store.awaitLoaded()
        fun assistantId(): Uuid = args.uuid("assistant_id").also {
            require(settings.getAssistantById(it) != null) { "Assistant not found" }
        }
        suspend fun folder(owner: Uuid? = null): Folder {
            val target = requireNotNull(folders.getFolderById(args.uuid("folder_id"))) { "Folder not found" }
            require(owner == null || target.assistantId == owner) { "Folder belongs to a different assistant" }
            return target
        }

        when (action) {
            "list_folders" -> JsonArray(folders.getFoldersOfAssistant(assistantId()).first().map { it.receipt() })
            "create_folder" -> folders.createFolder(assistantId(), args.title()).receipt()
            "rename_folder", "dissolve_folder" -> {
                val target = folder(if ("assistant_id" in args) assistantId() else null)
                if (action == "rename_folder") {
                    val name = args.title()
                    folders.renameFolder(target.id, name)
                    buildJsonObject {
                        put("folder_id", target.id.toString())
                        put("previous_title", target.name)
                        put("title", name)
                    }
                } else {
                    val members = repo.getConversationsOfAssistant(target.assistantId).first()
                        .filter { it.folderId == target.id }.map { it.id }
                    service.deleteFolder(target.id)
                    buildJsonObject {
                        put("dissolved_folder", target.receipt())
                        put("unfiled_conversation_ids", members.jsonIds())
                    }
                }
            }
            "move", "unfile" -> {
                val ids =
                    batch?.map { Uuid.parse(it.jsonPrimitive.content) }?.distinct()
                        ?: listOf(args.uuid("conversation_id"))
                require(ids.isNotEmpty()) { "请指定要移动的会话" }
                val unfile = action == "unfile"
                require(unfile || "assistant_id" in args || "folder_id" in args) { "请指定目标助手或文件夹" }
                val owner = if (!unfile && "assistant_id" in args) assistantId() else null
                val destination = if (!unfile && "folder_id" in args) folder(owner) else null
                val before = repo.librarySummaries(ids)
                require(before.size == ids.size) { "有会话已删除，请重新选择" }
                val targets = ids.map { id ->
                    val original = before.getValue(id)
                    val next = owner ?: original.assistantId
                    require(destination == null || destination.assistantId == next) { "目标文件夹不属于该助手" }
                    require(next == original.assistantId || id != conversationId) { "不能更换正在运行的核心助手" }
                    val folderId = when {
                        unfile -> null
                        destination != null -> destination.id
                        next != original.assistantId -> null
                        else -> original.folderId
                    }
                    original.copy(assistantId = next, folderId = folderId)
                }
                val errors = mutableMapOf<Uuid, String>()
                for (target in targets) {
                    val original = before.getValue(target.id)
                    try {
                        if (target.assistantId != original.assistantId) {
                            service.moveConversationToAssistant(target.id, target.assistantId, target.folderId)
                        } else if (target.folderId != original.folderId) {
                            service.moveConversationToFolder(target.id, target.folderId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (batch == null) throw e
                        errors[target.id] = "移动失败，请核对目标助手和文件夹"
                    }
                }
                val after = repo.librarySummaries(ids)
                val results = targets.map { target ->
                    val chat = before.getValue(target.id)
                    val saved = after[target.id]
                    if (saved?.assistantId != target.assistantId || saved.folderId != target.folderId) {
                        errors[target.id] = "会话已移走或删除，请重新查找"
                    }
                    buildJsonObject {
                        put("conversation_id", target.id.toString())
                        put("title", chat.title.takeWithoutSplittingSurrogates(120))
                        put("previous_assistant_id", chat.assistantId.toString())
                        put("previous_folder_id", chat.folderId?.toString())
                        put("assistant_id", saved?.assistantId?.toString())
                        put("folder_id", saved?.folderId?.toString())
                        put("saved", target.id !in errors)
                        errors[target.id]?.let { put("error", it) }
                    }
                }
                if (batch == null) {
                    results.single()
                } else {
                    buildJsonObject {
                        put("succeeded", results.size - errors.size)
                        put("failed", errors.size)
                        put("items", JsonArray(results))
                    }
                }
            }
            "create_chat" -> {
                val owner = assistantId()
                val chat = service.createSavedConversation(
                    assistantId = owner,
                    title = args.title(),
                    folderId = if ("folder_id" in args) folder(owner).id else null,
                )
                chat.receipt()
            }
            else -> {
                val id = args.uuid("conversation_id")
                require(repo.existsConversationById(id)) { "Saved conversation not found" }
                val chat = requireNotNull(service.getConversation(id)) { "Conversation not found" }
                buildJsonObject {
                    put("conversation_id", id.toString())
                    when (action) {
                        "rename" -> {
                            val title = args.title()
                            service.updateTitle(id, title)
                            put("previous_title", chat.title)
                            put("title", title)
                        }
                        "set_pinned" -> {
                            val pinned = requireNotNull(args["pinned"]?.jsonPrimitive
                                ?.takeUnless { it.isString }?.booleanOrNull) { "Expected pinned boolean" }
                            if (chat.isPinned != pinned) service.toggleConversationPinned(id)
                            check(service.getConversation(id)?.isPinned == pinned) { "Pin state changed concurrently" }
                            put("previous_pinned", chat.isPinned)
                            put("pinned", pinned)
                        }
                        "create_branch", "switch_branch" -> {
                            require(id != conversationId) { "Cannot change the active core branch" }
                            val before = repo.getConversationTree(id).branches.firstOrNull { it.active }
                            if (action == "create_branch") {
                                require(
                                    "branch_id" !in args || args.string("branch_id") == before?.id
                                ) { "Select the branch first" }
                                service.createConversationBranch(id, args.uuid("message_id"))
                            } else {
                                service.switchConversationBranch(id, args.string("branch_id"))
                            }
                            val branches = repo.getConversationTree(id).branches
                            // The first split also materializes the original path as a saved branch.
                            put("previous_branch_id", (before ?: branches.single { !it.active }).id)
                            put("branch_id", branches.single { it.active }.id)
                        }
                        "fork" -> {
                            if ("branch_id" in args) {
                                val active = repo.getConversationTree(id).branches.singleOrNull { it.active }
                                require(active?.id == args.string("branch_id")) { "Select the branch first" }
                            }
                            val message = args.uuid("message_id")
                            require(
                                chat.currentMessages.any { it.id == message }
                            ) { "Select the message version first" }
                            put("fork", service.forkConversationAtMessage(id, message).receipt())
                        }
                        "set_prompt" -> {
                            val prompt = args.string("system_prompt").ifEmpty { null }
                            service.updateConversationSystemPrompt(id, prompt)
                            put("previous_system_prompt", chat.customSystemPrompt.orEmpty())
                            put("saved", true)
                            put(
                                "custom_prompt_active",
                                !prompt.isNullOrBlank() && settings.getAssistantOf(chat).allowConversationSystemPrompt
                            )
                        }
                        "configure" -> {
                            val model = if ("model_id" in args) args.uuid("model_id") else null
                            require(model == null || settings.providers.any { provider ->
                                provider.enabled && provider.models.any { it.id == model && it.type == ModelType.CHAT }
                            }) {
                                "Chat model not found"
                            }
                            val modes = args.ids("mode_injection_ids", settings.modeInjections.map { it.id })
                            val books = args.ids("lorebook_ids", settings.lorebooks.map { it.id })
                            require(model != null || modes != null || books != null) { "Missing configuration" }
                            service.updateChatAssistant(id) { current ->
                                if (model != null) put("previous_model_id", current.chatModelId?.toString())
                                if (modes !=
                                    null) {
                                    put("previous_mode_injection_ids", current.modeInjectionIds.jsonIds())
                                }
                                if (books != null) put("previous_lorebook_ids", current.lorebookIds.jsonIds())
                                current.copy(
                                    chatModelId = model ?: current.chatModelId,
                                    modeInjectionIds = modes ?: current.modeInjectionIds,
                                    lorebookIds = books ?: current.lorebookIds,
                                )
                            }
                        }
                        else -> error("Unknown action")
                    }
                }
            }
        }
    },
)

private fun JsonObject.string(key: String) =
    requireNotNull(this[key]?.jsonPrimitive?.takeIf { it.isString }?.content) { "Expected string: $key" }

private fun JsonObject.uuid(key: String) = Uuid.parse(string(key))

private fun JsonObject.title() = string("title").trim().also { require(it.isNotEmpty()) { "Empty title" } }

private fun JsonObject.ids(key: String, known: List<Uuid>): Set<Uuid>? =
    this[key]?.jsonArray?.mapTo(mutableSetOf()) { Uuid.parse(it.jsonPrimitive.content) }
        ?.also { require(known.containsAll(it)) { "Unknown reference in $key" } }

private fun Collection<Uuid>.jsonIds() = JsonArray(map { JsonPrimitive(it.toString()) })

private fun Folder.receipt(): JsonElement = buildJsonObject {
    put("folder_id", id.toString())
    put("assistant_id", assistantId.toString())
    put("title", name)
}

private fun Conversation.receipt(): JsonElement = buildJsonObject {
    put("conversation_id", id.toString())
    put("assistant_id", assistantId.toString())
    put("folder_id", folderId?.toString())
    put("title", title)
}
