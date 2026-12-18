package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.Serializable
import me.rerere.ai.context.ContextExclusion
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.ContextSource
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.sanitizeRequest
import me.rerere.ai.provider.sanitizedEndpoint
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.ContextRequestDAO
import me.rerere.rikkahub.data.db.entity.ContextRequestEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.mapLocalFileUrls
import me.rerere.rikkahub.utils.decodeSqliteJson
import me.rerere.rikkahub.utils.encodeSqliteJson
import kotlin.uuid.Uuid

/** Historical request bodies and local reply snapshots from a single chat. */
@Serializable
internal data class TavernProjectRequests(
    val conversationId: Uuid? = null,
    val requests: List<Request> = emptyList(),
    val responses: Map<Uuid, UIMessage> = emptyMap(),
) {
    val isEmpty: Boolean get() = requests.isEmpty()

    @Serializable
    data class Request(
        val id: Uuid,
        val runId: Uuid,
        val responseMessageId: Uuid,
        val protocol: String,
        val endpoint: String,
        val model: String,
        val createdAt: Long,
        val selection: ContextSelection,
        val sources: List<ContextSource>,
        val exclusions: List<ContextExclusion>,
        val rawEdited: Boolean,
        val redactedPaths: List<String>,
        val bodySha256: String,
        val transportStatus: String,
        val generationStatus: String,
        val attempts: Int,
        val responseCode: Int?,
        val failureType: String?,
        val body: String,
    )

    fun mapAttachments(transform: (String) -> String): TavernProjectRequests = copy(
        responses = responses.mapValues { (_, message) ->
            message.copy(parts = message.parts.map { it.mapLocalFileUrls(transform) })
        },
    )

    fun validate(archive: TavernChatArchive) {
        require(conversationId == archive.conversation.id || (conversationId == null && isEmpty)) {
            "The project request archive belongs to a different chat."
        }
        val runs = requests.mapTo(hashSetOf()) { it.runId }
        require(
            requests.mapTo(hashSetOf()) { it.id }.size == requests.size &&
                responses.keys.all { it in runs } && responses.values.all { it.role == MessageRole.ASSISTANT }
        ) { "The project request archive has invalid request or reply references." }
        for (request in requests) {
            require(BODY_SHA256.matches(request.bodySha256) && request.attempts >= 0) {
                "The project request archive has invalid request metadata."
            }
            val sanitized = runCatching {
                request.body.trimStart().startsWith('{') && sanitizeRequest(request.body).body == request.body &&
                    sanitizedEndpoint(request.endpoint) == request.endpoint
            }.getOrDefault(false)
            require(sanitized) { "The project request archive must contain sanitized request data." }
        }
    }

    fun prepareRestore(
        archive: TavernChatArchive,
        destination: Conversation,
        messageIds: Map<Uuid, Uuid>,
    ): Restore {
        if (isEmpty) return Restore(destination.id, emptyList(), emptyMap())
        val source = archive.conversation.id.toString()
        val target = destination.id.toString()
        require(source != target && conversationId == archive.conversation.id) {
            "The project request archive requires a new chat."
        }

        val runIds = requests.map { it.runId }.distinct().associateWith { Uuid.random() }
        val localIds = messageIds.mapKeys { (oldId, _) -> oldId.toString() }.toMutableMap()
        val detachedConversations = mutableMapOf<String, Uuid>()
        val detachedMessages = mutableMapOf<Pair<String, String>, Uuid>()
        fun localMessageId(id: String): String =
            if (id.isEmpty()) id else localIds.getOrPut(id, Uuid::random).toString()

        fun sourceRef(attribution: ContextSource): ContextSource {
            if (attribution.conversationId == source) {
                return attribution.copy(conversationId = target, messageId = localMessageId(attribution.messageId))
            }
            val detachedConversation = detachedConversations.getOrPut(attribution.conversationId, Uuid::random)
            val detachedMessage = if (attribution.messageId.isEmpty()) {
                ""
            } else {
                detachedMessages
                    .getOrPut(attribution.conversationId to attribution.messageId, Uuid::random).toString()
            }
            return attribution.copy(conversationId = detachedConversation.toString(), messageId = detachedMessage)
        }

        val rows = requests.map { request ->
            val selection = request.selection.copy(
                excludedMessages = request.selection.excludedMessages.mapTo(mutableSetOf(), ::localMessageId),
                messageOrder = request.selection.messageOrder.map(::localMessageId),
            )
            ContextRequestEntity(
                id = Uuid.random().toString(),
                conversationId = target,
                runId = runIds.getValue(request.runId).toString(),
                responseMessageId = localMessageId(request.responseMessageId.toString()),
                protocol = request.protocol,
                endpoint = request.endpoint,
                model = request.model,
                createdAt = request.createdAt,
                selection = encodeSqliteJson(selection),
                sources = encodeSqliteJson(request.sources.map(::sourceRef)),
                exclusions = encodeSqliteJson(
                    request.exclusions.map { it.copy(messageId = localMessageId(it.messageId)) }
                ),
                rawEdited = request.rawEdited,
                redactedPaths = encodeSqliteJson(request.redactedPaths),
                bodySha256 = request.bodySha256,
                transportStatus = request.transportStatus,
                generationStatus = request.generationStatus,
                attempts = request.attempts,
                responseCode = request.responseCode,
                failureType = request.failureType,
            ) to request.body
        }
        val replies = responses.map { (runId, reply) ->
            runIds.getValue(runId) to reply.copy(
                id = Uuid.parse(localMessageId(reply.id.toString())),
                contextState = ContextMessageState(),
            )
        }.toMap()
        return Restore(destination.id, rows, replies)
    }

    /** Written inside the conversation and branch insert transaction. */
    class Restore internal constructor(
        private val conversationId: Uuid,
        private val rows: List<Pair<ContextRequestEntity, String>>,
        private val replies: Map<Uuid, UIMessage>,
    ) {
        suspend fun insert(dao: ContextRequestDAO, destinationId: Uuid) {
            require(conversationId == destinationId) { "The project request archive targets a different chat." }
            for ((row, body) in rows) dao.save(row, body)
            for ((runId, reply) in replies) {
                dao.saveResponse(
                    runId = runId.toString(),
                    conversationId = destinationId.toString(),
                    response = encodeSqliteJson(reply),
                    fileUrls = encodeSqliteJson(reply.parts.localFileUrls()),
                )
            }
        }
    }

    companion object {
        private val BODY_SHA256 = Regex("[0-9a-fA-F]{64}")

        /** Read under the same Room transaction as the chat graph. */
        suspend fun capture(dao: ContextRequestDAO, archive: TavernChatArchive): TavernProjectRequests {
            val conversation = archive.conversation.id
            val source = conversation.toString()
            val rows = dao.list(source)
            if (rows.isEmpty()) return TavernProjectRequests()
            val requests = rows.map { row ->
                Request(
                    id = Uuid.parse(row.id),
                    runId = Uuid.parse(row.runId),
                    responseMessageId = Uuid.parse(row.responseMessageId),
                    protocol = row.protocol,
                    endpoint = row.endpoint,
                    model = row.model,
                    createdAt = row.createdAt,
                    selection = decodeSqliteJson(row.selection),
                    sources = decodeSqliteJson(row.sources),
                    exclusions = decodeSqliteJson(row.exclusions),
                    rawEdited = row.rawEdited,
                    redactedPaths = decodeSqliteJson(row.redactedPaths),
                    bodySha256 = row.bodySha256,
                    transportStatus = row.transportStatus,
                    generationStatus = row.generationStatus,
                    attempts = row.attempts,
                    responseCode = row.responseCode,
                    failureType = row.failureType,
                    body = dao.bodyChunks(row.id).joinToString(""),
                )
            }
            val responses = buildMap {
                for (runId in requests.mapTo(linkedSetOf()) { it.runId }) {
                    val body = dao.responseChunksForConversation(source, runId.toString()).joinToString("")
                    if (body.isNotEmpty()) put(runId, decodeSqliteJson<UIMessage>(body))
                }
            }
            return TavernProjectRequests(conversation, requests, responses)
        }
    }
}
