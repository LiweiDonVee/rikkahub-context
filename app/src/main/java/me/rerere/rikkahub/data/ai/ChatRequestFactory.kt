package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.prompts.buildCoreMemoryPrompt
import me.rerere.rikkahub.data.model.expandCoreTarget
import me.rerere.rikkahub.data.ai.coreassistant.isCoreConversation
import me.rerere.rikkahub.data.ai.coreassistant.coreInstructions
import me.rerere.rikkahub.data.ai.coreassistant.corePlanPrompt
import me.rerere.rikkahub.data.ai.coreassistant.withCoreInjections
import me.rerere.rikkahub.data.ai.coreassistant.withCoreNoteLabel
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.last
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.runAgent
import me.rerere.rikkahub.data.ai.coreassistant.CORE_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.getAssistantById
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
import me.rerere.ai.provider.renderRequestBody
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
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
import me.rerere.workspace.WorkspaceShellStatus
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
    val coreInstructions: String? = null,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    private val workspaceRepository: WorkspaceRepository,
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
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        writingOnly: Boolean = false,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val core = settings.isCoreConversation(conversation)
        val base = settings.getAssistantOf(conversation)
        val assistant = if (core) settings.withCoreInjections(base) else base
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
            memories = when {
                !assistant.enableMemory -> emptyList()
                writingOnly -> listOfNotNull(
                    memoryRepository.getFile(assistant.memoryId, MemoryFile.PROFILE_PATH),
                    memoryRepository.getFile(assistant.memoryId, MemoryFile.PREFERENCES_PATH),
                )
                else -> memoryRepository.getFiles(assistant.memoryId)
            },
            tools = if (writingOnly) emptyList() else chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                allowCoreTools = core,
            ),
            coreInstructions = if (core) settings.coreInstructions(conversation.id, writingOnly) else null,
            tavernChatMetadata = conversation.tavernHeader?.get("chat_metadata") as? JsonObject,
        )
    }

    /** Workbench first step only. Never allocate a response, request observer or agent. */
    internal suspend fun previewDraftRequest(
        settings: Settings,
        conversation: Conversation,
        messages: List<UIMessage>,
        selection: ContextSelection = ContextSelection(),
        tavernGenerationType: String = "normal",
    ): RequestReview = withContext(Dispatchers.IO) {
        try {
            val turn = createContext(settings, conversation).withSelectedTools(selection, approveNewTools = true)
            val tavern = turn.tavernTurn(messages, responseMessageId = null, generationType = tavernGenerationType)
            val notices = mutableListOf<String>()
            val workspace = turn.assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }
            val remote = workspace?.isSsh() == true
            if (remote && workspace.shellStatus == WorkspaceShellStatus.READY.name) {
                notices += "离线预览未连接远程工作区，已省略其环境提示。实际内容请查看发前确认。"
            }
            val step = buildStep(
                turn = turn,
                messages = messages,
                selection = selection,
                includeHistoryReasoning = selection.includeReasoning,
                tavernTurn = tavern,
                // Replace OCR at its normal position, after context limits and exclusions.
                stepTransformers = inputTransformers.mapNotNull {
                    when {
                        it === OcrTransformer -> DraftImageCheck
                        it is TemplateTransformer -> it.forDraft
                        it is WorkspaceReminderTransformer && remote -> null
                        else -> it
                    }
                },
            )
            providerManager.renderRequestBody(turn.providerSetting, step.messages, step.params, turn.streamOutput())
                .draftReview(step.messages, notices, tavern?.worldInfo?.let(::worldInfoLabels).orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: DraftPreviewException) {
            throw e
        } catch (_: InvalidMcpServerNamesException) {
            throw DraftPreviewException("请检查 MCP 服务名称，仅可包含英文字母和数字。")
        } catch (_: Exception) {
            // Adapter and JSON exceptions can include an endpoint, local path or unredacted body.
            throw DraftPreviewException("无法生成离线请求预览，请检查模型、服务商配置和消息内容。")
        }
    }

    private fun ChatTurnContext.streamOutput() =
        assistant.tavernProfile?.let(TavernPromptCompiler::generationSettings)?.stream ?: assistant.streamOutput

    private fun ChatTurnContext.withSelectedTools(selection: ContextSelection, approveNewTools: Boolean) =
        copy(tools = tools.filter { selection.includeSkills || it.name != "use_skill" }.map { tool ->
            if (approveNewTools) tool.copy(needsApproval = { true }) else tool
        })

    private fun ChatTurnContext.tavernTurn(
        messages: List<UIMessage>,
        responseMessageId: Uuid?,
        generationType: String,
    ) = assistant.tavernProfile?.let {
        val previousState = messages.asReversed().firstNotNullOfOrNull { message ->
            message.contextState.tavernWorldState?.takeIf { message.id != responseMessageId }
        }
        TavernTurn(
            previousState?.let { state -> JsonInstant.decodeFromJsonElement(TavernWorldInfo.State.serializer(), state) },
            generationType,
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
        val tavernTurn = turn.tavernTurn(messages, responseMessageId, tavernGenerationType)
        val effectiveTurn = turn.withSelectedTools(selection, approveNewTools)
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = effectiveTurn.tools,
            stream = turn.streamOutput(),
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
                    it.transformThinkTags(Clock.System.now(), generationFinished = false)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun interruptedPreview(message: UIMessage) = onInterruptedPreview(message)

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    // Parse the raw step once. A preview may be withholding half of a tag.
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .transformThinkTags(Clock.System.now(), generationFinished = true)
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
            onRetry = { Log.w(TAG, "Compression request failed (${it.cause.javaClass.simpleName}), retrying in ${it.delay}") },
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

    /** One isolated model turn. No source conversation, saved chat, or runnable tool is attached. */
    internal suspend fun suggestContextAdjustment(
        settings: Settings,
        modelId: Uuid,
        prompt: String,
    ): String {
        check(settings.coreAssistant.enabled && settings.getAssistantById(CORE_ASSISTANT_ID) != null) {
            "请先启用核心助手"
        }
        val requestSettings = settings.copy(assistants = settings.assistants.map {
            if (it.id == CORE_ASSISTANT_ID) it.copy(chatModelId = modelId, workspaceId = null) else it
        })
        val temporary = Conversation(assistantId = CORE_ASSISTANT_ID, messageNodes = emptyList())
        val context = createContext(requestSettings, temporary, writingOnly = true)
        check(context.model.id == modelId) { "所选模型已不可用，请重新选择" }
        val turn = context.copy(
            model = context.model.copy(tools = emptySet()),
            coreInstructions = settings.coreInstructions(temporary.id, adjusting = true),
        )
        // A notice becomes a literal user message after the system and injection transformations.
        // Braces, placeholders and tool text in the history must be kept verbatim.
        val input = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Notice("调整上下文", prompt)),
        )
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, CORE_ASSISTANT_ID, null),
            ),
            providerSetting = turn.providerSetting,
            messages = listOf(input),
            stream = turn.assistant.streamOutput,
            retry = settings.retryPolicy(),
            resumeLastMessage = false,
            maxSteps = 1,
            previewInterval = 100.milliseconds,
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = buildStep(turn, messages)
        }
        val result = runAgent(request, hooks).last() as AgentEvent.Finished
        check(result.reason == AgentFinishReason.Completed) { "请让核心助手只返回修改内容" }
        return result.message.compressionSummaryOrNull()?.takeIf { it.isNotBlank() }
            ?: error("核心助手没有返回可预览的内容，请重试")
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
        stepTransformers: List<InputMessageTransformer> = inputTransformers,
    ): StepRequest {
        val assistant = turn.assistant
        val limited = messages.limitContext(assistant.contextMessageLimit)
        val compiled = compileContext(limited, selection, ignoreMissingOrderIds = true)
        val system = buildString {
            turn.coreInstructions?.let { appendLine(it) }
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
                if (turn.coreInstructions == null) append(buildMemoryPrompt(turn.memories))
                else append(buildCoreMemoryPrompt(turn.memories, withTools = turn.tools.isNotEmpty()))
            }
            turn.tools.forEach { tool ->
                appendLine()
                append(tool.systemPrompt(turn.model, compiled.messages))
            }
        }
        val tavernProfile = assistant.tavernProfile
        val history = if (compiled.literalTextOnly) compiled.messages else compiled.messages.map { item ->
            val labeled = item.withCoreNoteLabel()
            if (turn.coreInstructions == null) labeled else labeled.expandCoreTarget()
        }
        val continued = if (compiled.literalTextOnly) history else history.withContinuationHint()
        val input = if (tavernProfile == null && system.isNotBlank()) {
            listOf(UIMessage.system(prompt = system).copy(isSynthetic = true)) + continued
        } else continued
        // Only skip scans whose inputs are known. Injections may introduce placeholders;
        // templates and workspace prompts must still consult their live sources each step.
        val transformers = when {
            tavernProfile != null -> stepTransformers.filterNot { it === PlaceholderTransformer }
            compiled.literalTextOnly -> stepTransformers.filterNot {
                it === DocumentAsPromptTransformer || it === OcrTransformer || it === DraftImageCheck ||
                    (it === PlaceholderTransformer && '{' !in system &&
                        assistant.modeInjectionIds.isEmpty() && assistant.lorebookIds.isEmpty())
            }
            else -> stepTransformers
        }
        val nativeMessages = input.transforms(
            transformers = transformers,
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
        val prepared = if (compiled.literalTextOnly && nativeMessages === input && tavern == null) {
            nativeMessages
        } else (tavern?.messages ?: nativeMessages).expandNotices()
        // Only guide a still-active agent step. This text belongs to the model, never to the user,
        // the stored assistant prompt or the chat transcript. The request archive sees what goes out.
        val plan = if (turn.coreInstructions != null && selection.includeToolCalls && selection.includeToolResults &&
            responseMessageId != null && limited.lastOrNull()?.id == responseMessageId &&
            responseMessageId.toString() !in selection.excludedMessages && prepared.lastOrNull()?.id == responseMessageId
        ) corePlanPrompt(limited) else null
        val requestMessages = if (plan == null) prepared else prepared.dropLast(1) + plan.applyTo(prepared.last())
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
                    exclusions = compiled.exclusions + outsideContext(messages, limited) +
                        tavern?.evidence?.historicalToolExclusions.orEmpty() + tavern?.evidence?.excludedMessageIds.orEmpty().map {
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

/** limitContext returns an ordered subset of the original messages. Do not scan that list
 * for each history entry, especially when no checkpoint or context limit removed anything. */
internal fun outsideContext(messages: List<UIMessage>, limited: List<UIMessage>): List<ContextExclusion> {
    if (messages.size == limited.size) return emptyList()
    val kept = limited.associateBy { it.id }
    return messages.mapNotNull { message ->
        val retained = kept[message.id]
        // Synthetic messages can share an ID. In that case preserve the original equality check.
        if (retained === message || (retained != null && message in limited)) null
        else ContextExclusion(message.contextKey, reason = "Outside configured context limit / checkpoint")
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
