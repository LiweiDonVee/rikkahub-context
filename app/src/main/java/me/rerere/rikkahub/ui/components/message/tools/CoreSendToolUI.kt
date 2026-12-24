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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Message01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.coreassistant.decodeCoreSendArgs
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskKind
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.context.icon
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun contactTargetLabel(id: Uuid, showModel: Boolean): String = key(id, showModel) {
    val service = koinInject<ChatService>()
    val settings = LocalSettings.current
    val label by produceState("正在核对目标", settings) {
        value = try {
            val chat = service.getConversation(id)
            if (chat == null) "找不到目标会话" else buildString {
                append(settings.getAssistantOf(chat).name.ifBlank { "默认助手" })
                append(" · ")
                append(chat.title.ifBlank { "未命名会话" })
                if (showModel) settings.getChatModelOf(chat)?.let { append("\n模型 · ${it.modelId}") }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            "无法核对目标会话"
        }
    }
    "$label · " + id.toString().takeLast(6)
}

internal object CoreSendToolUI : ToolUIRenderer {
    override val toolName = "rikka_send"
    override fun icon(context: ToolUIContext) = HugeIcons.Message01

    @Composable
    override fun title(context: ToolUIContext) = when (context.arguments.getStringContent("kind")) {
        "agent" -> "委托另一会话的助手"
        "question" -> "到另一会话提问"
        "message" -> "给另一会话留言"
        else -> "跨会话发送"
    }

    override fun hasSummary(context: ToolUIContext) = true

    @Composable
    override fun Summary(context: ToolUIContext) = Details(context, null)

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        Column(
            Modifier.fillMaxHeight(0.8f).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title(context), style = MaterialTheme.typography.headlineSmall)
            Details(context, onDismissRequest)
        }
    }

    @Composable
    private fun Details(context: ToolUIContext, dismiss: (() -> Unit)?) {
        val args = remember(context.arguments) { runCatching { decodeCoreSendArgs(context.arguments) }.getOrNull() }
        val receiptId = context.content.getStringContent("conversation_id")
        val id = remember(receiptId, args?.conversationId) {
            runCatching { Uuid.parse(receiptId ?: args?.conversationId.orEmpty()) }.getOrNull()
        }
        val kind = remember(args) { runCatching { args?.type() }.getOrNull() }
        if (id == null || args == null || kind == null) {
            Text(if (context.loading) "正在准备消息" else "请检查目标会话和消息参数")
            return
        }
        val receipt = context.content.getStringContent("status")
        val target = context.content.getStringContent("title") ?: contactTargetLabel(id, kind == CoreTaskKind.Agent)
        if (receipt != null && dismiss == null) {
            Text(target, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        } else CardGroup {
            item(
                leadingContent = { CardGroupIcon(kind.icon) },
                headlineContent = { Text(target) },
                supportingContent = {
                    Text(when (kind) {
                        CoreTaskKind.Message -> "仅在目标会话留下原文，不调用对方模型。"
                        CoreTaskKind.Question -> "由人在目标会话作答，答复传回本会话继续处理，可能产生模型费用。"
                        CoreTaskKind.Agent -> "对方助手将使用目标会话的上下文和模型处理，回答会传回本会话，可能产生模型费用。"
                    })
                },
            )
            item(
                headlineContent = { Text(args.prompt) },
                supportingContent = {
                    Column {
                        if (kind == CoreTaskKind.Question) {
                            Text(if (args.options.isEmpty()) "自由回答" else "单选 · " + args.options.joinToString(" / "))
                        }
                        if (args.afterReply.isNotBlank()) Text("答复后 · ${args.afterReply}")
                    }
                },
            )
        }
        val status = when (receipt) {
            "delivered" -> "已送达"
            "waiting_reply" -> "已送达，已向对方请求回复"
            "waiting_approval" -> "已送达，已向对方请求确认"
            "replied" -> "已收到回答"
            "failed" -> "发送或执行失败"
            else -> null
        }
        if (status != null) Text(status, style = MaterialTheme.typography.titleSmall)
        if (receipt == "failed") context.content.getStringContent("detail")?.let { Text(it) }
        context.content.getStringContent("error")?.let {
            Text(it.lineSequence().first().substringAfter("] "), color = MaterialTheme.colorScheme.error)
        }
        context.content.getStringContent("answer")?.let { Text(it, maxLines = if (dismiss == null) 4 else Int.MAX_VALUE) }
        if (receiptId != null) OpenTarget(id, dismiss)
    }

    @Composable
    private fun OpenTarget(id: Uuid, dismiss: (() -> Unit)?) {
        val navigator = LocalNavController.current
        val service = koinInject<ChatService>()
        val scope = rememberCoroutineScope()
        var missing by remember(id) { mutableStateOf(false) }
        TextButton(onClick = {
            scope.launch {
                try {
                    if (service.getConversation(id) == null) {
                        missing = true
                        return@launch
                    }
                    dismiss?.invoke()
                    navigator.navigateToChat(Screen.Chat(id = id.toString()))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    missing = true
                }
            }
        }) { Text(if (missing) "目标会话无法打开" else "打开目标会话") }
    }
}
