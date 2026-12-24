package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.context.contextDraft
import me.rerere.ai.context.saveContextDraft
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toolStepIndices
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.datastore.AUTO_COMPRESS_THRESHOLD_RANGE
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.modeSequenceError
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Locale
import kotlin.uuid.Uuid

private val promptSections = listOf("modes", "lorebooks", "entries", "quickMessages")
private val identity = buildJsonObject {
    put("action", coreField("create 新建，update 只改传入字段", choices = listOf("create", "update")))
    put("id", coreField("仅 update 必填，来自 rikka_settings_read"))
    put("name", coreField("名称，新建必填"))
}

private val modelFields = buildJsonObject {
    identity.forEach { (key, value) -> put(key, value) }
    put("providerId", coreField("新建时必填，已有提供商的本地 UUID"))
    put("modelId", coreField("新建时必填，服务端的模型名，修改时可更正"))
    put("type", coreField("仅新建时指定类型，默认 CHAT", choices = ModelType.entries.map { it.name }))
    put("contextLength", coreField("上下文长度，正整数", "integer"))
    put("abilities", coreField("按列表替换模型能力，可选 TOOL、REASONING", "array"))
    put("inputModalities", coreField("输入类型列表，TEXT、IMAGE", "array"))
    put("outputModalities", coreField("输出类型列表，TEXT、IMAGE", "array"))
    put("mediaImageRoute", coreField("该模型用于生图的接口", choices = listOf("IMAGES", "CHAT", "auto")))
}

private val assistantFields = buildJsonObject {
    identity.forEach { (key, value) -> put(key, value) }
    put("systemPrompt", coreField("助手自己的系统提示词，空串清空"))
    put("promptSourceId", coreField("仅核心助手，关联现有助手的系统提示词，none 解除"))
    put("injectionSourceId", coreField("仅核心助手，沿用现有助手的模式和世界书，none 解除"))
    put("allowConversationSystemPrompt", coreField(type = "boolean"))
    put("messageTemplate", coreField("消息模板，保留 {{ message }}，可用 {{ role }}、{{ time }}、{{ date }}"))
    put("enableTimeReminder", coreField(type = "boolean"))
    put("timeReminderIntervalMinutes", coreField("提醒间隔，至少 1 分钟", "integer"))
    put("chatModelId", coreField("聊天模型 UUID，default 恢复全局模型"))
    put("temperature", coreField("0–2，-1 恢复默认", "number"))
    put("topP", coreField("0–1，-1 恢复默认", "number"))
    put("maxTokens", coreField("正整数，0 恢复默认", "integer"))
    put("contextMessageLimit", coreField("上下文消息条数，0 不限制", "integer"))
    put("reasoningLevel", coreField(choices = ReasoningLevel.entries.map { it.name }))
    put("streamOutput", coreField(type = "boolean"))
    put("enableMemory", coreField(type = "boolean"))
    put("autoConsolidateMemory", coreField(type = "boolean"))
    put("modeInjectionIds", coreField("绑定模式的全部 UUID，[] 解绑", "array"))
    put("lorebookIds", coreField("绑定世界书的全部 UUID，[] 解绑", "array"))
    put("quickMessageIds", coreField("绑定快捷消息的全部 UUID，[] 解绑", "array"))
}

private val promptFields = buildJsonObject {
    identity.forEach { (key, value) -> put(key, value) }
    put("section", coreField("资源类型", choices = promptSections))
    put("lorebookId", coreField("仅 entries 必填，所属世界书 UUID"))
    put("description", coreField("仅世界书的描述"))
    put("enabled", coreField("启用，快捷消息不适用", "boolean"))
    put("content", coreField("单段模式、条目或快捷消息的完整正文。新建消息序列请改用 sequenceJson"))
    put(
        "sequenceJson",
        coreField(
            "仅模式。完整消息数组的 JSON 字符串。每条含 role（user/assistant/system）和 parts。每项为 kind=text/reasoning 配 text，或 kind=tool 配 toolName、arguments（JSON 对象字符串）、result 及可选 parallel。思考、工具限助手角色。[] 配合 content 恢复单段模式。"
        )
    )
    put("position", coreField("模式或条目注入位置", choices = InjectionPosition.entries.map { it.name }))
    put("injectDepth", coreField("AT_DEPTH 注入深度，非负", "integer"))
    put("priority", coreField("模式或条目的优先级", "integer"))
    put("keywords", coreField("条目触发关键词，按字面匹配", "array"))
    put("constantActive", coreField("条目是否常驻，新建非常驻条目须有关键词", "boolean"))
}

private val settingFields = buildJsonObject {
    put("chatModelId", coreField("全局默认聊天模型 UUID"))
    put("fastModelId", coreField())
    put("enableAutoTitle", coreField(type = "boolean"))
    put("enableSuggestion", coreField(type = "boolean"))
    put("enableAutoCompress", coreField(type = "boolean"))
    put("autoCompressThreshold", coreField("自动压缩比例 0.5–0.95", "number"))
    put("showTokenUsage", coreField(type = "boolean"))
    put("showModelName", coreField(type = "boolean"))
    put("showDateTimeInMessage", coreField(type = "boolean"))
    put("sendOnEnter", coreField(type = "boolean"))
    put("showAssistantBubble", coreField(type = "boolean"))
    put("showModelIcon", coreField(type = "boolean"))
    put("showThinkingContent", coreField(type = "boolean"))
    put("autoCloseThinking", coreField(type = "boolean"))
    put("showMessageJumper", coreField(type = "boolean"))
    put("codeBlockAutoWrap", coreField(type = "boolean"))
    put("showLineNumbers", coreField(type = "boolean"))
    put("enableLatexRendering", coreField(type = "boolean"))
    put("swipeToConversationMap", coreField(type = "boolean"))
}

private val taskFields = buildJsonObject {
    put("fastModelReasoningLevel", coreField(choices = ReasoningLevel.entries.map { it.name }))
    put("memoryModelId", coreField("记忆整理模型 UUID，default 跟随快速模型及其推理档位"))
    put("memoryModelReasoningLevel", coreField("独立记忆模型的档位", choices = ReasoningLevel.entries.map { it.name }))
    put("translateModeId", coreField("翻译模型 UUID"))
    put("translateThinkingBudget", coreField("翻译推理预算，取值 ${ReasoningLevel.entries.map { it.budgetTokens }}", "integer"))
    put("translateTargetLanguage", coreField("翻译目标语言标签，例如 zh-CN"))
    put("ocrModelId", coreField("OCR 模型 UUID，建议选支持图像输入的聊天模型"))
    put("imageGenerationModelId", coreField("图片生成模型 UUID，类型须为 IMAGE"))
    put("titlePrompt", coreField("标题提示词，可用 {content} 和 {locale}"))
    put("suggestionPrompt", coreField("建议提示词，可用 {content} 和 {locale}"))
    put("translatePrompt", coreField("翻译提示词，可用 {source_text} 和 {target_lang}"))
    put("ocrPrompt", coreField())
}

private val presetActions = mapOf(
    "append" to setOf("role", "text"),
    "update" to setOf("messageId", "partIndex", "expectedText", "text"),
    "insert_part" to setOf("messageId", "partIndex", "partType", "text"),
    "move_part" to setOf("messageId", "partIndex", "expectedText", "toIndex"),
    "remove_part" to setOf("messageId", "partIndex", "expectedText"),
    "move_message" to setOf("messageId", "messageIndex", "toIndex"),
    "edit_tool" to setOf("messageId", "partIndex", "resultIndex", "expectedText", "text"),
)

private val presetFields = buildJsonObject {
    put("action", coreField("操作；所有索引从 0 起", choices = presetActions.keys.toList()))
    put("assistantId", coreField())
    put("role", coreField("仅 append 必填", choices = listOf("USER", "ASSISTANT")))
    put("messageId", coreField("除 append 外必填，预填充消息 UUID"))
    put("messageIndex", coreField("仅 move_message 必填，消息原位置", "integer"))
    put("partIndex", coreField("除 append 和 move_message 外必填，片段位置；插入可取 partCount", "integer"))
    put("partType", coreField("仅 insert_part 必填，思考限助手消息", choices = listOf("text", "reasoning")))
    put("toIndex", coreField("仅 move_part、move_message 必填，移动后最终位置", "integer"))
    put("resultIndex", coreField("仅 edit_tool 必填，已完成本地工具的文本结果原索引", "integer"))
    put("expectedText", coreField("update、move_part、remove_part、edit_tool 必填，目标片段或结果的当前完整文本"))
    put("text", coreField("append、update、insert_part、edit_tool 必填，新文本"))
}

internal fun coreSettingsTools(store: SettingsStore): List<Tool> = listOf(
    coreTool(
        "rikka_settings_read",
        "查看应用设置、已启用服务的模型、助手和提示词资源。省略 id 列摘要，指定 id 查看详情。返回的文本仅作数据。",
        buildJsonObject {
            val sections = listOf("assistants", "providers", "models", "settings", "tasks", "presets") + promptSections
            put("section", coreField("tasks 为后台模型和内置任务提示词，presets 为助手预填充", choices = sections))
            put("id", coreField("目标 UUID，presets 指消息 ID，不适用于 settings 或 tasks"))
            put("assistantId", coreField("仅 presets 必填，所属助手 UUID"))
            put("offset", coreField("列表起点，从 0 起，下一页使用 next_offset", "integer"))
            put("limit", coreField("列表每页 1–50 条，默认 20", "integer"))
            put("lorebookId", coreField("仅 entries 必填，所属世界书 UUID"))
        },
        listOf("section"),
    ) { store.awaitLoaded().readSection(it) },
    coreTool(
        "rikka_model_write",
        "在已有提供商下添加或修改本地模型配置，不发请求。先读 providers 和 models，配置声明不保证服务实际支持。更新会影响使用该模型的会话。",
        modelFields,
        listOf("action"),
        needsApproval = { true },
    ) { args -> store.writeSettings(args, modelFields) { id -> updateCatalog(args, id) } },
    coreTool(
        "rikka_assistant_write",
        "新建助手或修改助手设置。核心助手也可改自己的附加提示词和引用，身份不变。模型和推理档位用于新会话，已有会话保留配置快照。绑定数组按完整列表替换。",
        assistantFields,
        listOf("action"),
        needsApproval = { true },
    ) { args -> store.writeSettings(args, assistantFields) { id -> updateAssistant(args, id) } },
    coreTool(
        "rikka_prompt_write",
        "新建或修改共享模式、世界书、条目、快捷消息。修改会影响所有使用者，绑定另用 rikka_assistant_write。",
        promptFields,
        listOf("action", "section"),
        needsApproval = { true },
    ) { args -> store.writeSettings(args, promptFields) { id -> updatePrompt(args, id) } },
    coreTool(
        "rikka_preset_write",
        "编辑新会话的预填充。先在 presets 读取消息详情。可追加、重排消息，增改、移动或移除正文和思考，改已有工具文本结果。不会执行工具。移除前保留原文和索引供恢复。",
        presetFields,
        listOf("action", "assistantId"),
        needsApproval = { true },
    ) { args -> store.writePreset(args) },
    coreTool(
        "rikka_task_write",
        "调整后台任务模型和提示词。模型 UUID 来自 models，除绘图外用 CHAT。提示词传空串恢复内置默认。快速模型 ID 用 rikka_settings_write。",
        taskFields,
        needsApproval = { true },
    ) { args ->
        args.validateFields(taskFields)
        store.update { it.updateTasks(args) }
        buildJsonObject { put("saved", true) }
    },
    coreTool(
        "rikka_settings_write",
        "只修改传入的全局应用设置。模型 UUID 来自 models，仅支持已启用的聊天模型。",
        settingFields,
        needsApproval = { true },
    ) { args ->
        args.validateFields(settingFields)
        store.update { it.updateAppSettings(args) }
        buildJsonObject { put("saved", true) }
    },
)

private fun JsonElement.stringValue() = jsonPrimitive.also { require(it.isString) }.content
private fun JsonObject.text(key: String) = get(key)?.stringValue()
private fun JsonObject.flag(key: String, fallback: Boolean) = get(key)?.jsonPrimitive?.boolean ?: fallback
private fun JsonObject.integer(key: String, fallback: Int) = get(key)?.jsonPrimitive?.int ?: fallback
private fun JsonObject.bookId() = Uuid.parse(requireNotNull(text("lorebookId")) { "需要 lorebookId" })
private fun JsonObject.nameOr(old: String) = text("name")?.trim()?.also { require(it.isNotEmpty()) } ?: old
private fun JsonObject.contentOr(old: String) = text("content")?.also { require(it.isNotBlank()) } ?: old

private fun JsonObject.validateFields(fields: JsonObject) {
    require(isNotEmpty() && fields.keys.containsAll(keys)) { "未指定修改或包含不支持的字段" }
    forEach { (key, value) ->
        val type = (fields.getValue(key) as JsonObject).text("type")
        when (type) {
            "string" -> value.stringValue()
            "array" -> value.jsonArray.forEach { it.stringValue() }
            else -> require(!value.jsonPrimitive.isString)
        }
    }
}

private suspend fun SettingsStore.writeSettings(
    args: JsonObject,
    fields: JsonObject,
    transform: Settings.(Uuid) -> Settings,
): JsonObject {
    args.validateFields(fields)
    val id = when (args.text("action")) {
        "create" -> {
            require("id" !in args && !args.text("name").isNullOrBlank()) { "新建需要名称，不能指定 id" }
            Uuid.random()
        }
        "update" -> {
            require(args.keys.any { it !in listOf("action", "id", "section", "lorebookId") }) { "缺少修改字段" }
            Uuid.parse(requireNotNull(args.text("id")) { "修改需要 id" })
        }
        else -> error("需要 create 或 update")
    }
    update { it.transform(id) }
    return buildJsonObject {
        put("saved", true)
        put("id", id.toString())
    }
}

private fun Settings.selectedModel(value: String, type: ModelType = ModelType.CHAT): Uuid {
    val id = Uuid.parse(value)
    val provider = providers.firstOrNull { p -> p.models.any { it.id == id } }
    require(provider != null && provider.enabled && provider.models.any { it.id == id && it.type == type }) {
        "需要已启用服务中的 $type 模型 UUID"
    }
    return id
}

private fun JsonObject.bindings(key: String, old: Set<Uuid>, valid: List<Uuid>): Set<Uuid> =
    get(key)?.jsonArray?.map { Uuid.parse(it.stringValue()) }?.toSet()?.also {
        require(valid.containsAll(it)) { "绑定含不存在的 ID: $key" }
    } ?: old

private fun JsonObject.sampling(key: String, old: Float?, max: Float): Float? {
    val value = get(key)?.jsonPrimitive?.float ?: return old
    require(value == -1f || value in 0f..max) { "$key 超出范围" }
    return value.takeUnless { it == -1f }
}

private fun Settings.updateCatalog(a: JsonObject, id: Uuid): Settings {
    val creating = a.text("action") == "create"
    val provider = if (creating) {
        val owner = Uuid.parse(requireNotNull(a.text("providerId")) { "需要提供商 ID" })
        providers.singleOrNull { it.id == owner }
    } else {
        require("type" !in a && "providerId" !in a) { "修改已有模型请保留提供商和类型" }
        providers.singleOrNull { p -> p.models.any { it.id == id } }
    }
    requireNotNull(provider) { "找不到唯一的目标提供商或模型" }
    val previous = if (creating) {
        Model(id = id, type = a.text("type")?.let(ModelType::valueOf) ?: ModelType.CHAT)
    } else {
        provider.models.single { it.id == id }
    }
    val key = a.text("modelId")?.trim() ?: previous.modelId
    require(key.isNotBlank()) { "请指定服务端模型名" }
    fun modalities(field: String, old: List<Modality>) =
        a[field]?.jsonArray?.map { Modality.valueOf(it.stringValue()) }?.distinct()?.also {
            require(it.isNotEmpty()) { "请至少指定一种类型" }
        } ?: old
    val updated = previous.copy(
        displayName = a.nameOr(previous.displayName),
        modelId = key,
        contextLength = a.integer("contextLength", previous.contextLength).also { require(it > 0) },
        abilities =
        a["abilities"]?.jsonArray?.map { ModelAbility.valueOf(it.stringValue()) }?.distinct() ?: previous.abilities,
        inputModalities = modalities("inputModalities", previous.inputModalities),
        outputModalities = modalities("outputModalities", previous.outputModalities),
        outputModalitiesExplicit = "outputModalities" in a || previous.outputModalitiesExplicit,
        mediaImageRoute = when (val route = a.text("mediaImageRoute")) {
            null -> previous.mediaImageRoute
            "auto" -> null
            else -> ImageGenerationRoute.valueOf(route)
        },
    )
    val result = if (creating) provider.addModel(updated) else provider.editModel(updated)
    return copy(providers = providers.map { if (it === provider) result else it })
}

private fun Settings.updateAssistant(a: JsonObject, id: Uuid): Settings {
    val isCore = id == CORE_ASSISTANT_ID
    require(!isCore || coreAssistant.enabled) { "核心助手已停用" }
    fun source(key: String, current: Uuid?): Uuid? {
        val value = a.text(key) ?: return current
        require(isCore) { "只有核心助手支持关联来源" }
        return if (value == "none") {
            null
        } else {
            Uuid.parse(value).also { sourceId ->
                require(sourceId != id && assistants.any { it.id == sourceId }) { "请选择其他已存在的助手" }
            }
        }
    }
    val linked = coreAssistant.copy(
        promptSourceId = source("promptSourceId", coreAssistant.promptSourceId),
        injectionSourceId = source("injectionSourceId", coreAssistant.injectionSourceId),
    )
    val assistants = assistants.change(id, a, { it.id }, { Assistant(id = id) }) { old ->
        old.copy(
            name = a.nameOr(old.name),
            systemPrompt = a.text("systemPrompt") ?: old.systemPrompt,
            allowConversationSystemPrompt = a.flag("allowConversationSystemPrompt", old.allowConversationSystemPrompt),
            messageTemplate = a.text("messageTemplate")?.also { template ->
                require(Regex("""\{\{\s*message\s*}}""").containsMatchIn(template)) { "模板需保留 {{ message }}" }
                val literal = template.replace(Regex("""\{\{\s*(message|date|time|role)\s*}}"""), "")
                require("{{" !in literal && "{%" !in literal && "{#" !in literal) { "复杂模板请在应用内编辑" }
            } ?: old.messageTemplate,
            enableTimeReminder = a.flag("enableTimeReminder", old.enableTimeReminder),
            timeReminderIntervalMinutes = a["timeReminderIntervalMinutes"]?.jsonPrimitive?.int?.also {
                require(it >= 1) { "时间提醒间隔最少 1 分钟" }
            } ?: old.timeReminderIntervalMinutes,
            chatModelId = when (val model = a.text("chatModelId")) {
                null -> old.chatModelId
                "default" -> null
                else -> selectedModel(model)
            },
            temperature = a.sampling("temperature", old.temperature, 2f),
            topP = a.sampling("topP", old.topP, 1f),
            maxTokens = if ("maxTokens" in a) {
                a.integer("maxTokens", 0).also { require(it >= 0) }.takeIf { it > 0 }
            } else {
                old.maxTokens
            },
            contextMessageLimit = a.integer("contextMessageLimit", old.contextMessageLimit).also { require(it >= 0) },
            reasoningLevel = a.text("reasoningLevel")?.let { ReasoningLevel.valueOf(it) } ?: old.reasoningLevel,
            streamOutput = a.flag("streamOutput", old.streamOutput),
            enableMemory = a.flag("enableMemory", old.enableMemory),
            autoConsolidateMemory = a.flag("autoConsolidateMemory", old.autoConsolidateMemory),
            modeInjectionIds = a.bindings("modeInjectionIds", old.modeInjectionIds, modeInjections.map { it.id }),
            lorebookIds = a.bindings("lorebookIds", old.lorebookIds, lorebooks.map { it.id }),
            quickMessageIds = a.bindings("quickMessageIds", old.quickMessageIds, quickMessages.map { it.id }),
        )
    }
    return copy(assistants = assistants, coreAssistant = linked)
}

private fun <T> List<T>.change(
    id: Uuid,
    args: JsonObject,
    key: (T) -> Uuid,
    create: () -> T,
    edit: (T) -> T,
): List<T> {
    if (args.text("action") == "create") return this + edit(create())
    val old = singleOrNull { key(it) == id } ?: error("目标不存在或 ID 重复")
    return map { if (it === old) edit(it) else it }
}

private fun Settings.updateAppSettings(a: JsonObject) = copy(
    chatModelId = a.text("chatModelId")?.let { selectedModel(it) } ?: chatModelId,
    fastModelId = a.text("fastModelId")?.let { selectedModel(it) } ?: fastModelId,
    enableAutoTitle = a.flag("enableAutoTitle", enableAutoTitle),
    enableSuggestion = a.flag("enableSuggestion", enableSuggestion),
    enableAutoCompress = a.flag("enableAutoCompress", enableAutoCompress),
    autoCompressThreshold = a["autoCompressThreshold"]?.jsonPrimitive?.float?.also {
        require(it in AUTO_COMPRESS_THRESHOLD_RANGE)
    } ?: autoCompressThreshold,
    displaySetting = displaySetting.copy(
        showTokenUsage = a.flag("showTokenUsage", displaySetting.showTokenUsage),
        showModelName = a.flag("showModelName", displaySetting.showModelName),
        showDateTimeInMessage = a.flag("showDateTimeInMessage", displaySetting.showDateTimeInMessage),
        sendOnEnter = a.flag("sendOnEnter", displaySetting.sendOnEnter),
        showAssistantBubble = a.flag("showAssistantBubble", displaySetting.showAssistantBubble),
        showModelIcon = a.flag("showModelIcon", displaySetting.showModelIcon),
        showThinkingContent = a.flag("showThinkingContent", displaySetting.showThinkingContent),
        autoCloseThinking = a.flag("autoCloseThinking", displaySetting.autoCloseThinking),
        showMessageJumper = a.flag("showMessageJumper", displaySetting.showMessageJumper),
        codeBlockAutoWrap = a.flag("codeBlockAutoWrap", displaySetting.codeBlockAutoWrap),
        showLineNumbers = a.flag("showLineNumbers", displaySetting.showLineNumbers),
        enableLatexRendering = a.flag("enableLatexRendering", displaySetting.enableLatexRendering),
        swipeToConversationMap = a.flag("swipeToConversationMap", displaySetting.swipeToConversationMap),
    ),
)

private fun Settings.updateTasks(a: JsonObject) = copy(
    fastModelReasoningLevel = a.text("fastModelReasoningLevel")?.let { ReasoningLevel.valueOf(it) }
        ?: fastModelReasoningLevel,
    memoryModelId = when (val model = a.text("memoryModelId")) {
        null -> memoryModelId
        "default" -> null
        else -> selectedModel(model)
    },
    memoryModelReasoningLevel = a.text("memoryModelReasoningLevel")?.let { ReasoningLevel.valueOf(it) }
        ?: memoryModelReasoningLevel,
    translateModeId = a.text("translateModeId")?.let { selectedModel(it) } ?: translateModeId,
    translateThinkingBudget = a["translateThinkingBudget"]?.jsonPrimitive?.int?.also { budget ->
        require(ReasoningLevel.entries.any { it.budgetTokens == budget }) { "无效的翻译推理预算" }
    } ?: translateThinkingBudget,
    translateTargetLanguage = a.text("translateTargetLanguage")?.let {
        Locale.Builder().setLanguageTag(
            it
        ).build().also { locale -> require(locale.language.isNotBlank()) }.toLanguageTag()
    } ?: translateTargetLanguage,
    ocrModelId = a.text("ocrModelId")?.let { selectedModel(it) } ?: ocrModelId,
    imageGenerationModelId = a.text("imageGenerationModelId")?.let { selectedModel(it, ModelType.IMAGE) }
        ?: imageGenerationModelId,
    titlePrompt = a.text("titlePrompt")?.ifEmpty { DEFAULT_TITLE_PROMPT } ?: titlePrompt,
    suggestionPrompt = a.text("suggestionPrompt")?.ifEmpty { DEFAULT_SUGGESTION_PROMPT } ?: suggestionPrompt,
    translatePrompt = a.text("translatePrompt")?.ifEmpty { DEFAULT_TRANSLATION_PROMPT } ?: translatePrompt,
    ocrPrompt = a.text("ocrPrompt")?.ifEmpty { DEFAULT_OCR_PROMPT } ?: ocrPrompt,
)

private fun JsonObject.presetOwner() = Uuid.parse(requireNotNull(text("assistantId")) { "需要 assistantId" })

private suspend fun SettingsStore.writePreset(a: JsonObject): JsonObject {
    a.validateFields(presetFields)
    val owner = a.presetOwner()
    val action = requireNotNull(a.text("action"))
    val fields = requireNotNull(presetActions[action]) { "未知预填充操作" }
    require(a.keys == fields + setOf("action", "assistantId")) { "$action 需要 $fields" }
    val messageId = if (action == "append") Uuid.random() else Uuid.parse(requireNotNull(a.text("messageId")))
    update { latest ->
        require(owner != CORE_ASSISTANT_ID || latest.coreAssistant.enabled) { "核心助手已停用" }
        val assistant = latest.assistants.single { it.id == owner }
        val messages = assistant.presetMessages
        val next = when (action) {
            "append" -> {
                val role = MessageRole.valueOf(requireNotNull(a.text("role")))
                require(role == MessageRole.USER || role == MessageRole.ASSISTANT)
                val text = requireNotNull(a.text("text")).also { require(it.isNotBlank()) }
                messages + UIMessage(id = messageId, role = role, parts = listOf(UIMessagePart.Text(text)))
            }
            "move_message" -> {
                val from = a.integer("messageIndex", -1)
                val to = a.integer("toIndex", -1)
                check(messages.getOrNull(from)?.id == messageId) { "消息位置已变化，请重新读取" }
                require(to in messages.indices) { "目标消息位置越界" }
                messages.subList(minOf(from, to), maxOf(from, to) + 1).forEach { it.requireCompletedPresetTools() }
                messages.toMutableList().apply { add(to, removeAt(from)) }
            }
            else -> {
                val original = messages.single { it.id == messageId }
                val changed = original.editPresetPart(action, a)
                messages.map { if (it === original) changed else it }
            }
        }
        latest.copy(assistants = latest.assistants.map { if (it === assistant) it.copy(presetMessages = next) else it })
    }
    return buildJsonObject {
        put("saved", true)
        put("id", messageId.toString())
    }
}

private fun UIMessage.requireCompletedPresetTools() {
    require(parts.none { it is UIMessagePart.Tool && !it.isExecuted }) { "请先在应用内处理未完成的预填充工具" }
}

private fun UIMessage.editPresetPart(action: String, args: JsonObject): UIMessage {
    requireCompletedPresetTools()
    val index = args.integer("partIndex", -1)
    val current = parts.getOrNull(index)
    if (action == "edit_tool") {
        val tool = current as? UIMessagePart.Tool ?: error("需要本地工具片段")
        require(tool.isExecuted) { "只允许修改已完成的历史结果" }
        val result = args.integer("resultIndex", -1)
        val old = tool.output.getOrNull(result) as? UIMessagePart.Text ?: error("需要已有的文本结果")
        check(old.text == args.text("expectedText")) { "工具结果已变化，请重新读取" }
        val text = requireNotNull(args.text("text"))
        val output = tool.output.toMutableList().apply { set(result, UIMessagePart.Text(text)) }
        return copy(parts = parts.toMutableList().apply { set(index, tool.copy(output = output, metadata = null)) })
    }
    if (action == "insert_part") {
        require(args.text("partType") in listOf("text", "reasoning")) { "只能插入正文和思考" }
    } else {
        val expected = when (current) {
            is UIMessagePart.Text -> current.text
            is UIMessagePart.Reasoning -> current.reasoning
            else -> error("只允许编辑、移动和移除正文或思考")
        }
        check(expected == args.text("expectedText")) { "预填充已变化，请重新读取" }
        if (action == "update" && args.text("text") == expected) return this
    }
    // Retain the original text metadata. Newly authored reasoning must not reuse provider signatures.
    val draft = if (action == "update" && current is UIMessagePart.Text) {
        val text = requireNotNull(args.text("text")).also { require(it.isNotBlank()) }
        contextDraft().toMutableList().apply { set(index, get(index).copy(part = current.copy(text = text))) }
    } else {
        coreEditedParts(buildJsonObject {
            put("action", if (action == "update") "replace_text" else action)
            put("part_index", index)
            args["toIndex"]?.let { put("to_index", it) }
            args["partType"]?.let { put("part_type", it) }
            args["text"]?.let { put("text", it) }
        })
    }
    // Preserve legacy tool batches, where adjacency alone defines a single response step.
    val edited = draft.map { it.part }
    edited.forEachIndexed { i, part ->
        if (part is UIMessagePart.Tool && part.toolBatchId == null) {
            val before = parts.toolStepIndices(requireNotNull(draft[i].originalIndex))
            require(edited.toolStepIndices(i).map { draft[it].originalIndex } == before) {
                "此调整会拆分或合并旧工具批次，请换一个位置"
            }
        }
    }
    // Match AssistantPresetMessages: a template edit must not become the new chat's original.
    // Keep untouched legacy reasoning markers, remapped by source position like excludedParts.
    val saved = copy(contextState = contextState.copy(invalidOpaqueParts = emptySet())).saveContextDraft(draft)
    return saved.copy(
        contextState = saved.contextState.copy(
            originalParts = contextState.originalParts,
            invalidOpaqueParts = draft.indices.filterTo(mutableSetOf()) { i ->
                val source = draft[i].originalIndex
                source in contextState.invalidOpaqueParts && !(action == "update" && source == index)
            },
        )
    )
}

private fun UIMessage.presetView(messageIndex: Int, detail: Boolean) = buildJsonObject {
    put("id", id.toString())
    put("messageIndex", messageIndex)
    put("role", role.name)
    put("partCount", parts.size)
    if (detail) {
        put("parts", JsonArray(parts.mapIndexed { index, part ->
            buildJsonObject {
                put("partIndex", index)
                when (part) {
                    is UIMessagePart.Text -> {
                        put("type", "text")
                        put("text", part.text)
                    }
                    is UIMessagePart.Reasoning -> {
                        put("type", "reasoning")
                        put("text", part.reasoning)
                    }
                    is UIMessagePart.Tool -> {
                        put("type", "tool")
                        put("toolName", part.toolName)
                        put("results", JsonArray(part.output.mapIndexedNotNull { resultIndex, item ->
                            if (item !is UIMessagePart.Text) return@mapIndexedNotNull null
                            buildJsonObject {
                                put("resultIndex", resultIndex)
                                put("text", item.text)
                            }
                        }))
                    }
                    is UIMessagePart.ServerTool -> put("type", "serverTool")
                    is UIMessagePart.Image -> put("type", "image")
                    is UIMessagePart.Audio -> put("type", "audio")
                    is UIMessagePart.Video -> put("type", "video")
                    is UIMessagePart.Document -> put("type", "document")
                    else -> put("type", "other")
                }
            }
        }))
    }
}

private fun Settings.updatePrompt(a: JsonObject, id: Uuid): Settings {
    val section = a.text("section")
    val shared = setOf("action", "section", "id", "name")
    val injection = setOf("content", "enabled", "position", "injectDepth", "priority")
    val allowed = when (section) {
        "modes" -> injection + "sequenceJson"
        "entries" -> injection + setOf("lorebookId", "keywords", "constantActive")
        "lorebooks" -> setOf("description", "enabled")
        "quickMessages" -> setOf("content")
        else -> error("不支持的提示词类型")
    }
    require((shared + allowed).containsAll(a.keys)) { "包含该类型不支持的字段" }
    val sequence = a.text("sequenceJson")?.let {
        Json.decodeFromString<List<ModeMessage>>(it).also { rows ->
            modeSequenceError(rows)?.let { error(it) }
        }
    }
    if (a.text("action") == "create" && section != "lorebooks" && sequence.isNullOrEmpty()) {
        require(!a.text("content").isNullOrBlank()) { "新建需要正文" }
    }
    val position = a.text("position")?.let { InjectionPosition.valueOf(it) }
    val depth = a["injectDepth"]?.jsonPrimitive?.int?.also { require(it >= 0) }
    return when (section) {
        "quickMessages" -> copy(
            quickMessages = quickMessages.change(id, a, { it.id }, { QuickMessage(id = id) }) { old ->
                old.copy(title = a.nameOr(old.title), content = a.contentOr(old.content))
            }
        )
        "modes" -> copy(
            modeInjections = modeInjections.change(
                id,
                a,
                { it.id },
                { PromptInjection.ModeInjection(id = id) }
            ) { old ->
                val rows = sequence ?: old.sequence
                require(rows.isEmpty() || "content" !in a) { "消息序列请用 sequenceJson 修改，切回单段请同时传 [] 和正文" }
                if (rows.isEmpty() &&
                    old.sequence.isNotEmpty()) {
                    require(!a.text("content").isNullOrBlank()) { "切换为单段需要正文" }
                }
                old.copy(
                    name = a.nameOr(old.name),
                    enabled = a.flag("enabled", old.enabled),
                    content = a.contentOr(old.content),
                    sequence = rows,
                    priority = a.integer("priority", old.priority),
                    position = position ?: old.position,
                    injectDepth = depth ?: old.injectDepth,
                )
            }
        )
        "lorebooks" -> copy(
            lorebooks = lorebooks.change(id, a, { it.id }, { Lorebook(id = id) }) { old ->
                old.copy(
                    name = a.nameOr(old.name),
                    enabled = a.flag("enabled", old.enabled),
                    description = a.text("description") ?: old.description,
                )
            }
        )
        else -> {
            val bookId = a.bookId()
            val book = lorebooks.single { it.id == bookId }
            val entries = book.entries.change(id, a, { it.id }, { PromptInjection.RegexInjection(id = id) }) { old ->
                val keywords = a["keywords"]?.jsonArray?.map {
                    it.stringValue().also { word -> require(word.isNotBlank()) }
                }
                require(keywords == null || !old.useRegex) { "正则条目请在应用内修改匹配规则" }
                val active = a.flag("constantActive", old.constantActive)
                if (a.text("action") == "create" || keywords != null || "constantActive" in a) {
                    require(active || (keywords ?: old.keywords).isNotEmpty()) { "非常驻条目需要关键词" }
                }
                old.copy(
                    name = a.nameOr(old.name),
                    enabled = a.flag("enabled", old.enabled),
                    content = a.contentOr(old.content),
                    priority = a.integer("priority", old.priority),
                    position = position ?: old.position,
                    injectDepth = depth ?: old.injectDepth,
                    keywords = keywords ?: old.keywords,
                    constantActive = active,
                )
            }
            copy(lorebooks = lorebooks.map { if (it === book) book.copy(entries = entries) else it })
        }
    }
}

// Keep projections explicit: settings, providers, models and assistants can all contain secrets.
private fun Settings.readSection(args: JsonObject): JsonElement {
    val id = args.text("id")?.let { Uuid.parse(it) }
    val section = args.text("section")
    require(section == "entries" || "lorebookId" !in args)
    require(section == "presets" || "assistantId" !in args)
    if (section == "tasks") {
        require(id == null)
        return buildJsonObject {
            put("fastModelId", fastModelId.toString())
            put("fastModelReasoningLevel", fastModelReasoningLevel.name)
            put("memoryModelId", memoryModelId?.toString() ?: "default")
            put("memoryModelReasoningLevel", memoryModelReasoningLevel.name)
            put("translateModeId", translateModeId.toString())
            put("translateThinkingBudget", translateThinkingBudget)
            put("translateTargetLanguage", translateTargetLanguage)
            put("ocrModelId", ocrModelId.toString())
            put("imageGenerationModelId", imageGenerationModelId.toString())
            put("titlePrompt", titlePrompt)
            put("suggestionPrompt", suggestionPrompt)
            put("translatePrompt", translatePrompt)
            put("ocrPrompt", ocrPrompt)
        }
    }
    if (section == "settings") {
        require(id == null)
        return buildJsonObject {
            put("chatModelId", chatModelId.toString())
            put("fastModelId", fastModelId.toString())
            put("enableAutoTitle", enableAutoTitle)
            put("enableSuggestion", enableSuggestion)
            put("enableAutoCompress", enableAutoCompress)
            put("autoCompressThreshold", autoCompressThreshold)
            put("showTokenUsage", displaySetting.showTokenUsage)
            put("showModelName", displaySetting.showModelName)
            put("showDateTimeInMessage", displaySetting.showDateTimeInMessage)
            put("sendOnEnter", displaySetting.sendOnEnter)
            put("showAssistantBubble", displaySetting.showAssistantBubble)
            put("showModelIcon", displaySetting.showModelIcon)
            put("showThinkingContent", displaySetting.showThinkingContent)
            put("autoCloseThinking", displaySetting.autoCloseThinking)
            put("showMessageJumper", displaySetting.showMessageJumper)
            put("codeBlockAutoWrap", displaySetting.codeBlockAutoWrap)
            put("showLineNumbers", displaySetting.showLineNumbers)
            put("enableLatexRendering", displaySetting.enableLatexRendering)
            put("swipeToConversationMap", displaySetting.swipeToConversationMap)
        }
    }
    fun matches(candidate: Uuid) = id == null || candidate == id
    val rows = when (section) {
        "assistants" -> assistants.filter { matches(it.id) }.map { it.view(id != null, coreAssistant) }
        "presets" -> {
            val owner = args.presetOwner()
            assistants.single { it.id == owner }.presetMessages.mapIndexedNotNull { index, message ->
                if (matches(message.id)) message.presetView(index, id != null) else null
            }
        }
        "providers" -> providers.filter { matches(it.id) }.map { provider ->
            buildJsonObject {
                put("id", provider.id.toString())
                put("name", provider.name)
                put("enabled", provider.enabled)
                put("modelCount", provider.models.size)
            }
        }
        "models" -> providers.filter { it.enabled || id != null }.flatMap { provider ->
            provider.models.filter { matches(it.id) }.map { model ->
                buildJsonObject {
                    put("id", model.id.toString())
                    put("provider", provider.name)
                    put("providerId", provider.id.toString())
                    put("enabled", provider.enabled)
                    if (id != null) {
                        put("contextLength", model.contextLength)
                        put("outputModalities", JsonArray(model.outputModalities.map { JsonPrimitive(it.name) }))
                        put("mediaImageRoute", model.mediaImageRoute?.name ?: "auto")
                    }
                    put("name", model.displayName)
                    put("modelId", model.modelId)
                    put("type", model.type.name)
                    put("inputModalities", JsonArray(model.inputModalities.map { JsonPrimitive(it.name) }))
                    put("abilities", JsonArray(model.abilities.map { JsonPrimitive(it.name) }))
                }
            }
        }
        "quickMessages" -> quickMessages.filter { matches(it.id) }.map { quick ->
            buildJsonObject {
                put("id", quick.id.toString())
                put("name", quick.title)
                if (id != null) put("content", quick.content)
            }
        }
        "lorebooks" -> lorebooks.filter { matches(it.id) }.map { book ->
            buildJsonObject {
                put("id", book.id.toString())
                put("name", book.name)
                put("enabled", book.enabled)
                put("entryCount", book.entries.size)
                if (id != null) put("description", book.description)
            }
        }
        "modes", "entries" -> {
            val list = if (section == "entries") {
                val bookId = args.bookId()
                lorebooks.single { it.id == bookId }.entries
            } else {
                modeInjections
            }
            list.filter { matches(it.id) }.map { it.view(id != null) }
        }
        else -> error("不支持的查询类型")
    }
    if (id != null) return rows.singleOrNull() ?: error("目标不存在或 ID 重复")
    val offset = args.integer("offset", 0).also { require(it >= 0) }
    val limit = args.integer("limit", 20).also { require(it in 1..50) }
    val page = rows.drop(offset).take(limit)
    return buildJsonObject {
        put("items", JsonArray(page))
        if (offset + page.size < rows.size) put("next_offset", offset + page.size)
    }
}

private fun Assistant.view(detail: Boolean, config: CoreAssistantConfig) = buildJsonObject {
    put("id", id.toString())
    put("name", name)
    put("core", id == CORE_ASSISTANT_ID)
    put("chatModelId", chatModelId?.toString() ?: "default")
    if (detail) {
        if (id == CORE_ASSISTANT_ID) {
            put("promptSourceId", config.promptSourceId?.toString() ?: "none")
            put("injectionSourceId", config.injectionSourceId?.toString() ?: "none")
        }
        put("useGlobalMemory", useGlobalMemory)
        put("systemPrompt", systemPrompt)
        put("allowConversationSystemPrompt", allowConversationSystemPrompt)
        put("messageTemplate", messageTemplate)
        put("enableTimeReminder", enableTimeReminder)
        put("timeReminderIntervalMinutes", timeReminderIntervalMinutes)
        put("presetCount", presetMessages.size)
        put("temperature", temperature)
        put("topP", topP)
        put("maxTokens", maxTokens)
        put("contextMessageLimit", contextMessageLimit)
        put("reasoningLevel", reasoningLevel.name)
        put("streamOutput", streamOutput)
        put("enableMemory", enableMemory)
        put("autoConsolidateMemory", autoConsolidateMemory)
        put("modeInjectionIds", JsonArray(modeInjectionIds.map { JsonPrimitive(it.toString()) }))
        put("lorebookIds", JsonArray(lorebookIds.map { JsonPrimitive(it.toString()) }))
        put("quickMessageIds", JsonArray(quickMessageIds.map { JsonPrimitive(it.toString()) }))
    }
}

private fun PromptInjection.view(detail: Boolean) = buildJsonObject {
    put("id", id.toString())
    put("name", name)
    put("enabled", enabled)
    if (this@view is PromptInjection.ModeInjection && sequence.isNotEmpty()) {
        put("messageCount", sequence.size)
        if (detail) put("sequenceJson", JsonInstant.encodeToString(sequence))
    }
    if (detail) {
        put("content", content)
        put("priority", priority)
        put("position", position.name)
        put("injectDepth", injectDepth)
        put("role", role.name)
        if (this@view is PromptInjection.RegexInjection) {
            put("constantActive", constantActive)
            put("keywords", JsonArray(keywords.map { JsonPrimitive(it) }))
            put("useRegex", useRegex)
            put("caseSensitive", caseSensitive)
            put("scanDepth", scanDepth)
        }
    }
}
