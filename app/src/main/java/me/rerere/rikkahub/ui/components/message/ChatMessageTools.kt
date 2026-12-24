package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkahub.data.ai.coreassistant.isContactQuestion
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.tools.PROPOSE_SKILL
import me.rerere.rikkahub.data.ai.tools.READ_SKILL_SOURCE
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.askUserAnswer
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.data.ai.tools.local.savedAskUserAnswerText
import me.rerere.rikkahub.data.ai.tools.local.savedAskUserAnswers
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.message.tools.DefaultToolPreview
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.ai.ui.ServerToolStatus
import kotlinx.serialization.json.JsonNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.ui.components.ui.StepContentBlock
import me.rerere.rikkahub.ui.components.ui.stepIconTint
import me.rerere.rikkahub.ui.components.ui.stepLabelColor
import me.rerere.rikkahub.ui.components.ui.stepLabelMaxLines
import me.rerere.rikkahub.ui.components.ui.stepLabelTextStyle
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ui.components.DotLoading
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

@Composable
fun ChainOfThoughtScope.ChatMessageServerToolStep(tool: UIMessagePart.ServerTool) {
    val loading = !tool.isFinished
    val failed = tool.status == ServerToolStatus.FAILED
    ChainOfThoughtStep(
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = if (failed && style == ChainOfThoughtStyle.TEXT) HugeIcons.AlertCircle else HugeIcons.Tools,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed),
                )
            }
        },
        label = {
            Text(
                text = stringResource(R.string.chat_message_tool_call_generic, tool.toolName),
                style = stepLabelTextStyle,
                color = stepLabelColor(failed = failed),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/** 发给模型的运行时通知，例如后台命令结束；展开后显示发给模型的原文 */
@Composable
fun ChainOfThoughtScope.ChatMessageNoticeStep(notice: UIMessagePart.Notice) {
    ChainOfThoughtStep(
        icon = {
            Icon(
                imageVector = HugeIcons.Notification01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = stepIconTint(),
            )
        },
        label = {
            Text(
                text = notice.title,
                style = stepLabelTextStyle,
                color = stepLabelColor(),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            StepContentBlock {
                Text(
                    text = notice.text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
fun ChainOfThoughtScope.ChatMessageToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean = false,
    assistant: Assistant? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: ToolApprovalState.Answered) -> Unit)? = null,
    onReanswerAskUser: (() -> Unit)? = null,
) {
    // ask_user 是交互式问答流程, 不走注册式渲染框架
    if (tool.toolName == PROPOSE_SKILL && tool.isPending) {
        PendingSkillStep(tool, onToolApproval)
        return
    }
    if (tool.toolName == ASK_USER_TOOL_NAME) {
        AskUserToolStep(tool, loading, onToolAnswer, onReanswerAskUser, onToolApproval)
        return
    }

    val renderer = remember(tool.toolName) { ToolUIRegistry.resolve(tool.toolName) }
    val outputJson = remember(tool) {
        if (tool.isExecuted) {
            runCatching {
                JsonInstant.parseToJsonElement(
                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                )
            }.getOrNull()
        } else {
            null
        }
    }
    // 输出不是 JSON (例如超长被截断后只剩文本预览) 时, 定制渲染器读不到任何字段, 详情改用默认渲染展示原文
    val outputUnparsable = tool.isExecuted && outputJson == null
    val context = remember(tool, loading, assistant) {
        ToolUIContext(
            tool = tool,
            arguments = tool.inputAsJson(),
            content = if (tool.isExecuted) outputJson ?: JsonObject(emptyMap()) else null,
            loading = loading,
            assistant = assistant,
        )
    }

    var showResult by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }
    // 文本样式的步骤内容默认收起
    var expanded by remember { mutableStateOf(style == ChainOfThoughtStyle.CARD) }
    val isPending = tool.isPending
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    // 执行出错（含被拒绝）时输出是带 error 字段的 JSON，见 AgentLoop 的 errorOutput
    val failed = isDenied || outputJson?.jsonObjectOrNull?.get("error").let { it != null && it !is JsonNull }
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    val duration = rememberToolDuration(tool, loading)

    // 摘要由注册的渲染器决定; 图片输出与拒绝原因为所有工具通用
    val registration = if (tool.toolName == PROPOSE_SKILL && !failed &&
        outputJson?.jsonObjectOrNull?.get("registered") == JsonPrimitive(true)
    ) (outputJson.jsonObjectOrNull?.get("name") as? JsonPrimitive)?.content else null
    val hasExtraContent = registration != null || renderer.hasSummary(context) || isDenied || images.isNotEmpty()
    // 行点击固定用来打开详情，没有地方切换展开，文本样式下普通摘要就一直收起；
    // 但等待审批（要看清批准的是什么）、被拒绝（拒绝原因）、有图片输出时必须直接显示
    val alwaysShowContent = registration != null || isPending || isDenied || images.isNotEmpty()

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        contentVisible = expanded || alwaysShowContent,
        icon = {
            if (loading) {
                DotLoading(
                    size = 10.dp
                )
            } else {
                Icon(
                    imageVector = if (failed && style == ChainOfThoughtStyle.TEXT) {
                        HugeIcons.AlertCircle
                    } else {
                        renderer.icon(context)
                    },
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed),
                )
            }
        },
        label = {
            Text(
                text = when (tool.toolName) {
                    PROPOSE_SKILL -> when {
                        registration != null -> "已注册技能 · $registration"
                        isDenied -> "已拒绝技能草稿"
                        failed -> "技能注册失败"
                        else -> "提交技能草稿"
                    }
                    READ_SKILL_SOURCE -> if (failed) "读取技能失败" else "参考已有技能"
                    else -> renderer.title(context)
                },
                style = stepLabelTextStyle,
                color = stepLabelColor(failed = failed),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        extra = if (isPending && onToolApproval != null) {
            {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalIconButton(
                        onClick = { showDenyDialog = true },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.chat_message_tool_deny),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    FilledTonalIconButton(
                        onClick = { onToolApproval(tool.toolCallId, true, "") },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = stringResource(R.string.chat_message_tool_approve),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        } else if (duration != null && duration >= 100.milliseconds) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = stepLabelColor(),
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        } else {
            null
        },
        onClick = { showResult = true },
        content = if (hasExtraContent) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (registration != null) {
                        val nav = LocalNavController.current
                        TextButton(onClick = { nav.navigate(Screen.SkillDetail(registration)) }) { Text("编辑技能") }
                    } else {
                        renderer.Summary(context)
                    }
                    if (images.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.wrapContentWidth(),
                        ) {
                            items(images) { image ->
                                ZoomableAsyncImage(
                                    model = image.url,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .height(64.dp)
                                        .wrapContentWidth(),
                                )
                            }
                        }
                    }
                    if (isDenied) {
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        Text(
                            text = stringResource(R.string.chat_message_tool_denied) +
                                if (reason.isNotBlank()) ": $reason" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        } else {
            null
        },
    )

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(tool.toolCallId, false, reason)
            }
        )
    }

    if (showResult) {
        ModalBottomSheet(
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            ),
            onDismissRequest = { showResult = false },
            content = {
                if (outputUnparsable) {
                    DefaultToolPreview(context = context)
                } else {
                    renderer.Preview(
                        context = context,
                        onDismissRequest = { showResult = false },
                    )
                }
            },
        )
    }
}

/**
 * 工具执行耗时；执行中随时间刷新，没有计时（拒绝、问答、旧消息）时为 null
 */
@Composable
private fun rememberToolDuration(tool: UIMessagePart.Tool, loading: Boolean): Duration? {
    val startedAt = tool.startedAt
    val finishedAt = tool.finishedAt
    val running = loading && startedAt != null && finishedAt == null
    val now by produceState(Clock.System.now(), running) {
        while (running) {
            value = Clock.System.now()
            delay(100)
        }
    }
    return when {
        startedAt == null -> null
        finishedAt != null -> finishedAt - startedAt
        running -> now - startedAt
        else -> null
    }
}

@Composable
private fun ChainOfThoughtScope.AskUserToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: ToolApprovalState.Answered) -> Unit)?,
    onReanswer: (() -> Unit)?,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)?,
) {
    val questions = remember(tool.input) { tool.askUserQuestions() }
    val chinese = Locale.current.language == "zh"
    val colors = MaterialTheme.colorScheme
    val request = if (chinese) "请求回复" else "Reply requested"
    // Pending questions are pinned by ChatMessage. Keep the form itself outside the
    // step's expandable detail so a tap cannot hide the controls or lose a draft.
    if (tool.isPending) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(HugeIcons.BubbleChatQuestion, null, Modifier.size(20.dp), tint = colors.primary)
                Text(request, style = MaterialTheme.typography.labelLargeEmphasized, color = colors.primary)
            }
            if (questions.isEmpty()) {
                val error = if (chinese) "问题为空或格式有误，无法回答。" else "The question is missing or invalid."
                Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error)
                if (onToolApproval != null) {
                    FilledTonalButton(
                        onClick = { onToolApproval(tool.toolCallId, false, error) },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(stringResource(R.string.chat_message_tool_deny))
                    }
                }
            } else if (onToolAnswer != null) {
                var draft by rememberAskUserDraft(questions)
                AskUserAnswerFields(questions, draft) { draft = it }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (tool.isContactQuestion && onToolApproval != null) {
                        TextButton(onClick = { onToolApproval(tool.toolCallId, false, "用户跳过了这次提问") }) {
                            Text(if (chinese) "跳过这次" else "Skip this time")
                        }
                    }
                    FilledTonalButton(
                        onClick = { onToolAnswer(tool.toolCallId, questions.askUserAnswer(draft)) },
                        enabled = questions.hasAnswers(draft),
                    ) {
                        Icon(HugeIcons.Tick01, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.chat_message_tool_submit), Modifier.padding(start = 4.dp))
                    }
                }
            } else {
                questions.forEach { Text(it.prompt, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        return
    }

    val saved = remember(tool) { tool.savedAskUserAnswers() }
    val denied = tool.approvalState as? ToolApprovalState.Denied
    val answered = denied == null && (saved.isNotEmpty() || tool.approvalState is ToolApprovalState.Answered)
    var expanded by remember { mutableStateOf(style == ChainOfThoughtStyle.CARD) }
    val busy = loading && !answered && denied == null
    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            if (busy) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = when {
                        denied != null -> HugeIcons.Cancel01
                        answered -> HugeIcons.Tick01
                        else -> HugeIcons.BubbleChatQuestion
                    },
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(),
                )
            }
        },
        label = {
            Text(
                text = when {
                    denied != null -> stringResource(R.string.chat_message_tool_denied)
                    !expanded && questions.size == 1 -> questions.first().prompt
                    answered -> if (chinese) "已回复" else "Answered"
                    questions.size > 1 -> stringResource(R.string.chat_message_tool_ask_questions, questions.size)
                    else -> request
                },
                style = stepLabelTextStyle,
                color = stepLabelColor(),
                modifier = Modifier.shimmer(isLoading = busy),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                questions.forEach { question ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(question.prompt, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        saved[question.id]?.let { value ->
                            Text(value, style = MaterialTheme.typography.titleSmallEmphasized, color = colors.primary)
                        }
                    }
                }
                if (saved.isEmpty()) {
                    val recorded = remember(tool) { denied?.reason ?: tool.savedAskUserAnswerText() }
                    if (recorded.isNotBlank()) {
                        Text(recorded, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                if (onReanswer != null && questions.isNotEmpty() &&
                    (tool.isExecuted || tool.approvalState is ToolApprovalState.Answered)
                ) {
                    FilledTonalButton(onClick = onReanswer, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.chat_message_tool_ask_reanswer))
                    }
                }
            }
        },
    )
}

@Composable
internal fun ToolDenyReasonDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var reason by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.chat_message_tool_deny_dialog_title))
        },
        text = {
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                label = { Text(stringResource(R.string.chat_message_tool_deny_dialog_hint)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(reason) }) {
                Text(stringResource(R.string.chat_message_tool_deny))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
