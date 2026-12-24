package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.context.webSearchFields
import me.rerere.rikkahub.data.ai.coreassistant.resolveCoreReplacement
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.mediaModelCatalog
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.data.repository.TranslationHistoryRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.takeWithoutSplittingSurrogates
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private val sections = mapOf(
    "assistants" to "助手", "providers" to "提供商", "models" to "模型", "settings" to "应用设置", "modes" to "模式",
    "lorebooks" to "世界书", "entries" to "世界书条目", "quickMessages" to "快捷消息",
    "tasks" to "后台任务", "presets" to "预填充消息", "config" to "配置",
    "messages" to "消息", "conversations" to "会话", "branches" to "分支",
)

private val operations = mapOf(
    "list_folders" to "查看文件夹", "create_folder" to "新建文件夹", "rename_folder" to "重命名文件夹",
    "dissolve_folder" to "解散文件夹并保留会话", "create_chat" to "新建会话", "rename" to "修改会话标题",
    "set_pinned" to "更改会话置顶状态", "move" to "移动会话", "unfile" to "移出文件夹",
    "create_branch" to "创建并切入分支", "switch_branch" to "切换分支", "fork" to "分叉为独立会话",
    "set_prompt" to "修改会话提示词", "configure" to "修改会话配置",
    "replace_text" to "替换消息内容", "insert_part" to "插入消息片段", "edit_tool" to "编辑历史工具记录",
    "convert_part" to "转换正文与思考", "remove_part" to "移除消息片段",
    "move_part" to "移动消息片段", "exclude" to "从上下文排除", "include" to "恢复参与上下文",
    "insert_message" to "插入历史消息", "restore" to "恢复原始消息并清除片段排除",
    "move_message" to "调整次序", "correct" to "纠正", "models" to "查看模型",
    "create" to "新建", "update" to "修改", "delete" to "删除", "list" to "列出",
    "enable" to "启用", "disable" to "停用", "add_reference" to "添加参考资料到", "replace" to "修改",
    "read" to "读取", "write" to "写入", "str_replace" to "替换", "append" to "追加",
)

private fun ToolUIContext.operation(): String {
    val action = arguments.getStringContent("action")
    val verb = operations[action]
    return when (tool.toolName) {
        "rikka_find" -> "查找" + (sections[arguments.getStringContent("scope")] ?: "会话")
        "rikka_read" -> "查看会话" + (sections[arguments.getStringContent("view")] ?: "消息")
        "rikka_manage" -> if ((arguments as? JsonObject)?.get("conversation_ids") is JsonArray) {
            "批量" + (verb ?: "整理会话")
        } else verb ?: "管理会话"
        "rikka_edit" -> verb ?: "编辑会话历史"
        "rikka_transfer" -> when (action) {
            "copy" -> "跨会话复制消息"
            "move" -> "跨会话移动消息"
            else -> "跨会话转移消息"
        }
        "rikka_settings_read" -> "查看" + (sections[arguments.getStringContent("section")] ?: "设置")
        "rikka_settings_write" -> "修改全局应用设置"
        "rikka_assistant_write" -> (verb ?: "管理") + "助手"
        "rikka_prompt_write" -> (verb ?: "管理") + "共享" + (sections[arguments.getStringContent("section")] ?: "提示词")
        "rikka_memory" -> (verb ?: "管理") + "记忆"
        "rikka_skill" -> (verb ?: "管理") + "技能"
        "rikka_task_write" -> "修改后台任务设置"
        "rikka_preset_write" -> "预填充 · " + (verb ?: "管理消息")
        "rikka_model_write" -> (verb ?: "管理") + "本地模型配置"
        "rikka_media" -> when (action) {
            "list" -> "查找媒体创作会话"
            "models" -> "查看媒体模型"
            "read" -> "查看媒体创作历史和草稿"
            "rename" -> "重命名媒体创作会话"
            else -> (verb ?: "管理") + "媒体创作草稿"
        }
        "rikka_translation" -> (verb ?: "管理") + "翻译记录"
        "rikka_favorite" -> when (action) {
            "add" -> "收藏消息"
            "remove" -> "取消收藏"
            else -> "查找收藏"
        }
        else -> "核心助手操作"
    }
}

private val mediaFields = mapOf(
    "count" to "生成数量", "resolution" to "分辨率", "aspect_ratio" to "宽高比", "duration_seconds" to "时长（秒）",
    "generate_audio" to "生成音频", "watermark" to "水印", "seed" to "随机种子", "prompt_enhancement" to "增强提示词",
    "quality" to "图像质量", "output_format" to "输出格式",
)

private val fields = mapOf(
    "promptSourceId" to "提示词来源", "injectionSourceId" to "注入来源",
    "old_text" to "原文", "new_text" to "新内容", "assistantId" to "助手", "expectedText" to "原内容",
    "translation_id" to "翻译记录", "translated_text" to "修订译文", "prompt" to "草稿提示词",
    "modelId" to "服务端模型名", "providerId" to "提供商", "abilities" to "模型能力", "type" to "类型",
    "contextLength" to "上下文长度", "inputModalities" to "输入类型", "outputModalities" to "输出类型",
    "mediaImageRoute" to "生图接口", "partType" to "片段类型", "toIndex" to "移至下标",
    "resultIndex" to "结果下标", "messageIndex" to "消息下标", "partIndex" to "片段下标", "messageId" to "预填充消息", "messageTemplate" to "消息模板",
    "timeReminderIntervalMinutes" to "提醒间隔（分钟）", "enableTimeReminder" to "时间提醒",
    "allowConversationSystemPrompt" to "允许单独设置会话提示词", "showAssistantBubble" to "助手气泡",
    "showModelIcon" to "模型图标", "showThinkingContent" to "显示思考", "autoCloseThinking" to "自动折叠思考",
    "showMessageJumper" to "消息跳转", "codeBlockAutoWrap" to "代码自动换行", "showLineNumbers" to "代码行号",
    "enableLatexRendering" to "公式渲染", "swipeToConversationMap" to "滑动查看地图",
    "memoryModelId" to "记忆模型", "memoryModelReasoningLevel" to "记忆模型推理档位",
    "fastModelReasoningLevel" to "快速任务推理档位", "translateModeId" to "翻译模型",
    "translateThinkingBudget" to "翻译推理预算", "translateTargetLanguage" to "翻译目标语言",
    "imageGenerationModelId" to "绘图模型", "ocrModelId" to "OCR 模型", "titlePrompt" to "标题提示词",
    "suggestionPrompt" to "后续提问提示词", "translatePrompt" to "翻译提示词", "ocrPrompt" to "OCR 提示词",
    "mode" to "复制方式", "old_str" to "匹配原文", "new_str" to "替换为", "if_version" to "需匹配版本",
    "query" to "关键词", "title" to "标题", "name" to "名称", "text" to "文本", "content" to "正文",
    "pinned" to "置顶", "description" to "描述", "path" to "路径", "role" to "角色",
    "part_index" to "片段下标", "to_index" to "移至下标", "field_index" to "字段下标",
    "result_index" to "结果下标", "part_type" to "片段类型", "tool_name" to "工具名称",
    "tool_input" to "工具参数", "tool_result" to "工具结果", "system_prompt" to "会话提示词",
    "systemPrompt" to "系统提示词", "temperature" to "温度", "topP" to "Top P", "maxTokens" to "最大 Token 数",
    "contextMessageLimit" to "上下文消息上限", "reasoningLevel" to "推理档位", "streamOutput" to "流式输出",
    "enableMemory" to "助手记忆", "autoConsolidateMemory" to "自动整理记忆", "enabled" to "启用",
    "position" to "注入位置", "injectDepth" to "注入深度", "priority" to "优先级", "keywords" to "触发词",
    "constantActive" to "常驻", "enableAutoTitle" to "自动标题", "enableSuggestion" to "后续提问建议",
    "enableAutoCompress" to "自动压缩", "autoCompressThreshold" to "压缩阈值", "showTokenUsage" to "显示用量",
    "showModelName" to "显示模型名", "showDateTimeInMessage" to "显示消息时间", "sendOnEnter" to "回车发送",
    "assistant_id" to "助手", "lorebookId" to "所属世界书", "model_id" to "会话模型", "chatModelId" to "聊天模型",
    "fastModelId" to "快速任务模型", "modeInjectionIds" to "绑定模式", "mode_injection_ids" to "绑定模式",
    "lorebookIds" to "绑定世界书", "lorebook_ids" to "绑定世界书", "quickMessageIds" to "绑定快捷消息",
)

private fun String.uuid() = runCatching { Uuid.parse(this) }.getOrNull()

private fun String.shortId() = "编号尾号 " + takeLast(6)

private fun Settings.resource(section: String?, raw: String): String {
    val id = raw.uuid() ?: return raw
    val name = when (section) {
        "assistants" -> assistants.find { it.id == id }?.name?.ifBlank { "默认助手" }
        "models" -> findModelById(id)?.let { it.displayName.ifBlank { it.modelId } }
        "providers" -> providers.find { it.id == id }?.name
        "modes" -> modeInjections.find { it.id == id }?.name
        "lorebooks" -> lorebooks.find { it.id == id }?.name
        "entries" -> lorebooks.firstNotNullOfOrNull { book -> book.entries.find { it.id == id }?.name }
        "quickMessages" -> quickMessages.find { it.id == id }?.title
        else -> null
    }
    return "${name?.ifBlank { null } ?: "未识别目标"}（${raw.shortId()}）"
}

private fun Settings.display(field: String, element: JsonElement): String {
    if (element is JsonArray) {
        return if (element.isEmpty()) "清空列表" else element.joinToString("、") { display(field, it) }
    }
    if (element !is JsonPrimitive) return element.toString()
    val raw = element.contentOrNull ?: return "空值"
    if (!element.isString) return when (raw) {
        "true" -> "是"
        "false" -> "否"
        else -> raw
    }
    return when (field) {
        "assistant_id", "assistantId" -> resource("assistants", raw)
        "promptSourceId", "injectionSourceId" -> if (raw == "none") "解除关联" else resource("assistants", raw)
        "messageId", "translation_id" -> raw.shortId()
        "providerId" -> resource("providers", raw)
        "partType", "part_type" -> when (raw) { "text" -> "正文"; "reasoning" -> "思考"; "tool" -> "工具"; else -> raw }
        "abilities" -> when (raw) { "TOOL" -> "工具调用"; "REASONING" -> "推理"; else -> raw }
        "memoryModelId" -> if (raw == "default") "跟随快速模型" else resource("models", raw)
        "translateModeId", "ocrModelId", "imageGenerationModelId" -> resource("models", raw)
        "model_id", "chatModelId", "fastModelId" -> if (raw == "default") "跟随全局" else resource("models", raw)
        "modeInjectionIds", "mode_injection_ids" -> resource("modes", raw)
        "lorebookId", "lorebookIds", "lorebook_ids" -> resource("lorebooks", raw)
        "quickMessageIds" -> resource("quickMessages", raw)
        else -> raw.ifEmpty { "（空字符串）" }
    }
}

private fun ToolUIContext.rows(): JsonArray? =
    (content as? JsonArray) ?: (content as? JsonObject)?.let { (it["items"] ?: it["skills"] ?: it["sessions"] ?: it["models"] ?: it["history"]) as? JsonArray }

private fun String.excerpt(limit: Int) = if (length <= limit) this else takeWithoutSplittingSurrogates(limit) + "…"

@Composable
private fun ConversationTarget(
    label: String, raw: String, branch: String?, messages: List<String>,
    edit: JsonObject? = null, full: Boolean = false,
) {
    val id = raw.uuid()
    val service: ChatService = koinInject()
    val repository: ConversationRepository = koinInject()
    // Keep a previous target's name out of the card if the streamed arguments change.
    key(raw, branch, messages, edit, full) {
        val description by produceState("正在核对会话…") {
            value = try {
                val chat = when {
                    id == null -> null
                    branch == null -> service.getConversation(id)
                    else -> repository.getBranchConversation(id, branch)
                }
                if (chat == null) {
                    "未找到指定会话或分支"
                } else {
                    buildString {
                        append(chat.title.ifBlank { "未命名会话" }.excerpt(64))
                        if (branch != null) append(" · 分支${branch.shortId()}")
                        if (messages.isNotEmpty()) {
                            val positions = chat.messageNodes.withIndex().associate { (index, node) ->
                                node.currentMessage.id.toString() to index + 1
                            }
                            append(" · ")
                            append(messages.joinToString("、", limit = 10) { message ->
                                positions[message]?.let { "第${it}条" } ?: "消息${message.shortId()}"
                            })
                            val position = positions[messages.first()]
                            if (edit != null && position != null && edit.getStringContent("action") != "insert_part") {
                                val message = chat.messageNodes[position - 1].currentMessage
                                val resolved = try {
                                    message.resolveCoreReplacement(edit)
                                } catch (invalid: IllegalArgumentException) {
                                    append("\n无法应用 · " + invalid.message.orEmpty())
                                    return@buildString
                                }
                                val index = resolved.getStringContent("part_index")?.toIntOrNull()
                                if (index == null) {
                                    if (edit.getStringContent("action") == "replace_text") append("\n缺少片段位置或要替换的原文")
                                    return@buildString
                                }
                                val part = message.parts.getOrNull(index)
                                val old = when (part) {
                                    is UIMessagePart.Text -> part.text
                                    is UIMessagePart.Reasoning -> part.reasoning
                                    is UIMessagePart.Tool -> when {
                                        "tool_result" in edit -> {
                                            val result = edit.getStringContent("result_index")?.toIntOrNull() ?: 0
                                            (part.output.getOrNull(result) as? UIMessagePart.Text)?.text
                                        }
                                        "tool_input" in edit -> part.input
                                        else -> part.toolName
                                    }
                                    is UIMessagePart.ServerTool -> edit.getStringContent("field_index")?.toIntOrNull()
                                        ?.let { part.webSearchFields().getOrNull(it)?.value }
                                    else -> null
                                }
                                val limit = if (full) 1000 else 96
                                old?.let { append("\n原内容 · " + it.excerpt(limit)) }
                                if ("old_text" in edit) {
                                    resolved.getStringContent("text")?.let { append("\n修改后 · " + it.excerpt(limit)) }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "无法核对会话"
            }
        }
        Text("$label · $description（${raw.shortId()}）", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun TargetSummary(context: ToolUIContext, full: Boolean) {
    val settings = LocalSettings.current
    val args = context.arguments as? JsonObject ?: return
    val action = args.getStringContent("action")
    val pending = context.tool.isPending
    val result = context.content
    val error = result.getStringContent("error")
    val details = full || pending
    val items = context.rows()
    val lines = buildList {
        args.getStringContent("id")?.let { id ->
            val section = when (context.tool.toolName) {
                "rikka_assistant_write" -> "assistants"
                "rikka_model_write" -> "models"
                else -> args.getStringContent("section")
            }
            add("目标 · " + settings.resource(section, id))
        }
        for ((field, value) in args) {
            if (field == "position" && context.tool.toolName == "rikka_transfer") continue
            if (field == "model_id" && context.tool.toolName == "rikka_media") {
                val id = (value as? JsonPrimitive)?.contentOrNull?.uuid()
                val selected = settings.mediaModelCatalog().selections.find { it.model.id == id }?.model
                add("媒体模型 · " + (selected?.displayName?.ifBlank { selected.modelId } ?: "未识别目标"))
                continue
            }
            if (field == "params" && value is JsonObject) {
                for ((key, param) in value) {
                    add((mediaFields[key] ?: key) + " · " + settings.display(key, param).excerpt(96))
                }
                continue
            }
            val label = fields[field] ?: continue
            add("$label · " + settings.display(field, value).excerpt(if (full) 1000 else 96))
        }
        if (pending) when {
            action == "move" && context.tool.toolName == "rikka_transfer" -> add("来源将切到移走消息后的新分支，原分支仍可切回")
            action == "move" && "assistant_id" in args && "folder_id" !in args -> add("换助手时会移出原文件夹")
            context.tool.toolName == "rikka_prompt_write" && action == "update" -> add("会影响使用这项资源的所有助手")
            context.tool.toolName == "rikka_edit" -> add("仅修改所选分支，保留其他路径")
            context.tool.toolName == "rikka_memory" && settings.assistants.any { it.id.toString() == args.getStringContent("assistant_id") && it.useGlobalMemory } ->
                add("这会修改多位助手共用的全局记忆")
            context.tool.toolName == "rikka_preset_write" -> add("仅影响之后新建的聊天")
            context.tool.toolName == "rikka_media" && action != "rename" -> add("仅保存草稿，生成由你手动发起")
            context.tool.toolName == "rikka_model_write" -> add("保存本地配置，不会调用提供商")
        }
        if (items != null) add("本次返回 ${items.size} 项" + if (result.getStringContent("next_offset") != null) "，还有更多" else "")
        result.getStringContent("succeeded")?.let { add("成功 $it 个 · 失败 " + result.getStringContent("failed") + " 个") }
        if (result.getStringContent("saved") == "true") add("已保存")
        if (context.tool.toolName == "rikka_translation") result.getStringContent("changed")?.let {
            add(if (it == "true") "已修订译文" else "译文未变")
        }
        result.getStringContent("inserted")?.let { add("已插入 $it 条消息") }
        result.getStringContent("original_source_branch_id")?.let { add("来源原分支 · " + it.shortId()) }
        result.getStringContent("omitted_incomplete_tool_parts")?.takeIf { it != "0" }?.let { add("已略过 $it 项不完整工具记录") }
        error?.let { add("操作失败 · " + it.excerpt(120)) }
    }
    CardGroup {
        formItem(headlineContent = {
            Text(when {
                pending -> "待确认 · ${context.operation()}"
                full -> context.operation()
                else -> "调用摘要"
            })
        }) {
            if (details) {
                if (action == "insert_message" && "message_id" !in args) Text("插入位置 · 会话开头")
                args.getStringContent("session_id")?.uuid()?.let { id ->
                    val media: MediaCreationRepository = koinInject()
                    val title by produceState("正在核对…", id) {
                        value = media.getSession(id)?.title?.ifBlank { "未命名会话" } ?: "未找到媒体会话"
                    }
                    Text("媒体会话 · ${title.excerpt(64)}（${id.toString().shortId()}）")
                }
                if (pending) args.getStringContent("translation_id")?.let { id ->
                    val repository: TranslationHistoryRepository = koinInject()
                    val previous by produceState("正在核对…", id) {
                        val row = repository.byId(id)
                        value = if (row == null) "未找到翻译记录" else {
                            val length = if (full) 1000 else 96
                            "原文 · ${row.sourceText.excerpt(length)}\n原译文 · ${row.translatedText.excerpt(length)}"
                        }
                    }
                    Text(previous, style = MaterialTheme.typography.bodyMedium)
                }
                (args["conversation_ids"] as? JsonArray)?.let { array ->
                    val ids = array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.uuid() }.distinct()
                    val repo: ConversationRepository = koinInject()
                    key(ids) {
                        val names by produceState<List<String>?>(null) {
                            value = try {
                                val chats = repo.librarySummaries(ids)
                                ids.map { id ->
                                    val title = chats[id]?.title?.ifBlank { "未命名会话" } ?: "未找到会话"
                                    "${title.excerpt(64)}（${id.toString().shortId()}）"
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                listOf("暂时无法核对会话")
                            }
                        }
                        Text("已选 ${ids.size} 个会话", style = MaterialTheme.typography.titleSmall)
                        val list = names
                        if (list == null) Text("正在核对…") else {
                            (if (full) list else list.take(3)).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            if (!full && list.size > 3) Text("点标题查看全部 ${list.size} 个会话")
                        }
                    }
                }
                args.getStringContent("conversation_id")?.let { raw ->
                    ConversationTarget(
                        if (action == "insert_message") "插入到以下消息后" else "会话",
                        raw, args.getStringContent("branch_id"), listOfNotNull(args.getStringContent("message_id")),
                        edit = args.takeIf { pending && context.tool.toolName == "rikka_edit" }, full = full,
                    )
                }
                args.getStringContent("source_id")?.let { raw ->
                    val messages = (args["message_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    val range = listOfNotNull(args.getStringContent("first_message_id"), args.getStringContent("last_message_id"))
                    val label = when {
                        args.getStringContent("entire_branch") == "true" -> "来源（整条分支）"
                        range.isNotEmpty() -> "来源（首尾均含）"
                        else -> "来源（${messages.size} 条）"
                    }
                    ConversationTarget(label, raw, args.getStringContent("source_branch_id"), messages + range)
                }
                args.getStringContent("target_id")?.let { raw ->
                    val before = args.getStringContent("before_message_id")
                    val after = args.getStringContent("after_message_id")
                    val placement = when {
                        before != null -> "以下消息前"
                        after != null -> "以下消息后"
                        args.getStringContent("position") == "start" -> "开头"
                        else -> "末尾"
                    }
                    ConversationTarget("目标 · $placement", raw, args.getStringContent("target_branch_id"), listOfNotNull(before ?: after))
                }
                args.getStringContent("folder_id")?.let { raw ->
                    val folders: FolderRepository = koinInject()
                    key(raw) {
                        val name by produceState("正在核对…") {
                            value = try {
                                raw.uuid()?.let { folders.getFolderById(it) }?.name ?: "未找到文件夹"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                "无法核对文件夹"
                            }
                        }
                        Text("文件夹 · $name（${raw.shortId()}）")
                    }
                }
            }
            if (!details) result.getStringContent("title")?.let { Text(it.excerpt(80)) }
            (if (details) lines else lines.takeLast(3)).forEach { line ->
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
            if (!full) Text("点步骤标题查看详情", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ResultList(context: ToolUIContext, onDismissRequest: () -> Unit) {
    val navigator = LocalNavController.current
    val repository: ConversationRepository = koinInject()
    val scope = rememberCoroutineScope()
    val readId = context.content.getStringContent("conversation_id")?.uuid()
    val rows = context.rows().orEmpty()
    val service: ChatService = koinInject()
    var failure by remember { mutableStateOf<String?>(null) }
    var opening by remember { mutableStateOf(false) }
    fun open(id: Uuid, branch: String? = null, node: String? = null, message: String? = null) {
        if (opening) return
        opening = true
        scope.launch {
            try {
                val chat = checkNotNull(service.getConversation(id)) { "会话已删除" }
                val path = if (branch == null) chat else checkNotNull(repository.getBranchConversation(id, branch)) { "所选分支已删除" }
                if (node != null || message != null) {
                    check(path.messageNodes.any {
                        (node == null || it.id.toString() == node) && (message == null || it.currentMessage.id.toString() == message)
                    }) { "原消息或版本已移走，请重新查找" }
                }
                if (branch != null && repository.getConversationTree(id).branches.none { it.id == branch && it.active }) {
                    service.switchConversationBranch(id, branch)
                }
                onDismissRequest()
                navigator.navigateToChat(Screen.Chat(id = id.toString(), nodeId = node))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "会话暂时无法打开"
            } finally {
                opening = false
            }
        }
    }
    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    val targetId = context.content.getStringContent("target_id")?.uuid()
    val sourceId = context.content.getStringContent("source_id")?.uuid()
    val original = context.content.getStringContent("original_source_branch_id")
    val media: MediaCreationRepository = koinInject()
    fun openMedia(id: Uuid) {
        if (opening) return
        opening = true
        scope.launch {
            try {
                check(media.getSession(id) != null) { "媒体会话已删除" }
                onDismissRequest()
                navigator.navigate(Screen.MediaCreation(id.toString()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "媒体会话暂时无法打开"
            } finally {
                opening = false
            }
        }
    }
    val mediaId = context.content.getStringContent("session_id")?.uuid()
    val settings = LocalSettings.current
    val tool = context.tool.toolName
    val section = context.arguments.getStringContent("section")
    val resourceId = when (tool) {
        "rikka_preset_write" -> context.arguments.getStringContent("assistantId")
        "rikka_memory" -> context.arguments.getStringContent("assistant_id")
        else -> context.content.getStringContent("id")
    }
    fun follow(screen: Screen) {
        onDismissRequest()
        navigator.navigate(screen)
    }
    CardGroup {
        if (mediaId != null) {
            item(onClick = { openMedia(mediaId) }) { Text("打开媒体创作会话") }
        }
        if (tool == "rikka_translation") {
            item(onClick = { follow(Screen.Translator) }) { Text("打开翻译页") }
        }
        if (tool == "rikka_model_write") {
            val provider = settings.providers.singleOrNull { p -> p.models.any { it.id.toString() == resourceId } }
            if (provider != null) item(onClick = { follow(Screen.SettingProviderDetail(provider.id.toString())) }) {
                Text("在提供商中核对模型")
            }
        }
        if (resourceId != null && settings.assistants.any { it.id.toString() == resourceId }) {
            when (tool) {
                "rikka_assistant_write", "rikka_preset_write" -> item(onClick = { follow(Screen.AssistantDetail(resourceId)) }) {
                    Text("打开助手设置")
                }
                "rikka_memory" -> item(onClick = { follow(Screen.AssistantMemory(resourceId)) }) {
                    Text("打开助手记忆")
                }
            }
        }
        if (targetId != null) {
            val node = ((context.content as? JsonObject)?.get("inserted_node_ids") as? JsonArray)?.firstOrNull()
            item(onClick = { open(targetId, context.content.getStringContent("target_branch_id"), (node as? JsonPrimitive)?.contentOrNull) }) {
                Text("打开目标分支并定位插入内容")
            }
        }
        if (sourceId != null && original != null) {
            item(onClick = { open(sourceId, original) }, supportingContent = { Text("切回来源原分支，保留目标中的副本") }) {
                Text("查看移动前的来源")
            }
        }
        val readBranch = context.content.getStringContent("branch_id")
        if (readId != null) {
            val node = context.content.getStringContent("node_id")
            val message = context.content.getStringContent("message_id")
            item(
                onClick = { open(readId, readBranch, node, message) },
                supportingContent = { Text(if (readBranch == null) "打开会话" else "打开指定分支") },
            ) { Text(context.content.getStringContent("title")?.ifBlank { null } ?: "会话（${readId.toString().shortId()}）") }
        }
        rows.forEachIndexed { index, row ->
            val node = row.getStringContent("node_id") ?: row.getStringContent("tip_node_id")
            val message = row.getStringContent("message_id") ?: row.getStringContent("tip_message_id")
            val chat = row.getStringContent("conversation_id")?.uuid() ?: readId?.takeIf { context.tool.toolName == "rikka_read" }
            val branch = row.getStringContent("branch_id") ?: readBranch
            val session = row.getStringContent("session_id")?.uuid()
            val resource = if (tool == "rikka_settings_read") row.getStringContent("id") else row.getStringContent("assistant_id")
            val link = when {
                resource != null && (section == "assistants" || tool == "rikka_find" && chat == null) &&
                    settings.assistants.any { it.id.toString() == resource } -> Screen.AssistantDetail(resource)
                section == "providers" && resource != null && settings.providers.any { it.id.toString() == resource } ->
                    Screen.SettingProviderDetail(resource)
                section == "models" -> row.getStringContent("providerId")?.let { raw ->
                    settings.providers.find { it.id.toString() == raw }?.let { Screen.SettingProviderDetail(raw) }
                }
                else -> null
            }
            val role = when (row.getStringContent("role")) {
                "user" -> "用户"
                "assistant" -> "助手"
                "system" -> "系统"
                else -> null
            }
            val part = ((row as? JsonObject)?.get("parts") as? JsonArray)?.firstOrNull()
            val title = listOfNotNull(
                row.getStringContent("title"), row.getStringContent("name"), row.getStringContent("label"),
                row.getStringContent("path"), row.getStringContent("source_text"), row.getStringContent("prompt"),
                row.getStringContent("modelId"), role, (row as? JsonPrimitive)?.contentOrNull,
            ).firstOrNull { it.isNotBlank() } ?: if (chat != null) "未命名会话" else "第 ${index + 1} 项"
            val headline = if (title.uuid() == null) title else "第 ${index + 1} 项（${title.shortId()}）"
            val supporting = listOfNotNull(
                row.getStringContent("assistant_name"), row.getStringContent("provider"),
                row.getStringContent("translated_text"), row.getStringContent("target_language"),
                row.getStringContent("kind"), row.getStringContent("status"),
                row.getStringContent("error") ?: "已保存".takeIf { row.getStringContent("saved") == "true" },
                row.getStringContent("snippet") ?: row.getStringContent("preview"), part.getStringContent("text") ?: part.getStringContent("tool_name"),
                if (row.getStringContent("active") == "true") "当前分支" else null,
                when {
                    session != null -> "打开媒体创作会话"
                    link != null -> "打开设置"
                    chat == null -> null
                    row.getStringContent("available") == "false" -> "收藏已失效"
                    branch != null -> "打开命中分支"
                    node != null -> "定位消息"
                    else -> "打开会话"
                },
            ).joinToString(" · ")
            item(
                onClick = when {
                    chat != null -> ({ open(chat, branch, node, message) })
                    session != null -> ({ openMedia(session) })
                    link != null -> ({ follow(link) })
                    else -> null
                },
                supportingContent = if (supporting.isBlank()) null else {
                    { Text(supporting, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                },
            ) { Text(headline, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
    }
}

internal class CoreAssistantToolUI(override val toolName: String) : ToolUIRenderer {
    companion object {
        val all = listOf(
            "rikka_find", "rikka_read", "rikka_manage", "rikka_edit", "rikka_transfer",
            "rikka_settings_read", "rikka_assistant_write", "rikka_settings_write", "rikka_prompt_write",
            "rikka_memory", "rikka_favorite", "rikka_skill", "rikka_task_write", "rikka_preset_write",
            "rikka_media", "rikka_translation", "rikka_model_write",
        ).map(::CoreAssistantToolUI)
    }

    @Composable
    override fun title(context: ToolUIContext): String = context.operation()

    override fun hasSummary(context: ToolUIContext) = context.tool.isPending || context.tool.isExecuted

    @Composable
    override fun Summary(context: ToolUIContext) {
        TargetSummary(context, full = false)
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        var raw by remember(context.tool.toolCallId) { mutableStateOf(false) }
        if (raw) {
            DefaultToolPreview(context) {
                TextButton(onClick = { raw = false }) { Text("返回摘要") }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxHeight(0.8f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TargetSummary(context, full = true)
                TextButton(onClick = { raw = true }) { Text("查看原始参数与结果") }
                ResultList(context, onDismissRequest)
            }
        }
    }
}
