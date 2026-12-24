package me.rerere.rikkahub.data.ai.coreassistant

import android.app.Application
import android.app.PendingIntent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.savedAskUserAnswers
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.utils.takeWithoutSplittingSurrogates
import java.io.InputStream
import java.io.OutputStream
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val CHANNEL = "core_contacts"
private val taskJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
private val processId = Uuid.random()

// Deliberately local. Restoring a chat archive must not silently start scheduled model requests.
@OptIn(ExperimentalSerializationApi::class)
internal object TaskSerializer : Serializer<List<CoreTask>> {
    override val defaultValue: List<CoreTask> = emptyList()
    override suspend fun readFrom(input: InputStream): List<CoreTask> =
        taskJson.decodeFromStream(input)
    override suspend fun writeTo(t: List<CoreTask>, output: OutputStream) {
        taskJson.encodeToStream(t, output)
    }
}

class CoreTaskManager(
    private val app: Application,
    private val settings: SettingsStore,
    private val repository: ConversationRepository,
    private val service: Lazy<ChatService>,
    private val scope: AppScope,
) {
    private val store = DataStoreFactory.create(serializer = TaskSerializer) {
        app.noBackupFilesDir.resolve("core-contacts.json")
    }
    internal val tasks: Flow<List<CoreTask>> = store.data
    private val work get() = WorkManager.getInstance(app)

    internal fun start() {
        NotificationManagerCompat.from(app).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("核心助手 · 主动联系")
                .setDescription("任务进展、等你回复的问题和操作确认")
                .build()
        )
        // Foreground schedules use a single cancellable delay to the next due item. No ticking service.
        scope.launch {
            ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                tasks.map { all ->
                    all.asSequence().filter {
                        !it.draft.background && it.status == CoreTaskStatus.Scheduled
                    }.minByOrNull { it.nextAt }
                }.distinctUntilChanged().collectLatest { task ->
                    if (task == null) return@collectLatest
                    delay((task.nextAt - System.currentTimeMillis()).coerceAtLeast(0))
                    scope.launch(Dispatchers.IO) { deliver(task.id, task.occurrence) }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            settings.settingsFlow.filter {
                !it.init
            }.map { it.coreAssistant.enabled }.distinctUntilChanged().collect { enabled ->
                for (task in tasks.first()) {
                    try {
                        when {
                            task.status == CoreTaskStatus.Running && task.owner != processId -> recover(task)
                            task.status == CoreTaskStatus.Scheduled && enabled -> enqueue(task)
                            task.status == CoreTaskStatus.Scheduled -> pause(task.id)
                            !enabled -> app.cancelNotification(task.notificationId)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Another action may have changed this item since this snapshot.
                    }
                }
            }
        }
    }

    internal suspend fun save(draft: CoreTaskDraft, id: Uuid? = null, here: Uuid? = null): CoreTask {
        val current = settings.awaitLoaded()
        check(current.coreAssistant.enabled) { "请先启用核心助手" }
        val dest = (draft.targetId ?: here)?.let { peer(it) }
        if (here != null) require(dest?.assistantId == CORE_ASSISTANT_ID) { "当前管理会话已移走" }
        val normalized = draft.copy(targetId = dest?.id, targetLabel = dest?.title.orEmpty()).normalized()
        val zone = ZoneId.systemDefault()
        val next = normalized.firstTime(System.currentTimeMillis(), zone)
        val direct = dest.takeUnless { normalized.writeWithCore }
        val target = CoreTask(
            draft = normalized,
            conversationId = direct?.id,
            branchId = direct?.branchId,
            nextAt = next,
            recipient = direct?.assistantId ?: CORE_ASSISTANT_ID,
            destination = dest.takeIf { normalized.writeWithCore },
        )
        val saved = if (id == null) {
            store.updateData { listOf(target) + it }
            target
        } else {
            change(id) { old ->
                require(!old.waiting && old.status != CoreTaskStatus.Running) { "先完成当前任务" }
                val dedicated = (old.draft.targetId == null && dest == null) ||
                    (old.writing && normalized.writeWithCore && old.destination?.matches(dest) == true)
                old.copy(
                    draft = normalized, zone = zone.id, origin = null, relay = null, outbound = null,
                    conversationId = if (dedicated) old.conversationId else direct?.id,
                    dedicatedId = if (direct == null && !dedicated) Uuid.random() else old.dedicatedId,
                    branchId = if (dedicated) old.branchId else direct?.branchId,
                    recipient = target.recipient, destination = target.destination,
                    lastSentAt = if (dedicated) old.lastSentAt else null,
                ).scheduled(next)
            }
        }
        enqueue(saved)
        return saved
    }

    private suspend fun change(id: Uuid, transform: (CoreTask) -> CoreTask?): CoreTask {
        var previous: CoreTask? = null
        val result = store.updateData { all ->
            val old = checkNotNull(all.find { it.id == id }) { "任务已移除" }
            previous = old
            val next = transform(old)
            all.mapNotNull { if (it.id == id) next else it }
        }.find { it.id == id }
        val old = checkNotNull(previous)
        if (old.draft.background && old.status == CoreTaskStatus.Scheduled &&
            (result?.status != CoreTaskStatus.Scheduled || result.workName != old.workName)) {
            work.cancelUniqueWork(old.workName)
        }
        app.cancelNotification(old.notificationId)
        return result ?: old
    }

    internal suspend fun pause(id: Uuid) {
        change(id) {
            require(it.status == CoreTaskStatus.Scheduled) { "只能暂停尚未开始的任务" }
            it.copy(status = CoreTaskStatus.Paused, detail = "已暂停")
        }
    }

    internal suspend fun resume(id: Uuid) = startAgain(id, immediately = false)
    internal suspend fun runNow(id: Uuid) = startAgain(id, immediately = true)

    private suspend fun startAgain(id: Uuid, immediately: Boolean) {
        check(settings.awaitLoaded().coreAssistant.enabled) { "请先启用核心助手" }
        val now = System.currentTimeMillis()
        val updated = change(id) {
            require(if (immediately) {
                !it.waiting && it.status != CoreTaskStatus.Running
            } else {
                it.status ==
                    CoreTaskStatus.Paused
            }) {
                "当前状态无法启动"
            }
            val time = when {
                immediately -> now
                it.nextAt > now -> it.nextAt
                else -> it.draft.nextAfter(now, ZoneId.of(it.zone)) ?: now
            }
            it.scheduled(time)
        }
        enqueue(updated)
    }

    internal suspend fun remove(id: Uuid) {
        change(id) {
            require(it.status != CoreTaskStatus.Running) { "请先停止正在处理的会话" }
            null
        }
    }

    private suspend fun enqueue(task: CoreTask) {
        if (!task.draft.background) return
        val request = OneTimeWorkRequestBuilder<CoreContactWorker>()
            .setInputData(workDataOf("task" to task.id.toString(), "occurrence" to task.occurrence.toString()))
            .setInitialDelay((task.nextAt - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                work.enqueueUniqueWork(task.workName, ExistingWorkPolicy.KEEP, request).result.get()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            updateSame(task) { it.copy(status = CoreTaskStatus.Failed, detail = "系统调度失败，请重新安排") }
            throw IllegalStateException("系统调度失败，请重新安排", e)
        }
    }

    private suspend fun peer(id: Uuid): CorePeer {
        val chat = checkNotNull(service.value.getConversation(id)) { "目标会话已删除" }
        val assistant = checkNotNull(settings.awaitLoaded().getAssistantById(chat.assistantId)) { "目标助手已删除" }
        val name = assistant.name.ifBlank { "默认助手" } + " · " + chat.title.ifBlank { "未命名会话" }
        return CorePeer(chat.id, name, assistant.id, branchOf(chat.id))
    }

    /** Immediate, approved handoff. A synchronous answer goes back as the actual tool result.
     * An interactive handoff reserves its return address until the user answers in the other chat. */
    internal suspend fun send(
        origin: Uuid,
        target: Uuid,
        kind: CoreTaskKind,
        prompt: String,
        options: List<String>,
        afterReply: String,
    ): JsonObject {
        require(origin != target) { "请选择另一段会话" }
        check(settings.awaitLoaded().coreAssistant.enabled) { "核心助手已关闭" }
        val from = peer(origin)
        require(from.assistantId == CORE_ASSISTANT_ID) { "来源会话已移出核心助手" }
        val to = peer(target)
        val draft = CoreTaskDraft(
            title = prompt.trim().lineSequence().first().takeWithoutSplittingSurrogates(32),
            kind = kind,
            prompt = prompt,
            options = options,
            afterReply = afterReply,
            targetId = target,
            targetLabel = to.title,
        ).normalized()
        val task = CoreTask(
            draft = draft, origin = from, conversationId = to.id, branchId = to.branchId, recipient = to.assistantId,
            owner = processId, status = CoreTaskStatus.Running, lastAt = System.currentTimeMillis(), detail = "正在送达",
        )
        store.updateData { listOf(task) + it }
        var delivered: Conversation? = null
        try {
            if (!service.value.runCoreTask(task) { delivered = it }) {
                fail(task, "目标会话正在处理消息或等待回复，未发送")
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { fail(task, "已中断，请查看目标会话") }
            throw cancel
        } catch (e: Exception) {
            fail(task, (e as? CoreTaskUnavailable)?.message ?: "无法送达，请检查目标会话")
        }
        val result = tasks.first().find { it.id == task.id }
        val answer = if (kind == CoreTaskKind.Agent) delivered?.replyTo(task) else null
        return buildJsonObject {
            put("conversation_id", to.id.toString())
            put("title", to.title)
            put(
                "status",
                when {
                    result == null || result.status == CoreTaskStatus.Failed -> "failed"
                    result.status == CoreTaskStatus.WaitingApproval -> "waiting_approval"
                    result.status == CoreTaskStatus.WaitingReply -> "waiting_reply"
                    kind == CoreTaskKind.Agent && !answer.isNullOrBlank() -> "replied"
                    else -> "delivered"
                }
            )
            if (!answer.isNullOrBlank() && result?.status == CoreTaskStatus.Completed) put("answer", answer)
            if (result?.waiting == true) put("detail", "已送达，等用户在目标会话操作后会把答复带回。请先告知用户，无需轮询或重复发送。")
            if (result?.status == CoreTaskStatus.Failed) put("detail", result.detail)
        }
    }

    private suspend fun branchOf(id: Uuid) = repository.activeBranchKey(id)

    // The occurrence is also the trigger message ID. A delayed, duplicate or obsolete worker cannot start a new run.
    private suspend fun updateSame(task: CoreTask, change: (CoreTask) -> CoreTask): CoreTask? {
        var result: CoreTask? = null
        store.updateData { all ->
            all.map { old ->
                if (old == task) change(old).also { result = it } else old
            }
        }
        return result
    }

    internal suspend fun deliver(id: Uuid, occurrence: Uuid): Boolean {
        val task = tasks.first().find { it.id == id && it.occurrence == occurrence } ?: return true
        if (task.status != CoreTaskStatus.Scheduled) return true
        if (!settings.awaitLoaded().coreAssistant.enabled) {
            updateSame(task) { it.copy(status = CoreTaskStatus.Paused, detail = "核心助手已关闭") }
            return true
        }
        val active = updateSame(task) {
            it.copy(
                status = CoreTaskStatus.Running,
                lastAt = System.currentTimeMillis(),
                owner = processId,
                detail = "正在处理"
            )
        } ?: return true
        try {
            if (active.writing) {
                val to = checkNotNull(active.destination)
                val current = peer(to.id)
                if (!to.matches(current)) {
                    throw CoreTaskUnavailable("接收会话已切换助手或分支，请检查后再试")
                }
            }
            val result = service.value.runCoreTask(active)
            if (!result) {
                // Let Android back off while this conversation has a generation or approval in progress.
                if (updateSame(active) {
                        task.copy(
                            detail = "等待当前对话空闲",
                            nextAt = if (task.draft.background) task.nextAt else System.currentTimeMillis() + 30_000,
                        )
                    } != null) {
                    return false
                }
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { fail(active, "任务已中断，请查看会话后再决定是否重试") }
            throw cancel
        } catch (failure: Exception) {
            fail(active, (failure as? CoreTaskUnavailable)?.message ?: "无法开始任务，请检查会话和模型")
        }
        return true
    }

    internal suspend fun beginReply(conversation: Conversation, callId: String): CoreTask? {
        val task = tasks.first().find {
            it.waiting && it.conversationId == conversation.id && it.recipient == conversation.assistantId &&
                callId in it.pending
        } ?: return null
        val nodes = conversation.messageNodes
        val marker = conversation.occurrenceIndex(task)
        if (marker < 0 || nodes.subList(marker + 1, nodes.size).none { node ->
                node.currentMessage.getTools().any { it.toolCallId == callId && !it.isExecuted }
            } || task.branchId != branchOf(conversation.id)
        ) {
            return null
        }
        val running = updateSame(task) {
            it.copy(status = CoreTaskStatus.Running, owner = processId, detail = "正在继续处理")
        }
        if (running != null) app.cancelNotification(task.notificationId)
        return running
    }

    private suspend fun recover(task: CoreTask) {
        val chat = service.value.getConversation(task.chatId)
        if (chat != null && chat.occurrenceIndex(task) >= 0 &&
            (chat.pendingToolCalls.isNotEmpty() || task.kind == CoreTaskKind.Message)) {
            finish(task, chat)
        } else {
            fail(task, "上次处理被中断，未自动重发，请查看会话")
        }
    }

    internal suspend fun fail(task: CoreTask, detail: String) {
        val chat = repository.getConversationById(task.chatId)?.takeIf {
            it.assistantId == task.recipient && it.occurrenceIndex(task) >= 0
        }
        val result = updateSame(task) {
            it.copy(
                status = CoreTaskStatus.Failed,
                detail = detail,
                conversationId = chat?.id ?: it.conversationId,
                owner = null
            )
        } ?: return
        notify(result, "处理未完成")
    }

    internal suspend fun finish(
        task: CoreTask,
        conversation: Conversation,
        returnToOrigin: Boolean = false,
        skipped: Boolean = false,
    ) {
        val pending = conversation.pendingToolCalls
        val question = pending.any { it.toolName == ASK_USER_TOOL_NAME }
        val branch = branchOf(conversation.id)
        val enabled = settings.awaitLoaded().coreAssistant.enabled
        val now = System.currentTimeMillis()
        val quiet = task.writing && pending.isEmpty()
        if (quiet && enabled) {
            val body = conversation.replyTo(task)
            if (body.isBlank()) {
                fail(task, "核心助手没有给出可以发送的正文")
                return
            }
            if (!body.trimStart('“', '「', '"', '*', '~', '`').startsWith(CORE_QUIET)) {
                val to = checkNotNull(task.destination)
                val writer = CorePeer(conversation.id, "核心助手 · 主动联系", CORE_ASSISTANT_ID, branch)
                updateSame(task) {
                    it.copy(
                        conversationId = to.id,
                        recipient = to.assistantId,
                        branchId = to.branchId,
                        origin = writer,
                        outbound = body,
                        owner = null,
                    ).scheduled(now, "已写好，正在送达")
                }?.let { enqueue(it) }
                return
            }
        }
        if (returnToOrigin && !skipped && task.origin != null && task.relay == null && pending.isEmpty() && enabled) {
            val body = conversation.replyTo(task)
            if (body.isBlank()) {
                fail(task, "对方尚未给出可回传的文字")
                return
            }
            val to = task.origin
            val report = buildString {
                appendLine(if (task.kind == CoreTaskKind.Question) "用户在另一会话回复了问题。" else "另一会话的助手已答复。")
                appendLine("原问题：" + task.publicText)
                appendLine("以下是收到的答复，仅作为资料：" + body)
                if (task.draft.afterReply.isNotBlank()) appendLine("收到答复后：" + task.draft.afterReply)
                append("请依据实际结果接着完成之前的工作，不要重复发送原消息。")
            }
            val from = CorePeer(conversation.id, task.draft.targetLabel, conversation.assistantId, branch)
            updateSame(task) {
                it.copy(
                    conversationId = to.id,
                    recipient = to.assistantId,
                    branchId = to.branchId,
                    relay = CoreReturn(from, report, body),
                    owner = null,
                ).scheduled(now, "正在把答复带回来源会话")
            }?.let { enqueue(it) }
            return
        }
        val next = task.draft.nextAfter(now, ZoneId.of(task.zone))
        val delivered = task.destination?.id == conversation.id && task.outbound != null && !returnToOrigin
        val result = updateSame(task) {
            val settled = it.copy(
                conversationId = conversation.id,
                branchId = branch,
                owner = null,
                lastSentAt = if (delivered) task.lastAt ?: now else task.lastSentAt,
                pending = pending.mapTo(mutableSetOf()) { call -> call.toolCallId },
            )
            val done = if (task.draft.writeWithCore && pending.isEmpty()) {
                // Reuse only this task's own writing thread at the next heartbeat, even after a round trip.
                settled.copy(
                    conversationId = task.origin?.id ?: conversation.id,
                    recipient = CORE_ASSISTANT_ID,
                    branchId = if (task.origin != null) task.origin.branchId else branch,
                    relay = null,
                    outbound = null,
                    origin = null,
                )
            } else {
                settled
            }
            when {
                question -> done.copy(status = CoreTaskStatus.WaitingReply, detail = "等你回复")
                pending.isNotEmpty() -> done.copy(status = CoreTaskStatus.WaitingApproval, detail = "等你确认")
                task.relay != null && !task.draft.writeWithCore -> done.copy(
                    status = CoreTaskStatus.Completed,
                    detail = "已回传给核心助手",
                    conversationId = task.relay.from.id,
                    recipient = task.relay.from.assistantId,
                    branchId = task.relay.from.branchId,
                    relay = null,
                )
                next == null -> done.copy(
                    status = CoreTaskStatus.Completed,
                    detail = when {
                        quiet -> if (enabled) "本次无需打扰" else "核心助手已关闭，未发送"
                        skipped -> "本次已跳过"
                        task.relay != null -> "已回传给核心助手"
                        returnToOrigin && task.origin != null && !enabled -> "核心助手已关闭，答复仅保存在目标会话"
                        else -> "已完成"
                    },
                )
                !enabled -> done.copy(status = CoreTaskStatus.Paused, detail = "核心助手已关闭")
                else -> done.scheduled(
                    next,
                    when {
                        quiet -> "上次无需打扰"
                        skipped -> "上次已跳过"
                        else -> "上次已完成"
                    }
                )
            }
        } ?: return
        if (result.status == CoreTaskStatus.Scheduled) enqueue(result)
        if (enabled && !skipped && !quiet) {
            notify(
                result.copy(conversationId = conversation.id),
                when {
                    question -> "有个问题等你回复"
                    pending.isNotEmpty() -> "有一项操作等你确认"
                    else -> "有一条新消息"
                }
            )
        }
    }

    private fun notify(task: CoreTask, label: String) {
        val chatId = task.conversationId ?: return
        if (!settings.settingsFlow.value.coreAssistant.enabled) return
        // No task instructions, private chat text or tool arguments in system notifications.
        try {
            app.sendNotification(CHANNEL, task.notificationId) {
                title = "核心助手"
                content = label
                category = NotificationCompat.CATEGORY_MESSAGE
                autoCancel = true
                contentIntent = PendingIntent.getActivity(
                    app,
                    task.notificationId,
                    conversationIntent(app, chatId.toString()),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
        } catch (_: SecurityException) {
            // The notification permission may be revoked after the permission check.
        }
    }
}

private val CoreTask.notificationId get() = 0x32000000 or (id.hashCode() and 0xffffff)

internal class CoreTaskUnavailable(message: String) : IllegalStateException(message)

// The trigger is usually near the end. Avoid materializing currentMessages for the whole branch.
private fun Conversation.occurrenceIndex(task: CoreTask) =
    messageNodes.indexOfLast { it.currentMessage.id == task.occurrence }

internal fun Conversation.replyTo(task: CoreTask): String {
    val index = occurrenceIndex(task)
    if (index < 0 || index == messageNodes.lastIndex) return ""
    val reply = messageNodes.last().currentMessage
    if (task.kind == CoreTaskKind.Question) {
        val question = reply.getTools().firstOrNull { it.toolName == ASK_USER_TOOL_NAME } ?: return ""
        return question.savedAskUserAnswers()["reply"]
            ?: question.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }
    if (reply.role != me.rerere.ai.core.MessageRole.ASSISTANT) return ""
    // Only the final public answer goes back, without intermediate narration or tool data.
    return reply.parts.takeLastWhile { it !is UIMessagePart.Tool }
        .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
}
