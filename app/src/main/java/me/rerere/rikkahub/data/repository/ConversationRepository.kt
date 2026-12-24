package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.core.net.toUri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.data.ai.tools.local.savedAskUserAnswers
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ContextRequestSummary
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.ContextConversationSort
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.computePreview
import me.rerere.rikkahub.data.model.conversationPreview
import me.rerere.rikkahub.data.model.insertContextNodes
import me.rerere.rikkahub.data.tavern.TavernChatArchive
import me.rerere.rikkahub.data.tavern.TavernProjectRequests
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.decodeSqliteJson
import me.rerere.rikkahub.utils.decodeSqliteJsonOrNull
import me.rerere.rikkahub.utils.encodeSqliteJson
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val appScope: AppScope,
) {
    private val rebuildIndexMutex = Mutex()
    private val branchDAO get() = database.conversationBranchDao()

    companion object {
        private const val TAG = "ConversationRepository"
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl)) ||
            database.contextRequestDao().hasResponseFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun getTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    fun contextConversations(assistantId: Uuid?, query: String, sort: ContextConversationSort, excludeId: Uuid?): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(pageSize = PAGE_SIZE, initialLoadSize = INITIAL_LOAD_SIZE, enablePlaceholders = false),
        pagingSourceFactory = {
            val escaped = query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            conversationDAO.contextConversations(assistantId?.toString(), "%$escaped%", sort.name, excludeId?.toString())
        },
    ).flow.map { page -> page.map(::conversationSummaryToConversation) }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    /** 不分助手、不分文件夹的全部会话，IM 模式的会话列表用 */
    fun getAllConversationsPaging(
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getAllPaging(sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME)
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getUnfiledConversationsOfAssistantPaging(
                assistantId = assistantId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(
        folderId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfFolderPaging(
                folderId = folderId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? = database.withTransaction {
        val entity = conversationDAO.getConversationById(uuid.toString()) ?: return@withTransaction null
        conversationEntityToConversation(entity, loadMessageNodes(entity.id))
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

    suspend fun insertConversation(conversation: Conversation) {
        indexedTransaction {
            conversationDAO.insert(conversationToConversationEntity(conversation))
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
            writeIndex { messageFtsManager.appendNodes(conversation.id.toString(), conversation.messageNodes) }
        }
    }

    internal suspend fun readTavernArchive(conversationId: Uuid): TavernChatArchive = database.withTransaction {
        loadTavernArchive(conversationId)
    }

    internal suspend fun readTavernProjectArchive(conversationId: Uuid): Pair<TavernChatArchive, TavernProjectRequests> =
        database.withTransaction {
            val archive = loadTavernArchive(conversationId)
            archive to TavernProjectRequests.capture(database.contextRequestDao(), archive)
        }

    private suspend fun loadTavernArchive(conversationId: Uuid): TavernChatArchive {
        val id = conversationId.toString()
        val entity = checkNotNull(conversationDAO.getConversationById(id)) { "Chat is not saved." }
        val tree = ConversationTree(branchDAO.links(id), branchDAO.branches(id))
        val nodes = if (tree.branches.isEmpty()) {
            loadMessageNodes(id)
        } else {
            messageNodeDAO.getIds(id).chunked(64)
                .flatMap { ids -> messageNodeDAO.getByIds(ids) }
                .sortedBy { it.nodeIndex }
                .map { it.toModel(emptySet()) }
        }
        return TavernChatArchive.of(conversationEntityToConversation(entity, nodes), tree)
    }

    internal suspend fun insertTavernArchive(
        conversation: Conversation,
        tree: ConversationTree,
        requests: TavernProjectRequests.Restore? = null,
    ) {
        indexedTransaction {
            insertConversation(conversation)
            branchDAO.insertLinks(tree.links)
            branchDAO.insertBranches(tree.branches)
            tree.branches.firstOrNull { it.active }?.let { updateImportedPreview(conversation, tree.links, it.tipId) }
            requests?.insert(database.contextRequestDao(), conversation.id)
        }
    }

    suspend fun updateConversation(conversation: Conversation, previous: Conversation? = null) {
        indexedTransaction {
            val id = conversation.id.toString()
            val old = previous ?: getConversationById(conversation.id)
            val oldNodes = old?.messageNodes.orEmpty()
            val nodes = conversation.messageNodes
            // The common append/edit path keeps every node in place. Index only structural changes.
            val aligned = oldNodes.size <= nodes.size && oldNodes.indices.all { oldNodes[it].id == nodes[it].id }
            val indexed = if (aligned) null else oldNodes.withIndex().associateBy { it.value.id }
            val active = branchDAO.active(id)
            val entity = conversationToConversationEntity(conversation)
            if (old == null || old.updateAt != conversation.updateAt || conversationToConversationEntity(old) != entity) {
                conversationDAO.update(entity)
            }

            val writes = mutableListOf<MessageNodeEntity>()
            val indexWrites = mutableListOf<MessageNode>()
            val indexRemovals = mutableSetOf<String>()
            nodes.forEachIndexed { position, node ->
                val oldPosition = if (aligned) position else indexed?.get(node.id)?.index
                val before = oldPosition?.let(oldNodes::getOrNull)
                if (before === node && oldPosition == position) return@forEachIndexed
                val messagesDiffer = before?.messages != node.messages
                val selectionChanged = before?.selectIndex != node.selectIndex
                val encoded = if (messagesDiffer || selectionChanged) JsonInstant.encodeToString(node.messages) else null
                val safeMessages = encoded?.replaceLoneSurrogates()
                // A reloaded node already contains the durable representation.
                val changedMessages = messagesDiffer && (before == null || safeMessages === encoded ||
                    safeMessages != encodeSqliteJson(before.messages))
                if (safeMessages != null && (changedMessages || selectionChanged)) {
                    writes.add(node.toEntity(id, position, safeMessages))
                } else if (active == null && before != null && oldPosition != position) {
                    messageNodeDAO.updatePosition(node.id.toString(), position)
                }
                if (changedMessages) {
                    indexWrites.add(node)
                    if (before != null) indexRemovals.add(node.id.toString())
                }
            }
            if (writes.isNotEmpty()) messageNodeDAO.insertAll(writes)

            val removed = when {
                oldNodes === nodes -> emptyList()
                active == null && aligned -> emptyList()
                active == null -> {
                    val currentIds = nodes.mapTo(HashSet()) { it.id }
                    oldNodes.filter { it.id !in currentIds }.map { it.id.toString() }
                }
                aligned && updateBranchTail(active, oldNodes, nodes) -> emptyList()
                else -> updateBranchPath(active, nodes)
            }
            removed.chunked(400).forEach { messageNodeDAO.deleteByIds(it) }
            if (removed.isNotEmpty()) deleteNodeFavorites(conversation.id, removed.map { Uuid.parse(it) })
            indexRemovals.addAll(removed)
            if (indexWrites.isNotEmpty() || indexRemovals.isNotEmpty()) {
                writeIndex { messageFtsManager.replaceNodes(id, indexRemovals, indexWrites) }
            }
        }
    }

    suspend fun getConversationTree(conversationId: Uuid): ConversationTree = database.withTransaction {
        val id = conversationId.toString()
        ConversationTree(branchDAO.links(id), branchDAO.branches(id))
    }

    internal suspend fun getConversationQuestions(conversationId: Uuid): List<ConversationQuestion> =
        database.withTransaction {
            val id = conversationId.toString()
            val tree = getConversationTree(conversationId)
            val preferred = tree.preferredBranchesByPath()
            val byVersion = tree.links.asSequence()
                .mapNotNull { link -> preferred[link.id]?.let { branch -> link.messageId to branch } }
                .sortedByDescending { it.second.active }
                .distinctBy { it.first }
                .toMap()
            val branchNumbers = tree.branches.mapIndexed { index, branch -> branch.id to index + 1 }.toMap()
            val isLinear = tree.branches.isEmpty()
            val questions = mutableListOf<ConversationQuestion>()
            val candidates = messageNodeDAO.findToolNodeIds(id, JsonInstant.encodeToString(ASK_USER_TOOL_NAME))
            for (chunk in candidates.chunked(64)) {
                for (entity in messageNodeDAO.getByIds(chunk)) {
                    val node = entity.toModel(emptySet())
                    for (message in node.messages) {
                        val branch = byVersion[message.id.toString()]
                        message.parts.forEachIndexed { index, part ->
                            if (part is UIMessagePart.Tool && part.toolName == ASK_USER_TOOL_NAME) {
                                val answers = part.savedAskUserAnswers()
                                part.askUserQuestions().forEach { question ->
                                    questions.add(ConversationQuestion(
                                        node.id, message.id, index, question, answers[question.id], message.createdAt,
                                        branch?.let { branchNumbers[it.id] }, branch?.active == true || isLinear && node.currentMessage.id == message.id,
                                    ))
                                }
                            }
                        }
                    }
                }
            }
            questions.sortedWith(compareByDescending<ConversationQuestion> { it.createdAt }.thenBy { it.partIndex })
        }

    suspend fun createConversationBranch(
        conversationId: Uuid,
        messageId: Uuid,
        reviseMessage: ((UIMessage) -> UIMessage)? = null,
    ): Conversation =
        indexedTransaction {
            val conversation = checkNotNull(getConversationById(conversationId))
            val nodeIndex = conversation.messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
            require(nodeIndex >= 0) { "Message not found in the active branch" }
            val id = conversationId.toString()
            val selected = conversation.messageNodes[nodeIndex]
            val original = selected.messages.first { it.id == messageId }
            val version = if (reviseMessage == null) {
                original
            } else {
                require(selected.currentMessage.id == messageId) { "Message version changed" }
                reviseMessage(original).also { revised ->
                    require(selected.messages.none { it.id == revised.id })
                    val node = selected.copy(messages = selected.messages + revised)
                    require(!revised.hasBase64Part())
                    messageNodeDAO.insertAll(listOf(node.toEntity(id, nodeIndex)))
                    writeIndex { messageFtsManager.appendNodes(id, listOf(node.copy(messages = listOf(revised), selectIndex = 0))) }
                }
            }
            val previous = branchDAO.active(id) ?: seedBranch(id, conversation.messageNodes)
            val prefix = branchDAO.path(previous.tipId).take(nodeIndex + 1)
            val tip = prefix.last()
            val selectedTip = if (tip.messageId == version.id.toString()) {
                tip
            } else {
                pathLink(id, tip.parentId, selected.id.toString(), version).also {
                    branchDAO.insertLinks(listOf(it))
                }
            }
            branchDAO.update(previous.copy(active = false))
            branchDAO.insertBranches(listOf(ConversationBranchEntity(Uuid.random().toString(), id, selectedTip.id, true)))
            conversationDAO.updateChatSuggestions(id, "[]")
            refreshBranchPreview(conversationId)
        }

    suspend fun switchConversationBranch(conversationId: Uuid, branchId: String): Conversation =
        database.withTransaction {
            val id = conversationId.toString()
            val branches = branchDAO.branches(id)
            val selected = branches.firstOrNull { it.id == branchId } ?: error("Branch not found")
            if (!selected.active) {
                branches.firstOrNull { it.active }?.let { branchDAO.update(it.copy(active = false)) }
                branchDAO.update(selected.copy(active = true))
                conversationDAO.updateChatSuggestions(id, "[]")
            }
            refreshBranchPreview(conversationId)
        }

    // Imports already contain every version. Avoid reading and decoding a whole deep tree again.
    private suspend fun updateImportedPreview(
        conversation: Conversation,
        links: List<ConversationPathEntity>,
        tipId: String?,
    ) {
        val byId = links.associateBy { it.id }
        val nodes = conversation.messageNodes.associateBy { it.id.toString() }
        val messages = generateSequence(byId[tipId]) { byId[it.parentId] }.take(links.size).mapNotNull { link ->
            nodes[link.nodeId]?.messages?.find { it.id.toString() == link.messageId }
        }
        conversationDAO.updatePreview(conversation.id.toString(), conversationPreview(messages).replaceLoneSurrogates())
    }

    private suspend fun refreshBranchPreview(conversationId: Uuid): Conversation {
        val conversation = checkNotNull(getConversationById(conversationId))
        val preview = conversation.computePreview().replaceLoneSurrogates()
        if (preview != conversation.preview) conversationDAO.updatePreview(conversationId.toString(), preview)
        return conversation.copy(preview = preview)
    }

    suspend fun getBranchConversation(conversationId: Uuid, branchId: String): Conversation? =
        database.withTransaction {
            val entity = conversationDAO.getConversationById(conversationId.toString()) ?: return@withTransaction null
            val branch = branchDAO.branches(entity.id).firstOrNull { it.id == branchId } ?: return@withTransaction null
            conversationEntityToConversation(entity, loadPathNodes(entity.id, branch.tipId))
        }

    internal suspend fun insertContextCopy(
        conversationId: Uuid,
        branchId: String?,
        position: ContextInsertionPosition,
        nodes: List<MessageNode>,
        prepare: (Conversation) -> Conversation,
    ): Conversation = indexedTransaction {
        val previous = if (branchId != null) {
            switchConversationBranch(conversationId, branchId)
        } else {
            check(branchDAO.active(conversationId.toString()) == null) { "目标会话的分支已变化，请重新选择" }
            checkNotNull(getConversationById(conversationId)) { "目标会话已删除" }
        }
        val updated = prepare(previous.insertContextNodes(position, nodes))
        updateConversation(updated, previous)
        updated
    }

    internal data class MovedContext(val source: Conversation, val target: Conversation, val originalBranch: String)

    /** Both paths advance in one transaction. The old source tip stays reachable, including its files and versions. */
    internal suspend fun moveContextNodes(
        sourceId: Uuid,
        sourceBranch: String?,
        selected: Set<Uuid>,
        targetId: Uuid,
        targetBranch: String?,
        position: ContextInsertionPosition,
        nodes: List<MessageNode>,
        prepare: (Conversation) -> Conversation,
    ): MovedContext = indexedTransaction {
        val id = sourceId.toString()
        val source = if (sourceBranch != null) {
            switchConversationBranch(sourceId, sourceBranch)
        } else {
            check(branchDAO.active(id) == null) { "来源分支已变化，请重新选择" }
            checkNotNull(getConversationById(sourceId)) { "来源会话已删除" }
        }
        val remaining = source.messageNodes.filterNot { it.currentMessage.id in selected }
        require(selected.isNotEmpty() && source.messageNodes.size - remaining.size == selected.size) { "来源消息已变化" }
        val original = branchDAO.active(id) ?: seedBranch(id, source.messageNodes)
        branchDAO.update(original.copy(active = false))
        branchDAO.insertBranches(listOf(original.copy(id = Uuid.random().toString(), active = true)))
        val changed = prepare(source.copy(messageNodes = remaining, chatSuggestions = emptyList(), updateAt = Instant.now()))
        updateConversation(changed, source)
        val target = insertContextCopy(targetId, targetBranch, position, nodes, prepare)
        MovedContext(changed.copy(preview = changed.computePreview()), target, original.id)
    }

    internal suspend fun compareBranches(conversationId: Uuid, firstId: String, secondId: String): BranchComparison =
        database.withTransaction {
            require(firstId != secondId)
            val first = checkNotNull(getBranchConversation(conversationId, firstId))
            val second = checkNotNull(getBranchConversation(conversationId, secondId))
            val shared = first.currentMessages.mapTo(hashSetOf()) { it.id }
                .intersect(second.currentMessages.mapTo(hashSetOf()) { it.id })
            suspend fun side(conversation: Conversation): ComparedBranch {
                val replies = conversation.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.id !in shared }
                    .associateBy { it.id.toString() }
                val decisions = replies.values.flatMap { message ->
                    message.parts.filterIsInstance<UIMessagePart.Tool>().flatMap { part ->
                        val questions = part.askUserQuestions()
                        val answers = if (questions.isEmpty()) emptyMap() else part.savedAskUserAnswers()
                        questions.map { question -> BranchDecision(question.prompt, answers[question.id]) }
                    }
                }
                val requests = replies.keys.chunked(400)
                    .flatMap { database.contextRequestDao().summaries(conversationId.toString(), it) }
                    .sortedWith(compareByDescending<ContextRequestSummary> { it.createdAt }.thenByDescending { it.id })
                return ComparedBranch(replies, decisions, requests)
            }
            BranchComparison(side(first), side(second))
        }

    suspend fun knownImportNodes(conversationId: Uuid): Set<Uuid> =
        messageNodeDAO.getIds(conversationId.toString()).mapTo(mutableSetOf(), Uuid::parse)

    /** Add source paths without replacing locally edited nodes or an already open branch. */
    suspend fun importConversationTree(
        conversation: Conversation,
        sourceLinks: List<ConversationPathEntity>,
        sourceTipId: String?,
    ): Boolean = indexedTransaction {
        val id = conversation.id.toString()
        val existing = conversationDAO.getConversationById(id)
        val oldBranches = branchDAO.branches(id)
        val oldLinks = branchDAO.links(id).mapTo(mutableSetOf()) { it.id }
        val ids = messageNodeDAO.getIds(id).toHashSet()
        val newNodes = conversation.messageNodes.filter { it.id.toString() !in ids }
        val newLinks = sourceLinks.filter { it.id !in oldLinks }
        val parentIds = sourceLinks.mapNotNullTo(mutableSetOf()) { it.parentId }
        val tips = (listOfNotNull(sourceTipId) + sourceLinks.filter { it.id !in parentIds }.map { it.id }).distinct()
        val branchIds = oldBranches.mapTo(mutableSetOf()) { it.id }
        val newBranches = tips.filter { "deepseek:$it" !in branchIds }.map { tip ->
            ConversationBranchEntity("deepseek:$tip", id, tip, existing == null && tip == tips.first())
        }
        if (existing != null && oldBranches.isNotEmpty() && newNodes.isEmpty() &&
            newLinks.isEmpty() && newBranches.isEmpty()) return@indexedTransaction false

        val oldPath = if (existing != null && oldBranches.isEmpty()) loadMessageNodes(id) else emptyList()
        if (existing == null) {
            conversationDAO.insert(conversationToConversationEntity(conversation))
        } else if (oldBranches.isEmpty()) {
            // An upstream current-path import is identified by the same deterministic session id.
            conversationDAO.updateAssistantId(id, conversation.assistantId.toString())
        }

        saveMessageNodes(id, newNodes)
        val localNodes = oldPath.associateBy { it.id.toString() }
        branchDAO.insertLinks(newLinks.map { link ->
            val local = localNodes[link.nodeId]?.messages?.firstOrNull { it.id.toString() == link.messageId }
            if (local == null) link else link.copy(label = local.branchLabel())
        })
        branchDAO.insertBranches(newBranches)
        if (existing != null && oldBranches.isEmpty()) {
            val preferred = newBranches.first()
            val path = branchDAO.path(preferred.tipId)
            if (oldPath.size == path.size && oldPath.zip(path).all { (node, link) ->
                    node.id.toString() == link.nodeId && node.currentMessage.id.toString() == link.messageId
                }) {
                branchDAO.update(preferred.copy(active = true))
            } else {
                seedBranch(id, oldPath)
            }
        }
        if (existing == null) newBranches.firstOrNull { it.active }?.let { updateImportedPreview(conversation, sourceLinks, it.tipId) }
        writeIndex { messageFtsManager.appendNodes(id, newNodes) }
        true
    }

    // A linear chat has an implicit original path. Its first fork must leave that same
    // path addressable, including for questions that were sent before the fork existed.
    private fun originalBranchId(id: String) =
        java.util.UUID.nameUUIDFromBytes("rikka:original-branch:$id".toByteArray()).toString()

    internal suspend fun activeBranchId(conversationId: Uuid): String? = branchDAO.active(conversationId.toString())?.id

    internal suspend fun activeBranchKey(conversationId: Uuid): String? =
        activeBranchId(conversationId)?.takeUnless { it == originalBranchId(conversationId.toString()) }

    private suspend fun seedBranch(id: String, nodes: List<MessageNode>): ConversationBranchEntity {
        val links = buildPath(id, null, nodes)
        branchDAO.insertLinks(links)
        val branch = ConversationBranchEntity(originalBranchId(id), id, links.lastOrNull()?.id, true)
        branchDAO.insertBranches(listOf(branch))
        return branch
    }

    /** The session serializes saves and branch changes. Only reuse its last written path for a stable prefix.
     * A moved node, another selected version or an earlier label edit goes through full path reconciliation.
     */
    private suspend fun updateBranchTail(
        branch: ConversationBranchEntity,
        previous: List<MessageNode>,
        nodes: List<MessageNode>,
    ): Boolean {
        val last = previous.lastOrNull() ?: return false
        val current = nodes[previous.lastIndex].currentMessage
        if (last.currentMessage.id != current.id) return false
        for (index in 0 until previous.lastIndex) {
            val before = previous[index]
            val after = nodes[index]
            if (before !== after && before.currentMessage != after.currentMessage) return false
        }
        val tip = branch.tipId?.let { branchDAO.link(it) } ?: return false
        if (tip.conversationId != branch.conversationId || tip.nodeId != last.id.toString() ||
            tip.messageId != current.id.toString()
        ) return false
        val label = current.branchLabel()
        if (label != tip.label) branchDAO.updateLabel(tip.id, label)
        if (nodes.size > previous.size) {
            val suffix = buildPath(branch.conversationId, tip.id, nodes.subList(previous.size, nodes.size))
            branchDAO.insertLinks(suffix)
            branchDAO.update(branch.copy(tipId = suffix.last().id))
        }
        return true
    }

    private suspend fun updateBranchPath(branch: ConversationBranchEntity, nodes: List<MessageNode>): List<String> {
        val path = branchDAO.path(branch.tipId)
        var common = 0
        while (common < minOf(path.size, nodes.size)) {
            val link = path[common]
            val node = nodes[common]
            if (link.nodeId != node.id.toString() || link.messageId != node.currentMessage.id.toString()) break
            val label = node.currentMessage.branchLabel()
            if (label != link.label) branchDAO.updateLabel(link.id, label)
            common++
        }
        if (common == path.size && common == nodes.size) return emptyList()
        val parent = path.getOrNull(common - 1)?.id
        val suffix = buildPath(branch.conversationId, parent, nodes.drop(common))
        branchDAO.insertLinks(suffix)
        branchDAO.update(branch.copy(tipId = suffix.lastOrNull()?.id ?: parent))
        if (common == path.size) return emptyList()

        // Retire only the replaced suffix. Other tips can still depend on that ancestry.
        val tree = ConversationTree(branchDAO.links(branch.conversationId), branchDAO.branches(branch.conversationId))
        val retained = tree.reachableLinks()
        val stale = path.drop(common).filter { it.id !in retained }
        stale.map { it.id }.chunked(400).forEach { branchDAO.deleteLinks(it) }
        val retainedNodes = tree.links.filter { it.id in retained }.mapTo(mutableSetOf()) { it.nodeId }
        return stale.map { it.nodeId }.distinct().filter { it !in retainedNodes }
    }

    private fun buildPath(id: String, parentId: String?, nodes: List<MessageNode>): List<ConversationPathEntity> {
        var parent = parentId
        return nodes.map { node ->
            pathLink(id, parent, node.id.toString(), node.currentMessage).also { parent = it.id }
        }
    }

    private fun pathLink(id: String, parent: String?, nodeId: String, message: UIMessage) =
        ConversationPathEntity(
            id = Uuid.random().toString(),
            conversationId = id,
            parentId = parent,
            nodeId = nodeId,
            messageId = message.id.toString(),
            label = message.branchLabel(),
            role = message.role.name,
        )

    suspend fun deleteConversation(conversation: Conversation) {
        val conversationId = conversation.id.toString()
        val allFiles = messageNodeDAO.getIds(conversationId).chunked(64).flatMap { ids ->
            val nodes = messageNodeDAO.getByIds(ids).map { it.toModel(emptySet()) }
            conversation.copy(messageNodes = nodes).files
        }
        val archivedFiles = database.contextRequestDao().responseFileLists(conversationId)
            .flatMap { JsonInstant.decodeFromString<List<String>>(it) }.map { it.toUri() }
        indexedTransaction {
            writeIndex { messageFtsManager.deleteConversation(conversationId) }
            // 收藏表和会话没有外键，要单独删
            favoriteDAO.deleteNodeFavoritesOfConversation(conversationId)
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
        }
        filesManager.deleteChatFiles((allFiles + archivedFiles).distinct().filterNot { hasFileReference(it.toString()) })
    }

    /** 删除这些节点的收藏，节点从会话里移除后调用 */
    suspend fun deleteNodeFavorites(conversationId: Uuid, nodeIds: Collection<Uuid>) {
        nodeIds
            .map { NodeFavoriteAdapter.buildRefKey(conversationId.toString(), it.toString()) }
            .chunked(500)
            .forEach { favoriteDAO.deleteByRefKeys(it) }
    }

    internal suspend fun latestOtherChat(assistantId: Uuid, except: Uuid?): Conversation? =
        libraryPage(assistantId, "", 0, 2).firstOrNull { it.id != except?.toString() }?.let(::conversationSummaryToConversation)

    internal suspend fun librarySummaries(ids: Collection<Uuid>): Map<Uuid, Conversation> =
        ids.map { it.toString() }.chunked(400).flatMap { conversationDAO.summariesByIds(it) }
            .associate { Uuid.parse(it.id) to conversationSummaryToConversation(it) }

    internal suspend fun libraryPage(
        assistantId: Uuid?, query: String, offset: Int, limit: Int, folderId: String? = null,
    ): List<LightConversationEntity> {
        val escaped = query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        return conversationDAO.libraryPage(assistantId?.toString(), "%$escaped%", offset, limit, folderId)
    }

    internal suspend fun libraryMessagePage(assistantId: Uuid?, query: String, offset: Int, limit: Int) =
        searchIndex { messageFtsManager.search(query, assistantIds = assistantId?.let { listOf(it.toString()) }, offset = offset, limit = limit) }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ) = searchIndex {
        messageFtsManager.search(keyword, sort, assistantId?.let { listOf(it.toString()) })
    }

    internal suspend fun searchConversationMessages(conversationId: Uuid, keyword: String) =
        searchIndex { messageFtsManager.search(keyword, conversationId = conversationId.toString()) }

    /** 只在 [assistantIds] 这些助手的对话里搜索 */
    suspend fun searchMessagesOfAssistants(keyword: String, assistantIds: Set<Uuid>) =
        searchIndex { messageFtsManager.search(keyword, MessageSearchSort.RELEVANCE, assistantIds.map { it.toString() }) }

    // Tag only failures from FTS statements. Errors reading/writing the primary tables must propagate.
    private class IndexCorruption(val error: SQLiteDatabaseCorruptException) : RuntimeException(error)

    private suspend fun writeIndex(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: SQLiteDatabaseCorruptException) {
            throw IndexCorruption(e)
        }
    }

    // A nested Room transaction cannot recover after a failed statement. Roll back the entire
    // operation (including both chats for moves) before resetting the index and retrying once.
    private suspend fun <T> indexedTransaction(block: suspend () -> T): T {
        try {
            return database.withTransaction(block)
        } catch (e: IndexCorruption) {
            if (database.inTransaction()) throw e
            recoverIndex(e.error)
        }
        try {
            return database.withTransaction(block)
        } catch (e: IndexCorruption) {
            throw e.error
        }
    }

    private suspend fun <T> searchIndex(block: suspend () -> List<T>): List<T> = try {
        block()
    } catch (e: SQLiteDatabaseCorruptException) {
        recoverIndex(e)
        emptyList()
    }

    private suspend fun recoverIndex(error: SQLiteDatabaseCorruptException) = withContext(NonCancellable) {
        // A cancelled search must not leave an empty index without scheduling a rebuild.
        if (!messageFtsManager.resetIfOnlyIndexCorrupt()) throw error
        appScope.launch {
            try {
                rebuildAllIndexes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Rebuilding the message index failed", e)
            }
        }
        Unit
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        rebuildIndexMutex.withLock {
            messageFtsManager.deleteAll()
            val allIds = conversationDAO.getAllIds()
            allIds.forEachIndexed { index, id ->
                database.withTransaction {
                    // Saves can run between chats. Remove any rows appended since deleteAll, then
                    // index every stored version and branch, including those outside the active path.
                    messageFtsManager.deleteConversation(id)
                    for (ids in messageNodeDAO.getIds(id).chunked(64)) {
                        val nodes = messageNodeDAO.getByIds(ids).mapNotNull { entity ->
                            decodeSqliteJsonOrNull<List<UIMessage>>(entity.messages)?.let { entity.toModel(emptySet(), it) }
                        }
                        messageFtsManager.appendNodes(id, nodes)
                    }
                }
                onProgress(index + 1, allIds.size)
            }
        }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title.replaceLoneSurrogates(),
            nodes = "[]", // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = encodeSqliteJson(conversation.chatSuggestions),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt.orEmpty().replaceLoneSurrogates(),
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd.orEmpty().replaceLoneSurrogates(),
            folderId = conversation.folderId?.toString() ?: "",
            config = conversation.config?.let { encodeSqliteJson(it) }.orEmpty(),
            preview = conversation.computePreview().replaceLoneSurrogates(),
            tavernHeader = conversation.tavernHeader?.let { encodeSqliteJson(it) },
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = decodeSqliteJson(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            config = conversationEntity.config.ifEmpty { null }?.let { decodeSqliteJson<ConversationConfig>(it) },
            preview = conversationEntity.preview,
            tavernHeader = conversationEntity.tavernHeader?.let { decodeSqliteJson(it) },
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinStatus(
            id = conversationId.toString(),
            isPinned = isPinned,
        )
    }

    suspend fun updateConversationAssistant(conversationId: Uuid, assistantId: Uuid, folderId: Uuid? = null) {
        conversationDAO.updateAssistantId(conversationId.toString(), assistantId.toString(), folderId?.toString().orEmpty())
    }

    /**
     * 只更新会话持有的配置（含注入绑定和工作目录），不重写消息节点。
     */
    suspend fun updateConversationConfig(conversation: Conversation) {
        conversationDAO.updateConfig(
            id = conversation.id.toString(),
            config = conversation.config?.let { encodeSqliteJson(it) }.orEmpty(),
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd.orEmpty().replaceLoneSurrogates(),
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title.replaceLoneSurrogates())
    }

    suspend fun updateCustomSystemPrompt(conversationId: Uuid, customSystemPrompt: String?) {
        conversationDAO.updateCustomSystemPrompt(conversationId.toString(), customSystemPrompt.orEmpty().replaceLoneSurrogates())
    }

    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        conversationDAO.updateChatSuggestions(
            id = conversationId.toString(),
            chatSuggestions = encodeSqliteJson(chatSuggestions),
        )
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            preview = entity.preview,
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        return database.withTransaction {
            branchDAO.active(conversationId)?.let { return@withTransaction loadPathNodes(conversationId, it.tipId) }
            val favoriteNodeIds = favoriteIds(conversationId)
            val nodes = mutableListOf<MessageNode>()
            var offset = 0
            val pageSize = 64
            while (true) {
                val page = try {
                    messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                } catch (e: SQLiteBlobTooBigException) {
                    e.printStackTrace()
                    offset += pageSize
                    continue
                } catch (e: CancellationException) {
                    // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
                    throw e
                } catch (e: IllegalStateException) {
                    e.printStackTrace()
                    offset += pageSize
                    continue
                }
                if (page.isEmpty()) break
                page.mapTo(nodes) { it.toModel(favoriteNodeIds) }
                offset += page.size
            }
            nodes
        }
    }

    private suspend fun favoriteIds(conversationId: String): Set<String> =
        favoriteDAO.getFavoriteNodeIdsOfConversation(conversationId).toSet()

    private suspend fun loadPathNodes(conversationId: String, tipId: String?): List<MessageNode> {
        val favorites = favoriteIds(conversationId)
        return branchDAO.path(tipId).chunked(64).flatMap { links ->
            val nodes = messageNodeDAO.getByIds(links.map { it.nodeId }).associateBy { it.id }
            links.map { link ->
                val node = checkNotNull(nodes[link.nodeId]) { "Branch path references a missing message" }.toModel(favorites)
                val selected = node.messages.indexOfFirst { it.id.toString() == link.messageId }
                if (selected < 0) node else node.copy(selectIndex = selected)
            }
        }
    }

    private fun MessageNodeEntity.toModel(
        favoriteNodeIds: Set<String>,
        decodedMessages: List<UIMessage> = decodeSqliteJson(messages),
    ): MessageNode = MessageNode(
        id = Uuid.parse(id),
        messages = decodedMessages,
        selectIndex = selectIndex,
        isFavorite = id in favoriteNodeIds,
    )

    private fun MessageNode.toEntity(
        conversationId: String,
        index: Int,
        encodedMessages: String = encodeSqliteJson(messages),
    ) = MessageNodeEntity(
        id = id.toString(),
        conversationId = conversationId,
        nodeIndex = index,
        messages = encodedMessages,
        selectIndex = selectIndex,
    )

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>) {
        if (nodes.isNotEmpty()) messageNodeDAO.insertAll(nodes.mapIndexed { index, node -> node.toEntity(conversationId, index) })
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val preview: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
