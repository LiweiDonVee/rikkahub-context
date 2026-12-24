package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.MediaCreationDraft
import me.rerere.rikkahub.data.model.MediaCreationModelSelection
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.model.MediaCreationRecord
import me.rerere.rikkahub.data.model.MediaCreationSession
import me.rerere.rikkahub.data.model.MediaModelCatalog
import me.rerere.rikkahub.data.model.deriveMediaCreationTitle
import me.rerere.rikkahub.data.model.imageOptions
import me.rerere.rikkahub.data.model.mediaModelCatalog
import me.rerere.rikkahub.data.model.supportedBy
import me.rerere.rikkahub.data.model.withImageRoute
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import java.security.MessageDigest
import kotlin.uuid.Uuid

@OptIn(ExperimentalSerializationApi::class)
private val mediaJson = Json { namingStrategy = JsonNamingStrategy.SnakeCase }

private val parameterFields = buildJsonObject {
    put("count", coreField("生成数量，正整数", "integer"))
    put("resolution", coreField())
    put("aspect_ratio", coreField())
    put("duration_seconds", coreField("秒数，-1 自动", "integer"))
    put("generate_audio", coreField(type = "boolean"))
    put("watermark", coreField(type = "boolean"))
    put("seed", coreField(type = "integer"))
    put("prompt_enhancement", coreField(type = "boolean"))
    put("quality", coreField("图像质量，参见 models"))
    put("output_format", coreField(choices = listOf("png", "jpeg", "webp")))
}

internal fun coreMediaTool(repo: MediaCreationRepository, store: SettingsStore): Tool = coreTool(
    name = "rikka_media",
    description = """
        只管理本地媒体资料，不生成、不上传。list 按标题或历史提示词找会话，models 列本机媒体模型和支持的选项。
        read 查看草稿和历史各版本（最新优先）。create 新建独立草稿；update 只改指定草稿字段；rename 改标题。
        update / rename 先 read，传回同一会话的 revision。发生冲突先核对手工编辑，勿直接重试。
    """.trimIndent(),
    properties = buildJsonObject {
        put("action", coreField(choices = listOf("list", "models", "read", "create", "update", "rename")))
        put("query", coreField("list / models 关键词"))
        put("offset", coreField("分页起点，从 0 开始", "integer"))
        put("limit", coreField("每页 1–30 项，默认 10", "integer"))
        put("session_id", coreField("read / update / rename 媒体会话 UUID"))
        put("revision", coreField("上次读取或保存的版本"))
        put("title", coreField("rename 必填，create 可选"))
        put("prompt", coreField("完整草稿提示词，空串清除"))
        put("model_id", coreField())
        put("params", buildJsonObject {
            put("type", "object")
            put("description", "仅传要设置的生成参数")
            put("properties", parameterFields)
        })
    },
    required = listOf("action"),
    needsApproval = { it["action"]?.jsonPrimitive?.content !in listOf("list", "models", "read") },
) { args ->
    val action = args.textValue("action")
    val offset = args["offset"]?.jsonPrimitive?.int ?: 0
    val limit = args["limit"]?.jsonPrimitive?.int ?: 10
    require(offset in 0..(Int.MAX_VALUE - 31) && limit in 1..30) { "分页范围无效" }
    val query = args.textValue("query").orEmpty().trim()
    fun id() = Uuid.parse(requireNotNull(args.textValue("session_id")) { "缺少媒体会话 ID" })
    fun page(key: String, rows: List<JsonObject>) = buildJsonObject {
        put(key, JsonArray(rows.take(limit)))
        if (rows.size > limit) put("next_offset", offset + limit)
    }
    when (action) {
        "list" -> page("sessions", repo.findSessions(query, offset, limit + 1).map { session ->
            buildJsonObject {
                put("session_id", session.id.toString())
                put("title", session.title)
                put("has_draft", session.draft.prompt.isNotBlank() || session.draft.assets.isNotEmpty())
            }
        })
        "models" -> page("models", store.awaitLoaded().mediaModelCatalog().selections.asSequence()
            .filter { it.model.displayName.contains(query, true) || it.model.modelId.contains(query, true) }
            .drop(offset).take(limit + 1).map { it.publicModel() }.toList())
        "read" -> {
            val session = requireNotNull(repo.getSession(id())) { "媒体会话不存在" }
            val rows = repo.historyPage(session.id, offset, limit + 1).map { it.publicRecord() }
            JsonObject(
                session.receipt(saved = false) + page("history", rows) + ("draft" to session.draft.publicDraft())
            )
        }
        "create" -> {
            require(args.keys.all { it in setOf("action", "title", "prompt", "model_id", "params") })
            val draft = MediaCreationDraft().patch(args, store.awaitLoaded().mediaModelCatalog())
            val title = args.textValue("title")?.trim() ?: deriveMediaCreationTitle(draft.prompt)
            repo.createIndependentSession(title, draft).receipt()
        }
        "update", "rename" -> {
            val allowed = if (action == "rename") setOf("title") else setOf("prompt", "model_id", "params")
            require(args.keys.all { it in allowed || it in setOf("action", "session_id", "revision") })
            require(args.keys.any { it in allowed }) { "缺少修改内容" }
            val models = if (action == "update") store.awaitLoaded().mediaModelCatalog() else null
            repo.editDraftSession(id()) { session ->
                require(args.textValue("revision") == session.revision()) { "草稿或标题已变化，请重新读取并核对" }
                if (models == null) {
                    val title = requireNotNull(args.textValue("title")).trim()
                    require(title.isNotBlank()) { "标题不能为空" }
                    session.copy(title = title)
                } else {
                    session.copy(draft = session.draft.patch(args, models))
                }
            }.receipt()
        }
        else -> error("未知媒体操作")
    }
}

private fun JsonObject.textValue(key: String): String? = get(key)?.jsonPrimitive?.let {
    require(it.isString) { "需要文本字段：$key" }
    it.content
}

private fun MediaCreationDraft.patch(args: JsonObject, catalog: MediaModelCatalog): MediaCreationDraft {
    val changes = args["params"]?.jsonObject ?: JsonObject(emptyMap())
    val requested = args.textValue("model_id")?.let { Uuid.parse(it) }
    val nextId = requested ?: modelId
    val next = copy(prompt = args.textValue("prompt") ?: prompt, modelId = nextId)
    if (requested == null && changes.isEmpty()) return next
    val model = requireNotNull(catalog.find(nextId)) { "请从 models 选择可用媒体模型" }
        .withImageRoute(params.routeOverride)
    if (nextId != modelId) {
        require(assets.supportedBy(model.capabilities) == assets) { "所选模型无法保留现有素材和角色" }
    }
    require(model.editableFields().containsAll(changes.keys)) { "所选模型不支持指定参数" }
    val patched = runCatching {
        mediaJson.decodeFromJsonElement<MediaCreationParams>(
            JsonObject(mediaJson.encodeToJsonElement(params).jsonObject + changes)
        )
    }.getOrElse { error("媒体参数格式不正确") }
    if ("count" in changes) require((patched.count ?: 0) > 0) { "数量必须为正整数" }
    if ("duration_seconds" in changes) {
        require(patched.durationSeconds == -1 || (patched.durationSeconds ?: 0) > 0) { "时长必须为正整数或 -1" }
    }
    if ("quality" in changes) require(patched.quality in model.imageOptions?.qualities.orEmpty())
    if ("output_format" in changes) require(patched.outputFormat in listOf("png", "jpeg", "webp"))
    return next.copy(params = patched)
}

private fun MediaCreationModelSelection.editableFields() = buildSet {
    capabilities.parameters.forEach {
        add(if (it == MediaGenerationParameter.DURATION) "duration_seconds" else it.name.lowercase())
    }
    imageOptions?.let {
        add("quality")
        if (it.supportsOutput) add("output_format")
    }
}

private fun MediaCreationModelSelection.publicModel() = buildJsonObject {
    put("model_id", model.id.toString())
    put("name", model.displayName.ifBlank { model.modelId })
    put("kind", model.kind.name)
    put("parameters", JsonArray(editableFields().map { JsonPrimitive(it) }))
    imageOptions?.let { put("qualities", JsonArray(it.qualities.map { name -> JsonPrimitive(name) })) }
}

// updateAt does not change on native saveDraft or rename. Include the full persisted draft, even hidden fields.
private fun MediaCreationSession.revision(): String = MessageDigest.getInstance("SHA-256")
    .digest("$id\n${Json.encodeToString(title)}\n${Json.encodeToString(draft)}".toByteArray())
    .joinToString("") { "%02x".format(it) }

private fun MediaCreationSession.receipt(saved: Boolean = true) = buildJsonObject {
    put("session_id", id.toString())
    put("title", title)
    put("revision", revision())
    if (saved) put("saved", true)
}

private val readOnlyParams = setOf(
    "output_compression",
    "background",
    "complexity",
    "input_fidelity",
    "minimal_request",
    "route_override",
)

private fun MediaCreationParams.publicParams() = JsonObject(
    mediaJson.encodeToJsonElement(this).jsonObject.filterKeys { it in parameterFields || it in readOnlyParams }
)

private fun MediaCreationDraft.publicDraft() = buildJsonObject {
    put("prompt", prompt)
    put("model_id", modelId?.toString())
    put("params", params.publicParams())
    put("asset_count", assets.size)
    put("editing_version", editingNodeId != null)
}

private fun MediaCreationRecord.publicRecord() = buildJsonObject {
    put("prompt", prompt)
    put("kind", kind.name)
    put("model", modelId)
    put("status", status.name)
    put("params", params.publicParams())
    put("input_count", inputs.size)
    put("output_count", outputs.size)
    put("created_at", createAt.toString())
}
