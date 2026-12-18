package me.rerere.rikkahub.data.tavern

import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.TavernMessageSource
import me.rerere.ai.ui.TavernSelectedSwipe
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toolStepIndices
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import java.io.Reader
import java.io.Writer
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

/** The first record is the header for both character and group conversations. */
internal object TavernChatJsonl {
    private val standardHeaderKeys = setOf("chat_metadata", "user_name", "name")
    private val headerKeys = standardHeaderKeys + setOf("character_name", "group_id")
    private val swipeKeys = setOf("swipes", "swipe_id", "swipe_info", "tt_swipe_cold")
    private val variantKeys = setOf("send_date", "gen_started", "gen_finished", "extra")
    private val zone get() = ZoneId.systemDefault()

    fun read(input: Reader, assistantId: Uuid, title: String): Conversation {
        val records = input.buffered().lineSequence().mapIndexedNotNull { index, line ->
            val text = line.trim().removePrefix("\uFEFF")
            if (text.isBlank()) null else parseRecord(text, index + 1)
        }.iterator()
        require(records.hasNext()) { "The Tavern JSONL file has no header." }
        val header = records.next()
        require("mes" !in header && (header.isEmpty() || header.keys.any(headerKeys::contains))) {
            "The first JSONL record is not a Tavern chat header."
        }

        val conversationId = Uuid.random()
        val importTime = Instant.now()
        val nodes = readTavernChatRecords(records) { row, index ->
            readNode(row, conversationId, index, importTime)
        }
        val first = nodes.firstOrNull()?.currentMessage?.tavernSource?.record?.get("send_date")
        val last = nodes.lastOrNull()?.currentMessage?.tavernSource?.record?.get("send_date")
        return Conversation(
            id = conversationId,
            assistantId = assistantId,
            title = title,
            messageNodes = nodes,
            createAt = timestamp(header["create_date"]) ?: timestamp(first) ?: importTime,
            updateAt = timestamp(last) ?: importTime,
            customSystemPrompt = header.obj("chat_metadata")?.str("system_prompt"),
            tavernHeader = header,
        )
    }

    private fun readNode(row: JsonObject, origin: Uuid, index: Int, importTime: Instant): MessageNode {
        val originalText = row.str("mes")
        val swipes = row.arr("swipes").orEmpty()
        require("tt_swipe_cold" !in row) {
            "This chat contains unloaded swipes. Export the complete JSONL file in TauriTavern."
        }
        val selected = row.primitive("swipe_id")?.intOrNull?.takeIf { it in swipes.indices }
            ?: swipes.indexOfFirst { it.strictString() != null && it.strictString() == originalText }.coerceAtLeast(0)
        val details = row.arr("swipe_info").orEmpty()
        val shared = row.filterKeys { it !in swipeKeys && it !in variantKeys && it != "mes" && it != "tool_calls" }
        val role = row.tavernRole()
        val versions = List(swipes.size.coerceAtLeast(1)) { variant ->
            val info = details.getOrNull(variant) as? JsonObject
            val selectedVariant = variant == selected
            val storedSwipe = swipes.getOrNull(variant).strictString()
            val text = if (selectedVariant) originalText ?: storedSwipe else storedSwipe.orEmpty()
            // Tavern can show a macro-expanded greeting while retaining its reusable template in the swipe.
            val originalSelectedSwipe = if (selectedVariant && originalText != null && storedSwipe != null &&
                originalText != storedSwipe
            ) {
                TavernSelectedSwipe(storedSwipe, originalText)
            } else {
                null
            }
            val record = JsonObject(shared + if (selectedVariant) {
                info.orEmpty().filterKeys(variantKeys::contains) + row.filterKeys(variantKeys::contains)
            } else {
                info.orEmpty().filterKeys(variantKeys::contains)
            })
            val extra = record.obj("extra")
            val parts = buildList {
                extra?.str("reasoning")?.let { add(UIMessagePart.Reasoning(it)) }
                text?.let { add(UIMessagePart.Text(it)) }
            }
            UIMessage(
                role = role,
                parts = parts,
                contextState = ContextMessageState(excluded = row.tavernExcluded()),
                createdAt = LocalDateTime.ofInstant(
                    timestamp(record["send_date"]) ?: importTime,
                    zone,
                ).toKotlinLocalDateTime(),
                finishedAt = timestamp(record["gen_finished"])?.let {
                    LocalDateTime.ofInstant(it, zone).toKotlinLocalDateTime()
                },
                tavernSource = TavernMessageSource(
                    origin,
                    index,
                    record,
                    info,
                    originalSelectedSwipe = originalSelectedSwipe
                ),
            )
        }
        return MessageNode(messages = versions, selectIndex = selected)
    }

    fun write(conversation: Conversation, characterName: String, output: Writer) {
        fun emit(record: JsonObject) {
            output.write(record.toString())
            output.write("\n")
        }

        val sourceHeader = conversation.tavernHeader ?: newTavernChatHeader()
        val header = if (sourceHeader.keys.any(standardHeaderKeys::contains)) {
            sourceHeader
        } else {
            JsonObject(sourceHeader + ("chat_metadata" to JsonObject(emptyMap())))
        }
        val metadata = header.obj("chat_metadata").orEmpty()
        val prompt = conversation.customSystemPrompt
        emit(
            if (prompt == metadata["system_prompt"].strictString()) {
                header
            } else {
                JsonObject(header + ("chat_metadata" to JsonObject(
                    if (prompt ==
                        null) {
                        metadata - "system_prompt"
                    } else {
                        metadata + ("system_prompt" to JsonPrimitive(prompt))
                    },
                )))
            },
        )

        val pending = mutableListOf<TavernDeferredRow>()
        var previous: TavernMessageSource? = null
        for (node in conversation.messageNodes) {
            val selected = node.currentMessage
            val source = selected.tavernSource
            val priorIndex = previous?.takeIf { it.origin == source?.origin }?.recordIndex
            val flush = if (source != null && priorIndex != null && source.recordIndex > priorIndex) {
                pending.filter { it.index < source.recordIndex }
            } else {
                pending.toList()
            }
            flush.sortedBy { it.index }.forEach { emit(it.row) }
            pending.removeAll(flush.toSet())

            val segments = selected.parts.tavernSegments()
            val canSwipe = selected.role != MessageRole.USER && selected.role != MessageRole.TOOL &&
                node.messages.none { it.getTools().isNotEmpty() || it.tavernSource?.legacyToolFloor != null }
            val legacy = source?.legacyToolFloor?.takeIf { segments.size == 1 && !selected.contextState.excluded }
            segments.forEachIndexed { index, segment ->
                val record = writeRecord(selected, characterName, segment.parts, useSource = index == 0)
                if (legacy != null) {
                    if (!legacy.standalone) emit(record)
                    pending.add(
                        TavernDeferredRow(legacy.recordIndex, writeTavernLegacyToolFloor(legacy.record, segment.tools))
                    )
                } else if (segment.tools.isEmpty()) {
                    emit(if (canSwipe && segments.size == 1) writeSwipes(record, node, characterName) else record)
                } else {
                    val rows = writeTavernCanonicalToolRows(record, segment.tools)
                    emit(rows.owner)
                    if (source == null) {
                        rows.results.forEach { emit(it.row) }
                    } else {
                        rows.results.forEach { result ->
                            if (result.index <= source.recordIndex) emit(result.row) else pending.add(result)
                        }
                    }
                }
            }
            previous = source
        }
        pending.sortedBy { it.index }.forEach { emit(it.row) }
    }

    private fun writeSwipes(record: JsonObject, node: MessageNode, characterName: String): JsonObject {
        if (node.messages.size == 1 && node.currentMessage.tavernSource?.swipeDetails == null) return record
        val variants = node.messages.map { writeRecord(it, characterName, it.parts, useSource = true) }
        val details = variants.zip(node.messages) { variant, message ->
            val source = message.tavernSource
            val original = source?.swipeDetails
            if (original == null) {
                JsonObject(variant.filterKeys(variantKeys::contains))
            } else {
                val fields = original.toMutableMap()
                for (key in variantKeys) {
                    val projected = variant[key]
                    if (projected == source.record[key]) continue
                    if (projected == null) fields.remove(key) else fields[key] = projected
                }
                JsonObject(fields)
            }
        }
        return JsonObject(record + mapOf(
            "swipes" to JsonArray(variants.zip(node.messages) { variant, message ->
                val current = variant.str("mes").orEmpty()
                val original = message.tavernSource?.originalSelectedSwipe
                JsonPrimitive(if (original?.displayedText == current) original.storedText else current)
            }),
            "swipe_id" to JsonPrimitive(node.selectIndex),
            "swipe_info" to JsonArray(details),
        ))
    }

    private fun writeRecord(
        message: UIMessage,
        characterName: String,
        parts: List<UIMessagePart>,
        useSource: Boolean,
    ): JsonObject = buildJsonObject {
        val source = message.tavernSource?.record?.takeIf { it.isNotEmpty() }
        if (useSource && source != null) {
            source.forEach { (key, value) ->
                if (key != "role" || message.role == source.tavernRole()) put(key, value)
            }
        } else {
            put(
                "name",
                source?.str("name") ?: when (message.role) {
                    MessageRole.USER -> "User"
                    MessageRole.SYSTEM -> "System"
                    else -> characterName
                },
            )
            put("send_date", message.createdAt.toJavaLocalDateTime().atZone(zone).toInstant().toString())
        }
        if (!useSource || source == null || message.role != source.tavernRole()) {
            put("is_user", message.role == MessageRole.USER)
            put(
                "is_system",
                message.contextState.excluded || message.role == MessageRole.SYSTEM || message.role == MessageRole.TOOL
            )
            if (message.role == MessageRole.TOOL) put("role", "system")
        } else if (source.tavernExcluded() != message.contextState.excluded) {
            put("is_system", message.contextState.excluded)
        }
        val textParts = parts.filterIsInstance<UIMessagePart.Text>()
        if (textParts.isNotEmpty() || source == null) put("mes", textParts.joinToString("\n") { it.text })

        val extra = if (useSource) source?.obj("extra") else null
        val editedExtra = extra.orEmpty().toMutableMap()
        val reasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("\n") { it.reasoning }
        if (reasoning.isNotBlank()) {
            editedExtra["reasoning"] = JsonPrimitive(reasoning)
        } else if (extra?.str("reasoning")?.isNotBlank() == true) {
            editedExtra.remove("reasoning")
        }
        val nativeMedia = parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Image -> tavernMedia(part.url, "image")
                is UIMessagePart.Video -> tavernMedia(part.url, "video")
                is UIMessagePart.Audio -> tavernMedia(part.url, "audio")
                else -> null
            }
        }
        val nativeFiles = parts.filterIsInstance<UIMessagePart.Document>().map { document ->
            buildJsonObject {
                put("url", document.url)
                put("name", document.fileName)
                put("mime", document.mime)
            }
        }
        if (nativeMedia.isNotEmpty()) editedExtra["media"] = mergeAttachments(extra?.arr("media"), nativeMedia)
        if (nativeFiles.isNotEmpty()) editedExtra["files"] = mergeAttachments(extra?.arr("files"), nativeFiles)
        if (editedExtra != extra.orEmpty()) put("extra", JsonObject(editedExtra))
    }

    private fun tavernMedia(url: String, type: String): JsonObject = buildJsonObject {
        put("url", url)
        put("type", type)
    }

    private fun mergeAttachments(existing: JsonArray?, additions: List<JsonObject>): JsonArray {
        val urls = existing.orEmpty().mapNotNullTo(mutableSetOf()) { (it as? JsonObject)?.str("url") }
        return JsonArray(existing.orEmpty() + additions.filter { urls.add(it.str("url").orEmpty()) })
    }

    private fun parseRecord(text: String, line: Int): JsonObject {
        val parsed = try {
            Json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            null
        }
        return requireNotNull(parsed as? JsonObject) { "Invalid Tavern JSONL record at line $line." }
    }

    private fun timestamp(value: JsonElement?): Instant? {
        val text = (value as? JsonPrimitive)?.content?.trim() ?: return null
        val epoch = text.toLongOrNull()
        if (epoch != null) {
            return if (epoch in -999_999_999_999L..999_999_999_999L) {
                Instant.ofEpochSecond(epoch)
            } else {
                Instant.ofEpochMilli(epoch)
            }
        }
        return runCatching { Instant.parse(text) }.getOrNull()
            ?: listOf(
                DateTimeFormatter.ISO_LOCAL_DATE_TIME,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("MMMM d, yyyy h:mma", Locale.US),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'@'HH'h'mm'm'ss's'SSS'ms'"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'@'HH'h'mm'm'ss's'"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd '@'HH'h' mm'm' ss's' SSS'ms'"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd '@'HH'h' mm'm' ss's'"),
            ).firstNotNullOfOrNull { format ->
                runCatching { LocalDateTime.parse(text.uppercaseAmPm(), format).atZone(zone).toInstant() }.getOrNull()
            }
    }

    private fun String.uppercaseAmPm(): String =
        if (endsWith("am", ignoreCase = true) ||
            endsWith("pm", ignoreCase = true)) {
            dropLast(2) + takeLast(2).uppercase(Locale.US)
        } else {
            this
        }
}

internal fun newTavernChatHeader(): JsonObject = buildJsonObject {
    put("user_name", "unused")
    put("character_name", "unused")
    put("chat_metadata", JsonObject(emptyMap()))
}

internal fun JsonObject.tavernRole(): MessageRole = when {
    str("role") == "tool" -> MessageRole.TOOL
    primitive("is_user")?.booleanOrNull == true || str("role") == "user" -> MessageRole.USER
    str("role") == "system" -> MessageRole.SYSTEM
    else -> MessageRole.ASSISTANT
}

// Tavern uses the system flag to keep a row visible in history while skipping it in prompt assembly.
internal fun JsonObject.tavernExcluded(): Boolean = primitive("is_system")?.booleanOrNull == true

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive
internal fun JsonObject.str(key: String): String? = this[key].strictString()
internal fun JsonElement?.strictString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private data class TavernChatSegment(val parts: List<UIMessagePart>, val tools: List<UIMessagePart.Tool>)

private fun List<UIMessagePart>.tavernSegments(): List<TavernChatSegment> = buildList {
    val content = mutableListOf<UIMessagePart>()
    var index = 0
    while (index < this@tavernSegments.size) {
        val part = this@tavernSegments[index]
        if (part is UIMessagePart.Tool && part.isExecuted) {
            val end = this@tavernSegments.toolStepIndices(index).last()
            val batch = this@tavernSegments.subList(index, end + 1)
            content.addAll(batch.filterNot { it is UIMessagePart.Tool })
            add(
                TavernChatSegment(
                    content.toList(),
                    batch.filterIsInstance<UIMessagePart.Tool>().filter { it.isExecuted }
                )
            )
            content.clear()
            index = end
        } else if (part !is UIMessagePart.Tool) {
            content.add(part)
        }
        index++
    }
    if (content.isNotEmpty() || isEmpty()) add(TavernChatSegment(content, emptyList()))
}
