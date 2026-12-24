package me.rerere.rikkahub.service

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import me.rerere.rikkahub.data.ai.coreassistant.CORE_ASSISTANT_ID
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentField
import me.rerere.rikkahub.data.ai.coreassistant.adjustedParts
import me.rerere.rikkahub.data.ai.coreassistant.CoreTask
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskKind
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskManager
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskUnavailable
import me.rerere.rikkahub.data.ai.coreassistant.delivery
import me.rerere.rikkahub.data.ai.coreassistant.completeContactReply
import me.rerere.rikkahub.data.ai.coreassistant.isContactQuestion
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.isAdmissionTimeout
import me.rerere.ai.agent.runAgent
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.ContextSource
import me.rerere.ai.context.ToolRunRecord
import me.rerere.ai.context.contextAtBreakpoint
import me.rerere.ai.context.contextText
import me.rerere.ai.context.restoreContextOriginal
import me.rerere.ai.context.saveContextEdit
import me.rerere.ai.context.validateToolEdit
import me.rerere.ai.context.withUserReasoning
import me.rerere.rikkahub.data.model.copyPresetMessageFiles
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.ai.ContextRequestStore
import me.rerere.rikkahub.data.ai.RequestReviewGate
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.mapLocalFileUrls
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.TavernMessageSource
import me.rerere.ai.ui.TavernSelectedSwipe
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.toolStepIndices
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.data.ai.tools.local.parseAskUserAnswers
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ContextCopyContent
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.LocalContextCopy
import me.rerere.rikkahub.data.model.insertContextNodes
import me.rerere.rikkahub.data.model.prepareContextCopy
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fillModelSnapshots
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.getStoredAssistantOf
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.data.tavern.TavernPromptCompiler
import me.rerere.rikkahub.data.tavern.TavernAuthorNote
import me.rerere.rikkahub.data.tavern.withTavernAuthorNote
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.withAssistantUpdate
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.model.withoutConversationFields
import me.rerere.rikkahub.data.model.withoutUnresumableToolCalls
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.ui.MediaGenerationSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.mediagen.model.MediaKind
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.model.alternateImageRoute
import me.rerere.rikkahub.data.model.deriveMediaCreationTitle
import me.rerere.rikkahub.data.model.forImageRoute
import me.rerere.rikkahub.data.model.withImageRoute
import me.rerere.rikkahub.data.model.mediaModelCatalog
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Clock
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

// 一轮回复里连续调用工具可以跑很久，每隔这么久把已经执行完的步骤落一次库
private val TurnCheckpointInterval = 30.seconds

class ChatImageRetry(
    val route: ImageGenerationRoute,
    val branch: List<Uuid>,
    val prompt: UIMessage,
    val replyId: Uuid?,
    val modelId: Uuid,
    val params: MediaCreationParams,
) {
    fun matches(conversation: Conversation): Boolean =
        conversation.messageNodes.map { it.currentMessage.id } == branch &&
            conversation.messageNodes.any { it.currentMessage.id == prompt.id && it.currentMessage.parts == prompt.parts }
}

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    val imageRetry: ChatImageRetry? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val requestFactory: ChatRequestFactory,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val translationHandler: TranslationHandler,
    private val metaGenerator: ConversationMetaGenerator,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val folderRepository: FolderRepository,
    private val backgroundShellManager: BackgroundShellManager,
    val contextRequestStore: ContextRequestStore,
    private val draftStore: ChatDraftStore,
    private val chatMediaGenerator: ChatMediaGenerator,
    private val coreTasks: CoreTaskManager,
) {
    /** 一次 agent 运行发给模型的消息，和回复要写进的节点 */
    private class ReplyTarget(val history: List<UIMessage>, val nodeId: Uuid) {
        /** 接着已有的助手消息写时是它的 id，新开回复时为空 */
        val continuedMessageId: Uuid? get() = history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id
    }

    private fun replyTargetOf(conversation: Conversation, regenerateNodeId: Uuid?): ReplyTarget {
        val nodes = conversation.messageNodes
        val history = if (regenerateNodeId != null) {
            val index = nodes.indexOfFirst { it.id == regenerateNodeId }
            check(index != -1) { "Message node $regenerateNodeId not found" }
            conversation.currentMessages.take(index)
        } else {
            conversation.currentMessages
        }
        val nodeId = when {
            history.lastOrNull()?.role == MessageRole.ASSISTANT -> nodes[history.lastIndex].id
            regenerateNodeId != null -> regenerateNodeId
            else -> Uuid.random()
        }
        return ReplyTarget(history, nodeId)
    }

    /** 一轮生成的结果 */
    private sealed interface TurnResult {
        data class Finished(val reason: AgentFinishReason) : TurnResult

        /** 没能完成：错误已经报告给用户，消息队列也已暂停 */
        data object Failed : TurnResult
    }

    private val conversationStore = object : ConversationStore {
        override suspend fun prepareWrite(): (Conversation) -> Conversation {
            // 会话落库即视为开始，此时把助手的配置固定到会话上
            val settings = settingsStore.awaitLoaded()
            return { it.bindConfig(settings).fillModelSnapshots(settings) }
        }

        override suspend fun write(previous: Conversation?, current: Conversation) {
            if (previous == null && !conversationRepo.existsConversationById(current.id)) {
                conversationRepo.insertConversation(current)
            } else {
                conversationRepo.updateConversation(current, previous)
            }
            if (previous != null && previous.messageNodes !== current.messageNodes) {
                withContext(Dispatchers.IO) { deleteUnreferencedFiles(previous, current) }
            }
        }
    }

    private val sessionManager = ConversationSessionManager(
        scope = appScope,
        store = conversationStore,
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
        onSessionRemoved = memoryConsolidationScheduler::onConversationLeft,
    )

    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        imageRetry: ChatImageRetry? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(
                title = title,
                error = error,
                conversationId = conversationId,
                solution = solution,
                imageRetry = imageRetry,
            )
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 会话被删除后发出，还开着这个会话的页面据此清空输入框（草稿和附件已经删掉了）
    private val _conversationDeletedFlow = MutableSharedFlow<Uuid>(extraBufferCapacity = 16)
    val conversationDeletedFlow: SharedFlow<Uuid> = _conversationDeletedFlow.asSharedFlow()

    fun cleanup() = runCatching { sessionManager.cleanup() }

    init {
        appScope.launch {
            backgroundShellManager.noticeEvents.collect { event ->
                when (event) {
                    is BackgroundShellNoticeEvent.Posted -> postNotice(event.conversationId, event.key, event.notice)
                    is BackgroundShellNoticeEvent.Withdrawn ->
                        sessionManager.get(event.conversationId)?.inbox?.withdraw(event.key)
                }
            }
        }
    }

    private fun onSessionGenerationFinished(session: ConversationSession, cause: Throwable?) {
        // 取消只来自停止（已自行暂停）或删除，这里再暂停会盖掉停止后用户发送时恢复的队列
        if (cause != null && cause !is CancellationException) session.inbox.pause()
        if (session.state.value.isAwaitingToolApproval) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch {
            // 先压缩再处理收件箱：压缩任务结束时会再回到这里
            if (cause == null && launchAutoCompressIfNeeded(session) != null) return@launch
            dispatchInbox(session.id)
        }
    }

    // 保留 UI/Web 的入口，生命周期和状态查询统一交给 SessionManager。
    fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.getConversationFlow(conversationId)

    /** 会话的最新内容：已加载的以内存为准，否则读数据库 */
    suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
            ?: conversationRepo.getConversationById(conversationId)

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessionManager.getGenerationJobStateFlow(conversationId)

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        sessionManager.getReplyMessageIdFlow(conversationId)

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        sessionManager.getGenerationStartedAtFlow(conversationId)

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = sessionManager.getConversationJobs()

    /** 任务槽里的任务在做什么，槽空着时是 null */
    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?> =
        sessionManager.getActivityFlow(conversationId)

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            val foregroundStarted = ChatGenerationForegroundService.acquire(
                context = context,
                generationId = generationId,
                conversationId = conversationId,
                activity = activity,
            )
            try {
                block()
            } finally {
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    // ---- 初始化对话 ----

    /** 会话是否已经落库；内存里没有这个会话时按已落库处理 */
    fun isConversationPersisted(conversationId: Uuid): Boolean =
        sessionManager.snapshot().firstOrNull { it.id == conversationId }?.existsInDatabase ?: true

    /**
     * 加载会话并把当前助手切成会话所属的助手。
     * 会话还不存在时用 [assistantId] 新建（为空则用当前助手）：显式传入，避免其他会话初始化时并发改了当前助手。
     */
    suspend fun initializeConversation(conversationId: Uuid, assistantId: Uuid? = null) {
        withLoadedSession(conversationId, newConversationAssistantId = assistantId) { session ->
            settingsStore.selectAssistant(session.state.value.assistantId)
        }
    }

    private suspend fun ensureInitialized(session: ConversationSession) {
        session.initialize(
            load = { loadConversation(session.id) },
            create = { newConversation(session.id) },
        )
    }

    /** 持有会话引用并确保已加载后执行 [block]；[createIfMissing] 为 false 时数据库里没有就抛 NotFoundException */
    private suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        createIfMissing: Boolean = true,
        newConversationAssistantId: Uuid? = null,
        block: suspend (ConversationSession) -> T,
    ): T = sessionManager.withSession(conversationId) { session ->
        session.initialize(
            load = { loadConversation(conversationId) },
            create = {
                if (!createIfMissing) throw NotFoundException("Conversation not found")
                newConversation(conversationId, newConversationAssistantId)
            },
        )
        block(session)
    }

    /** Create through the native initializer so preset attachments and alternate greetings are preserved. */
    internal suspend fun createSavedConversation(
        assistantId: Uuid,
        title: String,
        folderId: Uuid?,
    ): Conversation = withLoadedSession(Uuid.random(), newConversationAssistantId = assistantId) { session ->
        check(session.state.value.assistantId == assistantId) { "助手已删除" }
        session.update { it.copy(title = title, folderId = folderId, newConversation = false) }
        session.flush()
    }

    // 带上助手的预设消息；[assistantId] 为空或助手已被删除时用当前助手
    private suspend fun newConversation(conversationId: Uuid, assistantId: Uuid? = null): Conversation {
        val settings = settingsStore.awaitLoaded()
        val assistant = assistantId?.let { settings.getAssistantById(it) } ?: settings.getCurrentAssistant()
        val conversation = Conversation.ofId(
            id = conversationId,
            assistantId = assistant.id,
            newConversation = true
        ).updateCurrentMessages(copyPresetMessageFiles(assistant.presetMessages, ::copyChatFile))
        val profile = assistant.tavernProfile ?: return conversation
        val greetings = TavernProfileCodec.greetings(profile)
        if (greetings.isEmpty()) return conversation
        val openingRecord = JsonObject(emptyMap())
        val openings = MessageNode(messages = greetings.map { greeting ->
            val opening = UIMessage.assistant(TavernPromptCompiler.renderGreeting(profile, greeting))
            val message = TavernPromptCompiler.transformStoredMessage(profile, opening)
            message.copy(tavernSource = TavernMessageSource(
                origin = conversationId,
                recordIndex = 0,
                record = openingRecord,
                swipeDetails = openingRecord,
                originalSelectedSwipe = TavernSelectedSwipe(greeting, message.toText()),
            ))
        })
        return conversation.copy(messageNodes = listOf(openings) + conversation.messageNodes)
    }

    // 引入会话配置之前创建的会话没有固定配置，加载时按助手当前的值补上，之后不再随助手变化。
    private suspend fun loadConversation(conversationId: Uuid): Conversation? {
        val conversation = conversationRepo.getConversationById(conversationId) ?: return null
        // settingsFlow 在启动初期还是占位值，固定配置必须基于真实设置
        val bound = conversation.bindConfig(settingsStore.awaitLoaded())
        if (bound !== conversation) conversationRepo.updateConversationConfig(bound)
        return bound
    }

    /**
     * 加载会话后在最新状态上修改并落库。
     * 删除消息或切换分支也可能解除工具审批阻塞，落库后重新检查队列。
     */
    private suspend fun mutate(conversationId: Uuid, transform: (Conversation) -> Conversation): Conversation =
        withLoadedSession(conversationId) { session ->
            session.update(transform)
            session.flush().also { dispatchInbox(conversationId) }
        }

    // 只删上次落库时引用、这次落库不再引用的文件；只在内存里出现过的文件宁可漏删也不误删
    private suspend fun deleteUnreferencedFiles(previous: Conversation, current: Conversation) {
        val currentNodes by lazy(LazyThreadSafetyMode.NONE) { current.messageNodes.associateBy { it.id } }
        val changed = previous.messageNodes.filterIndexed { index, old ->
            val next = current.messageNodes.getOrNull(index)?.takeIf { it.id == old.id } ?: currentNodes[old.id]
            old.messages !== next?.messages
        }
        if (changed.isEmpty()) return
        val files = previous.copy(messageNodes = changed).files
        if (files.isEmpty()) return
        val session = sessionManager.get(current.id)
        val queuedFiles = (session?.inbox?.state?.value?.messages.orEmpty() +
            listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val deletedFiles = files.distinct().filterNot {
            it in queuedFiles || conversationRepo.hasFileReference(it.toString())
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.d(TAG, "Removed ${deletedFiles.size} unreferenced chat files")
        }
    }

    // ---- 发送消息 ----

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        sessionManager.getInboxFlow(conversationId)

    /** 删除收件箱里的一项：用户输入连同只被它引用的附件一起删，通知直接丢弃 */
    fun removeInboxItem(conversationId: Uuid, itemId: Uuid) {
        (sessionManager.get(conversationId)?.inbox?.remove(itemId) as? QueuedMessage)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.inbox?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessionManager.get(conversationId)?.inbox?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessionManager.snapshot()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.inbox.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    fun retryImageRoute(conversationId: Uuid, errorId: Uuid) {
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val retry = errors.value.firstOrNull { it.id == errorId && it.conversationId == conversationId }
                ?.imageRetry ?: return
            if (!retry.matches(session.state.value)) return
            val started = sendMedia(
                conversationId = conversationId,
                content = retry.prompt.parts,
                modelId = retry.modelId,
                params = retry.params.forImageRoute(retry.route),
                retryPrompt = retry.prompt,
                retryReplyId = retry.replyId,
                retryBranch = retry.branch,
            )
            if (started) dismissError(errorId)
        }
    }

    /** 媒体任务占用当前会话的生成槽，切换页面不取消。只有本轮输入会交给媒体接口。 */
    fun sendMedia(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        modelId: Uuid,
        params: MediaCreationParams,
        retryPrompt: UIMessage? = null,
        retryReplyId: Uuid? = null,
        retryBranch: List<Uuid>? = null,
    ): Boolean {
        val session = sessionManager.getOrCreate(conversationId)
        return try {
            val selection = settingsStore.settingsFlow.value.mediaModelCatalog().find(modelId)?.withImageRoute(params.routeOverride)
                ?: error(context.getString(R.string.media_model_unavailable))
            chatMediaGenerator.validate(content, selection)
            val prompt = retryPrompt ?: UIMessage(role = MessageRole.USER, parts = content)
            val source = MediaGenerationSource(modelId, prompt.id, JsonInstant.encodeToJsonElement(params).jsonObject)
            synchronized(session) {
                check(session.canStartNextTurn && session.inbox.state.value.messages.isEmpty()) {
                    "请先完成当前生成、队列或工具确认"
                }
                session.replyMessageId.value = null
                val job = launchGenerationJob(conversationId, keepAliveInBackground = false) {
                    try {
                        ensureInitialized(session)
                        if (retryPrompt == null) {
                            val node = prompt.copy(mediaGeneration = source).toMessageNode()
                            session.update {
                                it.copy(
                                    messageNodes = it.messageNodes + node,
                                    chatSuggestions = emptyList(),
                                    title = if (it.title.isBlank() && it.messageNodes.isEmpty()) {
                                        deriveMediaCreationTitle(prompt.toText())
                                    } else it.title,
                                )
                            }
                            session.flush()
                        }
                        val nodes = session.state.value.messageNodes
                        val index = nodes.indexOfFirst { it.currentMessage.id == prompt.id }
                        check(index >= 0 && if (retryReplyId == null) index == nodes.lastIndex
                            else nodes.getOrNull(index + 1)?.currentMessage?.id == retryReplyId
                        ) { "当前分支的原始提示词或回复已变化" }

                        val branch = nodes.map { it.currentMessage.id }
                        check((retryBranch == null || branch == retryBranch) && nodes[index].currentMessage.parts == content) {
                            "当前分支的原始提示词或回复已变化"
                        }
                        val model = selection.model
                        val name = model.displayName.ifBlank { model.modelId }
                        session.processingStatus.value = if (model.kind == MediaKind.IMAGE) "正在生成图像 · $name" else "正在生成视频 · $name"
                        val started = TimeSource.Monotonic.markNow()
                        val parts = try {
                            chatMediaGenerator.generate(conversationId, content, selection, params)
                        } catch (e: ImageRouteRejected) {
                            val retry = selection.alternateImageRoute?.let {
                                ChatImageRetry(it, branch, prompt, retryReplyId, modelId, params)
                            }
                            reportFailure(session, e, R.string.error_title_generation, retry)
                            return@launchGenerationJob
                        }
                        val reply = UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = parts,
                            modelId = modelId,
                            modelSnapshot = ModelSnapshot(model.modelId, name),
                            mediaGeneration = source,
                            finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                            generationTimeMs = started.elapsedNow().inWholeMilliseconds,
                        )
                        currentCoroutineContext().ensureActive()
                        session.update { latest ->
                            val current = latest.messageNodes
                            check(current.map { it.currentMessage.id } == branch && current[index].currentMessage.parts == content) {
                                "生成期间会话已变化，结果已保存在媒体创作中"
                            }
                            val updated = if (retryReplyId == null) {
                                check(current.lastIndex == index) { "生成期间会话已变化，结果已保存在媒体创作中" }
                                current + reply.toMessageNode()
                            } else {
                                val node = current.getOrNull(index + 1)
                                check(node != null && node.currentMessage.id == retryReplyId) { "原回复已变化，结果已保存在媒体创作中" }
                                current.toMutableList().apply {
                                    this[index + 1] = node.copy(messages = node.messages + reply, selectIndex = node.messages.size)
                                }
                            }
                            latest.copy(messageNodes = updated, chatSuggestions = emptyList())
                        }
                        session.flush()
                    } catch (e: Exception) {
                        reportFailure(session, e, R.string.error_title_generation)
                    } finally {
                        session.processingStatus.value = null
                    }
                }
                session.setJob(job)
                true
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            addError(e, conversationId, title = context.getString(R.string.error_title_generation))
            false
        }
    }

    private fun regenerateMedia(conversation: Conversation, source: MediaGenerationSource, target: UIMessage) {
        val messages = conversation.currentMessages
        val index = messages.indexOfFirst { it.id == source.promptId && it.role == MessageRole.USER }
        val prompt = messages.getOrNull(index)
        val reply = if (target.role == MessageRole.ASSISTANT) target else messages.getOrNull(index + 1)
        if (prompt == null || (reply != null && (reply.role != MessageRole.ASSISTANT ||
                reply.mediaGeneration?.promptId != source.promptId || messages.getOrNull(index + 1)?.id != reply.id))) {
            addError(IllegalStateException("原媒体提示词与回复已分开，请从输入框重新发送"), conversation.id)
            return
        }
        // 从提示词重新生成时也沿用当前选中回复的接口，其他回复保留自己的参数。
        val selectedSource = reply?.mediaGeneration ?: source
        val params = runCatching { JsonInstant.decodeFromJsonElement<MediaCreationParams>(selectedSource.params) }
            .getOrElse {
                addError(IllegalArgumentException("无法读取原媒体参数，请从输入框重新发送"), conversation.id)
                return
            }
        sendMedia(conversation.id, prompt.parts, selectedSource.modelId, params, prompt, reply?.id, messages.map { it.id })
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            // 没有排队的用户输入时，新消息就是用户要继续的意思；等待中的通知跟着这一轮发出
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(content, answer)
            dispatchInbox(conversationId)
        }
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = sessionManager.getOrCreate(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.inbox.state.value.paused || session.inbox.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(!session.state.value.isAwaitingToolApproval) {
                context.getString(R.string.chat_page_voice_tools_before_resume)
            }
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchInbox(conversationId)
        }
        return reply
    }

    /**
     * 放入一条运行时通知，例如后台命令结束。
     * 正在生成时这一轮在下一步请求模型前取走；空闲时主动开一轮，不用等用户再发消息。
     */
    fun postNotice(conversationId: Uuid, key: String, notice: UIMessagePart.Notice) {
        sessionManager.getOrCreate(conversationId).inbox.post(key, notice)
        dispatchInbox(conversationId)
    }

    /** 会话空闲时从收件箱开始下一轮：先发用户输入，只剩通知时单独开一轮 */
    private fun dispatchInbox(conversationId: Uuid): Job? {
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            if (!session.canStartNextTurn) return null
            return when (val next = session.inbox.takeNext() ?: return null) {
                is InboxTurn.Message -> {
                    session.submittingMessage = next.message
                    sendQueuedMessage(session, next.message)
                }

                InboxTurn.Notices -> sendQueuedNotices(session)
            }
        }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        // 新消息开始初始化前就清掉旧回复，初始化失败或任务启动前取消也不能留下旧预览。
        session.replyMessageId.value = null
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = queued.answer,
        ) {
            try {
                ensureInitialized(session)
                finishInterruptedPendingTools(session)

                val assistant = settingsStore.awaitLoaded().getStoredAssistantOf(session.state.value)
                val userMessage = prepareUserMessage(assistant, queued.parts)

                val previousIds = session.state.value.currentMessages.mapTo(HashSet()) { it.id }
                // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
                // 不回复时留在收件箱，这一轮结束后单独开一轮
                val notices = if (queued.answer) session.inbox.takeNotices() else emptyList()
                session.update {
                    it.copy(
                        messageNodes = it.messageNodes +
                            listOfNotNull(notices.takeIf { n -> n.isNotEmpty() }?.toNoticeNode()) +
                            userMessage.toMessageNode(),
                    )
                }
                session.flush()
                session.submittingMessage = null

                val result = if (queued.answer) runTurn(session) else null

                queued.reply?.completeWith(runCatching {
                    check(result != TurnResult.Failed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check((result as? TurnResult.Finished)?.reason !is AgentFinishReason.AwaitingApproval) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    session.state.value.currentMessages
                        .filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                Log.w(TAG, "Sending message failed (${e.javaClass.simpleName})")
                reportFailure(session, e, R.string.error_title_send_message)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    /** 只有通知在等时开的一轮：通知存成一个 user 节点，模型的回复是它的下一个节点 */
    private fun sendQueuedNotices(session: ConversationSession): Job {
        val conversationId = session.id
        session.replyMessageId.value = null
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                // 通知来自已经开始过的会话；会话刚被删除时不能重新创建
                session.initialize(
                    load = { loadConversation(conversationId) },
                    create = { throw NotFoundException("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.state.value.isAwaitingToolApproval) return@launchGenerationJob
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                // 存成 user 节点：重新生成和分支都和普通消息一样
                session.update { it.copy(messageNodes = it.messageNodes + notices.toNoticeNode()) }
                session.flush()
                runTurn(session)
                _generationDoneFlow.emit(conversationId)
            } catch (e: NotFoundException) {
                Log.w(TAG, "sendQueuedNotices: conversation $conversationId not found, dropping notices")
                session.inbox.takeNotices()
            } catch (e: Exception) {
                reportFailure(session, e, R.string.error_title_generation)
            }
        }
        session.setJob(job)
        return job
    }

    private fun List<UIMessagePart.Notice>.toNoticeNode() =
        UIMessage(role = MessageRole.USER, parts = this).toMessageNode()

    // 发送、重新生成和审批失败时报告错误并暂停队列，排队的消息等用户处理完再继续
    private fun reportFailure(
        session: ConversationSession,
        error: Exception,
        @StringRes title: Int,
        imageRetry: ChatImageRetry? = null,
    ) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        addError(error, session.id, title = context.getString(title), imageRetry = imageRetry)
    }

    // ---- 重新生成消息 ----

    /** 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支 */
    fun regenerateAtMessage(conversationId: Uuid, messageId: Uuid) {
        val current = sessionManager.get(conversationId)?.state?.value
        val target = current?.currentMessages?.firstOrNull { it.id == messageId }
        if (current != null && target?.mediaGeneration != null) {
            regenerateMedia(current, checkNotNull(target.mediaGeneration), target)
            return
        }
        if (current?.currentMessages?.lastOrNull()?.let { it.id == messageId && it.role == MessageRole.ASSISTANT } == true) {
            previewContextRequest(conversationId, messageId, reviewBeforeSend = false)
            return
        }
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId = conversationId) {
                try {
                    previousJob?.join()
                    session.replyMessageId.value = null
                    ensureInitialized(session)
                    val node = session.state.value.getMessageNodeByMessageId(messageId)
                        ?: return@launchGenerationJob

                    if (node.role == MessageRole.USER) {
                        session.tryUpdate { conversation ->
                            val index = conversation.messageNodes.indexOfFirst { it.id == node.id }
                            // 查找之后这条消息被删掉了
                            if (index == -1) return@tryUpdate null
                            conversation.copy(messageNodes = conversation.messageNodes.take(index + 1))
                        } ?: return@launchGenerationJob
                        session.flush()
                        runTurn(session, tavernGenerationType = "regenerate")
                    } else {
                        runTurn(session, regenerateNodeId = node.id, tavernGenerationType = "swipe")
                    }

                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_regenerate_message)
                }
            }

            session.setJob(job)
        }
    }

    /** Android owns the worker lifetime. Reserve the ordinary chat slot without changing the active assistant. */
    internal suspend fun runCoreTask(
        task: CoreTask,
        onDelivered: ((Conversation) -> Unit)? = null,
    ): Boolean = withLoadedSession(
        task.chatId, createIfMissing = task.conversationId == null, newConversationAssistantId = CORE_ASSISTANT_ID,
    ) { session ->
        coroutineScope {
            val job = synchronized(session) {
                if (!session.canStartNextTurn || session.inbox.state.value.items.isNotEmpty()) return@synchronized null
                async(start = CoroutineStart.LAZY) {
                    val current = session.state.value
                    val settings = settingsStore.awaitLoaded()
                    if (!settings.coreAssistant.enabled || current.assistantId != task.recipient ||
                        settings.getAssistantById(task.recipient) == null) throw CoreTaskUnavailable("会话已移走或核心助手已关闭")
                    val branch = conversationRepo.activeBranchKey(session.id)
                    if (branch != task.branchId) throw CoreTaskUnavailable("会话已切换分支，请切回原分支再试")
                    if (current.currentMessages.any { it.id == task.occurrence }) throw CoreTaskUnavailable("本次内容已经送达，未重复发送")
                    if (session.existsInDatabase != (task.conversationId != null)) throw CoreTaskUnavailable("任务会话已发生变化")
                    val items = task.delivery(System.currentTimeMillis()).map { it.toMessageNode() }
                    session.update { latest ->
                        latest.copy(
                            title = if (task.conversationId == null) task.draft.title else latest.title,
                            newConversation = false,
                            chatSuggestions = emptyList(),
                            updateAt = Instant.now(),
                            messageNodes = latest.messageNodes + items,
                        )
                    }
                    session.flush()
                    if (task.kind == CoreTaskKind.Agent) {
                        continueCoreTask(session, task, returnToOrigin = onDelivered == null)
                    } else {
                        coreTasks.finish(task, session.state.value)
                    }
                    onDelivered?.invoke(session.state.value)
                }.also { session.setJob(it) }
            }
            if (job == null) false else {
                job.await()
                true
            }
        }
    }

    private suspend fun continueCoreTask(
        session: ConversationSession,
        task: CoreTask,
        returnToOrigin: Boolean,
        skipped: Boolean = false,
    ) {
        try {
            if (task.kind == CoreTaskKind.Question &&
                (task.origin != null || skipped || !settingsStore.awaitLoaded().coreAssistant.enabled)
            ) {
                // The reply is addressed to the sender, not to the recipient's model.
                session.update { latest -> latest.completeContactReply(task.pending) }
                session.flush()
            } else if (!session.state.value.isAwaitingToolApproval) {
                val result = runTurn(session, coreTask = task)
                if (result == TurnResult.Failed) {
                    coreTasks.fail(task, "处理失败，请打开会话查看原因")
                    return
                }
                if ((result as? TurnResult.Finished)?.reason == AgentFinishReason.StepLimitReached) {
                    coreTasks.fail(task, "已到本轮步数上限，可回到会话继续")
                    return
                }
            }
            coreTasks.finish(task, session.state.value, returnToOrigin = returnToOrigin, skipped = skipped)
        } catch (failure: Exception) {
            withContext(NonCancellable) { coreTasks.fail(task, "处理已中断，请回到会话查看") }
            throw failure
        }
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        askUserForm: JsonObject? = null,
    ) {
        val session = sessionManager.getOrCreate(conversationId)
        val manual = session.state.value.currentMessages.firstNotNullOfOrNull { message ->
            if (!message.contextState.manualToolExecution) null else message.parts.withIndex().firstOrNull {
                val tool = it.value as? UIMessagePart.Tool
                tool?.toolCallId == toolCallId && tool.isPending
            }?.let { message to it.index }
        }
        if (manual != null) {
            val (message, index) = manual
            appScope.launch {
                try {
                    session.getJob()?.join()
                    if (approved && answer == null) {
                        rerunContextTool(conversationId, message.id, index, confirmedSideEffects = true)
                        return@launch
                    }
                    editContextHistory(conversationId) { conversation ->
                        val node = conversation.getMessageNodeByMessageId(message.id) ?: return@editContextHistory conversation
                        if (node.currentMessage.id != message.id) return@editContextHistory conversation
                        val tool = node.currentMessage.parts.getOrNull(index) as? UIMessagePart.Tool ?: return@editContextHistory conversation
                        if (tool.toolCallId != toolCallId || !tool.isPending) return@editContextHistory conversation
                        val updated = tool.copy(
                            output = listOf(UIMessagePart.Text(answer ?: "Tool execution denied by user: $reason")),
                            approvalState = if (answer != null) ToolApprovalState.Answered(answer, askUserForm) else ToolApprovalState.Denied(reason),
                        )
                        conversation.upsertMessage(node.id, node.currentMessage.copy(parts = node.currentMessage.parts.toMutableList().also { it[index] = updated }))
                    }
                } catch (e: Exception) { if (e is CancellationException) throw e else addError(e, conversationId) }
            }
            return
        }
        synchronized(session) {
            val previousJob = session.getJob()

            val hasOtherPendingTools = session.state.value.currentMessages.any { message ->
                message.getTools().any { it.isPending && it.toolCallId != toolCallId }
            }

            val job = launchGenerationJob(
                conversationId = conversationId,
                keepAliveInBackground = !hasOtherPendingTools,
            ) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        val newApprovalState = when {
                            answer != null -> ToolApprovalState.Answered(answer, askUserForm)
                            approved -> ToolApprovalState.Approved
                            else -> ToolApprovalState.Denied(reason)
                        }

                        val contactQuestion = session.state.value.pendingToolCalls.any {
                            it.toolCallId == toolCallId && it.isContactQuestion
                        }
                        val updated = session.tryUpdate { it.withToolApproval(toolCallId, newApprovalState) }
                            ?: return@afterPreviousGeneration
                        session.flush()

                        // Only continue generation when all pending tools are handled.
                        val followup = coreTasks.beginReply(updated, toolCallId)
                        if (followup != null) {
                            continueCoreTask(
                                session, followup, returnToOrigin = true,
                                skipped = contactQuestion && newApprovalState is ToolApprovalState.Denied,
                            )
                        } else if (contactQuestion) {
                            // A removed, copied or detached request has no live return address.
                            // Keep the user's choice locally. It must not start a turn with another assistant.
                            session.update { it.completeContactReply(setOf(toolCallId)) }
                            session.flush()
                        } else if (!updated.isAwaitingToolApproval) {
                            runTurn(session)
                        }

                        _generationDoneFlow.emit(conversationId)
                    }
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_tool_approval)
                }
            }

            session.setJob(job, cancelPrevious = false)
        }
    }

    // ---- 生成回复 ----

    /**
     * 生成一轮回复：请求模型、执行工具，直到模型不再调用工具、有工具需要审批或达到步数上限。
     *
     * 默认接着当前分支的末尾回复；[regenerateNodeId] 不为空时只发送这个节点之前的消息，回复作为它的新分支。
     * 发送的最后一条是助手消息时从它继续（比如审批之后），回复写回那条消息。
     * 开了自动压缩时，工具执行完发现上下文占用达到阈值就在这里压缩，之后的步骤写进检查点后面新的一条回复。
     * 失败时报告错误、暂停消息队列并返回 [TurnResult.Failed]；取消时直接抛出。
     */
    private suspend fun runTurn(
        session: ConversationSession,
        regenerateNodeId: Uuid? = null,
        tavernGenerationType: String? = null,
        coreTask: CoreTask? = null,
    ): TurnResult {
        val proactive = coreTask != null
        val conversationId = session.id
        var runId = Uuid.random()
        // 先清理上一轮状态；确定历史后，仅为真正的续写恢复消息 ID。
        session.replyMessageId.value = null
        // 生成开始前失败时通知只用来取消 Live Update，用不到发送者名称
        var senderName = ""
        try {
            val settings = settingsStore.awaitLoaded()
            // 清掉上一轮的建议；没法继续执行的工具调用发给模型会被拒绝，先去掉。
            // 重新生成时只清理要发给模型的节点，被重新生成的节点保持原样，旧回复留作分支
            val conversation = session.update { latest -> latest.copy(chatSuggestions = emptyList()) }

            var target = replyTargetOf(conversation, regenerateNodeId)
            // 接着上一条助手消息写时就是它，否则等第一次输出。要在 createContext 之前换掉，
            // 它会挂起也可能失败，期间或失败后不能还指着上一轮的回复
            session.replyMessageId.value = target.continuedMessageId
            // 中途压缩把检查点插在回复之后；重新生成较早的消息时后面还有别的节点，不压缩
            val canCompress = regenerateNodeId == null || conversation.messageNodes.lastOrNull()?.id == regenerateNodeId

            // Only the writing phase can opt out of the full tool catalogue. Answer processing
            // and ordinary chat keep their original permissions and assistant configuration.
            val writingOnly = coreTask?.writing == true && !coreTask.draft.writingTools
            val turn = requestFactory.createContext(settings, conversation, writingOnly)
            senderName = if (turn.assistant.useAssistantAvatar) {
                turn.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)
            session.flush()

            var finishReason: AgentFinishReason? = null
            var capturedReply: UIMessage? = null
            var finishStatus = "interrupted"
            // 上一段是压缩后新开的；摘要加系统提示词本身就超过阈值时再压也没用，这一轮不再压缩
            var afterCompression = false
            var compressionUseless = false
            var lastCheckpoint = TimeSource.Monotonic.markNow()
            try {
                while (true) {
                    val replyNodeId = target.nodeId
                    val freshReply = afterCompression
                    fun updatePreview(message: UIMessage) {
                        session.update { it.upsertMessage(replyNodeId, message) }
                        session.replyMessageId.value = message.id
                        capturedReply = message
                    }
                    val (request, hooks) = requestFactory.createAgent(
                        turn = turn,
                        messages = target.history,
                        processingStatus = session.processingStatus,
                        takePendingParts = session.inbox::takeNotices,
                        runId = runId,
                        pauseAfterTools = pause@{ message ->
                            if (!canCompress || compressionUseless) return@pause false
                            // 同一条回复只试一次，压缩失败后接着它写时不再重试
                            if (message.id == session.autoCompressedReplyId) return@pause false
                            if (!reachesAutoCompressThreshold(turn.model, message.contextTokens())) return@pause false
                            if (freshReply && (message.stepCount ?: 0) <= 1) {
                                compressionUseless = true
                                return@pause false
                            }
                            true
                        },
                        onInterruptedPreview = ::updatePreview,
                        tavernGenerationType = tavernGenerationType ?: if (target.continuedMessageId == null) "normal" else "continue",
                    )
                    finishReason = null
                    withContext(Dispatchers.IO) {
                        runAgent(request, hooks).collect { event ->
                        when (event) {
                            is AgentEvent.MessageUpdated -> {
                                // 生成过程中只有网络重试的提示会留着，收到新内容说明重试已经成功
                                session.processingStatus.value = null
                                updatePreview(event.message)
                                // 通知等边缘副作用由 ChatNotificationManager 消费；
                                // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                                if (!proactive) appEventBus.tryEmit(
                                    AppEvent.ChatGenerationUpdate(conversationId, event.message, senderName)
                                )
                                // 平时等这一轮结束才落库，中途进程崩溃或被杀时整轮的操作都没了 (#2377)。
                                // 工具执行完是完整的一步，只在这里存，不会把生成到一半的内容写进库
                                if (event.message.endsWithExecutedTool() &&
                                    lastCheckpoint.elapsedNow() >= TurnCheckpointInterval
                                ) {
                                    lastCheckpoint = TimeSource.Monotonic.markNow()
                                    saveTurnCheckpoint(session)
                                }
                            }

                            is AgentEvent.Retrying -> {
                                logRetry(event.attempt)
                                session.processingStatus.value = retryStatus(event.attempt)
                            }

                            is AgentEvent.Finished -> {
                                Log.i(TAG, "runTurn: finished (${event.reason})")
                                finishReason = event.reason
                            }
                        }
                    }
                    }
                    if (finishReason != AgentFinishReason.Paused) {
                        finishStatus = if (finishReason is AgentFinishReason.AwaitingApproval) {
                            "awaiting_tool_approval"
                        } else {
                            "completed"
                        }
                        break
                    }

                    afterCompression = compressMidTurn(session)
                    if (afterCompression) {
                        contextRequestStore.finish(runId, conversationId, "completed", capturedReply)
                        runId = Uuid.random()
                        capturedReply = null
                    }
                    // 压缩成功：检查点在末尾，新开一条回复；失败：接着刚才那条回复写
                    target = replyTargetOf(session.state.value, regenerateNodeId = null)
                    session.replyMessageId.value = target.continuedMessageId
                }
            } catch (e: Exception) {
                finishStatus = if (e is CancellationException) "cancelled" else "failed"
                throw e
            } finally {
                withContext(NonCancellable) {
                    session.processingStatus.value = null
                    contextRequestStore.finish(runId, conversationId, finishStatus, capturedReply)
                    // 可能被取消了，或者意外结束，兜底保存
                    val finished = session.finishGeneration()
                    // 生成结束：取消 Live Update 通知，后台时发送完成通知
                    appEventBus.emit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            contentPreview = if (proactive) null else finished.currentMessages.lastOrNull()
                                ?.toText()?.take(50)?.trim() ?: "",
                        )
                    )
                }
            }

            val reason = checkNotNull(finishReason)
            // 等待审批时这一轮还没结束，标题、建议和记忆整理等审批之后再做
            if (reason !is AgentFinishReason.AwaitingApproval) {
                if (!proactive) {
                    sessionManager.launchWithSession(conversationId) { generateTitle(conversationId) }
                    sessionManager.launchWithSession(conversationId) { generateSuggestion(conversationId) }
                }
                if (turn.assistant.enableMemory) memoryConsolidationScheduler.onTurnFinished(session.state.value)
            }
            return TurnResult.Finished(reason)
        } catch (e: CancellationException) {
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            throw e
        } catch (e: InvalidMcpServerNamesException) {
            session.inbox.pause()
            addError(
                error = IllegalStateException(
                    context.getString(R.string.error_mcp_invalid_server_name, e.names.joinToString(", "))
                ),
                conversationId = conversationId,
            )
            return TurnResult.Failed
        } catch (e: Exception) {
            // 兜底取消 Live Update 通知（生成开始前失败时上面的 finally 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            Log.w(TAG, "Generation failed (${e.javaClass.simpleName})")
            addError(e, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "runTurn: $e")
            Logging.log(TAG, e.stackTraceToString())
            return TurnResult.Failed
        } catch (e: OutOfMemoryError) {
            // 组装请求体时一次性分配上百 MB（多张大图的 base64）会 OOM。它不是 Exception，
            // 不接住就只会落到 AppScope 打日志，界面看不到任何错误 (#2365)。
            // 抛出后那块大分配已随栈展开释放，可以继续运行
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            Log.e(TAG, "runTurn: out of memory", e)
            Logging.log(TAG, "runTurn: $e")
            addError(
                IllegalStateException(
                    "Out of memory while building the request. The conversation likely contains too many " +
                        "or too large images; remove some of them or start a new conversation.",
                    e
                ),
                conversationId,
                title = context.getString(R.string.error_title_generation)
            )
            return TurnResult.Failed
        }
    }

    // 中途落库只是多一层保险，失败了不影响这一轮继续，结束时还会再存一次
    private suspend fun saveTurnCheckpoint(session: ConversationSession) {
        try {
            session.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save turn checkpoint for ${session.id}", e)
        }
    }

    // 模型不支持工具调用时，搜索和 MCP 工具都不会生效，提醒一下
    private fun warnIfToolsUnavailable(turn: ChatTurnContext, conversationId: Uuid) {
        if (ModelAbility.TOOL in turn.model.abilities) return
        if (turn.coreInstructions != null || shouldUseExternalWebSearch(turn.assistant, turn.model) ||
            mcpManager.getAllAvailableTools(turn.assistant).isNotEmpty()
        ) {
            addError(
                IllegalStateException(context.getString(R.string.tools_warning)),
                conversationId,
                title = context.getString(R.string.error_title_tool_unavailable)
            )
        }
    }

    private fun logRetry(attempt: RetryAttempt) {
        Log.w(
            TAG,
            "Provider request failed (${attempt.cause.javaClass.simpleName}), retrying in ${attempt.delay} (${attempt.retry}/${attempt.maxRetries})",
        )
    }

    private fun retryStatus(attempt: RetryAttempt): String {
        val cause = attempt.cause
        val reason = when {
            cause.isAdmissionTimeout() -> R.string.chat_generation_provider_busy
            cause is UnknownHostException -> R.string.chat_generation_network_unknown_host
            cause is SocketTimeoutException -> R.string.chat_generation_network_timeout
            cause is ConnectException || cause is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(
            R.string.chat_generation_network_retrying,
            context.getString(reason),
            attempt.retry,
            attempt.maxRetries,
        )
    }

    private suspend fun finishInterruptedPendingTools(session: ConversationSession) {
        session.tryUpdate { it.cancelInterruptedTools() }
        session.flush()
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        force: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        withLoadedSession<Unit>(conversationId) { session ->
            val incarnation = session.incarnation
            val conversation = session.state.value
            if (!force && conversation.title.isNotBlank()) return@withLoadedSession

            val settings = settingsStore.awaitLoaded()
            // 关掉自动生成后只跳过对话结束时的自动调用，手动重新生成照常执行
            if (!force && !settings.enableAutoTitle) return@withLoadedSession

            runCatching {
                val title = metaGenerator.generateTitle(settings, conversation)
                // 只写标题这一列：这时可能已经在生成下一轮，不能把还没生成完的内容一起落库。
                // 生成期间会话被删除的话不写入
                session.updateMetadata(
                    transform = { it.copy(title = title) },
                    persist = { conversationRepo.updateTitle(conversationId, title) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                Log.w(TAG, "Title generation failed (${it.javaClass.simpleName})")
                addError(
                    error = it,
                    conversationId = conversationId,
                    title = context.getString(R.string.error_title_generate_title),
                    solution = ChatErrorSolution.CheckFastModelSettings,
                )
            }
        }
    }

    // ---- 生成建议 ----

    private suspend fun generateSuggestion(conversationId: Uuid): Unit = withContext(Dispatchers.IO) {
        sessionManager.withSession<Unit>(conversationId) { session ->
            runCatching {
                val settings = settingsStore.awaitLoaded()
                if (!settings.enableSuggestion) return@runCatching

                // 上一轮的建议在这一轮开始时已经清掉了
                ensureInitialized(session)
                val incarnation = session.incarnation
                val suggestions = metaGenerator.generateSuggestions(settings, session.state.value)
                    ?: return@runCatching

                // 只写建议这一列，理由同标题
                session.updateMetadata(
                    transform = { it.copy(chatSuggestions = suggestions) },
                    persist = { conversationRepo.updateChatSuggestions(conversationId, suggestions) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                Log.w(TAG, "Suggestion generation failed (${it.javaClass.simpleName})")
            }
        }
    }

    // ---- 压缩对话历史 ----

    /**
     * 开始把上一个检查点之后的消息压缩成摘要检查点，不等它完成。
     *
     * 压缩和生成一样在会话的任务槽里跑：聊天页显示压缩中，切换对话、离开页面都不影响，停止生成可以取消；
     * 失败报告到这个对话的错误里。返回失败只表示没能开始，比如正在生成。
     *
     * [keepRecentMessages] 为 0 时压缩全部消息，请求和上一轮对话前缀一致，缓存命中最好；
     * 大于 0 时最近的这些消息不参与压缩、留在检查点之后，对话已经超出模型上下文、整段发不出去时用来缩小压缩请求。
     */
    suspend fun compressConversation(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
    ): Result<Unit> = runCatching {
        withLoadedSession(conversationId) { session ->
            synchronized(session) {
                // 生成中的回复还没写完，压缩不到它，检查点也不能插到它前面。
                // 等审批时允许压缩：保留区可以把待审批的工具留在检查点之后
                check(session.getJob() == null) { context.getString(R.string.chat_page_compress_blocked_generating) }
                launchCompressionJob(
                    session = session,
                    additionalPrompt = additionalPrompt,
                    keepRecentMessages = keepRecentMessages,
                    clearSuggestions = true,
                ) { result ->
                    // 停止生成取消的不算失败，addError 会忽略
                    result.onFailure { e ->
                        addError(e, session.id, title = context.getString(R.string.error_title_compress_conversation))
                    }
                }
            }
        }
    }

    /**
     * 回复结束后上下文占用达到设置的比例时开一个任务自动压缩，返回这个任务；不需要压缩时返回 null。
     * 上一轮失败或被停止时队列是暂停的，这时不压缩，等用户恢复队列、下一轮结束后再看。
     */
    private fun launchAutoCompressIfNeeded(session: ConversationSession): Job? {
        synchronized(session) {
            val settings = settingsStore.settingsFlow.value
            if (!settings.enableAutoCompress || !session.isInitialized) return null
            if (!session.canStartNextTurn || session.inbox.state.value.paused) return null
            val conversation = session.state.value
            val reply = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
            if (reply.id == session.autoCompressedReplyId) return null
            // A simple note or locally resolved question must never trigger a paid compression call.
            if (reply.parts.firstOrNull()?.metadata?.containsKey("core_task") == true) return null
            // 已经压缩过的话检查点在回复之后，这里取到的是 null
            val model = settings.getChatModelOf(conversation) ?: return null
            if (!reachesAutoCompressThreshold(model, conversation.lastContextTokens())) return null

            session.autoCompressedReplyId = reply.id
            return launchCompressionJob(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                // 建议是这一轮刚生成的，自动压缩不清掉
                clearSuggestions = false,
            ) { result ->
                result.onFailure { e ->
                    Log.w(TAG, "Auto compression failed", e)
                    // 这一轮的回复已经完成，压缩失败不暂停队列；取消时 addError 会忽略
                    addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
                }
            }
        }
    }

    /**
     * 开一个压缩任务占住任务槽，调用方须持有会话锁并确认槽是空的。
     *
     * 和生成共用任务槽：期间界面显示加载中，新消息照常排队、压缩完再发，停止生成能取消它，
     * 重新生成会取消它，审批会排在它后面。[onResult] 恰好调用一次，取消时收到 CancellationException。
     * 失败只交给 [onResult]，任务本身正常结束，免得被当成生成失败暂停收件箱。
     */
    private fun launchCompressionJob(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        // 成功回调之后、任务结束之前被取消的话完成回调还会再报一次取消，只认第一次
        val delivered = AtomicBoolean(false)
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchGenerationJob(conversationId = session.id, activity = SessionActivity.Compressing) {
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                insertCompressionCheckpoint(session, additionalPrompt, keepRecentMessages, clearSuggestions)
                deliver(Result.success(Unit))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                deliver(Result.failure(e))
            } finally {
                session.processingStatus.value = null
            }
        }
        // 包括任务还没进入函数体就被取消的情况
        job.invokeOnCompletion { cause -> if (cause != null) deliver(Result.failure(cause)) }
        session.setJob(job, activity = SessionActivity.Compressing)
        return job
    }

    private fun reachesAutoCompressThreshold(model: Model, contextTokens: Int?): Boolean {
        val settings = settingsStore.settingsFlow.value
        if (!settings.enableAutoCompress || contextTokens == null || model.contextLength <= 0) return false
        return contextTokens >= model.contextLength * settings.autoCompressThreshold
    }

    /**
     * 一轮回复的中途压缩上下文：这时回复里的工具都已经执行完，把到它为止的全部消息压成检查点。
     * 在生成任务里直接做，任务槽和前台服务一直占着，停止生成同样能取消。
     *
     * @return 是否压缩成功；失败时报告错误，这一轮照常继续
     */
    private suspend fun compressMidTurn(session: ConversationSession): Boolean {
        val reply = session.state.value.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        session.autoCompressedReplyId = reply?.id
        // 压缩前把已经生成的内容存下来
        session.finishGeneration()
        session.setActivity(SessionActivity.Compressing)
        session.processingStatus.value = context.getString(R.string.chat_page_compressing)
        return try {
            insertCompressionCheckpoint(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                clearSuggestions = false,
                midTurn = true,
            )
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Mid-turn compression failed", e)
            addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
            false
        } finally {
            session.processingStatus.value = null
            // 被取消时任务槽可能已经换成别的任务，不能改它的状态
            if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
        }
    }

    /**
     * 把上一个检查点之后、最近 [keepRecentMessages] 条之前的消息压缩成摘要检查点。
     * 只在占着任务槽的任务里调用：期间别的生成开始时会先取消它，提交时不用再检查是否在生成。
     */
    private suspend fun insertCompressionCheckpoint(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        midTurn: Boolean = false,
    ) {
        val conversation = session.state.value
        val nodes = conversation.messageNodes
        val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        // 压缩范围是 (checkpointIndex, endIndex)，之后的节点原样保留
        val endIndex = nodes.size - keepRecentMessages.coerceAtLeast(0)
        // 上一个检查点之后没有可压缩的消息
        if (endIndex <= checkpointIndex + 1) {
            throw IllegalStateException(
                context.getString(
                    if (keepRecentMessages > 0) {
                        R.string.chat_page_compress_not_enough_messages
                    } else {
                        R.string.chat_page_compress_nothing_to_compress
                    }
                )
            )
        }
        // 未完成的工具调用没有结果，请求会被服务端拒绝；压到检查点之前也再不会执行。
        // 保留区里的不发给压缩请求，压缩后照常留在检查点之后，不用检查
        check(nodes.subList(checkpointIndex + 1, endIndex).none { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }) { context.getString(R.string.chat_page_compress_handle_pending_tools) }

        // 必须和对话用同一个模型、同一套请求组装，才能命中提示词缓存
        val turn = requestFactory.createContext(settingsStore.awaitLoaded(), conversation)
        val summary = requestFactory.generateCompressionSummary(
            turn = turn,
            messages = conversation.currentMessages.take(endIndex),
            compressPrompt = buildCompressPrompt(
                additionalPrompt = additionalPrompt,
                locale = Locale.getDefault().displayName,
                midTurn = midTurn,
            ),
        )

        // 原消息原样保留，摘要插在压缩范围的最后一条消息之后。摘要生成期间对话可能已变化，
        // 因此按节点定位插入到最新状态。
        session.update { latest ->
            val updated = latest.insertContextCheckpoint(
                afterNodeId = nodes[endIndex - 1].id,
                summary = summary,
            ) ?: throw IllegalStateException(
                context.getString(R.string.chat_page_compress_conversation_changed)
            )
            if (clearSuggestions) updated.copy(chatSuggestions = emptyList()) else updated
        }
        session.flush()
    }

    // ---- 聊天页配置 ----

    /**
     * 聊天页对助手的修改：会话持有的字段只改当前会话，其余写回助手设置。
     *
     * @param update 接收会话视角下的助手，返回修改后的助手
     */
    suspend fun updateChatAssistant(conversationId: Uuid, update: (Assistant) -> Assistant) {
        withLoadedSession(conversationId) { session ->
            val settings = settingsStore.awaitLoaded()
            val conversation = session.state.value
            val stored = settings.getStoredAssistantOf(conversation)
            val updated = update(settings.getAssistantOf(conversation))
            val assistant = updated.withoutConversationFields(conversation, stored)
            session.updateMetadata(
                transform = { it.withAssistantUpdate(updated, settings) },
                persist = conversationRepo::updateConversationConfig,
            )
            if (assistant != stored) {
                settingsStore.update { latest ->
                    latest.copy(assistants = latest.assistants.map { if (it.id == assistant.id) assistant else it })
                }
            }
        }
    }

    /**
     * 切换搜索方式，传 null 的一项保持不变。
     * 模型内置搜索在会话开始前是模型自身的开关，开始后固定在会话上。
     */
    suspend fun updateChatSearch(
        conversationId: Uuid,
        enableWebSearch: Boolean? = null,
        builtInSearch: Boolean? = null,
    ) {
        withLoadedSession(conversationId) { session ->
            val conversation = session.state.value
            if (conversation.config != null) {
                session.updateMetadata(
                    transform = {
                        it.copy(
                            config = it.config?.let { config ->
                                config.copy(
                                    enableWebSearch = enableWebSearch ?: config.enableWebSearch,
                                    builtInSearch = builtInSearch ?: config.builtInSearch,
                                )
                            }
                        )
                    },
                    persist = conversationRepo::updateConversationConfig,
                )
                return@withLoadedSession
            }
            settingsStore.update { settings ->
                val assistant = settings.getAssistantOf(conversation)
                val model = settings.getChatModelOf(conversation)
                settings.copy(
                    assistants = if (enableWebSearch == null) {
                        settings.assistants
                    } else {
                        settings.assistants.map {
                            if (it.id == assistant.id) it.copy(enableWebSearch = enableWebSearch) else it
                        }
                    },
                    providers = if (builtInSearch == null || model == null) {
                        settings.providers
                    } else {
                        settings.providers.map { provider ->
                            provider.editModel(
                                model.copy(
                                    tools = if (builtInSearch) {
                                        model.tools + BuiltInTools.Search
                                    } else {
                                        model.tools - BuiltInTools.Search
                                    }
                                )
                            )
                        }
                    },
                )
            }
        }
    }

    // 工作目录和配置一起按列落库；还没落过库的新会话先留在内存里，发出第一条消息时一起写入
    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(
                transform = { it.copy(workspaceCwd = workspaceCwd) },
                persist = conversationRepo::updateConversationConfig,
            )
        }
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(customSystemPrompt = systemPrompt) },
            persist = { conversationRepo.updateCustomSystemPrompt(conversationId, systemPrompt) },
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(title = title) },
            persist = { conversationRepo.updateTitle(conversationId, title) },
        )
    }

    /**
     * 用户在聊天页改的单列字段：已落库的会话只写这一列，生成中也不会顺带写入还没生成完的回复；
     * 还没落过库的新会话整份落库，留下记录（没有内容的新会话仍然不写）。
     */
    private suspend fun updateColumn(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend () -> Unit,
    ) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(transform, persist = { persist() })
            if (!session.existsInDatabase) session.flush()
        }
    }

    // ---- 会话元数据 ----

    private suspend fun updateConversationMetadata(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            session.updateMetadata(transform, persist)
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid, folderId: Uuid? = null) {
        if (folderId != null) require(folderRepository.getFolderById(folderId)?.assistantId == assistantId) { "目标文件夹不属于该助手" }
        // Keep bulk moves proportional to the number of chats, not the size of their histories.
        if (sessionManager.get(conversationId) == null) {
            conversationRepo.updateConversationAssistant(conversationId, assistantId, folderId)
            if (sessionManager.get(conversationId) == null) return
        }
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(assistantId = assistantId, folderId = folderId) },
            persist = { conversationRepo.updateConversationAssistant(conversationId, it.assistantId, it.folderId) },
        )
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     * 有 session 的会话先改内存，免得之后整份落库时写回旧的文件夹；没有的只改这一列，不必加载整个会话。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessionManager.get(conversationId) == null) {
            conversationRepo.updateConversationFolderId(conversationId, folderId)
            // 写库期间页面可能刚好打开了这个会话，加载时读到的可能是旧值，再同步一次内存
            if (sessionManager.get(conversationId) == null) return
        }
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(folderId = folderId) },
            persist = { conversationRepo.updateConversationFolderId(conversationId, folderId) },
        )
    }

    /**
     * 还没开始的新会话跟随抽屉里选中的文件夹，首次落库时归入；已经落库的会话不受影响，移动走 [moveConversationToFolder]。
     */
    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?) {
        val folder = folderId?.let { folderRepository.getFolderById(it) }
        withLoadedSession(conversationId) { session ->
            session.updateDraft { latest ->
                // 文件夹属于助手：已被删除或不属于会话的助手时不归入
                val target = folder?.takeIf { it.assistantId == latest.assistantId }?.id
                if (latest.folderId == target) latest else latest.copy(folderId = target)
            }
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessionManager.snapshot().any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     * 已加载的会话先改内存再删库，之后落库不会写回已删除的文件夹。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.folderId == folderId }
            .forEach { session ->
                // 这一列由下面删文件夹时统一清空，这里只改内存，不让会话因此变成有未落库的修改
                session.updateMetadata(
                    transform = { if (it.folderId == folderId) it.copy(folderId = null) else it },
                    persist = {},
                )
            }
        folderRepository.deleteFolder(folderId)
    }

    // ---- 删除会话 ----

    /**
     * 删除会话：停掉生成后在会话的写锁内删库，内存换成一个还没落过库的新会话。
     * 还停在这个会话上的页面看到的是空会话，之后再发消息会新建记录，不会写回已删除的那条。
     */
    suspend fun deleteConversation(conversationId: Uuid) {
        val session = sessionManager.getOrCreate(conversationId)
        discardQueuedMessages(session)
        session.replace(newConversation(conversationId), existsInDatabase = false) { previous ->
            conversationRepo.getConversationById(conversationId)?.let { conversationRepo.deleteConversation(it) }
            // 数据库那份不知道只在内存里出现过的附件
            previous?.let { snapshot ->
                filesManager.deleteChatFiles(snapshot.files.distinct().filterNot { conversationRepo.hasFileReference(it.toString()) })
            }
        }
        sessionManager.removeIfIdle(session)
        draftStore.discard(conversationId)
        _conversationDeletedFlow.emit(conversationId)
        // 后台命令随会话一起终止, 撤销删除也不会恢复; 终止要等宽限期, 不阻塞删除
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val persisted = conversationRepo.getConversationsOfAssistant(assistantId).first().map { it.id }
        val loaded = sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.assistantId == assistantId }
            .map { it.id }
        (persisted + loaded).distinct().forEach { deleteConversation(it) }
    }

    private fun discardQueuedMessages(session: ConversationSession) {
        session.inbox.pause()
        session.inbox.state.value.messages.forEach { queued ->
            (session.inbox.remove(queued.id) as? QueuedMessage)?.let(::cleanupQueuedAttachments)
        }
        session.inbox.takeNotices()
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            sessionManager.withSession<Unit>(conversationId) { session ->
                try {
                    ensureInitialized(session)
                    val settings = settingsStore.awaitLoaded()

                    val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n\n") { it.text }
                        .trim()

                    if (messageText.isBlank()) return@withSession

                    val loadingText = context.getString(R.string.translating)
                    session.update { it.withTranslation(message.id, loadingText) }

                    translationHandler.translateText(
                        settings = settings,
                        sourceText = messageText,
                        targetLanguage = targetLanguage
                    ) { translatedText ->
                        session.update { it.withTranslation(message.id, translatedText) }
                    }.collect()

                    session.flush()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (session.isInitialized) session.update { it.withTranslation(message.id, null) }
                    addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
                }
            }
        }
    }

    suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        mutate(conversationId) { it.withTranslation(messageId, null) }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        saveContextMessage(conversationId, messageId, parts)
    }

    /** History editing never dispatches the inbox, requests a model, or executes a tool. */
    private suspend fun editContextHistory(conversationId: Uuid, transform: (Conversation) -> Conversation): Conversation =
        withLoadedSession(conversationId) { session ->
            check(session.getJob()?.isActive != true) { "Stop the current generation before editing history" }
            session.update(transform)
            session.flush()
        }

    internal suspend fun updateTavernAuthorNote(conversationId: Uuid, note: TavernAuthorNote) {
        editContextHistory(conversationId) { conversation -> conversation.withTavernAuthorNote(note) }
    }

    suspend fun authorizedContextTools(conversationId: Uuid) = withLoadedSession(conversationId) { session ->
        requestFactory.createContext(settingsStore.awaitLoaded(), session.state.value).tools
    }

    suspend fun saveContextMessage(conversationId: Uuid, messageId: Uuid, parts: List<UIMessagePart>, originalIndices: List<Int?>? = null, expectedMessage: UIMessage? = null) {
        val original = getConversation(conversationId)?.messageNodes
            ?.lastOrNull { it.currentMessage.id == messageId }?.currentMessage
            ?: throw NotFoundException("Message no longer exists")
        check(expectedMessage == null || original == expectedMessage) { "消息已发生变化，请重新打开编辑器" }
        editContextHistory(conversationId) { conversation ->
            val node = conversation.getMessageNodeByMessageId(messageId) ?: throw NotFoundException("Message no longer exists")
            check(node.currentMessage == original) { "Message changed while editing; reopen the editor" }
            conversation.upsertMessage(node.id, original.saveEditedParts(parts, originalIndices))
        }
    }

    internal suspend fun contextBranchId(conversationId: Uuid): String? =
        conversationRepo.activeBranchId(conversationId)

    internal suspend fun applyContextAdjustments(
        conversationId: Uuid,
        branchId: String?,
        expected: List<UIMessage>,
        changes: Map<CoreAdjustmentField, String>,
    ): Map<Uuid, UIMessage> {
        val byMessage = changes.filter { it.key.text != it.value }.entries.groupBy { it.key.messageId }
        val originals = expected.filter { it.id in byMessage }
        require(originals.isNotEmpty() && originals.size == byMessage.size) { "所选消息已变化，请重新选择" }
        return reviseContextBatch(conversationId, branchId, originals) { before ->
            val edits = byMessage.getValue(before.id).associate { it.key to it.value }
            before.saveEditedParts(before.adjustedParts(edits), originalIndices = null)
        }
    }

    internal suspend fun reviseContextOnPath(
        conversationId: Uuid,
        branchId: String?,
        expected: UIMessage,
        transform: (UIMessage) -> UIMessage,
    ): UIMessage = reviseContextBatch(conversationId, branchId, listOf(expected), transform).getValue(expected.id)

    /** Validate every selected version before the single history write. Preserve shared originals on sibling paths. */
    private suspend fun reviseContextBatch(
        conversationId: Uuid,
        branchId: String?,
        expected: List<UIMessage>,
        transform: (UIMessage) -> UIMessage,
    ): Map<Uuid, UIMessage> = withLoadedSession(conversationId, createIfMissing = false) { session ->
        val saved = mutableMapOf<Uuid, UIMessage>()
        session.changeBranch {
            val current = session.state.value
            val tree = conversationRepo.getConversationTree(conversationId)
            check(tree.branches.singleOrNull { it.active }?.id == branchId) { "会话已切换分支，请切回原分支或重新选择" }
            val originals = expected.associateBy { it.id }
            val nodes = current.messageNodes.filter { it.currentMessage.id in originals }
            check(nodes.size == originals.size && nodes.all { it.currentMessage == originals[it.currentMessage.id] }) {
                "所选消息已变化，请重新打开工作台"
            }
            val shared = if (tree.branches.size > 1) {
                val elsewhere = tree.copy(branches = tree.branches.filterNot { it.active }).reachableLinks()
                tree.links.filter { it.id in elsewhere }.mapTo(mutableSetOf()) { it.messageId }
            } else emptySet()
            val updatedNodes = current.messageNodes.map { node ->
                val before = originals[node.currentMessage.id] ?: return@map node
                val revised = transform(before)
                val fork = revised != before && before.id.toString() in shared
                val next = if (fork) revised.copy(id = Uuid.random()) else revised
                saved[before.id] = next
                if (fork) {
                    node.copy(messages = node.messages + next, selectIndex = node.messages.size)
                } else {
                    node.copy(messages = node.messages.toMutableList().apply { this[node.selectIndex] = next })
                }
            }
            val updated = conversationStore.prepareWrite()(current.copy(messageNodes = updatedNodes))
            conversationStore.write(current, updated)
            updated
        }
        saved
    }

    suspend fun restoreContextMessage(conversationId: Uuid, messageId: Uuid) {
        editContextHistory(conversationId) { conversation ->
            val node = conversation.getMessageNodeByMessageId(messageId) ?: throw NotFoundException("Message no longer exists")
            conversation.upsertMessage(node.id, node.currentMessage.restoreContextOriginal())
        }
    }

    suspend fun setContextExclusion(conversationId: Uuid, messageId: Uuid, partIndex: Int? = null, excluded: Boolean) {
        editContextHistory(conversationId) { conversation ->
            val node = conversation.getMessageNodeByMessageId(messageId) ?: throw NotFoundException("Message no longer exists")
            conversation.upsertMessage(node.id, node.currentMessage.withContextExclusion(partIndex, excluded))
        }
    }

    private suspend fun contextPositionAfterMessage(conversationId: Uuid, messageId: Uuid?): ContextInsertionPosition {
        if (messageId == null) return ContextInsertionPosition.Start
        val node = getConversation(conversationId)?.getMessageNodeByMessageId(messageId)
            ?: throw NotFoundException("Insertion position no longer exists")
        return ContextInsertionPosition.After(node.id)
    }

    suspend fun insertContextMessages(conversationId: Uuid, afterMessageId: Uuid?, messages: List<UIMessage>): List<Uuid> =
        insertContextMessages(conversationId, contextPositionAfterMessage(conversationId, afterMessageId), messages)

    suspend fun insertContextMessages(conversationId: Uuid, position: ContextInsertionPosition, messages: List<UIMessage>): List<Uuid> {
        val nodes = messages.map { message ->
            val inserted = if (message.getTools().isEmpty()) message else message.copy(
                parts = message.parts.map { if (it is UIMessagePart.Tool && !it.isExecuted) it.copy(approvalState = ToolApprovalState.Pending) else it },
                contextState = message.contextState.copy(manualToolExecution = true),
            )
            MessageNode.of(inserted)
        }
        editContextHistory(conversationId) { it.insertContextNodes(position, nodes) }
        return nodes.map { it.id }
    }

    /** Raw imports are already fresh, completed messages. Append a batch to the path shown in the preview. */
    internal suspend fun insertRawContext(
        expected: Conversation,
        branchId: String?,
        position: ContextInsertionPosition,
        messages: List<UIMessage>,
    ): List<Uuid> = withLoadedSession(expected.id, createIfMissing = expected.newConversation) { session ->
        require(messages.isNotEmpty() && messages.all { row -> row.getTools().all { it.isExecuted } }) {
            "请选择已配对的调用和结果"
        }
        val nodes = messages.map { MessageNode.of(it) }
        fun insert(current: Conversation): Conversation {
            check(current.assistantId == expected.assistantId && current.messageNodes == expected.messageNodes) {
                "插入路径已变化，请重新选择位置"
            }
            return current.insertContextNodes(position, nodes)
        }
        if (!session.existsInDatabase) {
            check(expected.newConversation && branchId == null && session.getJob()?.isActive != true) { "当前会话已变化" }
            session.update(::insert)
            session.flush()
        } else session.changeBranch {
            val current = session.state.value
            check(conversationRepo.activeBranchId(expected.id) == branchId) { "会话已切换分支，请重新打开导入" }
            val updated = conversationStore.prepareWrite()(insert(current))
            conversationStore.write(current, updated)
            updated
        }
        nodes.map { it.id }
    }

    /** mode: original, text (one per source), merged (one explicit user message). */
    suspend fun copyContextMessages(sourceId: Uuid, messageIds: Set<Uuid>, targetId: Uuid, afterMessageId: Uuid?, mode: String): List<Uuid> =
        copyContextMessages(sourceId, messageIds, targetId, contextPositionAfterMessage(targetId, afterMessageId), mode)

    suspend fun copyContextMessages(
        sourceId: Uuid,
        messageIds: Set<Uuid>,
        targetId: Uuid,
        position: ContextInsertionPosition,
        mode: String,
        sourceBranchId: String? = null,
    ): List<Uuid> {
        require(sourceId != targetId) { "Select another conversation as the copy destination" }
        val source = (if (sourceBranchId == null) getConversation(sourceId)
        else conversationRepo.getBranchConversation(sourceId, sourceBranchId))
            ?: throw NotFoundException("Source conversation or branch not found")
        val activeBranch = conversationRepo.getConversationTree(targetId).branches.firstOrNull { it.active }
        return saveContextCopy(targetId, activeBranch?.id, position, source.prepareContextCopy(messageIds, mode))
    }

    internal suspend fun saveContextCopy(
        targetId: Uuid,
        targetBranchId: String?,
        position: ContextInsertionPosition,
        content: ContextCopyContent,
        localCopy: LocalContextCopy? = null,
    ): List<Uuid> {
        require(content.messages.isNotEmpty()) { "没有可复制的内容" }
        return withLoadedSession(targetId, createIfMissing = false) { session ->
            var copies = emptyList<MessageNode>()
            session.changeBranch {
                val prepare = conversationStore.prepareWrite()
                val target = if (localCopy != null) {
                    check(conversationRepo.activeBranchId(targetId) == targetBranchId) {
                        "当前分支已变化，请取消预览并重新选择"
                    }
                    val current = session.state.value
                    val source = if (localCopy.sourceBranchId == null) current
                    else conversationRepo.getBranchConversation(targetId, localCopy.sourceBranchId)
                    localCopy.validate(current, source)
                    current
                } else if (targetBranchId == null) session.state.value else
                    checkNotNull(conversationRepo.getBranchConversation(targetId, targetBranchId)) { "目标分支已删除" }
                target.insertContextNodes(position, emptyList())
                withContextCopies(content) { nodes ->
                    copies = nodes
                    conversationRepo.insertContextCopy(targetId, targetBranchId, position, nodes, prepare)
                }
            }
            copies.map { it.id }
        }
    }

    // Lock both sessions in ID order, even for two simultaneous transfers in opposite directions.
    internal suspend fun moveContextMessages(
        sourceId: Uuid,
        sourceBranchId: String?,
        selected: Set<Uuid>,
        targetId: Uuid,
        targetBranchId: String?,
        position: ContextInsertionPosition,
    ): Pair<String, List<Uuid>> {
        require(sourceId != targetId)
        val (firstId, secondId) = listOf(sourceId, targetId).sortedBy { it.toString() }
        return withLoadedSession(firstId, createIfMissing = false) { first ->
            withLoadedSession(secondId, createIfMissing = false) { second ->
                lateinit var result: ConversationRepository.MovedContext
                var inserted = emptyList<Uuid>()
                first.changeBranch {
                    second.changeBranch {
                        val source = checkNotNull(
                            if (sourceBranchId == null) getConversation(sourceId)
                            else conversationRepo.getBranchConversation(sourceId, sourceBranchId)
                        ) { "来源会话或分支已删除" }
                        val content = source.prepareContextCopy(selected, "original")
                        val represented = content.messages.flatMap { it.contextState.sources }.map { Uuid.parse(it.messageId) }.toSet()
                        require(content.omittedToolItems == 0 && represented == selected) {
                            "请成组选择已完成的工具调用和结果，或改为复制。原消息未移动。"
                        }
                        val prepare = conversationStore.prepareWrite()
                        result = withContextCopies(content) { nodes ->
                            inserted = nodes.map { it.id }
                            conversationRepo.moveContextNodes(
                                sourceId, sourceBranchId, selected, targetId, targetBranchId, position, nodes, prepare,
                            )
                        }
                        if (secondId == sourceId) result.source else result.target
                    }
                    if (firstId == sourceId) result.source else result.target
                }
                result.originalBranch to inserted
            }
        }
    }

    private suspend fun <T> withContextCopies(content: ContextCopyContent, write: suspend (List<MessageNode>) -> T): T {
        val clonedFiles = mutableMapOf<String, String>()
        var committed = false
        try {
            val nodes = withContext(Dispatchers.IO) {
                content.materialize { path ->
                    clonedFiles.getOrPut(path) {
                        copyChatFile(path).also { check(it != path) { "复制附件失败，原消息仍在来源会话" } }
                    }
                }.map { MessageNode.of(it) }
            }
            return write(nodes).also { committed = true }
        } finally {
            if (!committed && clonedFiles.isNotEmpty()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    filesManager.deleteChatFiles(clonedFiles.values.map { it.toUri() })
                }
            }
        }
    }

    /** Explicit tool-only action. A new attempt is persisted; no model request is made. */
    fun rerunContextTool(conversationId: Uuid, messageId: Uuid, partIndex: Int, confirmedSideEffects: Boolean) {
        require(confirmedSideEffects) { "Explicit confirmation is required because tool replay may have external side effects" }
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            check(session.getJob()?.isActive != true) { "Conversation is busy" }
            session.inbox.pause()
            val job = launchGenerationJob(conversationId) {
                try {
                    ensureInitialized(session)
                    val node = session.state.value.getMessageNodeByMessageId(messageId) ?: error("Message no longer exists")
                    val original = node.currentMessage
                    check(original.id == messageId) { "Tool call is no longer on the selected conversation path" }
                    val tool = original.parts.getOrNull(partIndex) as? UIMessagePart.Tool ?: error("Tool call no longer exists")
                    val definitions = authorizedContextTools(conversationId)
                    val args = validateToolEdit(tool, definitions)
                    val running = tool.copy(startedAt = kotlin.time.Clock.System.now(), finishedAt = null)
                    val prior = ToolRunRecord(tool = tool, status = "previous")
                    val beforeRun = original.saveContextEdit(original.parts).copy(contextState = original.contextState.copy(
                        originalParts = original.contextState.originalParts ?: original.parts,
                        toolRuns = original.contextState.toolRuns + prior + ToolRunRecord(tool = running, status = "running"),
                    ))
                    session.update { it.upsertMessage(node.id, beforeRun) }
                    session.flush()
                    var failed = false
                    val output = try {
                        definitions.single { it.name == tool.toolName }.execute(args).ifEmpty { listOf(UIMessagePart.Text("(no output)")) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        failed = true
                        listOf(UIMessagePart.Text("Tool execution failed: ${e.javaClass.simpleName}: ${e.message}"))
                    }
                    val completed = running.copy(output = output, approvalState = ToolApprovalState.Approved, finishedAt = kotlin.time.Clock.System.now())
                    session.update { current ->
                        val latest = current.getMessageNodeByMessageId(messageId)?.currentMessage ?: return@update current
                        current.upsertMessage(node.id, latest.copy(
                            parts = latest.parts.toMutableList().also { it[partIndex] = completed },
                            contextState = latest.contextState.copy(toolRuns = latest.contextState.toolRuns.dropLast(1) + ToolRunRecord(tool = completed, status = if (failed) "failed" else "completed")),
                        ))
                    }
                    session.flush()
                } catch (e: Exception) {
                    withContext(NonCancellable) {
                        session.update { current ->
                            val node = current.getMessageNodeByMessageId(messageId) ?: return@update current
                            val latest = node.currentMessage
                            val runs = latest.contextState.toolRuns
                            if (runs.lastOrNull()?.status != "running") current else current.upsertMessage(node.id, latest.copy(
                                contextState = latest.contextState.copy(toolRuns = runs.dropLast(1) + runs.last().copy(status = if (e is CancellationException) "interrupted" else "failed")),
                            ))
                        }
                        session.flush()
                    }
                    if (e !is CancellationException) addError(e, conversationId)
                    throw e
                }
            }
            session.setJob(job)
        }
    }

    /** Starts the real build pipeline and pauses at its serialized first request until gate.confirm(). */
    suspend fun saveMessageForPreview(conversationId: Uuid, parts: List<UIMessagePart>): RequestReviewGate {
        require(!parts.isEmptyInputMessage()) { "Message is empty" }
        val settings = settingsStore.awaitLoaded()
        val conversation = withLoadedSession(conversationId) { it.state.value }
        val message = prepareUserMessage(settings.getStoredAssistantOf(conversation), parts)
        insertContextMessages(conversationId, conversation.currentMessages.lastOrNull()?.id, listOf(message))
        return previewContextRequest(conversationId, message.id, continueAfter = true)
    }

    internal suspend fun prepareUserMessage(assistant: Assistant, parts: List<UIMessagePart>): UIMessage {
        val message = UIMessage(role = MessageRole.USER, parts = parts.replaceUserRegexes(assistant))
        val profile = assistant.tavernProfile ?: return message
        return TavernPromptCompiler.transformStoredMessage(profile, message)
    }

    fun previewContextRequest(
        conversationId: Uuid,
        messageId: Uuid,
        partIndex: Int? = null,
        continueAfter: Boolean = false,
        selection: ContextSelection = ContextSelection(),
        newVariant: Boolean = false,
        reviewBeforeSend: Boolean = true,
        branchOnConfirm: Boolean = false,
    ): RequestReviewGate {
        require(!branchOnConfirm || reviewBeforeSend)
        val gate = RequestReviewGate()
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            check(session.getJob()?.isActive != true) { "Conversation is busy" }
            if (!branchOnConfirm) session.inbox.pause()
            val job = launchGenerationJob(conversationId) {
                val owner = checkNotNull(currentCoroutineContext()[Job])
                var responseId = Uuid.random()
                val runId = Uuid.random()
                var capturedReply: UIMessage? = null
                var branchCommitted = false
                var finishStatus = "interrupted"
                try {
                    ensureInitialized(session)
                    session.flush()
                    val source = session.state.value
                    val sourceIncarnation = session.incarnation
                    val anchorIndex = source.messageNodes.indexOfFirst { it.currentMessage.id == messageId }
                    require(anchorIndex >= 0) { "Breakpoint no longer exists" }
                    val anchor = source.messageNodes[anchorIndex]
                    val original = anchor.currentMessage
                    val history = contextAtBreakpoint(source.currentMessages, messageId, partIndex, continueAfter, selection)
                    val historyIds = history.mapTo(HashSet()) { it.id.toString() }
                    val requestSelection = selection.copy(messageOrder = selection.messageOrder.filter { it in historyIds })
                    val replace = original.role == MessageRole.ASSISTANT
                    val prefixParts = if (replace) history.lastOrNull()?.takeIf { it.id == messageId }?.parts.orEmpty() else emptyList()
                    if (replace && !newVariant && !branchOnConfirm) responseId = messageId
                    val replyNodeId = if (replace) anchor.id else Uuid.random()
                    val replyState = if (replace) {
                        val state = original.contextState
                        state.copy(
                            originalParts = if (branchOnConfirm) null else state.originalParts ?: original.parts,
                            excludedParts = state.excludedParts.filterTo(mutableSetOf()) { it < prefixParts.size },
                            invalidOpaqueParts = state.invalidOpaqueParts.filterTo(mutableSetOf()) { it < prefixParts.size },
                            toolRuns = if (branchOnConfirm) emptyList() else state.toolRuns,
                            manualToolExecution = true,
                            requestSelection = requestSelection,
                        )
                    } else {
                        ContextMessageState(manualToolExecution = true, requestSelection = requestSelection)
                    }
                    var expectedNodes = source.messageNodes
                    var wroteReply = false
                    if (branchOnConfirm) {
                        gate.onMainApproved = {
                            val committed = session.changeBranch(owner = owner) {
                                check(session.incarnation == sourceIncarnation && session.state.value.messageNodes == expectedNodes) {
                                    "History changed after the preview was prepared"
                                }
                                val revise: ((UIMessage) -> UIMessage)? = if (replace) {
                                    { message -> message.copy(
                                        id = responseId,
                                        parts = prefixParts,
                                        annotations = emptyList(),
                                        finishedAt = null,
                                        usage = null,
                                        lastUsage = null,
                                        generationTimeMs = null,
                                        stepCount = null,
                                        translation = null,
                                        contextState = replyState,
                                    ) }
                                } else null
                                conversationRepo.createConversationBranch(conversationId, messageId, revise)
                            }
                            expectedNodes = committed.messageNodes
                            branchCommitted = true
                            session.inbox.pause()
                        }
                    }
                    fun applyPreview(message: UIMessage) {
                        if (branchOnConfirm && !branchCommitted) return
                        val generated = message.copy(id = responseId, parts = prefixParts + message.parts, contextState = replyState)
                        val updated = session.update { latest ->
                            if (!wroteReply) {
                                check(latest.messageNodes == expectedNodes) { "History changed after the preview was prepared" }
                            }
                            if (replace || wroteReply) {
                                latest.upsertMessage(replyNodeId, generated)
                            } else {
                                latest.copy(messageNodes = latest.messageNodes.take(anchorIndex + 1) +
                                    MessageNode(replyNodeId, listOf(generated)) + latest.messageNodes.drop(anchorIndex + 1))
                            }
                        }
                        wroteReply = true
                        capturedReply = updated.getMessageNodeByMessageId(responseId)?.currentMessage
                        session.replyMessageId.value = responseId
                    }
                    val turn = requestFactory.createContext(settingsStore.awaitLoaded(), source)
                    val (request, hooks) = requestFactory.createAgent(
                        turn, history, session.processingStatus,
                        selection = requestSelection, reviewGate = gate.takeIf { reviewBeforeSend }, resumeLastMessage = false,
                        responseMessageId = responseId, approveNewTools = true,
                        runId = runId,
                        onInterruptedPreview = ::applyPreview,
                        tavernGenerationType = when {
                            prefixParts.isNotEmpty() -> "continue"
                            replace && newVariant -> "swipe"
                            replace -> "regenerate"
                            else -> "normal"
                        },
                    )
                    withContext(Dispatchers.IO) {
                        runAgent(request, hooks).collect { event ->
                            when (event) {
                                is AgentEvent.MessageUpdated -> applyPreview(event.message)
                                is AgentEvent.Finished -> {
                                    finishStatus = if (event.reason is AgentFinishReason.AwaitingApproval) "awaiting_tool_approval" else "completed"
                                }
                                is AgentEvent.Retrying -> logRetry(event.attempt)
                            }
                        }
                    }
                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    finishStatus = if (e is CancellationException) "cancelled" else "failed"
                    if (e is CancellationException) throw e
                    gate.fail(e.message ?: e.javaClass.simpleName)
                    addError(e, conversationId)
                    // A failed draft should not trigger normal generation completion work.
                    if (branchOnConfirm && !branchCommitted) {
                        throw CancellationException("Branch preview ended before dispatch").apply { initCause(e) }
                    }
                } finally {
                    withContext(NonCancellable) {
                        contextRequestStore.finish(runId, conversationId, finishStatus, capturedReply)
                        session.processingStatus.value = null
                        if (capturedReply != null) {
                            session.update { current ->
                                val node = current.getMessageNodeByMessageId(responseId) ?: return@update current
                                val reply = node.messages.first { it.id == responseId }.finishReasoning()
                                current.upsertMessage(node.id, reply).copy(updateAt = Instant.now())
                            }
                            session.flush()
                        }
                    }
                }
            }
            gate.cancelRun = { job.cancel() }
            session.setJob(job)
        }
        return gate
    }

    /** Save a revised human answer at a tool boundary on its own branch. */
    internal suspend fun reanswerAskUser(
        conversationId: Uuid,
        messageId: Uuid,
        partIndex: Int,
        expected: UIMessagePart.Tool,
        answer: ToolApprovalState.Answered,
    ): UIMessage = withLoadedSession(conversationId, createIfMissing = false) { session ->
        session.changeBranch {
            conversationRepo.createConversationBranch(conversationId, messageId) { original ->
                val tool = original.parts.getOrNull(partIndex) as? UIMessagePart.Tool ?: error("Question no longer exists")
                check(tool == expected && expected.toolName == ASK_USER_TOOL_NAME) { "Question changed while editing" }
                val questions = tool.askUserQuestions()
                val values = parseAskUserAnswers(answer.answer).orEmpty()
                require(questions.isNotEmpty() && questions.size == values.size && questions.all { !values[it.id].isNullOrBlank() }) {
                    "Answer each question before saving"
                }
                val revised = tool.copy(
                    approvalState = answer,
                    output = listOf(UIMessagePart.Text(answer.answer)),
                    startedAt = null,
                    finishedAt = null,
                )
                val end = original.parts.toolStepIndices(partIndex).last() + 1
                val parts = original.parts.take(end).toMutableList().also { it[partIndex] = revised }
                original.copy(
                    id = Uuid.random(),
                    parts = parts,
                    annotations = emptyList(),
                    finishedAt = null,
                    usage = null,
                    generationTimeMs = null,
                    lastUsage = null,
                    stepCount = null,
                    translation = null,
                    contextState = original.contextState.copy(
                        originalParts = null,
                        excluded = false,
                        excludedParts = original.contextState.excludedParts.filterTo(mutableSetOf()) { it < end && it != partIndex },
                        invalidOpaqueParts = original.contextState.invalidOpaqueParts.filterTo(mutableSetOf()) { it < end },
                        sources = original.contextState.sources + ContextSource(
                            conversationId.toString(), messageId.toString(), partIndex, description = "Reanswered ask_user",
                        ),
                        toolRuns = emptyList(),
                        manualToolExecution = true,
                        requestSelection = null,
                    ),
                )
            }
        }.currentMessages.last()
    }

    suspend fun createConversationBranch(conversationId: Uuid, messageId: Uuid): Conversation =
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            session.changeBranch { conversationRepo.createConversationBranch(conversationId, messageId) }
        }

    suspend fun switchConversationBranch(conversationId: Uuid, branchId: String): Conversation =
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            session.changeBranch { conversationRepo.switchConversationBranch(conversationId, branchId) }
        }

    suspend fun revealBranchNode(conversationId: Uuid, nodeId: Uuid): Conversation =
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            val current = session.state.value
            if (current.messageNodes.any { it.id == nodeId }) return@withLoadedSession current
            val tree = conversationRepo.getConversationTree(conversationId)
            val branch = tree.branchForNode(nodeId.toString()) ?: return@withLoadedSession current
            session.changeBranch { conversationRepo.switchConversationBranch(conversationId, branch.id) }
        }

    suspend fun revealBranchMessage(conversationId: Uuid, nodeId: Uuid, messageId: Uuid): Conversation =
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            val current = session.state.value
            if (current.messageNodes.any { it.id == nodeId && it.currentMessage.id == messageId }) {
                return@withLoadedSession current
            }
            session.changeBranch {
                val branch = conversationRepo.getConversationTree(conversationId)
                    .branchForMessage(nodeId.toString(), messageId.toString())
                    ?: throw NotFoundException("This reply version is not selected on a saved path")
                conversationRepo.switchConversationBranch(conversationId, branch.id)
            }
        }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val source = withLoadedSession(conversationId) { it.state.value }
        val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
        val fork = source.fork(messageId, existingTitles, copyFile = ::copyChatFile)
            ?: throw NotFoundException("Message not found")
        // 新会话直接落库，打开时再从数据库加载
        val forkConversation = conversationStore.prepareWrite()(fork)
        conversationRepo.insertConversation(forkConversation)
        memoryConsolidationScheduler.onConversationForked(forkConversation)
        return forkConversation
    }

    private fun copyChatFile(url: String): String =
        filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        editContextHistory(conversationId) { conversation ->
            val targetNode = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")
            if (selectIndex !in targetNode.messages.indices) {
                throw BadRequestException("Invalid selectIndex")
            }
            if (targetNode.selectIndex == selectIndex) return@editContextHistory conversation
            conversation.selectBranch(nodeId, selectIndex)
        }
    }

    // 收藏记录在单独的表里，节点上的标记只用于显示，不需要落库
    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean) {
        val session = sessionManager.get(conversationId)?.takeIf { it.isInitialized } ?: return
        session.updateMetadata(transform = { it.withNodeFavorite(nodeId, favorite) }, persist = {})
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        editContextHistory(conversationId) { conversation ->
            conversation.deleteMessage(messageId)
                ?: if (failIfMissing) throw NotFoundException("Message not found") else conversation
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    // 不清理会话缓存
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val jobs = synchronized(session) {
            session.inbox.pause()
            session.cancelJobs()
        }
        if (jobs.isEmpty()) return
        jobs.forEach { it.join() }
        if (session.isInitialized) finishInterruptedPendingTools(session)
    }
}

// 一批工具按顺序执行，最后一个有了结果就是都执行完了；模型开始回复后末尾是新内容，不再成立
private fun UIMessage.endsWithExecutedTool(): Boolean =
    (parts.lastOrNull() as? UIMessagePart.Tool)?.isExecuted == true

internal fun UIMessage.saveEditedParts(parts: List<UIMessagePart>, originalIndices: List<Int?>?): UIMessage {
    val originalTools = getTools()
    var changedCall = false
    val edited = parts.map { part ->
        if (part !is UIMessagePart.Tool) return@map part
        val previous = originalTools.find { it.toolCallId == part.toolCallId && it.toolBatchId == part.toolBatchId }
        if (previous == null || previous.toolName != part.toolName || previous.input != part.input ||
            (previous.isExecuted && !part.isExecuted)
        ) {
            changedCall = true
            part.copy(approvalState = ToolApprovalState.Pending)
        } else part
    }
    val saved = if (originalIndices == null) saveContextEdit(edited) else saveContextEdit(edited, originalIndices)
    return if (changedCall) saved.copy(contextState = saved.contextState.copy(manualToolExecution = true)) else saved
}

internal fun UIMessage.withContextExclusion(partIndex: Int?, excluded: Boolean): UIMessage {
    val state = contextState
    val updated = if (partIndex == null) state.copy(excluded = excluded) else {
        require(partIndex in parts.indices)
        state.copy(excludedParts = if (excluded) state.excludedParts + partIndex else state.excludedParts - partIndex)
    }
    return copy(contextState = updated)
}
