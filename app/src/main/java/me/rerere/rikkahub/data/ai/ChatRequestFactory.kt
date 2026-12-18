package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.ContextExclusion
import me.rerere.ai.context.compileContext
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.tavern.TavernPromptCompiler
import me.rerere.rikkahub.data.tavern.TavernGenerationSettings
import me.rerere.rikkahub.data.tavern.TavernWorldInfo
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
data class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    val tools: List<Tool>,
    val tavernChatMetadata: JsonObject? = null,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
    private val contextRequestStore: ContextRequestStore,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(settings: Settings, conversation: Conversation): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
            ),
            tavernChatMetadata = conversation.tavernHeader?.get("chat_metadata") as? JsonObject,
        )
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        selection: ContextSelection = ContextSelection(),
        reviewGate: RequestReviewGate? = null,
        resumeLastMessage: Boolean = true,
        responseMessageId: Uuid = messages.lastOrNull()?.takeIf { resumeLastMessage && it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.id ?: Uuid.random(),
        approveNewTools: Boolean = false,
        runId: Uuid = Uuid.random(),
        pauseAfterTools: (UIMessage) -> Boolean = { false },
        onInterruptedPreview: suspend (UIMessage) -> Unit = {},
        tavernGenerationType: String = if (resumeLastMessage && messages.lastOrNull()?.role == MessageRole.ASSISTANT) "continue" else "normal",
    ): Pair<AgentRequest, AgentHooks> {
        val tavernTurn = turn.assistant.tavernProfile?.let {
            val previousState = messages.asReversed().firstNotNullOfOrNull { message ->
                message.contextState.tavernWorldState?.takeIf { message.id != responseMessageId }
            }
            TavernTurn(
                previousState?.let { state -> JsonInstant.decodeFromJsonElement(TavernWorldInfo.State.serializer(), state) },
                tavernGenerationType,
            )
        }
        val presetStream = turn.assistant.tavernProfile?.let(TavernPromptCompiler::generationSettings)?.stream
        val effectiveTurn = turn.copy(tools = turn.tools.filter { selection.includeSkills || it.name != "use_skill" }.map { tool ->
            if (approveNewTools) tool.copy(needsApproval = { true }) else tool
        })
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = effectiveTurn.tools,
            stream = presetStream ?: turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
            resumeLastMessage = resumeLastMessage,
            responseMessageId = responseMessageId,
            previewInterval = 50.milliseconds,
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(effectiveTurn, messages, processingStatus, selection, reviewGate, responseMessageId, runId, if (!resumeLastMessage) selection.includeReasoning else null, tavernTurn)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun interruptedPreview(message: UIMessage) = onInterruptedPreview(message)

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .map { output ->
                            val transformed = turn.assistant.tavernProfile?.let { profile ->
                                TavernPromptCompiler.transformStoredMessage(profile, output)
                            } ?: output
                            val world = tavernTurn?.worldInfo?.state
                            val worldState = world?.let { state -> JsonInstant.encodeToJsonElement(TavernWorldInfo.State.serializer(), state).jsonObject }
                            transformed.copy(contextState = transformed.contextState.copy(tavernWorldState = worldState), parts = transformed.parts.map { part ->
                                if (approveNewTools && part is UIMessagePart.Tool && !part.isExecuted) {
                                    part.copy(approvalState = ToolApprovalState.Pending)
                                } else part
                            })
                        }
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        selection: ContextSelection = ContextSelection(),
        reviewGate: RequestReviewGate? = null,
        responseMessageId: Uuid? = null,
        runId: Uuid = Uuid.random(),
        includeHistoryReasoning: Boolean? = null,
        tavernTurn: TavernTurn? = null,
    ): StepRequest {
        val assistant = turn.assistant
        val limited = messages.limitContext(assistant.contextMessageLimit)
        val limitedIds = limited.mapTo(HashSet()) { it.id.toString() }
        val compiled = compileContext(limited, selection.copy(messageOrder = selection.messageOrder.filter { it in limitedIds }))
        val system = buildString {
            val effectiveSystemPrompt =
                if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                    turn.conversationSystemPrompt
                } else {
                    assistant.systemPrompt
                }
            if (effectiveSystemPrompt.isNotBlank()) {
                append(effectiveSystemPrompt)
            }

            if (assistant.enableMemory) {
                appendLine()
                append(buildMemoryPrompt(turn.memories))
            }
            turn.tools.forEach { tool ->
                appendLine()
                append(tool.systemPrompt(turn.model, compiled.messages))
            }
        }
        val tavernProfile = assistant.tavernProfile
        val nativeMessages = buildList {
            if (tavernProfile == null && system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(compiled.messages.withContinuationHint())
        }.transforms(
            transformers = if (tavernProfile == null) inputTransformers else inputTransformers.filterNot { it === PlaceholderTransformer },
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
            ocrRequestControl = responseMessageId?.let { responseId ->
                { ocrModel, ocrMessages -> contextRequestStore.control(
                    conversationId = turn.conversationId, runId = runId, responseMessageId = responseId,
                    model = ocrModel.modelId, messages = ocrMessages, selection = selection, exclusions = emptyList(),
                    gate = reviewGate, reviewPurpose = "ocr",
                ) }
            },
        )
        val tavern = tavernProfile?.let { profile ->
            TavernPromptCompiler.compile(
                profile = profile,
                messages = nativeMessages,
                systemPrompt = system.trim(),
                tokenBudget = turn.model.contextLength,
                sessionId = turn.conversationId.toString(),
                modelName = turn.model.modelId,
                supportsCompletionNames = turn.providerSetting is ProviderSetting.OpenAI && !turn.providerSetting.useResponseApi,
                generationType = tavernTurn?.generationType ?: "normal",
                worldState = tavernTurn?.previous ?: TavernWorldInfo.State(),
                frozenWorldInfo = tavernTurn?.worldInfo,
                worldMessageCount = messages.count { !it.isSynthetic },
                outputReserve = assistant.maxTokens,
                chatMetadata = turn.tavernChatMetadata,
                toolTurnHistory = messages.filterNot { it.contextState.excluded },
            )
        }
        if (tavern != null && tavernTurn != null) tavernTurn.worldInfo = tavern.worldResult
        val requestMessages = (tavern?.messages ?: nativeMessages).expandNotices()
        val tavernSettings = tavern?.settings
        val params = TextGenerationParams(
            model = turn.model,
            temperature = tavernSettings?.temperature ?: assistant.temperature,
            topP = tavernSettings?.topP ?: assistant.topP,
            maxTokens = tavernSettings?.maxTokens ?: assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            includeHistoryReasoning = includeHistoryReasoning,
            orderedSystemMessages = tavern != null,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                if (tavernSettings != null) addAll(tavernSettings.requestOptions(turn.providerSetting))
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
            requestControl = responseMessageId?.let { responseId ->
                contextRequestStore.control(
                    conversationId = turn.conversationId,
                    runId = runId,
                    responseMessageId = responseId,
                    model = turn.model.modelId,
                    messages = requestMessages,
                    selection = selection,
                    exclusions = compiled.exclusions + messages.filter { it !in limited }.map {
                        ContextExclusion(it.id.toString(), reason = "Outside configured context limit / checkpoint")
                    } + tavern?.evidence?.historicalToolExclusions.orEmpty() + tavern?.evidence?.excludedMessageIds.orEmpty().map {
                        ContextExclusion(it.toString(), reason = "Outside Tavern preset token budget")
                    },
                    gate = reviewGate,
                    worldInfo = tavern?.worldResult?.let(::worldInfoLabels).orEmpty(),
                )
            },
        )
        return StepRequest(requestMessages, params)
    }
}

private class TavernTurn(
    val previous: TavernWorldInfo.State?,
    val generationType: String,
    var worldInfo: TavernWorldInfo.Result? = null,
)

private fun TavernGenerationSettings.requestOptions(provider: ProviderSetting): List<CustomBody> = buildList {
    val stop = stopSequences.takeIf { it.isNotEmpty() }?.map(::JsonPrimitive)?.let(::JsonArray)
    when (provider) {
        is ProviderSetting.OpenAI if !provider.useResponseApi -> {
            frequencyPenalty?.let { add(CustomBody("frequency_penalty", JsonPrimitive(it))) }
            presencePenalty?.let { add(CustomBody("presence_penalty", JsonPrimitive(it))) }
            seed?.let { add(CustomBody("seed", JsonPrimitive(it))) }
            stop?.let { add(CustomBody("stop", it)) }
        }
        is ProviderSetting.Claude -> {
            topK?.let { add(CustomBody("top_k", JsonPrimitive(it))) }
            stop?.let { add(CustomBody("stop_sequences", it)) }
        }
        else -> Unit
    }
}

private fun worldInfoLabels(world: TavernWorldInfo.Result): List<String> = world.events.map { event ->
    val placement = world.placements.firstOrNull { it.bookName == event.bookName && it.entryId == event.entryId }
    val position = when (event.position) {
        TavernWorldInfo.Position.BEFORE_CHARACTER -> "角色设定之前"
        TavernWorldInfo.Position.AFTER_CHARACTER -> "角色设定之后"
        TavernWorldInfo.Position.AUTHOR_NOTE_TOP -> "作者注释之前"
        TavernWorldInfo.Position.AUTHOR_NOTE_BOTTOM -> "作者注释之后"
        TavernWorldInfo.Position.AT_DEPTH -> "深度 ${placement?.depth ?: 0}"
        TavernWorldInfo.Position.EXAMPLES_TOP -> "示例对话之前"
        TavernWorldInfo.Position.EXAMPLES_BOTTOM -> "示例对话之后"
        TavernWorldInfo.Position.OUTLET -> "插槽 ${placement?.outletName.orEmpty()}"
        null -> "跟随预设"
    }
    "${event.bookName} · ${event.displayName.ifBlank { event.entryId }} · $position"
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE
