package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.mapLocalFileUrls
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.utils.JsonInstant
import java.io.InputStream
import java.io.OutputStream
import kotlin.uuid.Uuid

private const val BRANCH_FORMAT = "rikkahub.branch-archive"
private const val BRANCH_VERSION = 1

/** A local transfer of a full native chat graph. Tavern itself accepts the separate JSONL export. */
@Serializable
internal data class TavernChatArchive(
    val conversation: Conversation,
    val links: List<TavernArchiveLink>,
    val branches: List<TavernArchiveBranch>,
    val format: String = BRANCH_FORMAT,
    val version: Int = BRANCH_VERSION,
) {
    @OptIn(ExperimentalSerializationApi::class)
    fun write(output: OutputStream) {
        validate()
        JsonInstant.encodeToStream(this, output)
    }

    fun mapAttachments(transform: (String) -> String): TavernChatArchive = copy(
        conversation = conversation.copy(messageNodes = conversation.messageNodes.map { node ->
            node.copy(messages = node.messages.map { it.mapArchiveAttachments(transform) })
        }),
    )

    /**
     * A newly imported chat has a fresh identity. Preserve every relation within the archive
     * while permitting the same source graph to be imported more than once.
     */
    fun newChat(
        assistantId: Uuid,
        onMessageIds: (Map<Uuid, Uuid>) -> Unit = {},
        isAvailableLocalFile: (String) -> Boolean = { false },
    ): Pair<Conversation, ConversationTree> {
        validate()
        val destination = Uuid.random()
        val archivedId = conversation.id.toString()
        val nodeIds = conversation.messageNodes.associate { it.id to Uuid.random() }
        val messageIds = conversation.messageNodes.flatMap { node ->
            node.messages
        }.associate { it.id to Uuid.random() }
        val paths = links.associate { it.id to Uuid.random().toString() }
        val nodes = conversation.messageNodes.map { node ->
            node.copy(
                id = nodeIds.getValue(node.id),
                messages = node.messages.map { archived ->
                    val message = archived.mapArchiveAttachments { url ->
                        if (isAvailableLocalFile(url)) url else "rikka-archive-attachment:$url"
                    }
                    val state = message.contextState
                    message.copy(
                        id = messageIds.getValue(message.id),
                        contextState = state.copy(
                            sources = state.sources.map { source ->
                                val importedMessage = if (source.conversationId == archivedId) {
                                    Uuid.parseOrNull(source.messageId)?.let(messageIds::get)
                                } else {
                                    null
                                }
                                if (importedMessage == null) {
                                    source
                                } else {
                                    source.copy(
                                        conversationId = destination.toString(),
                                        messageId = importedMessage.toString(),
                                    )
                                }
                            },
                            requestSelection = state.requestSelection?.let { selection ->
                                fun remap(id: String) = Uuid.parseOrNull(id)?.let(messageIds::get)?.toString() ?: id
                                selection.copy(
                                    excludedMessages = selection.excludedMessages.mapTo(mutableSetOf(), ::remap),
                                    messageOrder = selection.messageOrder.map(::remap),
                                )
                            },
                        ),
                    )
                },
            )
        }
        val tree = ConversationTree(
            links = links.map { link ->
                ConversationPathEntity(
                    id = paths.getValue(link.id),
                    conversationId = destination.toString(),
                    parentId = link.parentId?.let(paths::getValue),
                    nodeId = nodeIds.getValue(link.nodeId).toString(),
                    messageId = messageIds.getValue(link.messageId).toString(),
                    label = link.label,
                    role = link.role,
                )
            },
            branches = branches.map { branch ->
                ConversationBranchEntity(
                    id = Uuid.random().toString(),
                    conversationId = destination.toString(),
                    tipId = branch.tipId?.let(paths::getValue),
                    active = branch.active,
                )
            },
        )
        onMessageIds(messageIds)
        return conversation.copy(
            id = destination,
            assistantId = assistantId,
            messageNodes = nodes,
            isPinned = false,
            modeInjectionIds = emptySet(),
            lorebookIds = emptySet(),
            folderId = null,
            config = null,
            workspaceCwd = null,
        ) to tree
    }

    private fun validate() {
        require(format == BRANCH_FORMAT && version == BRANCH_VERSION) { "Unsupported Rikka branch archive format." }
        val nodes = conversation.messageNodes.associateBy { it.id }
        val pathLinks = links.associateBy { it.id }
        val messages = conversation.messageNodes.flatMap { it.messages }
        require(
            nodes.size == conversation.messageNodes.size &&
                messages.mapTo(mutableSetOf()) { it.id }.size == messages.size
        ) {
            "The Rikka branch archive has duplicate message or node IDs."
        }
        require(nodes.values.all { it.selectIndex in it.messages.indices }) {
            "The Rikka branch archive has an invalid message selection."
        }
        require(pathLinks.size == links.size && branches.mapTo(mutableSetOf()) { it.id }.size == branches.size) {
            "The Rikka branch archive has duplicate path or branch IDs."
        }
        if (links.isNotEmpty() || branches.isNotEmpty()) {
            require(branches.count { it.active } == 1 && branches.all { it.tipId == null || it.tipId in pathLinks }) {
                "The Rikka branch archive has an invalid branch tip."
            }
        }
        val validated = mutableSetOf<String>()
        for (link in links) {
            require(nodes[link.nodeId]?.messages?.any { it.id == link.messageId } == true) {
                "The Rikka branch archive refers to a missing message."
            }
            val reachable = mutableSetOf<String>()
            var current: String? = link.id
            while (current != null && current !in validated) {
                require(reachable.add(current)) { "The Rikka branch archive has a cycle." }
                val ancestor =
                    requireNotNull(pathLinks[current]) { "The Rikka branch archive refers to a missing path." }
                current = ancestor.parentId
            }
            validated.addAll(reachable)
        }
    }

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        fun read(input: InputStream): TavernChatArchive =
            JsonInstant.decodeFromStream<TavernChatArchive>(input).also { it.validate() }

        fun of(conversation: Conversation, tree: ConversationTree): TavernChatArchive = TavernChatArchive(
            conversation.copy(
                modeInjectionIds = emptySet(),
                lorebookIds = emptySet(),
                config = null,
                workspaceCwd = null,
                folderId = null,
            ),
            tree.links.map { link ->
                TavernArchiveLink(
                    link.id,
                    link.parentId,
                    Uuid.parse(link.nodeId),
                    Uuid.parse(link.messageId),
                    link.label,
                    link.role
                )
            },
            tree.branches.map { branch -> TavernArchiveBranch(branch.id, branch.tipId, branch.active) },
        )
    }
}

@Serializable
internal data class TavernArchiveLink(
    val id: String,
    val parentId: String?,
    val nodeId: Uuid,
    val messageId: Uuid,
    val label: String,
    val role: String,
)

@Serializable
internal data class TavernArchiveBranch(val id: String, val tipId: String?, val active: Boolean)

private fun UIMessage.mapArchiveAttachments(transform: (String) -> String): UIMessage = copy(
    parts = parts.map { it.mapLocalFileUrls(transform) },
    contextState = contextState.copy(
        originalParts = contextState.originalParts?.map { it.mapLocalFileUrls(transform) },
        toolRuns = contextState.toolRuns.map { run ->
            run.copy(tool = run.tool.copy(output = run.tool.output.map { it.mapLocalFileUrls(transform) }))
        },
    ),
)
