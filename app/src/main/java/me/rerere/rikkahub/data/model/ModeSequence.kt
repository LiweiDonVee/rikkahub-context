package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.files.FileFolders

/** A reusable instruction contains authored data only. No execution state, credentials or provider IDs. */
@Serializable
data class ModeMessage(
    val role: MessageRole = MessageRole.ASSISTANT,
    val parts: List<ModePart> = listOf(ModePart()),
)

@Serializable
enum class ModePartKind {
    @SerialName("text")
    TEXT,

    @SerialName("reasoning")
    REASONING,

    @SerialName("tool")
    TOOL,

    @SerialName("image")
    IMAGE,

    @SerialName("audio")
    AUDIO,

    @SerialName("video")
    VIDEO,

    @SerialName("document")
    DOCUMENT,

    @SerialName("server_search")
    SERVER_SEARCH,
}

@Serializable
data class ModePart(
    val kind: ModePartKind = ModePartKind.TEXT,
    val text: String = "",
    val toolName: String = "",
    val arguments: String = "{}",
    val result: String = "",
    /** Join the immediately preceding call. A tool always owns its result, even if it is empty. */
    val parallel: Boolean = false,
    val url: String = "",
    val fileName: String = "附件",
    val mime: String = "application/octet-stream",
    /** A single text result still uses result, with optional Skill markers on the call. */
    val resultParts: List<ModePart> = emptyList(),
    val skillName: String? = null,
    val skillPath: String? = null,
    /** Native historical search blocks without call IDs. Never a local tool. */
    val serverSearch: ServerToolMetadata? = null,
)

internal val ModePartKind.assistantOnly: Boolean
    get() = this == ModePartKind.REASONING || this == ModePartKind.TOOL || this == ModePartKind.SERVER_SEARCH

// A mode can also arrive via sequenceJson. Only accept the local references generated
// by FilesManager, never a content grant, arbitrary private file, URL or template.
private val managedAttachment = Regex(
    """file:///data/(?:user/\d+|data)/${Regex.escape(BuildConfig.APPLICATION_ID)}/files/${FileFolders.UPLOAD}/""" +
        """[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.[\p{L}\p{N}_+-]+"""
)

internal fun ModePart.attachmentError(): String? = when (kind) {
    ModePartKind.IMAGE, ModePartKind.AUDIO, ModePartKind.VIDEO, ModePartKind.DOCUMENT ->
        if (!managedAttachment.matches(url)) "请用附件选择器添加本应用管理的文件" else null
    else -> null
}

internal fun modeSequenceError(sequence: List<ModeMessage>): String? {
    sequence.forEachIndexed { i, message ->
        val row = "第 ${i + 1} 条消息"
        if (message.role == MessageRole.TOOL) return "$row 的工具结果应放在助手的工具调用中"
        if (message.parts.isEmpty()) return "请为 $row 添加内容"
        message.parts.forEachIndexed { j, part ->
            val where = "$row · 第 ${j + 1} 项"
            if (part.kind.assistantOnly && message.role != MessageRole.ASSISTANT) {
                return "$where 需要助手角色"
            }
            part.attachmentError()?.let { return "$where · $it" }
            if (part.kind == ModePartKind.SERVER_SEARCH) {
                if (part.parallel || part.resultParts.isNotEmpty() || part.result.isNotEmpty() ||
                    runCatching { part.renderServerSearch("preview") }.isFailure
                ) {
                    return "$where 的服务端搜索记录无效"
                }
            } else if (part.kind == ModePartKind.TOOL) {
                if (part.toolName.isBlank()) return "$where 需要工具名称"
                if (runCatching { Json.parseToJsonElement(part.arguments) }.getOrNull() !is JsonObject) {
                    return "$where 的工具参数应是 JSON 对象，例如 {}"
                }
                if (part.parallel && message.parts.getOrNull(j - 1)?.kind != ModePartKind.TOOL) {
                    return "$where 前面没有可并行的工具调用"
                }
                if (part.resultParts.isNotEmpty() && part.result.isNotEmpty()) return "$where 的工具结果重复"
                part.resultParts.forEach { output ->
                    if (output.kind == ModePartKind.TOOL || output.kind == ModePartKind.SERVER_SEARCH ||
                        output.resultParts.isNotEmpty()) {
                        return "$where 的工具结果不能嵌套工具调用"
                    }
                    output.attachmentError()?.let { return "$where · $it" }
                }
            } else if ((part.kind == ModePartKind.TEXT || part.kind == ModePartKind.REASONING) && part.text.isBlank()) {
                return "请填写 $where 的内容"
            }
        }
    }
    return null
}
