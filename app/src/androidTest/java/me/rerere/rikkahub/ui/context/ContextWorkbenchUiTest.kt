package me.rerere.rikkahub.ui.context

import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.data.ai.coreassistant.CORE_ASSISTANT_ID
import me.rerere.rikkahub.data.ai.coreassistant.CoreTask
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskDraft
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskKind
import me.rerere.rikkahub.data.ai.coreassistant.CoreRepeat
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskManager
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskStatus
import me.rerere.rikkahub.data.ai.coreassistant.currentCorePlan
import me.rerere.rikkahub.data.model.PromptInjection
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.swipeLeft
import androidx.test.espresso.action.ViewActions.swipeRight
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.LoopbackProvider
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.forkConversationTitle
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.tavern.TavernChatJsonl
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.ui.components.context.AskUserHistoryAnchor
import me.rerere.rikkahub.ui.components.context.AskUserReanswerSheet
import me.rerere.rikkahub.ui.components.context.ContextConversationPicker
import me.rerere.rikkahub.ui.components.context.ContextInsertionSheet
import me.rerere.rikkahub.ui.components.context.ContextWorkbench
import me.rerere.rikkahub.ui.components.context.MessagePartsEditor
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantPresetMessages
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantRoleplayPage
import me.rerere.rikkahub.ui.pages.chat.ConversationBranchComparisonSheet
import me.rerere.rikkahub.ui.pages.chat.ConversationQuestionsSheet
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ui.toast.rememberToasterState
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Instant
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ContextWorkbenchUiTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val conversationId = Uuid.random()
    private val service get() = GlobalContext.get().get<ChatService>()
    private val settings get() = GlobalContext.get().get<SettingsStore>()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var createdConversation = false
    private var temporaryAssistant: Uuid? = null
    private var previousAssistant: Uuid? = null
    private val extraConversations = mutableListOf<Uuid>()
    private val extraAssistants = mutableListOf<Uuid>()

    @After fun cleanup() = runBlocking {
        scenario?.close()
        extraConversations.forEach { service.removeConversationReference(it); service.deleteConversation(it) }
        if (extraAssistants.isNotEmpty()) settings.update { it.copy(assistants = it.assistants.filterNot { a -> a.id in extraAssistants }) }
        if (createdConversation) { service.removeConversationReference(conversationId); service.deleteConversation(conversationId) }
        temporaryAssistant?.let { id -> settings.update { it.copy(assistants = it.assistants.filterNot { a -> a.id == id }, assistantId = previousAssistant ?: it.assistantId) } }
        Unit
    }
    private suspend fun persist(message: UIMessage) = persist(listOf(message))
    private suspend fun persist(messages: List<UIMessage>) {
        GlobalContext.get().get<ConversationRepository>().insertConversation(Conversation.ofId(conversationId, messages = messages.map { MessageNode.of(it) }).copy(title = "Context UI fixture"))
        service.addConversationReference(conversationId); service.initializeConversation(conversationId); createdConversation = true
    }
    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        scenario!!.onActivity { activity -> activity.setContent {
            val state by settings.settingsFlow.collectAsState()
            CompositionLocalProvider(LocalSettings provides state, LocalToaster provides rememberToasterState(), LocalNavController provides Navigator(mutableListOf(Screen.Chat(conversationId.toString())))) {
                RikkahubTheme(ColorMode.LIGHT) { Surface(Modifier.fillMaxSize(), color = CustomColors.topBarColors.containerColor) { content() } }
            }
        } }
    }
    @Test fun coreAssistantRemembersAcrossChatsAndEditsFromTheWorkbenchOnlyAfterApproval() = runBlocking {
        val initial = settings.awaitLoaded()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val memories = GlobalContext.get().get<MemoryRepository>()
        val key = CORE_ASSISTANT_ID.toString()
        check(initial.assistants.none { it.id == CORE_ASSISTANT_ID } && memories.getFiles(key).isEmpty())
        check(repo.getConversationsOfAssistant(CORE_ASSISTANT_ID).first().isEmpty())
        val replies = java.util.concurrent.LinkedBlockingQueue<String>()
        fun sse(delta: String, finish: String): String {
            fun chunk(data: String, reason: String) =
                """data: {"id":"chatcmpl-core","object":"chat.completion.chunk","created":1700000000,"model":"core-fixture","choices":[{"index":0,"delta":$data,"finish_reason":$reason}]}""" + "\n\n"
            return chunk(delta, "null") + chunk("{}", JsonPrimitive(finish).toString()) + "data: [DONE]\n\n"
        }
        fun text(content: String) = sse("""{"role":"assistant","content":${JsonPrimitive(content)}}""", "stop")
        fun tool(name: String, args: JsonObject) = sse(
            """{"role":"assistant","tool_calls":[{"index":0,"type":"function","id":"call_$name","function":{"name":"$name","arguments":${JsonPrimitive(args.toString())}}}]}""",
            "tool_calls",
        )
        val context = instrumentation.targetContext
        val openDrawer = context.getString(R.string.chat_page_open_conversation_list)
        val body = "Olive orchard fixture"
        val change = "Olive orchard revised"
        val preference = "Prefer diagrams on paper"
        val done = """{"id":"chatcmpl-memory","model":"memory-fixture","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant","content":"Reviewed"},"finish_reason":"stop"}]}"""
        val write = """{"id":"chatcmpl-memory","model":"memory-fixture","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant","tool_calls":[{"id":"call_bg","type":"function","function":{"name":"memory_write","arguments":"{\"path\":\"/profile.md\",\"if_version\":\"new\",\"content\":\"Archivist fixture\"}"}}]},"finish_reason":"tool_calls"}]}"""
        val backgroundReplies = java.util.concurrent.LinkedBlockingQueue(listOf(write, done))
        LoopbackProvider(done, nextResponse = { backgroundReplies.poll() ?: done }).use { background ->
            LoopbackProvider("", stream = true, nextResponse = { replies.poll() ?: text("Unexpected step") }).use { server ->
                val model = Model(modelId = "core-fixture", displayName = "Core Local", abilities = listOf(ModelAbility.TOOL))
                val bg = Model(modelId = "memory-fixture", abilities = listOf(ModelAbility.TOOL))
                val provider = ProviderSetting.OpenAI(name = "Core loopback", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model))
                val organizer = ProviderSetting.OpenAI(name = "Memory loopback", baseUrl = background.baseUrl, apiKey = "fixture", models = listOf(bg))
                val mode = PromptInjection.ModeInjection(name = "Studio", content = "LIVE_INJECTION")
                val writer = Assistant(name = "提示词样本", systemPrompt = "LINKED_PROMPT", chatModelId = model.id)
                val reader = Assistant(name = "注入样本", systemPrompt = "UNSELECTED_PROMPT", modeInjectionIds = setOf(mode.id), chatModelId = model.id)
                val message = UIMessage.assistant(body)
                settings.update {
                    it.copy(providers = it.providers + listOf(provider, organizer), assistants = it.assistants + listOf(writer, reader),
                        chatModelId = model.id, fastModelId = model.id, memoryModelId = bg.id,
                        assistantId = writer.id, modeInjections = it.modeInjections + mode,
                        enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false)
                }
                fun sent(): JsonObject {
                    val packet = server.bodies.poll(12, TimeUnit.SECONDS)
                    if (packet == null) screenshot("core-missing-request.png")
                    assertEquals("POST /v1/chat/completions HTTP/1.1", server.requestLines.poll())
                    return Json.parseToJsonElement(requireNotNull(packet)).jsonObject
                }
                fun JsonObject.tools() = getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
                fun clickSource(label: String, name: String) {
                    revealText(label)
                    click(label)
                    waitFor { findText("选择" + label + "来源") != null }
                    click(name)
                    waitFor { findText("关闭核心助手") != null }
                }
                val target = extraConversation("Orchard planning", writer.id, listOf(UIMessage.user("Draft"), message))
                try {
                    reopenReplayTarget(target, body)
                    val ordinary = service.authorizedContextTools(target.id)
                    assertFalse(ordinary.any { it.name.startsWith("rikka_") })
                    click(openDrawer)
                    click("核心助手")
                    waitFor { findText("启用并开始对话") != null }
                    screenshot("core-onboarding.png")
                    clickSource("系统提示词", writer.name)
                    clickSource("提示词注入", reader.name)
                    screenshot("core-linked.png")
                    click("启用并开始对话")
                    waitFor { findText("关闭核心助手") == null && findText(openDrawer) != null }
                    assertTrue(server.bodies.isEmpty())
                    val activated = settings.awaitLoaded()
                    assertEquals(writer.id, activated.coreAssistant.promptSourceId)
                    assertEquals(reader.id, activated.coreAssistant.injectionSourceId)
                    assertTrue(activated.assistants.single { it.id == CORE_ASSISTANT_ID }.autoConsolidateMemory)
                    // Reproduce a real model appending to a missing file, then following the conflict receipt.
                    replies.add(tool("memory_append", buildJsonObject {
                        put("path", "/preferences.md"); put("content", preference); put("if_version", "new")
                    }))
                    replies.add(tool("memory_write", buildJsonObject {
                        put("path", "/preferences.md"); put("content", preference); put("if_version", "new")
                    }))
                    replies.add(text("Preference noted"))
                    setText("", "I am an archivist. Please remember my diagram preference.")
                    click(context.getString(R.string.send))
                    val first = sent()
                    val firstSystem = first.getValue("messages").toString()
                    assertTrue(firstSystem.contains("核心助手"))
                    assertTrue(firstSystem.contains("LINKED_PROMPT"))
                    assertTrue(firstSystem.contains("LIVE_INJECTION"))
                    assertFalse(firstSystem.contains("UNSELECTED_PROMPT"))
                    assertFalse(firstSystem.contains(body))
                    assertTrue("主动维护长期记忆" in first.getValue("messages").toString())
                    assertFalse("By default, do not write during the conversation" in first.getValue("messages").toString())
                    assertTrue(first.tools().containsAll(listOf("memory_write", "rikka_find", "rikka_read", "rikka_edit", "rikka_transfer", "rikka_manage", "rikka_settings_read", "rikka_memory")))
                    val conflict = sent().getValue("messages").toString()
                    assertTrue("call_memory_append" in conflict && "does not exist" in conflict)
                    assertTrue(sent().getValue("messages").toString().contains("call_memory_write"))
                    waitFor {
                        findText("Preference noted", substring = true) != null &&
                            findText(context.getString(R.string.chat_message_tool_memory_unchanged)) != null &&
                            findText(context.getString(R.string.chat_message_tool_create_memory)) != null
                    }
                    assertNull(findText(context.getString(R.string.chat_message_tool_edit_memory)))
                    assertEquals(preference, memories.getFile(key, "/preferences.md")?.content)
                    screenshot("core-memory.png")
                    val coreChat = repo.getConversationsOfAssistant(CORE_ASSISTANT_ID).first { it.isNotEmpty() }.single()
                    val guarded = service.authorizedContextTools(coreChat.id).single { it.name == "rikka_find" }
                    settings.update { old ->
                        old.copy(assistants = old.assistants.map { if (it.id == writer.id) it.copy(systemPrompt = "UPDATED_LINK") else it })
                    }
                    reopenReplayTarget(target, body)
                    val organized = withTimeout(30_000) {
                        memories.getFilesFlow(key).first { files -> files.any { it.path == "/profile.md" } }
                    }
                    assertTrue(organized.any { it.content == "Archivist fixture" })
                    val automatic = Json.parseToJsonElement(checkNotNull(background.bodies.poll())).jsonObject
                    assertTrue(automatic.tools().none { it.startsWith("rikka_") })
                    assertTrue(automatic["messages"].toString().contains("I am an archivist"))
                    openMessageMenu(body)
                    click("上下文工作台 / Inspector")
                    waitFor { findText("上下文工作台") != null }
                    click(context.getString(R.string.more_options))
                    click("交给核心助手")
                    waitFor { findText("处理这条消息") != null }
                    screenshot("core-target.png")
                    click("处理这条消息")
                    waitFor { findText("移除管理目标") != null && findText(target.title + " · 第2条消息") != null }
                    assertNull(findText(body, substring = true))
                    assertTrue(server.bodies.isEmpty())
                    screenshot("core-draft.png")
                    replies.add(tool("rikka_find", buildJsonObject { put("query", "Orchard"); put("scope", "conversations") }))
                    // A small model supplied only the chip's message id, omitting the conversation id.
                    replies.add(tool("rikka_read", buildJsonObject { put("message_id", message.id.toString()) }))
                    replies.add(tool("rikka_edit", buildJsonObject {
                        put("conversation_id", target.id.toString()); put("message_id", message.id.toString())
                        put("action", "replace_text"); put("old_text", "fixture"); put("text", "revised")
                    }))
                    replies.add(text("Updated the orchard"))
                    setText("", "修改这条消息")
                    click(context.getString(R.string.send))
                    val second = sent().getValue("messages").toString()
                    assertTrue(second.contains(message.id.toString()) && second.contains(target.id.toString()))
                    assertTrue(second.contains(preference) && second.contains("Archivist fixture"))
                    assertTrue(second.contains("UPDATED_LINK") && second.contains("LIVE_INJECTION"))
                    assertFalse(second.contains("LINKED_PROMPT") || second.contains("Preference noted") || second.contains(body))
                    assertTrue(sent().getValue("messages").toString().contains(target.title))
                    assertTrue(sent().getValue("messages").toString().contains(body))
                    waitFor {
                        findText(context.getString(R.string.chat_message_tool_approve)) != null &&
                            findText("原内容 · $body", substring = true) != null && findText("修改后 · $change", substring = true) != null
                    }
                    assertTrue(server.bodies.isEmpty())
                    assertEquals(body, repo.getConversationById(target.id)!!.currentMessages.last().toText())
                    screenshot("core-approval.png")
                    click(context.getString(R.string.chat_message_tool_approve))
                    assertTrue(sent().getValue("messages").toString().contains("saved"))
                    waitFor { findText("Updated the orchard", substring = true) != null }
                    screenshot("core-done.png")
                    val edited = repo.getConversationById(target.id)!!.currentMessages.last()
                    assertEquals(change, edited.toText())
                    assertEquals(message.parts, edited.contextState.originalParts)
                    assertEquals(2, repo.getConversationsOfAssistant(CORE_ASSISTANT_ID).first().size)
                    assertTrue(server.bodies.isEmpty())
                    click(openDrawer)
                    click("核心助手")
                    revealText("关闭管理能力，保留会话与记忆")
                    click("关闭管理能力，保留会话与记忆")
                    waitFor { !settings.settingsFlow.value.coreAssistant.enabled }
                    assertFalse(service.authorizedContextTools(coreChat.id).any { it.name.startsWith("rikka_") })
                    assertTrue(runCatching { guarded.execute(buildJsonObject {}) }.isFailure)
                    assertEquals(preference, memories.getFile(key, "/preferences.md")?.content)
                    reopenReplayTarget(target, change)
                } finally {
                    scenario?.close()
                    scenario = null
                    repo.getConversationsOfAssistant(CORE_ASSISTANT_ID).first().forEach { service.deleteConversation(it.id) }
                    settings.update { initial }
                    memories.deleteFilesOfAssistant(key)
                }
            }
        }
        Unit
    }

    @Test fun coreSearchOpensTheMatchedInactiveBranchAndHonorsDeniedWrites() = runBlocking {
        val previous = settings.awaitLoaded()
        check(previous.assistants.none { it.id == CORE_ASSISTANT_ID })
        val repo = GlobalContext.get().get<ConversationRepository>()
        val context = instrumentation.targetContext
        val replies = java.util.concurrent.LinkedBlockingQueue<String>()
        fun chat(payload: String, reason: String) =
            """{"id":"chatcmpl-find","model":"core-local","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant",$payload},"finish_reason":"$reason"}]}"""
        fun tool(name: String, args: JsonObject) = chat(
            """"tool_calls":[{"id":"call_$name","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args.toString())}}}]""",
            "tool_calls",
        )
        val found = chat(""""content":"Located the original path"""", "stop")
        LoopbackProvider(found, nextResponse = { replies.poll() ?: found }).use { server ->
            val model = Model(modelId = "core-local", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Core fixture", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model))
            val owner = Assistant(name = "Orchard", chatModelId = model.id)
            val manager = Assistant(id = CORE_ASSISTANT_ID, name = "核心助手", streamOutput = false, chatModelId = model.id)
            settings.update {
                it.copy(providers = it.providers + provider, assistants = it.assistants + listOf(owner, manager),
                    coreAssistant = it.coreAssistant.copy(enabled = true), assistantId = manager.id, chatModelId = model.id,
                    enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false)
            }
            val entry = UIMessage.user("Seed")
            val hit = UIMessage.assistant("Pelicanpath before sunrise")
            val source = extraConversation("Birdwatching", owner.id, listOf(entry, hit))
            val chat = extraConversation("Local desk", manager.id, listOf(UIMessage.assistant("Ready for management")))
            try {
                service.createConversationBranch(source.id, entry.id)
                service.insertContextMessages(source.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Garden alternate")))
                val tree = repo.getConversationTree(source.id)
                val match = tree.branches.single { !it.active }.id
                val alternate = tree.branches.single { it.active }.id
                reopenReplayTarget(chat, "Ready for management")
                replies.add(tool("rikka_manage", buildJsonObject {
                    put("action", "rename"); put("conversation_id", source.id.toString()); put("title", "Do not use")
                }))
                replies.add(tool("rikka_find", buildJsonObject {
                    put("scope", "messages"); put("query", "Pelicanpath"); put("assistant_id", owner.id.toString())
                }))
                replies.add(found)
                setText("", "Find my hidden bird notes")
                click(context.getString(R.string.send))
                val deny = context.getString(R.string.chat_message_tool_deny)
                click(deny)
                waitFor { findText(context.getString(R.string.chat_message_tool_deny_dialog_title)) != null }
                click(deny)
                waitFor { findText("Located the original path", substring = true) != null }
                assertEquals(3, server.bodies.size)
                server.bodies.remove()
                assertTrue(server.bodies.remove().contains("denied by user"))
                assertTrue(server.bodies.remove().contains(match))
                assertEquals(source.title, repo.getConversationById(source.id)?.title)
                assertEquals(tree, repo.getConversationTree(source.id))
                // A step that takes >=100 ms also exposes its duration in the accessible label.
                click("查找消息", substring = true)
                waitFor { findText("打开命中分支", substring = true) != null }
                screenshot("core-search-match.png")
                click("打开命中分支", substring = true)
                waitFor { findText(source.title) != null && findText(hit.toText(), substring = true) != null }
                assertEquals(match, repo.getConversationTree(source.id).branches.single { it.active }.id)
                assertEquals("Garden alternate", repo.getBranchConversation(source.id, alternate)?.currentMessages?.last()?.toText())
                assertTrue(server.bodies.isEmpty())

                val anchor = UIMessage.user("Destination anchor")
                val destination = extraConversation("Transfer destination", owner.id, listOf(anchor))
                reopenReplayTarget(chat, "Located the original path")
                replies.add(tool("rikka_transfer", buildJsonObject {
                    put("action", "move")
                    put("source_id", source.id.toString())
                    put("source_branch_id", match)
                    put("message_ids", JsonArray(listOf(JsonPrimitive(hit.id.toString()))))
                    put("target_id", destination.id.toString())
                    put("after_message_id", anchor.id.toString())
                }))
                replies.add(chat(""""content":"Transfer applied"""", "stop"))
                setText("", "Move that message")
                click(context.getString(R.string.send))
                val approve = context.getString(R.string.chat_message_tool_approve)
                waitFor { findText(approve) != null }
                screenshot("core-transfer.png")
                assertEquals(1, server.bodies.size)
                assertEquals(listOf(entry.id, hit.id), repo.getConversationById(source.id)?.currentMessages?.map { it.id })
                assertEquals(listOf(anchor.id), repo.getConversationById(destination.id)?.currentMessages?.map { it.id })
                click(approve)
                waitFor { findText("Transfer applied", substring = true) != null }
                assertEquals(2, server.bodies.size)
                assertEquals(listOf(entry.id), repo.getConversationById(source.id)?.currentMessages?.map { it.id })
                assertEquals(listOf(entry.id, hit.id), repo.getBranchConversation(source.id, match)?.currentMessages?.map { it.id })
                assertEquals("Garden alternate", repo.getBranchConversation(source.id, alternate)?.currentMessages?.last()?.toText())
                val moved = requireNotNull(repo.getConversationById(destination.id)).currentMessages
                assertEquals(listOf(anchor.toText(), hit.toText()), moved.map { it.toText() })
                assertTrue(moved.last().id != hit.id)
                click("跨会话移动消息", substring = true)
                click("打开目标分支并定位插入内容")
                waitFor { findText(destination.title) != null && findText(hit.toText(), substring = true) != null }
                assertEquals(2, server.bodies.size)

                reopenReplayTarget(chat, "Transfer applied")
                val librarian = Assistant(name = "Field notes")
                settings.update { it.copy(assistants = it.assistants + librarian) }
                replies.add(tool("rikka_manage", buildJsonObject {
                    put("action", "move")
                    put("assistant_id", librarian.id.toString())
                    put("conversation_ids", JsonArray(listOf(source, destination).map { JsonPrimitive(it.id.toString()) }))
                }))
                replies.add(chat(""""content":"Both chats filed"""", "stop"))
                setText("", "File both chats under Field notes")
                click(context.getString(R.string.send))
                waitFor { findText(approve) != null && findText("已选 2 个会话") != null &&
                    findText("Transfer destination", substring = true) != null && findText("Birdwatching", substring = true) != null }
                screenshot("core-batch.png")
                val pair = listOf(source.id, destination.id)
                assertTrue(repo.librarySummaries(pair).values.all { it.assistantId == owner.id })
                click(approve)
                waitFor { findText("Both chats filed", substring = true) != null }
                assertEquals(4, server.bodies.size)
                assertEquals(listOf(librarian.id, librarian.id), repo.librarySummaries(pair).values.map { it.assistantId })
                assertEquals(moved.map { it.id }, repo.getConversationById(destination.id)?.currentMessages?.map { it.id })
                assertEquals("Garden alternate", repo.getBranchConversation(source.id, alternate)?.currentMessages?.last()?.toText())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { previous }
            }
        }
        Unit
    }


    @Test fun coreSavesAStandaloneMediaDraftAndOpensItWithoutGenerating() = runBlocking {
        val previous = settings.awaitLoaded()
        check(previous.assistants.none { it.id == CORE_ASSISTANT_ID })
        val repo = GlobalContext.get().get<MediaCreationRepository>()
        val context = instrumentation.targetContext
        val model = Model(modelId = "core-local", abilities = listOf(ModelAbility.TOOL))
        val artist = MediaGenerationModel("gpt-image-1", MediaKind.IMAGE, "Studio fixture")
        val prompt = "Ink drawing of two pears"
        val title = "Pears ${Uuid.random().toString().take(8)}"
        val args = buildJsonObject {
            put("action", "create")
            put("title", title)
            put("model_id", artist.id.toString())
            put("prompt", prompt)
            put("params", buildJsonObject { put("quality", "high") })
        }
        val draft = """{"id":"chatcmpl-draft","model":"core-local","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant","tool_calls":[{"id":"call_draft","type":"function","function":{"name":"rikka_media","arguments":${JsonPrimitive(args.toString())}}}]},"finish_reason":"tool_calls"}]}"""
        val reply = """{"id":"chatcmpl-done","model":"core-local","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant","content":"Ready in the studio"},"finish_reason":"stop"}]}"""
        val index = java.util.concurrent.atomic.AtomicInteger()
        LoopbackProvider(reply, nextResponse = { if (index.getAndIncrement() == 0) draft else reply }).use { server ->
            val chat = ProviderSetting.OpenAI(name = "Local only", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model))
            val media = MediaGenerationProviderSetting.OpenAI(
                name = "Studio", baseUrl = server.baseUrl, apiKey = "synthetic-media-provider-secret", models = listOf(artist),
            )
            val owner = Assistant(id = CORE_ASSISTANT_ID, name = "核心助手", streamOutput = false, chatModelId = model.id)
            settings.update {
                it.copy(providers = it.providers + chat, mediaGenerationProviders = it.mediaGenerationProviders + media,
                    assistants = it.assistants + owner, coreAssistant = it.coreAssistant.copy(enabled = true),
                    assistantId = owner.id, chatModelId = model.id,
                    enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false)
            }
            try {
                val desk = extraConversation("Local studio desk", owner.id, listOf(UIMessage.assistant("Ready for drafts")))
                reopenReplayTarget(desk, "Ready for drafts")
                setText("", "Prepare a high-quality draft")
                click(context.getString(R.string.send))
                val approve = context.getString(R.string.chat_message_tool_approve)
                waitFor { findText(approve) != null && findText(prompt, substring = true) != null }
                assertTrue(repo.findSessions(title, 0, 2).isEmpty())
                assertEquals(1, server.bodies.size)
                screenshot("core-studio-approval.png")
                click(approve)
                waitFor { findText("Ready in the studio", substring = true) != null }
                val session = repo.findSessions(title, 0, 2).single()
                assertEquals("high", session.draft.params.quality)
                assertEquals(artist.id, session.draft.modelId)
                assertEquals(prompt, session.draft.prompt)
                click("新建媒体创作草稿", substring = true)
                click("打开媒体创作会话")
                waitFor { findText(prompt, substring = true) != null && findText("高质量", substring = true) != null }
                screenshot("core-studio-draft.png")
                assertTrue(repo.getRecordsOfSession(session.id).isEmpty())
                assertEquals(2, server.bodies.size)
                assertTrue(server.bodies.none { it.contains("synthetic-media-provider-secret") })
                assertTrue(server.requestLines.all { it == "POST /v1/chat/completions HTTP/1.1" })
            } finally {
                scenario?.close()
                scenario = null
                repo.findSessions(title, 0, 2).filter { it.title == title }.forEach { repo.deleteSession(it.id) }
                settings.update { previous }
            }
        }
        Unit
    }


    // Opt in on an empty emulator. The host forwards this loopback port to an offline, tool-capable model.
    private suspend fun withLocalCore(block: suspend (Uuid, ConversationRepository, MemoryRepository) -> Unit) {
        val port = InstrumentationRegistry.getArguments().getString("coreLocalPort")?.toIntOrNull()
        org.junit.Assume.assumeTrue(port != null && android.os.Build.MODEL.startsWith("sdk"))
        require(requireNotNull(port) in 1024..65535)
        val previous = settings.awaitLoaded()
        check(previous.assistants.none { it.id == CORE_ASSISTANT_ID })
        val repo = GlobalContext.get().get<ConversationRepository>()
        check(repo.libraryPage(null, "", 0, 1).isEmpty()) { "Use an empty test installation" }
        val memories = GlobalContext.get().get<MemoryRepository>()
        val key = CORE_ASSISTANT_ID.toString()
        check(memories.getFiles(key).isEmpty())
        val model = Model(modelId = "core-local", displayName = "Offline fixture", abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(name = "Loopback", baseUrl = "http://127.0.0.1:$port/v1", apiKey = "fixture", models = listOf(model))
        val owner = Assistant(name = "手账")
        val manager = Assistant(
            id = CORE_ASSISTANT_ID, name = "核心助手", streamOutput = true, chatModelId = model.id,
            temperature = 0.0f, enableMemory = true, autoConsolidateMemory = false,
        )
        settings.update {
            it.copy(providers = listOf(provider), assistants = listOf(owner, manager), coreAssistant = it.coreAssistant.copy(enabled = true),
                assistantId = manager.id, chatModelId = model.id, enableAutoTitle = false, enableSuggestion = false,
                enableAutoCompress = false)
        }
        try {
            block(owner.id, repo, memories)
        } finally {
            scenario?.close()
            scenario = null
            settings.update { previous }
            memories.deleteFilesOfAssistant(key)
        }
    }

    private suspend fun askLocalCore(title: String, prompt: String, capture: String): UIMessage {
        val desk = extraConversation(title, CORE_ASSISTANT_ID, listOf(UIMessage.assistant("需要我整理什么？")))
        reopenReplayTarget(desk, "需要我整理什么")
        setText("", prompt)
        click(instrumentation.targetContext.getString(R.string.send))
        // The first job event can precede our subscription. Observe the actual new message first.
        withTimeout(1_200_000) {
            service.getConversationFlow(desk.id).first { chat ->
                chat.currentMessages.size > desk.currentMessages.size &&
                    chat.currentMessages.last().let { it.role == MessageRole.ASSISTANT && it.parts.isNotEmpty() }
            }
            service.getGenerationJobStateFlow(desk.id).first { it == null }
        }
        screenshot(capture)
        return requireNotNull(service.getConversation(desk.id)).currentMessages.last()
    }

    @Test fun coreLocalModelFindsAChatAndReadsAnUnseenCode() = runBlocking {
        withLocalCore { ownerId, repo, _ ->
            val code = Uuid.random().toString().take(8).uppercase()
            val title = "北岸的蓝色笔记"
            val target = extraConversation(title, ownerId, listOf(UIMessage.user("今天的取件码是 $code 。")))
            val other = extraConversation("南岸的蓝色笔记", ownerId, listOf(UIMessage.user("今天的取件码是 9D7C0E4F 。")))
            val answer = askLocalCore(
                "离线整理", "帮我查找标题为《$title》的会话，读取里面的取件码。只回复取件码，不要修改任何内容。",
                "core-local-model.png",
            )
            val calls = answer.getTools()
            val find = calls.indexOfFirst { it.toolName == "rikka_find" && it.isExecuted }
            val read = calls.indexOfFirst { it.toolName == "rikka_read" && it.isExecuted && it.input.contains(target.id.toString()) }
            assertTrue("Completed tools " + calls.joinToString { it.toolName }, find >= 0 && read > find)
            assertTrue(calls.none { it.input.contains(other.id.toString()) })
            assertTrue(calls.all { it.toolName in setOf("rikka_find", "rikka_read") })
            assertTrue(answer.parts.filterIsInstance<UIMessagePart.Text>().any { code in it.text })
            waitFor { findText(code, substring = true) != null }
            for (original in listOf(target, other)) {
                val after = requireNotNull(repo.getConversationById(original.id))
                assertEquals(original.title, after.title)
                assertEquals(original.currentMessages.map { it.id to it.parts }, after.currentMessages.map { it.id to it.parts })
            }
        }
    }

    @Test fun coreLocalModelRemembersAUniquePreferenceAcrossChats() = runBlocking {
        withLocalCore { _, _, memories ->
            val prefix = "青鸟" + Uuid.random().toString().take(5).uppercase()
            val saved = askLocalCore(
                "我的排版偏好", "请记住我对读书笔记的长期排版偏好，标题开头固定用「$prefix」。以后开新聊天也按这个习惯。",
                "core-local-remember.png",
            )
            assertTrue("Expected a memory write", saved.getTools().any {
                it.isExecuted && it.toolName in setOf("memory_write", "memory_append")
            })
            assertTrue(memories.getFiles(CORE_ASSISTANT_ID.toString()).any { prefix in it.content })
            val recalled = askLocalCore(
                "另一段对话", "我习惯让读书笔记的标题以什么开头？请只答那个前缀。",
                "core-local-recall.png",
            )
            assertTrue(recalled.getTools().all { it.toolName in setOf("memory_list", "memory_read") })
            assertTrue(recalled.parts.filterIsInstance<UIMessagePart.Text>().any { prefix in it.text })
            waitFor { findText(prefix, substring = true) != null }
        }
    }

    @Test fun coreLocalModelEditsAWorkbenchReferenceAndCopiesItAfterApproval() = runBlocking {
        withLocalCore { ownerId, repo, _ ->
            val context = instrumentation.targetContext
            val approve = context.getString(R.string.chat_message_tool_approve)
            val nonce = Uuid.random().toString().take(6).uppercase()
            val body = "清单 $nonce 里有一盒茉莉花茶和两本书。"
            val revised = body.replace("茉莉花茶", "白毫银针")
            val original = UIMessage.assistant(body)
            val source = extraConversation("行李清单", ownerId, listOf(UIMessage.user("带些什么？"), original))
            val dest = extraConversation("出行备忘录", ownerId, listOf(UIMessage.user("周末出发。")))
            suspend fun stored(chat: Conversation) = requireNotNull(repo.getConversationById(chat.id)).currentMessages

            reopenReplayTarget(source, body)
            openMessageMenu(body)
            click("上下文工作台 / Inspector")
            waitFor { findText("上下文工作台") != null }
            click(context.getString(R.string.more_options))
            click("交给核心助手")
            click("处理这条消息")
            waitFor { findText("移除管理目标") != null && findText(source.title + " · 第2条消息") != null }
            assertNull(findText(nonce, substring = true))
            setText("", "请先读我交给你的这条历史消息，把其中的「茉莉花茶」改为「白毫银针」，其余文字、编号和标点原样保留，直接修改原消息。")
            click(context.getString(R.string.send))
            val desk = withTimeout(60_000) {
                repo.getConversationsOfAssistant(CORE_ASSISTANT_ID).first { it.isNotEmpty() }.single().id
            }
            extraConversations += desk
            val state = service.getConversationFlow(desk)
            val jobs = service.getGenerationJobStateFlow(desk)
            suspend fun proposal(name: String, previous: Uuid? = null): UIMessagePart.Tool {
                withTimeout(1_200_000) {
                    state.first { chat ->
                        chat.currentMessages.lastOrNull()?.let {
                            it.role == MessageRole.ASSISTANT && it.id != previous && it.parts.isNotEmpty()
                        } == true
                    }
                    jobs.first { it == null }
                }
                val tools = state.value.currentMessages.last().getTools()
                screenshot("core-local-$name.png")
                val pending = tools.singleOrNull { it.isPending }
                assertEquals("Model selected " + tools.joinToString { it.toolName }, name, pending?.toolName)
                waitFor { findText(approve) != null }
                return requireNotNull(pending)
            }
            suspend fun approveAndWait(tool: UIMessagePart.Tool) {
                click(approve)
                withTimeout(240_000) {
                    state.first { chat ->
                        chat.currentMessages.last().getTools().any { it.toolCallId == tool.toolCallId && it.isExecuted }
                    }
                    jobs.first { it == null }
                }
            }

            val edit = proposal("rikka_edit")
            assertTrue(state.value.currentMessages.last().getTools().any { it.toolName == "rikka_read" && it.isExecuted })
            assertTrue(edit.input.contains(original.id.toString()) && edit.input.contains(source.id.toString()))
            waitFor { findText(revised, substring = true) != null && findText(body, substring = true) != null }
            assertEquals(body, stored(source).last().toText())
            approveAndWait(edit)
            val saved = stored(source).last()
            assertEquals(revised, saved.toText())
            assertEquals(original.parts, saved.contextState.originalParts)
            val firstReply = state.value.currentMessages.last().id

            setText("", "把刚修改好的那一条消息原样复制到已有会话《出行备忘录》的末尾，保留来源消息。")
            click(context.getString(R.string.send))
            val copy = proposal("rikka_transfer", firstReply)
            val args = Json.parseToJsonElement(copy.input).jsonObject
            assertEquals(JsonPrimitive("copy"), args["action"])
            assertEquals(JsonPrimitive(source.id.toString()), args["source_id"])
            assertEquals(JsonPrimitive(dest.id.toString()), args["target_id"])
            assertTrue(copy.input.contains(saved.id.toString()))
            assertEquals(dest.currentMessages.map { it.id }, stored(dest).map { it.id })
            approveAndWait(copy)
            assertEquals(listOf("周末出发。", revised), stored(dest).map { it.toText() })
            assertEquals(saved.id, stored(source).last().id)
            assertEquals(revised, stored(source).last().toText())
            reopenReplayTarget(dest, revised)
            screenshot("core-local-copied.png")
        }
    }

    @Test fun historicalQuestionOffersOriginalChoicesAndSavesOnlyOnCommit() = runBlocking {
        settings.awaitLoaded()
        val previous = """{"answers":{"choice":"Blue"}}"""
        val question = UIMessagePart.Tool(
            "ask-fixture", "ask_user",
            """{"questions":[{"id":"choice","question":"Which color should we use?","options":["Blue","Green"],"selection_type":"single"}]}""",
            output = listOf(UIMessagePart.Text(previous)),
            approvalState = ToolApprovalState.Answered(previous),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(question))
        persist(message)
        val repo = GlobalContext.get().get<ConversationRepository>()
        show {
            val current by service.getConversationFlow(conversationId).collectAsState()
            var anchor by remember { mutableStateOf<AskUserHistoryAnchor?>(null) }
            CompositionLocalProvider(LocalTTSState provides rememberCustomTtsState()) {
                current.messageNodes.firstOrNull()?.let { node ->
                    ChatMessage(
                        node = node, onFork = {}, onRegenerate = {}, onEdit = {}, onShare = {},
                        onDelete = {}, onUpdate = {},
                        onReanswerAskUser = { anchor = AskUserHistoryAnchor(node.currentMessage.id, 0, it) },
                    )
                }
            }
            anchor?.let { AskUserReanswerSheet(conversationId, it, onDismiss = { anchor = null }) }
        }

        val res = instrumentation.targetContext
        val reanswer = res.getString(R.string.chat_message_tool_ask_reanswer)
        val save = res.getString(R.string.chat_message_tool_ask_save_branch)
        val cancel = res.getString(R.string.cancel)
        click(reanswer)
        waitFor { findText(save) != null }
        assertNotNull(findText("Blue"))
        assertNotNull(findText("Green"))
        screenshot("context-ask-user-reanswer.png")
        click(cancel)
        waitFor { findText(save) == null }
        assertTrue(repo.getConversationTree(conversationId).branches.isEmpty())

        click(reanswer)
        click("Green")
        click(save)
        waitFor { service.getConversationFlow(conversationId).value.currentMessages.single().id != message.id }
        assertEquals(2, repo.getConversationTree(conversationId).branches.size)
        val saved = service.getConversation(conversationId)!!.currentMessages.single().getTools().single()
        assertEquals("""{"answers":{"choice":"Green"}}""", (saved.approvalState as ToolApprovalState.Answered).answer)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun branchMapSearchFindsFullSharedTextAndCanChooseAnInactivePath() = runBlocking {
        settings.awaitLoaded()
        val question = UIMessage.user("Organize the research notes. " + "Earlier evidence. ".repeat(9) + "SharedOrchidTrail")
        val original = UIMessage.assistant("Original research outline")
        persist(listOf(question, original))
        service.createConversationBranch(conversationId, question.id)
        val secondPath = UIMessage.user("Collect a second interpretation")
        service.insertContextMessages(
            conversationId, ContextInsertionPosition.End, listOf(secondPath, UIMessage.assistant("Detailed interpretation")),
        )
        service.createConversationBranch(conversationId, secondPath.id)
        service.insertContextMessages(conversationId, ContextInsertionPosition.End, listOf(UIMessage.assistant("Short interpretation")))
        val repository = GlobalContext.get().get<ConversationRepository>()
        val res = instrumentation.targetContext
        scenario = ActivityScenario.launch(conversationIntent(res, conversationId.toString()))
        waitFor { findText("Short interpretation") != null && findText("Context UI fixture") != null }
        val tree = repository.getConversationTree(conversationId)
        val title = Rect().also { findText("Context UI fixture")!!.getBoundsInScreen(it) }
        waitFor {
            val menu = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                if (it.contentDescription?.toString() != res.getString(R.string.more_options) || !it.isVisibleToUser) return@findNode false
                val bounds = Rect().also(it::getBoundsInScreen)
                bounds.centerY() in title.top..title.bottom
            } ?: return@waitFor false
            var action = menu
            while (!action.isClickable && action.parent != null) action = action.parent
            action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        click(res.getString(R.string.chat_branch_tree_title))
        val active = res.getString(R.string.chat_branch_tree_current_path, res.getString(R.string.chat_branch_tree_path, 3))
        waitFor { findText(active, substring = true) != null && findText("Detailed interpretation", substring = true) != null }
        screenshot("context-branch-visual-tree.png")
        setText("", "SharedOrchidTrail")
        waitFor { findText("[SharedOrchidTrail]", substring = true) != null }
        click("[SharedOrchidTrail]", substring = true)
        waitFor { findText(res.getString(R.string.chat_branch_tree_choose_path)) != null }
        assertNotNull(findText("Original research outline", substring = true))
        assertEquals(tree, repository.getConversationTree(conversationId))
        screenshot("context-branch-visual-search.png")
        click(res.getString(R.string.chat_branch_tree_path, 1))
        waitFor {
            findText("Original research outline") != null && findText(res.getString(R.string.chat_branch_tree_search)) == null
        }
        assertEquals(tree.branches.first().id, repository.getConversationTree(conversationId).branches.single { it.active }.id)
        assertEquals(listOf(question, original), repository.getConversationById(conversationId)!!.currentMessages)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun messageMenuOpensAStandaloneForkWithItsOwnHistory() = runBlocking {
        settings.awaitLoaded()
        val prompt = UIMessage.user("Standalone fixture prompt")
        val anchor = UIMessage.assistant("Independent fork anchor")
        val tail = UIMessage.user("Original chat only")
        persist(listOf(prompt, anchor, tail))
        val repository = GlobalContext.get().get<ConversationRepository>()
        val source = repository.getConversationById(conversationId)!!
        val sourceTree = repository.getConversationTree(conversationId)
        val expectedTitle = forkConversationTitle(source.title, repository.getTitlesOfAssistant(source.assistantId))
        scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, conversationId.toString()))
        openMessageMenu("Independent fork anchor")
        val res = instrumentation.targetContext
        val standalone = res.getString(R.string.chat_branch_create_conversation)
        waitFor { findText(standalone) != null }
        assertNotNull(findText(res.getString(R.string.chat_branch_create_here)))
        screenshot("context-branch-split-actions.png")
        click(standalone)
        val fork = withTimeout(10_000) {
            repository.getConversationsOfAssistant(source.assistantId).first { it.any { item -> item.title == expectedTitle } }
                .single { it.title == expectedTitle }
        }
        extraConversations.add(fork.id)
        waitFor { findText(expectedTitle) != null && findText("Independent fork anchor", substring = true) != null }
        assertNull(findText("Original chat only", substring = true))
        val saved = repository.getConversationById(fork.id)!!
        assertNotEquals(source.id, saved.id)
        assertEquals(source.assistantId, saved.assistantId)
        assertEquals(listOf(prompt.toText(), anchor.toText()), saved.currentMessages.map { it.toText() })
        assertTrue(saved.messageNodes.zip(source.messageNodes).all { (copied, original) -> copied.id != original.id })
        assertEquals(source.currentMessages, repository.getConversationById(conversationId)!!.currentMessages)
        assertEquals(sourceTree, repository.getConversationTree(conversationId))
        assertTrue(service.contextRequestStore.observe(fork.id).first().isEmpty())
        assertNull(service.getGenerationJobStateFlow(fork.id).first())
    }

    @Test fun searchFindsAnOlderBranchByOptionAndOpensItsSavedAnswer() = runBlocking {
        settings.awaitLoaded()
        val user = UIMessage.user("Consider two routes")
        val question = UIMessagePart.Tool(
            "ask-history", "ask_user",
            """{"questions":[{"id":"route","question":"Which route?","options":["Coast","Mountain"],"selection_type":"single"}]}""",
            output = listOf(UIMessagePart.Text("""{"answers":{"route":"Take a ferry"}}""")),
            toolBatchId = Uuid.random(),
        )
        val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(question))
        persist(listOf(user, original))
        service.createConversationBranch(conversationId, user.id)
        val repository = GlobalContext.get().get<ConversationRepository>()
        var located by mutableStateOf(false)
        show {
            val scope = rememberCoroutineScope()
            if (!located) {
                ConversationQuestionsSheet(
                    onDismiss = {},
                    loadQuestions = { repository.getConversationQuestions(conversationId) },
                    onLocate = { entry ->
                        scope.launch {
                            service.revealBranchMessage(conversationId, entry.nodeId, entry.messageId)
                            located = true
                        }
                    },
                )
            }
        }
        val res = instrumentation.targetContext
        waitFor { findText("Which route?") != null }
        setText("", "unknown")
        waitFor { findText("Which route?") == null }
        setText("unknown", "Mountain")
        waitFor { findText("Which route?") != null }
        screenshot("context-branch-question-search.png")
        click("Which route?")
        assertNotNull(findText("Mountain", substring = true))
        assertNotNull(findText("Take a ferry"))
        screenshot("context-branch-question-detail.png")
        click(res.getString(R.string.chat_questions_locate))
        waitFor { located }
        assertEquals(original.id, repository.getConversationById(conversationId)!!.currentMessages.last().id)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun branchComparisonShowsArchivedRepliesUsageAndRequestDiffWithoutSwitchingBranches() = runBlocking {
        settings.awaitLoaded()
        val user = UIMessage.user("Compare routes")
        fun answer(choice: String) = UIMessagePart.Tool(
            "route", "ask_user",
            """{"questions":[{"id":"route","question":"Which route?","options":["Coast","Mountain"],"selection_type":"single"}]}""",
            output = listOf(UIMessagePart.Text("""{"answers":{"route":"$choice"}}""")),
        )
        val first = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(answer("Coast"), UIMessagePart.Text("The coast has a ferry.")),
            usage = TokenUsage(30, 5, 3, 35))
        val second = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(answer("Mountain"), UIMessagePart.Text("The mountain has a railway.")),
            usage = TokenUsage(42, 8, 7, 50))
        persist(listOf(user, first))
        service.createConversationBranch(conversationId, user.id)
        service.insertContextMessages(conversationId, ContextInsertionPosition.End, listOf(second))
        val repository = GlobalContext.get().get<ConversationRepository>()
        val store = service.contextRequestStore
        val tree = repository.getConversationTree(conversationId)
        for ((reply, value) in listOf(first to "coast", second to "mountain")) {
            val run = Uuid.random()
            val control = store.control(conversationId, run, reply.id, "fixture", emptyList(), ContextSelection(), emptyList())
            val body = control.prepare("openai_chat_completions", "https://example.test/v1/chat", """{"model":"fixture","choice":"$value"}""")
            control.dispatched(body)
            control.transportFinished(200, null)
            store.finish(run, conversationId, "completed", reply)
        }
        show {
            ConversationBranchComparisonSheet(
                tree = tree,
                store = store,
                onDismiss = {},
                loadComparison = { a, b -> repository.compareBranches(conversationId, a, b) },
            )
        }
        val res = instrumentation.targetContext
        waitFor {
            findText("The coast has a ferry.") != null &&
                findText("The mountain has a railway.") != null &&
                findText("/choice") != null
        }
        assertNotNull(findText(res.getString(R.string.chat_branch_compare_usage, 42, 8, 7)))
        assertNotNull(findText(res.getString(R.string.chat_branch_compare_usage, 30, 5, 3)))
        assertNotNull(findText(res.getString(R.string.chat_branch_compare_choices)))
        assertNotNull(findText("Coast"))
        assertNotNull(findText("Mountain"))
        screenshot("context-branch-compare.png")
        val branchOne = res.getString(R.string.chat_branch_tree_path, 1)
        val branchTwo = res.getString(R.string.chat_branch_tree_path, 2)
        click("A · $branchTwo")
        click(branchOne)
        waitFor { findText("A · $branchOne") != null && findText("B · $branchTwo") != null }
        click(res.getString(R.string.chat_branch_compare_view_request))
        waitFor { findText("choice", substring = true) != null }
        assertEquals(tree, repository.getConversationTree(conversationId))
        assertEquals(2, store.observe(conversationId).first().size)
        assertNull(service.getGenerationJobStateFlow(conversationId).first())
    }

    @Test fun textOnlyHistoryCanGainItsFirstThoughtWithoutDispatchAndUseNativeWorkbenchTabs() = runBlocking {
        settings.awaitLoaded()
        val message = UIMessage.assistant("A reply that originally had no thinking")
        persist(message)
        show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }
        waitFor { findText("上下文工作台") != null }
        screenshot("context-v2-workbench.png")
        click("添加内容"); click("思考")
        waitFor { findText("编辑消息") != null }
        setText("", "New authored thinking\n\nExact newlines")
        screenshot("context-v2-history-editor.png")
        click("保存")
        waitFor { service.getConversationFlow(conversationId).value.currentMessages.single().parts.size == 2 }
        val edited = service.getConversation(conversationId)!!.currentMessages.single()
        assertEquals(message.id, edited.id)
        assertEquals(message.parts.single(), edited.parts[0])
        assertEquals("New authored thinking\n\nExact newlines", (edited.parts[1] as UIMessagePart.Reasoning).reasoning)
        assertNull(service.getGenerationJobStateFlow(conversationId).first())
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        waitFor { findText("编辑消息") == null }
        screenshot("context-v2-workbench-edited.png")
        click("请求记录")
        waitFor { findText("没有已记录请求。", substring = true) != null }
        screenshot("context-v2-records.png")
        click("本次请求")
        waitFor { findText("历史 Thinking") != null }
        screenshot("context-v2-request-controls.png")
    }
    @Test fun enabledSkillAndNestedReferencePreviewCancelAndSaveWithoutDispatch() = runBlocking {
        settings.awaitLoaded()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val skills = GlobalContext.get().get<SkillManager>()
        val suffix = conversationId.toString().take(8)
        val name = "demo-$suffix"
        val disabled = "other-$suffix"
        val path = "references/嵌套/guide.md"
        val body = "Main fixture"
        val guide = "Nested fixture"
        val message = UIMessage.assistant("Original reply")
        val dirs = mutableListOf<File>()
        fun install(id: String, text: String): File {
            val dir = skills.getSkillsDir().resolve(id)
            check(dir.mkdir())
            dirs += dir
            dir.resolve("SKILL.md").writeText("---\nname: $id\ndescription: Test only\n---\n$text")
            checkNotNull(skills.findSkill(id))
            return dir
        }
        fun fillFromPreview() {
            click("添加内容")
            click("Skill 与参考资料")
            waitFor { findText(name, substring = true) != null }
            assertNull(findText(disabled, substring = true))
            click(name, substring = true)
            click("SKILL.md")
            click(path)
            screenshot("context-skill-files.png")
            click("预览所选")
            revealText(body, substring = true)
            revealText(guide, substring = true)
            screenshot("context-skill-preview.png")
            click("填入调用和结果")
            waitFor { findText("编辑消息") != null }
        }
        try {
            val dir = install(name, body)
            install(disabled, "Hidden fixture")
            val reference = dir.resolve(path)
            check(reference.parentFile!!.mkdirs())
            reference.writeText(guide)
            repo.insertConversation(
                Conversation.ofId(conversationId, messages = listOf(MessageNode.of(message))).copy(
                    title = "Skill picker fixture",
                    config = ConversationConfig(enabledSkills = setOf(name)),
                )
            )
            createdConversation = true
            service.addConversationReference(conversationId)
            service.initializeConversation(conversationId)
            val before = checkNotNull(repo.getConversationById(conversationId))
            val generation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                service.getGenerationJobStateFlow(conversationId).collect { assertNull("Unexpected dispatch", it) }
            }
            try {
                show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }
                fillFromPreview()
                click("取消编辑")
                waitFor { findText("上下文工作台") != null }
                assertEquals(before, repo.getConversationById(conversationId))
                assertEquals(before.currentMessages, service.getConversationFlow(conversationId).value.currentMessages)

                fillFromPreview()
                // Executing use_skill again on Save would return these new values.
                dir.resolve("SKILL.md").appendText(" changed")
                reference.appendText(" changed")
                click("保存")
                waitFor { findText("上下文工作台") != null && service.getConversationFlow(conversationId).value.currentMessages.single().parts.size == 3 }
                val saved = checkNotNull(repo.getConversationById(conversationId)).currentMessages.single()
                assertEquals(message.id, saved.id)
                assertEquals(message.role, saved.role)
                assertEquals(message.parts.single(), saved.parts.first())
                assertTrue(saved.contextState.toolRuns.isEmpty())
                val tools = saved.parts.drop(1).map { it as UIMessagePart.Tool }
                assertEquals(2, tools.size)
                assertEquals(2, tools.map { it.toolCallId }.distinct().size)
                tools.forEachIndexed { index, tool ->
                    assertTrue(tool.toolCallId.isNotBlank())
                    assertNull(tool.startedAt)
                    assertNull(tool.finishedAt)
                    assertEquals("use_skill", tool.toolName)
                    assertEquals(buildJsonObject {
                        put("name", name)
                        if (index == 1) put("path", path)
                    }, Json.parseToJsonElement(tool.input))
                    val result = tool.output.single() as UIMessagePart.Text
                    assertEquals(if (index == 0) body else guide, result.text)
                    assertEquals(JsonPrimitive(name), result.metadata?.get("context_skill_name"))
                    assertEquals(JsonPrimitive(if (index == 0) "SKILL.md" else path), result.metadata?.get("context_skill_path"))
                }
                click("编辑完整内容")
                waitFor { findText("编辑消息") != null }
                revealText(body)
                val resultField = checkNotNull(findText(body))
                setText(body, "Edited fixture")
                // Refresh the exact editable node. Compose may retain the old accessibility
                // snapshot even after the text field has visibly changed.
                waitFor { resultField.refresh() && resultField.text.toString() == "Edited fixture" }
                screenshot("context-skill-edit.png")
                click("取消编辑")
                waitFor { findText("上下文工作台") != null }
                assertEquals(saved, checkNotNull(repo.getConversationById(conversationId)).currentMessages.single())
                revealText("$name / $path", substring = true)
                click("$name / $path", substring = true)
                waitFor { findText("编辑消息") != null && findText(guide)?.isVisibleToUser == true }
                click("编辑工具名和参数 JSON")
                waitFor { findText("参数 JSON") != null }
                click("取消编辑")
                waitFor { findText("上下文工作台") != null }
                assertEquals(saved, checkNotNull(repo.getConversationById(conversationId)).currentMessages.single())
                assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
            } finally {
                generation.cancel()
            }
        } finally {
            dirs.forEach { check(it.deleteRecursively()) }
        }
    }
    @Test fun editedServerSearchReopensAndSendsOnlyUpdatedSources() = runBlocking {
        val previous = settings.awaitLoaded()
        val reply = "Edited search received"
        val mock = """{"id":"resp_search","model":"search-replay","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$reply","annotations":[]}]}]}"""
        LoopbackProvider(mock).use { server ->
            val model = Model(modelId = "search-replay", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Search loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val assistant = Assistant(name = "Search fixture", chatModelId = model.id, streamOutput = false, localTools = emptyList())
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                val raw = """{"id":"ws_demo","type":"web_search_call","status":"completed","action":{"type":"search","query":"Old search","sources":[{"type":"url","url":"https://example.invalid/before"}]}}"""
                val call = Json.parseToJsonElement(raw).jsonObject
                val part = UIMessagePart.ServerTool(toolCallId = "ws_demo", toolName = "web_search",
                    input = call.getValue("action"), status = ServerToolStatus.COMPLETED,
                    metadata = ServerToolMetadata(protocol = ServerToolProtocol.OPENAI_RESPONSES, call = call).toMetadata())
                val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part, UIMessagePart.Text("Search history")))
                val target = extraConversation("Search wire fixture", assistant.id, listOf(UIMessage.user("Lookup fixture"), message))
                service.addConversationReference(target.id)
                service.initializeConversation(target.id)
                show { ContextWorkbench(target.id, message.id, onDismiss = {}) }
                click("编辑网页搜索")
                setText("Old search", "New search")
                setText("https://example.invalid/before", "https://example.invalid/after")
                screenshot("search-web-server.png")
                click("应用修改")
                click("保存")
                waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
                val repo = GlobalContext.get().get<ConversationRepository>()
                val updated = checkNotNull(repo.getConversationById(target.id))
                val saved = updated.currentMessages.last()
                val expected = Json.parseToJsonElement(raw.replace("Old search", "New search").replace("/before", "/after")).jsonObject
                assertEquals(expected.getValue("action"), (saved.parts.first() as UIMessagePart.ServerTool).input)
                assertEquals(message.parts, saved.contextState.originalParts)
                assertTrue(service.contextRequestStore.observe(target.id).first().isEmpty())
                assertTrue(server.bodies.isEmpty())
                service.removeConversationReference(target.id)
                reopenReplayTarget(updated, "Search history")
                val sent = sendReplayFollowUp(target.id, "Continue using saved sources", reply, server)
                assertEquals(expected, sent.getValue("input").jsonArray.single { it.jsonObject["id"] == JsonPrimitive("ws_demo") })
                assertFalse(sent.toString().contains("Old search"))
                assertFalse(sent.toString().contains("/before"))
                assertTrue(server.bodies.isEmpty())
            } finally {
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistantId = previous.assistantId, enableAutoTitle = previous.enableAutoTitle,
                    enableSuggestion = previous.enableSuggestion, enableAutoCompress = previous.enableAutoCompress) }
            }
        }
    }

    @Test fun searchPickerAddsAResultAndRestoresDeletedSourceWithoutExecuting() = runBlocking {
        settings.awaitLoaded()
        val saved = java.util.concurrent.atomic.AtomicReference<UIMessage>()
        val tool = Tool(name = "search_web", description = "Web search fixture",
            parameters = { InputSchema.Obj(buildJsonObject { put("query", buildJsonObject { put("type", "string") }) }) },
            execute = { error("Search was dispatched") })
        val original = UIMessage.assistant("Manual search fixture")
        show {
            MessagePartsEditor(message = original, loadTools = { listOf(tool) }, onDismiss = {},
                onSave = { edited, _ -> saved.set(edited) })
        }
        click("添加内容")
        click("工具调用")
        click("search_web", substring = true)
        waitFor { findText("网页搜索") != null }
        setText("", "Local query")
        click("已有搜索结果")
        click("添加结果")
        waitFor { findText("完成") != null }
        setText("", "Added title")
        click("完成")
        click("Added title", substring = true)
        revealText("删除这条结果")
        click("删除这条结果")
        click("撤销删除")
        waitFor { findText("Added title", substring = true) != null }
        click("应用修改")
        waitFor { findText("编辑消息") != null }
        assertNull(saved.get())
        click("保存")
        waitFor { saved.get() != null }
        val added = saved.get().getTools().single()
        assertEquals("Local query", Json.parseToJsonElement(added.input).jsonObject.getValue("query").jsonPrimitive.content)
        val output = Json.parseToJsonElement((added.output.single() as UIMessagePart.Text).text).jsonObject
        assertFalse("retrievedAt" in output)
        val entry = output.getValue("items").jsonArray.single().jsonObject
        assertEquals("Added title", entry.getValue("title").jsonPrimitive.content)
        assertEquals(JsonPrimitive(1), entry["index"])
        assertTrue(entry.getValue("id").jsonPrimitive.content.isNotBlank())
        assertTrue(saved.get().contextState.toolRuns.isEmpty())
    }

    @Test fun historicalWebSearchEditsAndReordersResultsOnlyOnSave() = runBlocking {
        settings.awaitLoaded()
        val input = """{"query":"Old query","domains":["example.invalid"],"options":{"limit":2}}"""
        val output = """
            {"answer":"Old answer","retrievedAt":"2026-01-01T00:00:00Z","items":[
              {"id":"abc123","index":1,"title":"First source","url":"https://example.invalid/one","text":"First excerpt","highlights":["Original"]},
              {"id":"def456","index":2,"title":"Second source","url":"https://example.invalid/two","text":"Second excerpt","score":0.75}
            ]}
        """.trimIndent()
        val tool = UIMessagePart.Tool(
            "saved-search", "search_web", input, listOf(UIMessagePart.Text(output)),
            startedAt = Instant.parse("2026-01-01T00:00:00Z"), finishedAt = Instant.parse("2026-01-01T00:00:01Z"),
            toolBatchId = Uuid.random(),
        )
        val body = UIMessagePart.Text("Source [citation,example.invalid](abc123)")
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(body, tool), modelId = Uuid.random())
        persist(message)
        val repo = GlobalContext.get().get<ConversationRepository>()
        val before = checkNotNull(repo.getConversationById(conversationId))
        suspend fun assertUnchanged() {
            assertEquals(before, repo.getConversationById(conversationId))
            assertEquals(before.currentMessages, service.getConversationFlow(conversationId).value.currentMessages)
        }
        fun openSearch() {
            waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
            revealText("编辑网页搜索")
            click("编辑网页搜索")
            waitFor { findText("网页搜索") != null }
        }
        fun replaceField(old: String, new: String) {
            revealText(old)
            val field = checkNotNull(findText(old))
            setText(old, new)
            waitFor { field.refresh() && field.text.toString() == new }
        }
        fun editSearch(capture: Boolean) {
            openSearch()
            replaceField("Old query", "New query")
            replaceField("Old answer", "New answer")
            revealText("First source", substring = true)
            click("First source", substring = true)
            waitFor { findText("编辑结果") != null }
            replaceField("First source", "Revised source")
            replaceField("https://example.invalid/one", "https://example.invalid/revised")
            replaceField("First excerpt", "Revised excerpt")
            if (capture) screenshot("search-web-result.png")
            click("完成")
            waitFor { findText("网页搜索") != null && findText("编辑结果") == null }
            revealText("下移第 1 条")
            click("下移第 1 条")
            if (capture) screenshot("search-web-editor.png")
            click("应用修改")
            waitFor { findText("编辑消息") != null && findText("网页搜索") == null }
        }
        val generation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            service.getGenerationJobStateFlow(conversationId).collect { assertNull("Unexpected dispatch", it) }
        }
        try {
            show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }
            editSearch(capture = false)
            assertUnchanged()
            click("取消编辑")
            waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
            assertUnchanged()
            editSearch(capture = true)
            assertUnchanged()
            click("保存")
            waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
            val saved = checkNotNull(repo.getConversationById(conversationId)).currentMessages.single()
            assertEquals(before.currentMessages.single(), saved.copy(parts = message.parts, contextState = message.contextState))
            assertEquals(message.parts, saved.contextState.originalParts)
            assertTrue(saved.contextState.toolRuns.isEmpty())
            val edited = saved.getTools().single()
            assertEquals(listOf(body, edited), saved.parts)
            assertTrue(saved.contextState.manualToolExecution)
            assertEquals(tool.copy(input = edited.input, output = edited.output, approvalState = ToolApprovalState.Pending), edited)
            assertEquals(Json.parseToJsonElement(input.replace("Old query", "New query")), Json.parseToJsonElement(edited.input))
            val original = Json.parseToJsonElement(output).jsonObject
            val items = original.getValue("items").jsonArray
            val first = JsonObject(items[1].jsonObject + ("index" to JsonPrimitive(1)))
            val second = JsonObject(items[0].jsonObject + buildJsonObject {
                put("index", 2)
                put("title", "Revised source")
                put("url", "https://example.invalid/revised")
                put("text", "Revised excerpt")
            })
            val expected = JsonObject(original + buildJsonObject {
                put("answer", "New answer")
                put("items", JsonArray(listOf(first, second)))
            })
            assertEquals(expected, Json.parseToJsonElement((edited.output.single() as UIMessagePart.Text).text))
            openSearch()
            revealText("New query")
            revealText("New answer")
            revealText("Revised source", substring = true)
            click("Revised source", substring = true)
            waitFor { findText("编辑结果") != null }
            revealText("https://example.invalid/revised")
            revealText("Revised excerpt")
            assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        } finally {
            generation.cancel()
        }
    }
    @Test fun ordinaryToolFieldsAndHistorySaveFreshCallsWithoutExecution() = runBlocking {
        settings.awaitLoaded()
        val executions = java.util.concurrent.atomic.AtomicInteger()
        val tool = Tool(
            name = "fixture_count",
            description = "Count fixture",
            parameters = {
                InputSchema.Obj(buildJsonObject {
                    put("count", buildJsonObject { put("type", "integer") })
                    put("exact", buildJsonObject { put("type", "boolean") })
                }, required = listOf("count", "exact"))
            },
            execute = { executions.incrementAndGet(); error("Editor dispatched a tool") },
        )
        val old = UIMessagePart.Tool("old-id", "fixture_lookup", """{"q":"past"}""", listOf(UIMessagePart.Text("Saved fixture")))
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(old))
        val before = JsonInstant.encodeToString(UIMessage.serializer(), source)
        val target = UIMessage.assistant("Target fixture")
        val saved = java.util.concurrent.atomic.AtomicReference<UIMessage>()
        show {
            MessagePartsEditor(
                message = target,
                loadTools = { listOf(tool, tool.copy(name = old.toolName)) },
                toolHistory = listOf(source),
                onDismiss = {},
                onSave = { edited, _ -> saved.set(edited) },
            )
        }
        fun addTool() {
            waitFor { findText("编辑消息") != null }
            revealText("添加内容")
            click("添加内容")
            click("工具调用")
            waitFor { findText("选择工具") != null }
        }
        addTool()
        click(tool.name, substring = true)
        waitFor { findText("编辑消息") != null }
        revealText("按字段填写")
        click("按字段填写")
        waitFor { findText("填写参数") != null }
        setText("", "7")
        click("true")
        screenshot("context-tool-fields.png")
        click("应用参数")
        addTool()
        click("已有记录")
        waitFor { findText("Saved fixture", substring = true) != null }
        click(old.toolName, substring = true)
        waitFor { findText("复用已有记录") != null && findText("Saved fixture", substring = true) != null }
        screenshot("context-tool-history.png")
        click("填入调用和结果")
        waitFor { findText("编辑消息") != null }
        click("保存")
        waitFor { saved.get() != null }
        val edited = checkNotNull(saved.get())
        assertEquals(target.id, edited.id)
        assertEquals(target.parts.single(), edited.parts.first())
        val calls = edited.getTools()
        assertEquals(listOf(tool.name, old.toolName), calls.map { it.toolName })
        assertTrue(calls.all { it.toolCallId.isNotBlank() && it.startedAt == null && it.finishedAt == null })
        assertEquals(3, (calls + old).map { it.toolCallId }.distinct().size)
        assertEquals(buildJsonObject { put("count", 7); put("exact", true) }, Json.parseToJsonElement(calls.first().input))
        assertTrue(calls.first().output.isEmpty())
        assertEquals(old.input, calls.last().input)
        assertEquals(old.output, calls.last().output)
        assertEquals(before, JsonInstant.encodeToString(UIMessage.serializer(), source))
        assertEquals(0, executions.get())
    }
    @Test fun insertedToolCanUseDifferentHistoricalArgumentsAndResultWithoutRunning() = runBlocking {
        settings.awaitLoaded()
        val one = UIMessagePart.Tool("first", "lookup", """{"q":"alpha"}""", listOf(UIMessagePart.Text("Alpha result")))
        val two = UIMessagePart.Tool("second", "lookup", """{"q":"beta"}""", listOf(UIMessagePart.Text("Beta result")))
        val other = UIMessagePart.Tool("third", "other", "{}", listOf(UIMessagePart.Text("Other result")))
        val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(one, two, other))
        persist(original)
        var done by mutableStateOf(false)
        show {
            val conversation by service.getConversationFlow(conversationId).collectAsState()
            if (!done) ContextInsertionSheet(conversation, onDismiss = {}, onInserted = { done = true })
        }
        click("新建上下文")
        click("添加内容")
        click("工具调用")
        click("已有记录")
        click("Alpha result", substring = true)
        click("只填参数")
        revealText("从记录选结果")
        click("从记录选结果")
        waitFor { findText("Beta result", substring = true) != null }
        assertNull(findText("Other result", substring = true))
        click("Beta result", substring = true)
        click("只填结果")
        click("保存")
        waitFor { done }
        val messages = checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(conversationId)).currentMessages
        assertEquals(2, messages.size)
        assertEquals(original, messages.first())
        val inserted = messages.last()
        assertEquals(MessageRole.ASSISTANT, inserted.role)
        val call = inserted.parts.single() as UIMessagePart.Tool
        assertEquals(one.input, call.input)
        assertEquals(two.output, call.output)
        assertTrue(original.getTools().none { it.toolCallId == call.toolCallId })
        assertTrue(inserted.contextState.toolRuns.isEmpty())
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }
    @Test fun assistantPresetEditorAddsThinkingAndLaterBodyEditingKeepsItForNewConversations() = runBlocking {
        previousAssistant = settings.awaitLoaded().assistantId
        val original = UIMessage.assistant("Original preset greeting")
        val assistant = Assistant(name = "Preset UI fixture", presetMessages = listOf(original))
        temporaryAssistant = assistant.id
        settings.update { it.copy(assistants = it.assistants + assistant, assistantId = assistant.id) }
        show {
            val state by settings.settingsFlow.collectAsState()
            val current = state.assistants.first { it.id == assistant.id }
            val scope = rememberCoroutineScope()
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                AssistantPresetMessages(current, state, onUpdate = { updated -> scope.launch { settings.update { it.copy(assistants = it.assistants.map { a -> if (a.id == updated.id) updated else a }) } } },
                    onSaveMessages = { expected, messages -> settings.update { stored ->
                        check(stored.assistants.first { it.id == assistant.id }.presetMessages == expected)
                        stored.copy(assistants = stored.assistants.map { if (it.id == assistant.id) it.copy(presetMessages = messages) else it })
                    } },
                )
            }
        }
        click("Original preset greeting")
        waitFor { findText("编辑预填充消息") != null }
        click("添加内容"); click("思考")
        setText("", "Preset authored thought\nTwo lines")
        screenshot("context-v2-preset-editor.png")
        click("保存")
        waitFor { settings.settingsFlow.value.assistants.first { it.id == assistant.id }.presetMessages.single().parts.size == 2 }
        waitFor { findText("编辑预填充消息") == null }
        click("Original preset greeting", substring = true)
        setText("Original preset greeting", "Edited preset greeting")
        click("保存")
        waitFor { settings.settingsFlow.value.assistants.first { it.id == assistant.id }.presetMessages.single().parts.filterIsInstance<UIMessagePart.Text>().single().text == "Edited preset greeting" }
        val saved = settings.settingsFlow.value.assistants.first { it.id == assistant.id }.presetMessages.single()
        assertEquals(original.id, saved.id); assertEquals(original.createdAt, saved.createdAt); assertEquals(original.role, saved.role)
        assertNull(saved.contextState.originalParts)
        assertEquals("Preset authored thought\nTwo lines", (saved.parts[1] as UIMessagePart.Reasoning).reasoning)
        service.addConversationReference(conversationId); service.initializeConversation(conversationId); createdConversation = true
        assertEquals(listOf(saved), service.getConversation(conversationId)!!.currentMessages)
        assertNull(service.getGenerationJobStateFlow(conversationId).first())
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        screenshot("context-v2-presets.png")
    }
    @Test fun nativeRoleplayOpeningsEditorCancelsAndSavesWithoutDispatch() = runBlocking {
        val initial = settings.awaitLoaded()
        val profile = TavernProfileCodec.updateCard(
            TavernProfileCodec.newCard("Opening editor fixture"),
            mapOf(
                "first_mes" to JsonPrimitive("Opening fixture default"),
                "alternate_greetings" to JsonArray(listOf(JsonPrimitive("Opening fixture alternative"))),
                "extensions" to buildJsonObject { put("fixture_custom", "untouched") },
            ),
        )
        val nativePrefill = UIMessage.user("Independent Rikka preset message")
        val model = Model(modelId = "roleplay-edit-fixture")
        LoopbackProvider("""{"choices":[]}""").use { server ->
            val provider = ProviderSetting.OpenAI(
                name = "Roleplay settings loopback",
                baseUrl = server.baseUrl,
                apiKey = "fixture",
                models = listOf(model),
            )
            val assistant = Assistant(
                name = "Opening editor fixture",
                tavernProfile = profile,
                presetMessages = listOf(nativePrefill),
                chatModelId = model.id,
            )
            temporaryAssistant = assistant.id
            previousAssistant = initial.assistantId
            settings.update {
                it.copy(assistants = it.assistants + assistant, assistantId = assistant.id, providers = it.providers + provider)
            }
            fun current() = settings.settingsFlow.value.assistants.first { it.id == assistant.id }
            val failure = "tavern-roleplay-settings-failure.png"
            try {
                show { AssistantRoleplayPage(assistant.id.toString()) }
                lateinit var openings: String
                lateinit var cancel: String
                lateinit var save: String
                scenario!!.onActivity { activity ->
                    openings = activity.getString(R.string.assistant_roleplay_openings)
                    cancel = activity.getString(R.string.cancel)
                    save = activity.getString(R.string.assistant_page_save)
                }
                click(openings)
                setText("Opening fixture default", "Discarded opening edit")
                click(cancel)
                waitFor(failureScreenshot = failure) { findText(cancel) == null }
                assertEquals(profile, current().tavernProfile)

                click(openings)
                setText("Opening fixture default", "Saved opening edit")
                click(save)
                waitFor(failureScreenshot = failure) {
                    findText(cancel) == null && findText("Saved opening edit", substring = true) != null
                }
                val saved = checkNotNull(current().tavernProfile)
                assertEquals(listOf("Saved opening edit", "Opening fixture alternative"), TavernProfileCodec.greetings(saved))
                assertEquals(TavernProfileCodec.cardData(profile)["extensions"], TavernProfileCodec.cardData(saved)["extensions"])
                assertEquals(listOf(nativePrefill), current().presetMessages)
                screenshot("tavern-roleplay-settings-openings.png")

                scenario?.close()
                show { AssistantRoleplayPage(assistant.id.toString()) }
                click(openings)
                waitFor(failureScreenshot = failure) { findText("Saved opening edit", substring = true) != null }
                assertTrue(server.bodies.isEmpty())
                assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
            } finally {
                settings.update { value -> value.copy(providers = value.providers.filterNot { it.id == provider.id }) }
            }
        }
    }

    @Test fun aNewInsertedMessageCanContainOnlyThinking() = runBlocking {
        settings.awaitLoaded()
        val anchor = UIMessage.user("Existing neighbor")
        persist(anchor)
        val draft = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        var finished by mutableStateOf(false)
        show { if (!finished) MessagePartsEditor(draft, title = "插入消息", isNew = true, onDismiss = { finished = true }, onSave = { edited, _ -> service.insertContextMessages(conversationId, anchor.id, listOf(edited)) }) }
        click("添加内容"); click("思考"); setText("", "A thinking-only inserted assistant"); click("保存")
        waitFor { service.getConversationFlow(conversationId).value.currentMessages.size == 2 }
        assertEquals(anchor, service.getConversation(conversationId)!!.currentMessages[0])
        assertTrue(service.getConversation(conversationId)!!.currentMessages[1].parts.single() is UIMessagePart.Reasoning)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }
    private suspend fun extraConversation(title: String, assistantId: Uuid, messages: List<UIMessage>, created: Long = 1): Conversation {
        val conversation = Conversation.ofId(Uuid.random(), assistantId = assistantId, messages = messages.map { MessageNode.of(it) })
            .copy(title = title, createAt = java.time.Instant.ofEpochMilli(created), updateAt = java.time.Instant.ofEpochMilli(100 - created))
        GlobalContext.get().get<ConversationRepository>().insertConversation(conversation)
        extraConversations += conversation.id
        return conversation
    }

    @Test fun conversationBrowserSearchesAssistantsTitlesAndSortsWithoutChangingTheActiveAssistant() = runBlocking {
        val active = settings.awaitLoaded().assistantId
        val alpha = Assistant(name = "Transfer Alpha")
        val beta = Assistant(name = "Transfer Beta")
        extraAssistants += listOf(alpha.id, beta.id)
        settings.update { it.copy(assistants = it.assistants + alpha + beta) }
        repeat(45) { extraConversation("Transfer paged ${it.toString().padStart(3, '0')}", alpha.id, emptyList(), it.toLong()) }
        val older = extraConversation("Transfer lookup Beta older", beta.id, emptyList(), 1)
        extraConversation("Transfer lookup Beta newer", beta.id, emptyList(), 2)
        var chosen by mutableStateOf<Conversation?>(null)
        show { if (chosen == null) ContextConversationPicker("选择目标会话", conversationId, onDismiss = {}, onSelect = { chosen = it }) }
        click("全部助手"); waitFor { findText("筛选助手") != null }; setText("", "Beta"); click("Transfer Beta"); waitFor { findText("筛选助手") == null }
        waitFor { findText("Transfer lookup Beta older") != null }
        click("最近更新"); click("最早创建")
        waitFor { findText("Transfer lookup Beta newer") != null }
        val before = android.graphics.Rect(); val after = android.graphics.Rect()
        findText("Transfer lookup Beta older")!!.getBoundsInScreen(before)
        findText("Transfer lookup Beta newer")!!.getBoundsInScreen(after)
        assertTrue(before.top < after.top)
        setText("", "Beta older")
        waitFor { findText("Transfer lookup Beta newer") == null }
        screenshot("context-v4-conversation-picker.png")
        click("Transfer lookup Beta older")
        waitFor { chosen != null }
        assertEquals(older.id, chosen!!.id)
        assertEquals(active, settings.settingsFlow.value.assistantId)
    }

    @Test fun importingFromTheDestinationKeepsItsMiddleAnchorWhileSearchingAndSelectingNoncontiguousMessages() = runBlocking {
        settings.awaitLoaded()
        val neighbors = listOf("Target first", "Target middle", "Target last").map { UIMessage.user(it) }
        persist(neighbors)
        val target = service.getConversation(conversationId)!!
        val assistant = Assistant(name = "Import agent")
        extraAssistants += assistant.id
        settings.update { it.copy(assistants = it.assistants + assistant) }
        val source = extraConversation("Import source fixture", assistant.id, listOf(UIMessage.user("Import first"), UIMessage.assistant("Skip this reply"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("Import third")))))
        var inserted by mutableStateOf<List<Uuid>>(emptyList())
        show { if (inserted.isEmpty()) ContextInsertionSheet(target, ContextInsertionPosition.Before(target.messageNodes[1].id), onDismiss = {}, onInserted = { inserted = it }) }
        click("从其他会话导入"); click("查找来源会话")
        setText("", "Import source"); click("Import source fixture")
        waitFor { findText("选择来源消息") != null }
        setText("", "Import")
        click("Import first"); click("Import third", substring = true); click("使用 2 条")
        waitFor { findText("第 2 条", substring = true) != null }
        screenshot("context-v4-import-anchor.png")
        click("预览复制")
        click("查看请求")
        waitFor { findText("Import first", substring = true)?.text?.contains("messages") == true }
        assertFalse(findText("Import first", substring = true)!!.text.toString().contains("Skip this reply"))
        click("关闭请求")
        click("取消预览")
        assertTrue(inserted.isEmpty())
        assertEquals(neighbors, service.getConversation(conversationId)!!.currentMessages)
        click("导入到此位置")
        waitFor { inserted.size == 2 }
        val saved = service.getConversation(conversationId)!!
        assertEquals(listOf("Target first", "Import first", "", "Target middle", "Target last"), saved.currentMessages.map { it.toText() })
        assertEquals("Import third", (saved.currentMessages[2].parts.single() as UIMessagePart.Reasoning).reasoning)
        assertEquals(source.id.toString(), saved.currentMessages[1].contextState.sources.single().conversationId)
        assertEquals(inserted, saved.messageNodes.subList(1, 3).map { it.id })
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun newContextUsesTheSearchablePositionPickerAndAlsoWorksInAnEmptyConversation() = runBlocking {
        settings.awaitLoaded()
        persist(listOf(UIMessage.user("Position first"), UIMessage.assistant("Position middle")))
        var inserted by mutableStateOf<List<Uuid>>(emptyList())
        show { val conversation by service.getConversationFlow(conversationId).collectAsState()
            if (inserted.isEmpty()) ContextInsertionSheet(conversation, onDismiss = {}, onInserted = { inserted = it })
        }
        click("会话结尾"); setText("", "Position middle")
        screenshot("context-v4-position-picker.png")
        click("插在第 2 条之前"); click("新建上下文"); click("添加内容"); click("正文")
        setText("", "Inserted in the middle"); click("保存")
        waitFor { inserted.isNotEmpty() }
        assertEquals(listOf("Position first", "Inserted in the middle", "Position middle"), service.getConversation(conversationId)!!.currentMessages.map { it.toText() })
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        scenario?.close()
        val empty = extraConversation("Empty target fixture", settings.settingsFlow.value.assistantId, emptyList())
        service.addConversationReference(empty.id); service.initializeConversation(empty.id)
        inserted = emptyList()
        show { if (inserted.isEmpty()) ContextInsertionSheet(service.getConversationFlow(empty.id).value, onDismiss = {}, onInserted = { inserted = it }) }
        click("新建上下文"); click("添加内容"); click("正文"); setText("", "First context in an empty conversation"); click("保存")
        waitFor { inserted.size == 1 }
        assertEquals("First context in an empty conversation", service.getConversation(empty.id)!!.currentMessages.single().toText())
        assertTrue(service.contextRequestStore.observe(empty.id).first().isEmpty())
    }

    @Test fun outboundCopyPreviewsBothBranchesAndCommitsOnlyTheSelectedTargetPath() = runBlocking {
        settings.awaitLoaded()
        LoopbackProvider("{}").use { server ->
            val model = Model(modelId = "branch-copy-fixture")
            val provider = ProviderSetting.OpenAI(name = "Branch copy loopback", baseUrl = server.baseUrl, models = listOf(model))
            val assistant = Assistant(name = "Branch copy fixture", chatModelId = model.id, streamOutput = false)
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant) }
            try {
                val cachedResult = UIMessagePart.Tool("cached-call", "lookup", """{"key":"fixture"}""",
                    output = listOf(UIMessagePart.Text("Fixture cached result")), toolBatchId = Uuid.random())
                val archivedReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                    UIMessagePart.Text("Transfer archived reply"),
                    cachedResult,
                    UIMessagePart.Tool("no-result", "lookup", "{}"),
                ))
                val (source, target) = seedBranchCopy(assistant.id, archivedReply)
                val repo = GlobalContext.get().get<ConversationRepository>()
                val sourceBefore = repo.getConversationById(source.id)
                val targetBefore = repo.getConversationById(target.id)
                val sourceTree = repo.getConversationTree(source.id)
                val targetTree = repo.getConversationTree(target.id)
                suspend fun checkReadOnly() {
                    assertEquals(sourceBefore, repo.getConversationById(source.id))
                    assertEquals(targetBefore, repo.getConversationById(target.id))
                    assertEquals(sourceTree, repo.getConversationTree(source.id))
                    assertEquals(targetTree, repo.getConversationTree(target.id))
                    assertTrue(service.contextRequestStore.observe(source.id).first().isEmpty())
                    assertTrue(service.contextRequestStore.observe(target.id).first().isEmpty())
                }

                openBranchCopyPreview(source, target)
                waitFor { findText("已略过 1 项", substring = true) != null }
                revealText("Fixture cached result", substring = true)
                checkReadOnly()
                click("取消预览")
                waitFor { findText("预览跨会话复制") == null }
                checkReadOnly()
                assertTrue(server.bodies.isEmpty())

                click("预览复制")
                click("复制并打开目标")
                waitFor {
                    findText("Transfer destination fixture") != null &&
                        findText("预览跨会话复制") == null && findText("上下文工作台") == null
                }
                val after = repo.getConversationById(target.id)!!
                val afterTree = repo.getConversationTree(target.id)
                val originalTargetBranch = targetTree.branches.single { it.active }
                assertEquals(targetTree.branches.first().id, afterTree.branches.single { it.active }.id)
                assertEquals(originalTargetBranch.tipId, afterTree.branches.single { it.id == originalTargetBranch.id }.tipId)
                assertEquals(targetBefore!!.currentMessages, repo.getBranchConversation(target.id, originalTargetBranch.id)!!.currentMessages)
                assertEquals(listOf("Destination shared opening", "Destination archived anchor", "Transfer source opening",
                    "Transfer archived reply", "Destination archived tail"), after.currentMessages.map { it.toText().trim() })
                val copied = after.currentMessages[3]
                assertNotEquals(archivedReply.id, copied.id)
                assertNotEquals(cachedResult.toolCallId, copied.getTools().single().toolCallId)
                assertEquals(cachedResult.output, copied.getTools().single().output)
                assertTrue(copied.contextState.manualToolExecution)
                assertEquals(archivedReply.id.toString(), copied.contextState.sources.single().messageId)
                assertEquals(sourceBefore, repo.getConversationById(source.id))
                assertEquals(sourceTree, repo.getConversationTree(source.id))

                scenario?.close()
                scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, target.id.toString()))
                waitFor { findText("Transfer destination fixture") != null && findText("Destination archived tail") != null }
                assertEquals(after.currentMessages, service.getConversation(target.id)!!.currentMessages)
                assertTrue(service.contextRequestStore.observe(target.id).first().isEmpty())
                assertTrue(service.contextRequestStore.observe(source.id).first().isEmpty())
                assertEquals(null, withContext(Dispatchers.IO) { server.bodies.poll(1, TimeUnit.SECONDS) })
            } finally {
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id }) }
            }
        }
    }

    @Test fun nativeTavernChatMatchesReferenceAndRecompilesWorldInfoOnItsOwnBranch() = runBlocking {
        val initialSettings = settings.awaitLoaded()
        val reply = "Tavern fixture reply"
        val jsonReply = """{"id":"native_tavern_fixture","model":"replay","choices":[{"index":0,"message":{"role":"assistant","content":"$reply"},"finish_reason":"stop"}]}"""
        val card = instrumentation.context.assets.open("tavern/mira.ccv3.json").bufferedReader().use { it.readText() }
        val profile = TavernProfileCodec.parseCard(card).copy(preset = buildJsonObject {
            put("temperature", 0.37)
            put("top_p", 0.79)
            put("openai_max_tokens", 192)
            put("openai_max_context", 4096)
            put("world_info_recursive", true)
        })
        val repo = GlobalContext.get().get<ConversationRepository>()
        LoopbackProvider(jsonReply).use { server ->
            val model = Model(modelId = "replay", contextLength = 4096)
            val provider = ProviderSetting.OpenAI(name = "Tavern native fixture", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model))
            val assistant = Assistant(name = "Mira", chatModelId = model.id, streamOutput = false, localTools = emptyList(), tavernProfile = profile)
            temporaryAssistant = assistant.id
            previousAssistant = initialSettings.assistantId
            settings.update { current ->
                current.copy(
                    assistantId = assistant.id,
                    assistants = current.assistants + assistant,
                    providers = current.providers + provider,
                    enableAutoTitle = false,
                    enableSuggestion = false,
                    enableAutoCompress = false,
                )
            }
            try {
                val activityContext = instrumentation.targetContext
                createdConversation = true
                service.addConversationReference(conversationId)
                service.initializeConversation(conversationId)
                scenario = ActivityScenario.launch(conversationIntent(activityContext, conversationId.toString()))
                waitFor { findText("GREETING-PRIMARY User") != null }
                click(activityContext.getString(R.string.chat_message_next_branch))
                waitFor { findText("GREETING-ALT-ONE User") != null }
                assertTrue(server.bodies.isEmpty())

                suspend fun send(text: String): JsonObject {
                    setText("", text)
                    click(activityContext.getString(R.string.send))
                    val body = withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }
                    assertEquals("POST /v1/chat/completions HTTP/1.1", server.requestLines.poll())
                    return Json.parseToJsonElement(checkNotNull(body)).jsonObject
                }
                fun requestRows(body: JsonObject) = body.getValue("messages").jsonArray.map { message ->
                    val row = message.jsonObject
                    Triple(row.getValue("role").jsonPrimitive.content, row["name"]?.jsonPrimitive?.content, row.getValue("content").jsonPrimitive.content)
                }

                val main = send("Inspect the ember key.")
                val reference = listOf(
                    Triple("system", null, "Write Mira's next reply in a fictional chat between Mira and User."),
                    Triple("system", null, "LORE-BEFORE recurse key"),
                    Triple("system", null, "DESC-Mira-User"),
                    Triple("system", null, "PERSONA-CALM"),
                    Triple("system", null, "SCENE-LANTERN"),
                    Triple("system", null, "[Example Chat]"),
                    Triple("system", "example_user", "EXAMPLE-QUESTION"),
                    Triple("system", "example_assistant", "EXAMPLE-ANSWER"),
                    Triple("system", null, "[Start a new Chat]"),
                    Triple("assistant", null, "GREETING-ALT-ONE User"),
                    Triple("system", null, "LORE-DEPTH Mira"),
                    Triple("user", null, "Inspect the ember key."),
                )
                assertEquals(reference, requestRows(main))
                assertEquals(JsonPrimitive(0.37), main["temperature"])
                assertEquals(JsonPrimitive(0.79), main["top_p"])
                assertEquals(JsonPrimitive(192), main["max_tokens"])
                waitFor { findText(reply) != null }
                val archive = withTimeout(10_000) {
                    service.contextRequestStore.observe(conversationId).first { records -> records.any { it.generationStatus == "completed" } }
                }.single()
                assertEquals(2, Regex("tavern_world_info").findAll(archive.sources).count())
                val saved = checkNotNull(repo.getConversationById(conversationId))
                assertEquals(1, saved.messageNodes.first().selectIndex)
                val proofDir = checkNotNull(activityContext.getExternalFilesDir(null))
                val export = File(proofDir, "rikka-tavern-exported-chat.jsonl")
                export.writer().use {
                    TavernChatJsonl.write(saved, "Mira", it)
                }
                val exportedOpening = Json.parseToJsonElement(export.readLines()[1]).jsonObject
                assertEquals(listOf("GREETING-PRIMARY {{user}}", "GREETING-ALT-ONE {{user}}", "GREETING-ALT-TWO {{user}}"),
                    exportedOpening.getValue("swipes").jsonArray.map { it.jsonPrimitive.content })

                openMessageMenu(reply)
                click("上下文工作台 / Inspector")
                waitFor { findText("上下文工作台") != null && findText(reply, substring = true) != null }
                click("请求记录")
                waitFor { findText("本次命中的世界书")?.isVisibleToUser == true }
                screenshot("tavern-world-info-archive.png")
                scenario?.close()

                scenario = ActivityScenario.launch(conversationIntent(activityContext, conversationId.toString()))
                waitFor { findText(reply) != null }
                openMessageMenu("GREETING-ALT-ONE User")
                click(activityContext.getString(R.string.chat_branch_create_here))
                waitFor { findText(reply) == null && findText("GREETING-ALT-ONE User") != null }
                val side = send("Walk through the unopened door.")
                assertEquals(reference.filterNot { it.third.startsWith("LORE-") }.dropLast(1) +
                    Triple("user", null, "Walk through the unopened door."), requestRows(side))
                waitFor { findText(reply) != null }
                val tree = repo.getConversationTree(conversationId)
                assertEquals(2, tree.branches.size)
                val original = checkNotNull(repo.getBranchConversation(conversationId, tree.branches.single { !it.active }.id))
                assertEquals(saved.currentMessages, original.currentMessages)
                assertTrue(server.bodies.isEmpty())
                File(proofDir, "rikka-tavern-native-evidence.json").writeText(buildJsonObject {
                    put("main", main)
                    put("other_branch", side)
                    put("world_info_archive_visible", true)
                    put("original_branch_unchanged", true)
                }.toString())
            } finally {
                settings.update { latest -> latest.copy(
                    providers = latest.providers.filterNot { it.id == provider.id },
                    enableAutoTitle = initialSettings.enableAutoTitle,
                    enableSuggestion = initialSettings.enableSuggestion,
                    enableAutoCompress = initialSettings.enableAutoCompress,
                ) }
            }
        }
    }

    @Test fun importedTavernHiddenRowsAndOldToolsRespectActualRequestSettings() = runBlocking {
        val initialSettings = settings.awaitLoaded()
        val reply = "Tavern strip fixture reply"
        val jsonReply = """{"id":"tavern_stripped_tools","model":"replay","choices":[{"index":0,"message":{"role":"assistant","content":"$reply"},"finish_reason":"stop"}]}"""
        LoopbackProvider(jsonReply).use { server ->
            val model = Model(modelId = "replay", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Tavern strip fixture", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model))
            val card = instrumentation.context.assets.open("tavern/mira.ccv3.json").bufferedReader().use { it.readText() }
            fun preset(strip: Boolean) = buildJsonObject {
                put("function_calling", true)
                put("strip_old_tool_calls", strip)
            }
            val profile = TavernProfileCodec.parseCard(card).copy(preset = preset(true))
            val assistant = Assistant(name = "Mira strip fixture", chatModelId = model.id, streamOutput = false, localTools = emptyList(), tavernProfile = profile)
            extraAssistants += assistant.id
            settings.update { current -> current.copy(
                assistantId = assistant.id,
                assistants = current.assistants + assistant,
                providers = current.providers + provider,
                enableAutoTitle = false,
                enableSuggestion = false,
                enableAutoCompress = false,
            ) }
            try {
                val jsonl = """
                    {"chat_metadata":{}}
                    {"name":"User","is_user":true,"mes":"Visible prior question"}
                    {"name":"User","is_user":true,"is_system":true,"mes":"HIDDEN-LAB-USER"}
                    {"name":"Mira","is_user":false,"is_system":true,"mes":"HIDDEN-LAB-OWNER","tool_calls":[{"id":"hidden-call","name":"fixture_lookup","parameters":"{}"}]}
                    {"role":"tool","tool_call_id":"hidden-call","mes":"HIDDEN-LAB-RESULT"}
                    {"name":"Mira","is_user":false,"mes":"TOOL-BOUND-LAB-TEXT","tool_calls":[{"id":"visible-call","name":"fixture_lookup","parameters":"{}"}]}
                    {"role":"tool","tool_call_id":"visible-call","mes":"VISIBLE-OLD-LAB-RESULT"}
                    {"name":"Mira","is_user":false,"mes":"Visible follow-up narrative"}
                """.trimIndent()
                val imported = TavernChatJsonl.read(jsonl.reader(), assistant.id, "Tavern hidden fixture")
                val repo = GlobalContext.get().get<ConversationRepository>()
                repo.insertConversation(imported)
                extraConversations += imported.id
                val activityContext = instrumentation.targetContext
                scenario = ActivityScenario.launch(conversationIntent(activityContext, imported.id.toString()))
                waitFor { findText("Visible follow-up narrative") != null }
                suspend fun send(text: String): String {
                    setText("", text)
                    click(activityContext.getString(R.string.send))
                    val body = withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }
                    assertEquals("POST /v1/chat/completions HTTP/1.1", server.requestLines.poll())
                    return checkNotNull(body)
                }
                val stripped = send("Continue with only ordinary history.")
                assertTrue(stripped.contains("Visible follow-up narrative"))
                assertFalse(stripped.contains("HIDDEN-LAB-"))
                assertFalse(stripped.contains("VISIBLE-OLD-LAB-RESULT"))
                assertFalse(stripped.contains("TOOL-BOUND-LAB-TEXT"))
                waitFor { findText(reply) != null }
                withTimeout(10_000) {
                    service.contextRequestStore.observe(imported.id).first { rows -> rows.any { it.generationStatus == "completed" } }
                }
                settings.update { current -> current.copy(assistants = current.assistants.map {
                    if (it.id == assistant.id) it.copy(tavernProfile = profile.copy(preset = preset(false))) else it
                }) }
                val normal = send("Continue with completed old tools.")
                assertFalse(normal.contains("HIDDEN-LAB-"))
                assertTrue(normal.contains("VISIBLE-OLD-LAB-RESULT"))
                assertTrue(normal.contains("visible-call"))
                val stored = checkNotNull(repo.getConversationById(imported.id))
                assertTrue(stored.currentMessages.any { it.contextState.excluded && it.toText().contains("HIDDEN-LAB-USER") })
                assertTrue(stored.currentMessages.any { it.contextState.excluded && it.getTools().any { tool -> tool.toolCallId == "hidden-call" && tool.isExecuted } })
                assertTrue(stored.currentMessages.any { !it.contextState.excluded && it.getTools().any { tool -> tool.toolCallId == "visible-call" } })
                val storedArchive = withTimeout(10_000) {
                    service.contextRequestStore.observe(imported.id).first { rows -> rows.count { it.generationStatus == "completed" } == 2 }
                }
                assertEquals(2, storedArchive.size)
                assertTrue(server.bodies.isEmpty())
                File(checkNotNull(activityContext.getExternalFilesDir(null)), "rikka-tavern-visibility-evidence.json").writeText(buildJsonObject {
                    put("strip_enabled", Json.parseToJsonElement(stripped))
                    put("strip_disabled", Json.parseToJsonElement(normal))
                    put("hidden_history_retained", true)
                }.toString())
            } finally {
                settings.update { latest -> latest.copy(
                    assistantId = initialSettings.assistantId,
                    providers = latest.providers.filterNot { it.id == provider.id },
                    enableAutoTitle = initialSettings.enableAutoTitle,
                    enableSuggestion = initialSettings.enableSuggestion,
                    enableAutoCompress = initialSettings.enableAutoCompress,
                ) }
            }
        }
    }

    @Test fun copiedToolBatchReplaysWhenSendingFromTheReopenedTarget() = runBlocking {
        val previous = settings.awaitLoaded()
        val replyText = "Synthetic replay reply"
        val mockReply = """{"id":"resp_fixture","model":"responses-replay-fixture","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$replyText","annotations":[]}]}]}"""
        LoopbackProvider(mockReply).use { server ->
            val model = Model(modelId = "responses-replay-fixture", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Responses replay loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val assistant = Assistant(name = "Responses replay fixture", chatModelId = model.id, streamOutput = false,
                enableMemory = true, autoConsolidateMemory = false, localTools = emptyList())
            val repo = GlobalContext.get().get<ConversationRepository>()
            val memory = GlobalContext.get().get<MemoryRepository>()
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                val batch = Uuid.random()
                val tools = listOf("alpha", "beta").map { key ->
                    UIMessagePart.Tool("call_fixture_$key", "memory_write",
                        """{"path":"/topics/replay-$key.md","content":"Synthetic $key","if_version":"new"}""",
                        output = listOf(UIMessagePart.Text("""{"saved":"$key"}""")),
                        startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        finishedAt = Instant.parse("2026-01-01T00:00:01Z"), toolBatchId = batch)
                }
                val beforeTools = "Transfer archived reply"
                val afterTools = "Transfer after the tools"
                val omitted = "Source archived but unselected"
                val archivedReply = UIMessage(role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(beforeTools)) + tools + UIMessagePart.Text(afterTools))
                val (source, target) = seedBranchCopy(assistant.id, archivedReply, UIMessage.assistant(omitted))
                val sourceBranch = repo.getConversationTree(source.id).branches.single { !it.active }
                val sourceHistory = repo.getBranchConversation(source.id, sourceBranch.id)!!.currentMessages
                val targetBranch = repo.getConversationTree(target.id).branches.single { !it.active }
                assertTrue(memory.getFiles(assistant.memoryId).isEmpty())

                openBranchCopyPreview(source, target)
                click("查看请求")
                waitFor { findText(afterTools, substring = true)?.text?.contains(beforeTools) == true }
                click("完整请求")
                waitFor { findText("Destination archived tail", substring = true)?.text?.contains("replay-alpha") == true }
                val raw = findText("Destination archived tail", substring = true)!!.text.toString()
                val preview = Json.parseToJsonElement(raw).jsonObject.getValue("input").jsonArray
                screenshot("raw-copy-preview.png")
                assertFalse(raw.contains(omitted))
                assertFalse(raw.contains("Transfer active source"))
                assertFalse(raw.contains("Destination active reply"))
                assertFalse("Preview must use target tool IDs", raw.contains("call_fixture_"))
                click("关闭请求")
                assertTrue(server.requestLines.isEmpty())
                click("复制并打开目标")
                waitFor { findText(target.title) != null && findText("上下文工作台") == null }
                scenario?.close()
                scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, target.id.toString()))
                waitFor { findText(target.title) != null && findText("Destination archived tail") != null }
                assertEquals(targetBranch.id, repo.getConversationTree(target.id).branches.single { it.active }.id)
                val copied = repo.getConversationById(target.id)!!.currentMessages[3]
                val copiedTools = copied.getTools()
                val copiedIds = copiedTools.map { it.toolCallId }
                assertEquals(2, copiedIds.size)
                assertEquals(2, copiedIds.toSet().size)
                assertTrue(copiedIds.none { it.isBlank() || it in tools.map { tool -> tool.toolCallId } })
                assertEquals(listOf(batch, batch), copiedTools.map { it.toolBatchId })
                assertTrue(server.bodies.isEmpty())

                val followUp = "Continue with both historical results."
                val targetBody = sendReplayFollowUp(target.id, followUp, replyText, server)
                assertEquals(preview, JsonArray(targetBody.getValue("input").jsonArray.dropLast(1)))
                assertEquals(copiedTools, repo.getConversationById(target.id)!!.currentMessages.single { it.id == copied.id }.getTools())
                assertTrue("The copied tools must never write their two files", memory.getFiles(assistant.memoryId).isEmpty())
                openMessageMenu(replyText)
                click("上下文工作台 / Inspector")
                click("点按切换消息", substring = true)
                revealText(replyText)
                click(replyText)
                click("请求记录")
                waitFor { findText("completed · attempts=1", substring = true) != null && findText("Request") != null }
                revealText("归档回复")

                scenario?.close()
                assertEquals(sourceHistory, service.switchConversationBranch(source.id, sourceBranch.id).currentMessages)
                scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, source.id.toString()))
                waitFor { findText(source.title) != null && findText(beforeTools) != null }
                val sourceBody = sendReplayFollowUp(source.id, followUp, replyText, server)
                assertEquals(sourceHistory, repo.getConversationById(source.id)!!.currentMessages.take(sourceHistory.size))
                assertTrue("The unedited tools must never write their two files", memory.getFiles(assistant.memoryId).isEmpty())
                assertNull(withContext(Dispatchers.IO) { server.bodies.poll(1, TimeUnit.SECONDS) })
                assertTrue(server.requestLines.isEmpty())

                fun message(role: String, text: String) = buildJsonObject { put("role", role); put("content", text) }
                fun assistantReplay(ids: List<String>): List<JsonObject> = buildList {
                    add(message("assistant", beforeTools))
                    tools.zip(ids).forEach { (tool, id) ->
                        add(buildJsonObject {
                            put("type", "function_call"); put("call_id", id)
                            put("name", tool.toolName); put("arguments", tool.input)
                        })
                    }
                    tools.zip(ids).forEach { (tool, id) ->
                        add(buildJsonObject {
                            put("type", "function_call_output"); put("call_id", id)
                            put("output", (tool.output.single() as UIMessagePart.Text).text)
                        })
                    }
                    add(message("assistant", afterTools))
                }
                assertEquals(JsonArray(listOf(message("user", "Transfer source opening"), message("assistant", omitted)) +
                    assistantReplay(tools.map { it.toolCallId }) + message("user", followUp)), sourceBody["input"])
                assertEquals(JsonArray(listOf(message("user", "Destination shared opening"),
                    message("assistant", "Destination archived anchor"), message("user", "Transfer source opening")) +
                    assistantReplay(copiedIds) + listOf(message("user", "Destination archived tail"), message("user", followUp))),
                    targetBody["input"])
                for (body in listOf(targetBody, sourceBody)) {
                    assertNull(body["previous_response_id"])
                    assertNull(body["reasoning"])
                    assertNull(body["include"])
                    assertTrue(body.getValue("tools").jsonArray.any { it.jsonObject["name"]?.jsonPrimitive?.content == "memory_write" })
                    assertEquals(model.modelId, body.getValue("model").jsonPrimitive.content)
                }
                assertEquals(sourceBody["tools"], targetBody["tools"])

                val receipt = buildJsonObject {
                    put("request_line", "POST /v1/responses HTTP/1.1")
                    put("source_requests", 1)
                    put("target_requests", 1)
                    put("memory_files_created", 0)
                    put("target_archive_visible_in_workbench", true)
                    put("mock_reply", replyText)
                    put("source_body", sourceBody)
                    put("target_body", targetBody)
                }
                File(instrumentation.targetContext.getExternalFilesDir(null), "responses-cross-branch-receipt.json")
                    .writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), receipt))
            } finally {
                memory.deleteFilesOfAssistant(assistant.memoryId)
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistantId = previous.assistantId, enableAutoTitle = previous.enableAutoTitle,
                    enableSuggestion = previous.enableSuggestion, enableAutoCompress = previous.enableAutoCompress) }
            }
        }
    }

    private suspend fun sendReplayFollowUp(id: Uuid, text: String, replyText: String, server: LoopbackProvider): JsonObject {
        setText("", text)
        click(instrumentation.targetContext.getString(R.string.send))
        val body = checkNotNull(withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }) {
            "The chat composer did not send a Responses request"
        }
        assertEquals("POST /v1/responses HTTP/1.1", server.requestLines.poll())
        waitFor { findText(replyText) != null }
        val completed = withTimeout(10_000) {
            service.contextRequestStore.observe(id).first { records -> records.any { it.generationStatus != "running" } }
        }.single()
        assertEquals("openai_responses", completed.protocol)
        assertEquals("completed", completed.generationStatus)
        assertEquals(200, completed.responseCode)
        val sent = Json.parseToJsonElement(body).jsonObject
        val archived = JsonInstant.decodeFromString<UIMessage>(service.contextRequestStore.response(completed.runId))
        assertEquals(replyText, archived.toText())
        assertEquals(sent["input"],
            Json.parseToJsonElement(service.contextRequestStore.body(completed.id)).jsonObject["input"])
        return sent
    }

    @Test fun rejectedNonStreamingResponseKeepsItsDetailsInApp() = runBlocking {
        val previous = settings.awaitLoaded()
        val marker = "synthetic-response-rejection-marker"
        LoopbackProvider("""{"error":{"message":"$marker"}}""", responseCode = 400).use { server ->
            val model = Model(modelId = "responses-error-fixture")
            val provider = ProviderSetting.OpenAI(name = "Responses error loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val assistant = Assistant(name = "Responses error fixture", chatModelId = model.id, streamOutput = false,
                localTools = emptyList())
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                val target = extraConversation("Responses error target", assistant.id, listOf(UIMessage.user("Error fixture history")))
                reopenReplayTarget(target, "Error fixture history")
                setText("", "Send the response-error fixture")
                click(instrumentation.targetContext.getString(R.string.send), waitForIdle = false)
                receiveResponsesRequest(server)
                val error = withTimeout(10_000) {
                    service.errors.first { errors -> errors.any { it.conversationId == target.id } }
                        .last { it.conversationId == target.id }
                }
                assertTrue(error.error.message.orEmpty().contains(marker))
                service.dismissError(error.id)
                val record = service.contextRequestStore.observe(target.id).first().single()
                assertEquals(400, record.responseCode)
                assertEquals("failed", record.generationStatus)
            } finally {
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistantId = previous.assistantId, enableAutoTitle = previous.enableAutoTitle,
                    enableSuggestion = previous.enableSuggestion, enableAutoCompress = previous.enableAutoCompress) }
            }
        }
    }

    @Test fun upstreamComposerDraftsAreIsolatedAndRestoredAfterReopen() = runBlocking {
        val assistant = settings.awaitLoaded().assistantId
        val a = extraConversation("Draft source fixture", assistant, listOf(UIMessage.user("History A")))
        val b = extraConversation("Draft sibling fixture", assistant, listOf(UIMessage.user("History B")))
        val drafts = GlobalContext.get().get<ChatDraftStore>()
        val repository = GlobalContext.get().get<ConversationRepository>()
        suspend fun typeAndPersist(conversation: Conversation, text: String) {
            reopenReplayTarget(conversation, conversation.currentMessages.single().toText())
            waitFor { findText(text) == null }
            setText("", text)
            withTimeout(10_000) {
                while (drafts.load(conversation.id)?.text != text) delay(50)
            }
        }
        typeAndPersist(a, "First isolated draft")
        typeAndPersist(b, "Second isolated draft")
        reopenReplayTarget(a, "First isolated draft")
        assertNull(findText("Second isolated draft"))
        reopenReplayTarget(b, "Second isolated draft")
        assertNull(findText("First isolated draft"))
        for (conversation in listOf(a, b)) {
            assertEquals(conversation.currentMessages, repository.getConversationById(conversation.id)!!.currentMessages)
            assertTrue(service.contextRequestStore.observe(conversation.id).first().isEmpty())
        }
    }

    @Test fun reopenedTargetStreamsCopiedToolBatchAndCompletesOnce() = runBlocking {
        val previous = settings.awaitLoaded()
        val model = Model(modelId = "responses-stream-fixture", abilities = listOf(ModelAbility.TOOL))
        val first = "Fixture first."
        val secondWord = "second."
        val second = " Fixture $secondWord"
        val full = first + second
        val firstFrame = responseTextDelta(first).toByteArray(Charsets.UTF_8)
        val finishResponse = CountDownLatch(1)
        LoopbackProvider(responseTextDelta(first) + responseTextDelta(second) + responseCompleted(full, model.modelId),
            stream = true, writeBody = { output, body ->
                output.write(firstFrame)
                output.flush()
                if (finishResponse.await(25, TimeUnit.SECONDS)) {
                    output.write(body, firstFrame.size, body.size - firstFrame.size)
                }
            }).use { server ->
            val provider = ProviderSetting.OpenAI(name = "Responses SSE loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val assistant = Assistant(name = "Responses SSE fixture", chatModelId = model.id, streamOutput = true,
                enableMemory = true, autoConsolidateMemory = false, localTools = emptyList())
            val repo = GlobalContext.get().get<ConversationRepository>()
            val memory = GlobalContext.get().get<MemoryRepository>()
            val requestStore = service.contextRequestStore
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                val batch = Uuid.random()
                val tools = listOf("alpha", "beta").map { key ->
                    UIMessagePart.Tool("call_stream_$key", "memory_write",
                        """{"path":"/topics/stream-$key.md","content":"Synthetic $key","if_version":"new"}""",
                        output = listOf(UIMessagePart.Text("""{"saved":"$key"}""")), toolBatchId = batch)
                }
                val reply = UIMessage(role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("Transfer archived reply")) + tools + UIMessagePart.Text("Transfer after the tools"))
                val fixtureSuffix = " " + Uuid.random().toString().take(6)
                val (source, target) = seedBranchCopy(assistant.id, reply, UIMessage.assistant("Unselected source item"), fixtureSuffix)
                val sourceBefore = repo.getConversationById(source.id)
                val sourceTree = repo.getConversationTree(source.id)
                val targetTree = repo.getConversationTree(target.id)
                val sibling = targetTree.branches.single { it.active }.id
                val selected = targetTree.branches.single { !it.active }.id
                val siblingBefore = repo.getBranchConversation(target.id, sibling)!!.messageNodes
                assertTrue(memory.getFiles(assistant.memoryId).isEmpty())

                openBranchCopyPreview(source, target)
                click("复制并打开目标")
                waitFor { findText(target.title) != null && findText("Destination archived tail") != null }
                reopenReplayTarget(target)
                val targetBefore = repo.getConversationById(target.id)!!.messageNodes
                val copied = targetBefore[3].currentMessage.getTools()
                val ids = copied.map { it.toolCallId }
                assertEquals(2, ids.size)
                assertEquals(2, ids.toSet().size)
                assertTrue(ids.none { it.isBlank() || it in tools.map { tool -> tool.toolCallId } })
                assertEquals(listOf(batch, batch), copied.map { it.toolBatchId })
                assertTrue(server.bodies.isEmpty())

                val endings = Channel<AppEvent.ChatGenerationEnded>(Channel.UNLIMITED)
                val watch = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    GlobalContext.get().get<AppEventBus>().events.collect { event ->
                        if (event is AppEvent.ChatGenerationEnded && event.conversationId == target.id) endings.send(event)
                    }
                }
                try {
                    val followUp = "Use the saved tool results."
                    setText("", followUp)
                    click(instrumentation.targetContext.getString(R.string.send), waitForIdle = false)
                    val body = receiveResponsesRequest(server)
                    assertStreamReplayInput(body, tools, ids, followUp)

                    waitFor(waitForIdle = false) { findText(first, substring = true) != null }
                    assertNull(findText(secondWord, substring = true))
                    assertEquals("running", requestStore.observe(target.id).first().single().generationStatus)
                    assertNull(endings.tryReceive().getOrNull())
                    screenshot("responses-stream-first-visible.png", waitForIdle = false)
                    finishResponse.countDown()
                    val ended = withTimeout(10_000) { endings.receive() }
                    assertEquals(full, ended.contentPreview)
                    withTimeout(10_000) { service.getGenerationJobStateFlow(target.id).first { it == null } }
                    val completed = requestStore.observe(target.id).first().single()
                    assertEquals("completed", completed.generationStatus)
                    assertEquals("openai_responses", completed.protocol)
                    assertEquals(200, completed.responseCode)

                    val after = repo.getConversationById(target.id)!!.messageNodes
                    assertEquals(targetBefore, after.dropLast(2))
                    assertEquals(followUp, after[after.lastIndex - 1].currentMessage.toText())
                    val result = after.last().currentMessage
                    assertEquals(full, result.toText())
                    assertEquals(result.id.toString(), completed.responseMessageId)
                    val archived = JsonInstant.decodeFromString<UIMessage>(requestStore.response(completed.runId))
                    assertEquals(result.id, archived.id)
                    assertEquals(full, archived.toText())
                    reopenReplayTarget(target, followUp)
                    assertEquals(after, service.getConversation(target.id)!!.messageNodes)
                    screenshot("responses-stream-reopened.png")
                    assertEquals(selected, repo.getConversationTree(target.id).branches.single { it.active }.id)
                    assertEquals(siblingBefore, repo.getBranchConversation(target.id, sibling)!!.messageNodes)
                    assertEquals(sourceBefore, repo.getConversationById(source.id))
                    assertEquals(sourceTree, repo.getConversationTree(source.id))
                    assertTrue(memory.getFiles(assistant.memoryId).isEmpty())
                    assertNull(withContext(Dispatchers.IO) { server.bodies.poll(1, TimeUnit.SECONDS) })
                    assertNull(withTimeoutOrNull(500) { endings.receive() })

                    val receipt = buildJsonObject {
                        put("request_line", "POST /v1/responses HTTP/1.1")
                        put("target_requests", 1)
                        put("visible_before_completion", first)
                        put("completion_events", 1)
                        put("completed_archives", 1)
                        put("persisted_reply", full)
                        put("memory_files_created", 0)
                        put("source_and_sibling_unchanged", true)
                        put("request", body)
                    }
                    File(instrumentation.targetContext.getExternalFilesDir(null), "responses-stream-cross-branch-receipt.json")
                        .writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), receipt))
                } finally {
                    watch.cancel()
                }
            } finally {
                finishResponse.countDown()
                memory.deleteFilesOfAssistant(assistant.memoryId)
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistantId = previous.assistantId, enableAutoTitle = previous.enableAutoTitle,
                    enableSuggestion = previous.enableSuggestion, enableAutoCompress = previous.enableAutoCompress) }
            }
        }
    }

    @Test fun copiedBranchResumesAfterResponsesEndsWithoutTerminalEvent() = runBlocking {
        resumeInterruptedCopiedBranch(truncateHttpBody = false)
    }

    @Test fun copiedBranchResumesAfterResponsesConnectionBreak() = runBlocking {
        resumeInterruptedCopiedBranch(truncateHttpBody = true)
    }

    private suspend fun resumeInterruptedCopiedBranch(truncateHttpBody: Boolean) {
        val previous = settings.awaitLoaded()
        val model = Model(modelId = "responses-retry-fixture", abilities = listOf(ModelAbility.TOOL))
        val partial = "Incomplete synthetic reply"
        val recovered = "Recovered synthetic reply"
        val followUp = "Use both copied results and write the fixture once."
        val livePath = "/topics/retry-live.md"
        val liveInput = """{"path":"$livePath","content":"Written once","if_version":"new"}"""
        val liveCall = buildJsonObject {
            put("type", "function_call")
            put("call_id", "call_retry_live")
            put("name", "memory_write")
            put("arguments", liveInput)
        }
        fun toolEvent(eventType: String): String {
            val event = buildJsonObject {
                put("type", eventType)
                put("output_index", 0)
                put("item", JsonObject(liveCall + ("id" to JsonPrimitive("fc_retry_live"))))
            }
            return "event: $eventType\ndata: $event\n\n"
        }
        val callResponse = toolEvent("response.output_item.added") + toolEvent("response.output_item.done") +
            responseCompleted("", model.modelId)
        val firstFrame = responseTextDelta(partial)
        val recoveryResponse = responseTextDelta(recovered) + responseCompleted(recovered, model.modelId)
        val interruptedResponse = if (truncateHttpBody) firstFrame + responseCompleted(partial, model.modelId) else firstFrame
        val responses = ArrayDeque(listOf(callResponse, interruptedResponse, recoveryResponse))
        val breakConnection = CountDownLatch(1)
        LoopbackProvider(response = recoveryResponse, stream = true, nextResponse = {
            responses.removeFirstOrNull() ?: recoveryResponse
        }, writeBody = { output, body ->
            if (body.toString(Charsets.UTF_8) == interruptedResponse) {
                output.write(firstFrame.toByteArray(Charsets.UTF_8))
                output.flush()
                breakConnection.await(25, TimeUnit.SECONDS)
            } else {
                output.write(body)
            }
        }).use { server ->
            val provider = ProviderSetting.OpenAI(name = "Responses retry loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val assistant = Assistant(name = "Responses retry fixture", chatModelId = model.id, streamOutput = true,
                enableMemory = true, autoConsolidateMemory = false, localTools = emptyList())
            val repo = GlobalContext.get().get<ConversationRepository>()
            val memory = GlobalContext.get().get<MemoryRepository>()
            val requestStore = service.contextRequestStore
            extraAssistants += assistant.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false,
                networkSetting = it.networkSetting.copy(enableAutoRetry = false)) }
            try {
                val batch = Uuid.random()
                val tools = listOf("alpha", "beta").map { key ->
                    UIMessagePart.Tool("call_retry_copied_$key", "memory_write",
                        """{"path":"/topics/retry-$key.md","content":"Copied $key","if_version":"new"}""",
                        output = listOf(UIMessagePart.Text("""{"saved":"$key"}""")), toolBatchId = batch)
                }
                val archived = UIMessage(role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("Transfer archived reply")) + tools + UIMessagePart.Text("Transfer after the tools"))
                val (source, target) = seedBranchCopy(assistant.id, archived, UIMessage.assistant("Unselected source item"),
                    " " + Uuid.random().toString().take(6))
                val sourceBefore = repo.getConversationById(source.id)
                val sourceTree = repo.getConversationTree(source.id)
                val targetTree = repo.getConversationTree(target.id)
                val sibling = targetTree.branches.single { it.active }.id
                val selected = targetTree.branches.single { !it.active }.id
                val siblingBefore = repo.getBranchConversation(target.id, sibling)!!.messageNodes

                openBranchCopyPreview(source, target)
                click("复制并打开目标")
                waitFor { findText(target.title) != null && findText("Destination archived tail") != null }
                reopenReplayTarget(target)
                val targetBefore = repo.getConversationById(target.id)!!.messageNodes
                val copiedIds = targetBefore[3].currentMessage.getTools().map { it.toolCallId }
                assertEquals(2, copiedIds.toSet().size)
                assertTrue(copiedIds.none { it.isBlank() || it in tools.map { tool -> tool.toolCallId } })
                assertTrue(server.bodies.isEmpty())
                // The copied historical tools have non-native {"saved": ...} results, not failed writes.
                assertNull(findText(instrumentation.targetContext.getString(R.string.chat_message_tool_memory_unchanged)))

                setText("", followUp)
                click(instrumentation.targetContext.getString(R.string.send), waitForIdle = false)
                val first = receiveResponsesRequest(server)
                assertStreamReplayInput(first, tools, copiedIds, followUp)
                val interrupted = receiveResponsesRequest(server)
                waitFor(waitForIdle = false) { findText(partial, substring = true) != null }
                breakConnection.countDown()
                withTimeout(12_000) { service.getGenerationJobStateFlow(target.id).first { it == null } }
                val failedRecords = requestStore.observe(target.id).first()
                assertEquals(2, failedRecords.size)
                assertTrue("The interrupted run was archived as ${failedRecords.map { it.generationStatus }}",
                    failedRecords.all { it.generationStatus == "failed" })
                val failedReply = repo.getConversationById(target.id)!!.currentMessages.last()
                assertEquals(partial, failedReply.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                val liveTool = failedReply.getTools().single()
                assertEquals("call_retry_live", liveTool.toolCallId)
                assertNotNull(liveTool.startedAt)
                assertNotNull(liveTool.finishedAt)
                val storedFile = memory.getFiles(assistant.memoryId).single()
                assertEquals(livePath, storedFile.path)
                assertEquals("Written once", storedFile.content)
                val expectedReplay = JsonArray(first.getValue("input").jsonArray + liveCall + buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", liveTool.toolCallId)
                    put("output", (liveTool.output.single() as UIMessagePart.Text).text)
                })
                assertEquals(expectedReplay, interrupted["input"])

                reopenReplayTarget(target, partial)
                openMessageMenu(partial)
                click("上下文工作台 / Inspector")
                val moreOptions = instrumentation.targetContext.getString(R.string.more_options)
                click("工具调用 · $moreOptions")
                click("从结果继续", waitForIdle = false)
                waitFor(waitForIdle = false) { findText("openai_responses") != null }
                assertTrue(server.bodies.isEmpty())
                click("确认发送", waitForIdle = false)
                val retry = receiveResponsesRequest(server)
                assertEquals(expectedReplay, retry["input"])
                waitFor { findText(recovered, substring = true) != null }
                withTimeout(12_000) { service.getGenerationJobStateFlow(target.id).first { it == null } }

                val finalRecords = requestStore.observe(target.id).first()
                assertEquals(3, finalRecords.size)
                val completed = finalRecords.single { it.generationStatus == "completed" }
                assertEquals(failedReply.id.toString(), completed.responseMessageId)
                val archivedReply = JsonInstant.decodeFromString<UIMessage>(requestStore.response(completed.runId))
                assertEquals(recovered, archivedReply.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                val targetAfter = repo.getConversationById(target.id)!!.messageNodes
                assertEquals(targetBefore, targetAfter.dropLast(2))
                assertEquals(followUp, targetAfter[targetAfter.lastIndex - 1].currentMessage.toText())
                val reply = targetAfter.last().currentMessage
                assertEquals(failedReply.id, reply.id)
                assertEquals(recovered, reply.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                assertEquals(listOf(liveTool), reply.getTools())
                assertEquals(listOf(storedFile), memory.getFiles(assistant.memoryId))
                val finalBranches = repo.getConversationTree(target.id).branches
                assertEquals(targetTree.branches.map { it.id }.toSet(), finalBranches.map { it.id }.toSet())
                assertEquals(selected, finalBranches.single { it.active }.id)
                assertEquals(siblingBefore, repo.getBranchConversation(target.id, sibling)!!.messageNodes)
                assertEquals(sourceBefore, repo.getConversationById(source.id))
                assertEquals(sourceTree, repo.getConversationTree(source.id))
                assertNull(withContext(Dispatchers.IO) { server.bodies.poll(1, TimeUnit.SECONDS) })

                val mode = if (truncateHttpBody) "transport-eof" else "missing-terminal"
                val receipt = buildJsonObject {
                    put("interruption", mode)
                    put("initial_request", first)
                    put("interrupted_request", interrupted)
                    put("manual_retry_request", retry)
                    put("interrupted_archive", "failed")
                    put("manual_retry_archive", completed.generationStatus)
                    put("same_reply_id", true)
                    put("source_and_sibling_unchanged", true)
                    put("new_tool_writes", 1)
                    put("copied_tool_writes", 0)
                }
                File(instrumentation.targetContext.getExternalFilesDir(null), "responses-retry-$mode.json")
                    .writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), receipt))
            } finally {
                breakConnection.countDown()
                memory.deleteFilesOfAssistant(assistant.memoryId)
                settings.update { it.copy(providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistantId = previous.assistantId, enableAutoTitle = previous.enableAutoTitle,
                    enableSuggestion = previous.enableSuggestion, enableAutoCompress = previous.enableAutoCompress,
                    networkSetting = previous.networkSetting) }
            }
        }
    }

    private fun responseTextDelta(text: String): String {
        val payload = buildJsonObject {
            put("type", "response.output_text.delta")
            put("item_id", "msg_fixture")
            put("output_index", 0)
            put("content_index", 0)
            put("delta", text)
        }
        return "event: response.output_text.delta\ndata: $payload\n\n"
    }

    private fun responseCompleted(text: String, model: String): String {
        val payload = """{"type":"response.completed","response":{"id":"resp_fixture","model":"$model","status":"completed","output":[{"type":"message","id":"msg_fixture","role":"assistant","content":[{"type":"output_text","text":"$text","annotations":[]}]}]}}"""
        return "event: response.completed\ndata: $payload\n\n"
    }

    private fun reopenReplayTarget(target: Conversation, visibleText: String = "Destination archived tail") {
        scenario?.close()
        scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, target.id.toString()))
        waitFor { findText(target.title) != null && findText(visibleText, substring = true) != null }
    }

    private suspend fun receiveResponsesRequest(server: LoopbackProvider): JsonObject {
        val body = checkNotNull(withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }) {
            "The chat composer did not send a Responses request"
        }
        assertEquals("POST /v1/responses HTTP/1.1", server.requestLines.poll())
        return Json.parseToJsonElement(body).jsonObject
    }

    private fun assertStreamReplayInput(body: JsonObject, tools: List<UIMessagePart.Tool>, ids: List<String>, followUp: String) {
        assertEquals("true", body.getValue("stream").jsonPrimitive.content)
        assertNull(body["previous_response_id"])
        assertTrue(body.getValue("tools").jsonArray.any { it.jsonObject["name"]?.jsonPrimitive?.content == "memory_write" })
        fun message(role: String, text: String) = buildJsonObject {
            put("role", role)
            put("content", text)
        }
        val expected = buildList {
            add(message("user", "Destination shared opening"))
            add(message("assistant", "Destination archived anchor"))
            add(message("user", "Transfer source opening"))
            add(message("assistant", "Transfer archived reply"))
            tools.zip(ids).forEach { (tool, id) ->
                add(buildJsonObject {
                    put("type", "function_call")
                    put("call_id", id)
                    put("name", tool.toolName)
                    put("arguments", tool.input)
                })
            }
            tools.zip(ids).forEach { (tool, id) ->
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", id)
                    put("output", (tool.output.single() as UIMessagePart.Text).text)
                })
            }
            add(message("assistant", "Transfer after the tools"))
            add(message("user", "Destination archived tail"))
            add(message("user", followUp))
        }
        assertEquals(JsonArray(expected), body["input"])
    }

    private suspend fun seedBranchCopy(
        assistantId: Uuid,
        archivedReply: UIMessage,
        omitted: UIMessage? = null,
        titleSuffix: String = "",
    ): Pair<Conversation, Conversation> {
        val prompt = UIMessage.user("Transfer source opening")
        val source = extraConversation("Transfer source fixture$titleSuffix", assistantId, listOfNotNull(prompt, omitted, archivedReply))
        service.createConversationBranch(source.id, prompt.id)
        service.insertContextMessages(source.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Transfer active source")))

        val start = UIMessage.user("Destination shared opening")
        val target = extraConversation("Transfer destination fixture$titleSuffix", assistantId, listOf(start,
            UIMessage.assistant("Destination archived anchor"), UIMessage.user("Destination archived tail")))
        service.addConversationReference(target.id)
        service.createConversationBranch(target.id, start.id)
        service.insertContextMessages(target.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Destination active reply")))
        return source to target
    }

    private fun openBranchCopyPreview(source: Conversation, target: Conversation) {
        scenario = ActivityScenario.launch(conversationIntent(instrumentation.targetContext, source.id.toString()))
        waitFor { findText(source.title) != null }
        openMessageMenu("Transfer active source")
        click("上下文工作台 / Inspector")
        click("跨会话")
        click(instrumentation.targetContext.getString(R.string.chat_branch_tree_source))
        click("Transfer archived reply", substring = true)
        waitFor { findText("选择来源消息") != null }
        click("Transfer source opening")
        click("Transfer archived reply", substring = true)
        click("使用 2 条")

        click("查找目标会话")
        setText("", target.title.removePrefix("Transfer "))
        click(target.title)
        click("选择目标分支")
        click("Destination archived tail")
        waitFor { findText("会话结尾") != null }
        click("会话结尾")
        waitFor { findText("选择插入位置") != null }
        setText("", "Destination archived anchor")
        click("插在第 2 条之后")
        click("预览复制")
        waitFor { findText("预览跨会话复制") != null }
    }


    private val contactTasks get() = GlobalContext.get().get<CoreTaskManager>()

    private fun showRequestRows() {
        val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        val list = requireNotNull(findNode(instrumentation.uiAutomation.rootInActiveWindow) {
            it.isVisibleToUser && it.actionList.any { action -> action.id == down }
        })
        val position = android.os.Bundle().apply { putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_ROW_INT, 2) }
        if (!list.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_TO_POSITION.id, position)) {
            list.performAction(down)
        }
    }

    @Test fun requestOrderIncludesAppendedRowsAndMovesOnlyTheRequestSelection() = runBlocking {
        settings.awaitLoaded()
        val first = UIMessage.user("Order focus")
        val second = UIMessage.assistant("Order second")
        val third = UIMessage.user("Order third")
        val fourth = UIMessage.assistant("Order appended")
        val partial = ContextSelection(messageOrder = listOf(third, second, first).map { it.id.toString() })
        val history = listOf(first.copy(contextState = first.contextState.copy(requestSelection = partial)), second, third, fourth)
        persist(history)
        show { ContextWorkbench(conversationId, first.id, onDismiss = {}) }
        click("本次请求")
        waitFor { findText("本次携带内容") != null }
        showRequestRows()
        fun top(label: String) = findText(label, substring = true)?.let { node ->
            Rect().also { node.getBoundsInScreen(it) }.takeIf { node.isVisibleToUser }?.top
        }
        waitFor { top("Order appended") != null && (top("Order third") ?: Int.MAX_VALUE) < (top("Order second") ?: 0) }
        val label = instrumentation.targetContext.getString(R.string.more_options)
        val bounds = Rect().also { findText("Order third", true)!!.getBoundsInScreen(it) }
        var button = requireNotNull(findNode(instrumentation.uiAutomation.rootInActiveWindow) {
            val rect = Rect().also(it::getBoundsInScreen)
            it.contentDescription?.toString() == label && it.isVisibleToUser && rect.top <= bounds.centerY() && rect.bottom >= bounds.top
        })
        while (!button.isClickable && button.parent != null) button = button.parent
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        click("下移")
        waitFor { (top("Order second") ?: Int.MAX_VALUE) < (top("Order third") ?: 0) && top("Order appended") != null }
        screenshot("perf-request-move.png")
        assertEquals(history.map { it.id }, service.getConversation(conversationId)!!.currentMessages.map { it.id })
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun contextPerformanceRequestOrder() = runBlocking {
        requirePerformanceFixture()
        settings.awaitLoaded()
        val history = List(180) { UIMessage.user("Perf row " + it.toString().padStart(3, '0')) }.toMutableList()
        val first = history.first()
        val order = history.asReversed().map { it.id.toString() }
        history[0] = first.copy(contextState = first.contextState.copy(requestSelection = ContextSelection(messageOrder = order)))
        persist(history)
        show { ContextWorkbench(conversationId, first.id, onDismiss = {}) }
        measureContext("request_tab_180", times = 3, prepare = { n ->
            if (n > 0) click("内容")
            waitFor { findText("编辑完整内容") != null }
        }) {
            click("本次请求", waitForIdle = false)
            withTimeout(60_000) {
                while (findText("本次携带内容")?.isVisibleToUser != true) delay(20)
            }
            instrumentation.waitForIdleSync()
        }
        showRequestRows()
        screenshot("perf-request-order.png")
        waitFor { findText("Perf row 179", substring = true)?.isVisibleToUser == true }
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        assertEquals(history.map { it.id }, service.getConversation(conversationId)!!.currentMessages.map { it.id })
        val store = service.contextRequestStore
        val runId = Uuid.random()
        val body = """{"model":"bench_20","messages":[{"role":"user","content":"archive sample"}]}"""
        val control = store.control(conversationId, runId, first.id, "unused", history, ContextSelection(), emptyList())
        assertEquals(body, control.prepare("openai_chat", "https://example.invalid/v1/chat/completions", body))
        store.finish(runId, conversationId, "completed", UIMessage.assistant("archive result"))
        measureContext("records_tab_180", times = 3, prepare = { n ->
            if (n > 0) {
                click("内容")
                waitFor { findText("编辑完整内容") != null }
            }
        }) {
            click("请求记录", waitForIdle = false)
            waitFor { findText("bench_20", substring = true)?.isVisibleToUser == true && findText("Request") != null }
        }
        screenshot("perf-request-archive.png")
        assertEquals(1, store.observe(conversationId).first().size)
    }

    @Test fun workbenchPageGesturesKeepInactiveControlsOutOfTheCurrentPage() = runBlocking {
        settings.awaitLoaded()
        val message = UIMessage.user("Page gesture fixture")
        persist(message)
        show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }

        fun visible(label: String) = findText(label, substring = true)?.isVisibleToUser == true
        fun page(label: String, hidden: String) {
            waitFor { visible(label) && !visible(hidden) }
        }
        page("编辑完整内容", "本次携带内容")
        onView(isRoot()).inRoot(isDialog()).perform(swipeLeft())
        page("本次携带内容", "编辑完整内容")
        onView(isRoot()).inRoot(isDialog()).perform(swipeLeft())
        page("没有已记录请求", "本次携带内容")
        onView(isRoot()).inRoot(isDialog()).perform(swipeRight())
        page("本次携带内容", "没有已记录请求")
        fun scrollPager(action: AccessibilityNodeInfo.AccessibilityAction) {
            val pager = checkNotNull(findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                it.className == "androidx.viewpager.widget.ViewPager" && action in it.actionList
            })
            assertTrue(pager.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
            assertTrue(pager.performAction(action.id))
        }
        scrollPager(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
        page("没有已记录请求", "本次携带内容")
        scrollPager(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT)
        page("本次携带内容", "没有已记录请求")
        click("内容")
        page("编辑完整内容", "本次携带内容")
        assertEquals(listOf(message.id), service.getConversation(conversationId)!!.currentMessages.map { it.id })
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun contextTabsFirstVisitAndOffscreenArchiveReplacement() = runBlocking {
        requirePerformanceFixture()
        settings.awaitLoaded()
        val history = List(180) { UIMessage.user("Tab check $it") }.toMutableList()
        val first = history.first()
        val order = history.asReversed().map { it.id.toString() }
        history[0] = first.copy(contextState = first.contextState.copy(requestSelection = ContextSelection(messageOrder = order)))
        persist(history)
        val store = service.contextRequestStore
        suspend fun saveRecord(model: String) {
            val runId = Uuid.random()
            val body = """{"model":"$model","messages":[{"role":"user","content":"archive sample"}]}"""
            val control = store.control(conversationId, runId, first.id, "unused", history, ContextSelection(), emptyList())
            assertEquals(body, control.prepare("openai_chat", "https://example.invalid/v1/chat/completions", body))
            store.finish(runId, conversationId, "completed", UIMessage.assistant("Reply $model"))
        }
        fun time() = SystemClock.elapsedRealtimeNanos() / 1_000
        fun report(name: String, start: Long, clicked: Long, shown: Long, idle: Long) {
            val values = listOf(clicked - start, shown - clicked, idle - shown, idle - start)
            instrumentation.sendStatus(2, Bundle().apply { putString("context_tab_visit", name + " " + values.joinToString(",")) })
        }
        fun visit(name: String, label: String, model: String? = null) {
            val start = time()
            click(label, waitForIdle = false)
            val clicked = time()
            if (model != null) {
                waitFor(waitForIdle = false) {
                    findText(model, substring = true)?.isVisibleToUser == true && findText("Request")?.isVisibleToUser == true
                }
            } else {
                val deadline = start + 10_000_000
                while (findText("本次携带内容")?.isVisibleToUser != true) {
                    check(time() < deadline)
                    SystemClock.sleep(20)
                }
            }
            val shown = time()
            instrumentation.waitForIdleSync()
            report(name, start, clicked, shown, time())
        }
        fun backToContent() {
            click("内容")
            waitFor { findText("编辑完整内容")?.isVisibleToUser == true }
        }
        val opened = time()
        show { ContextWorkbench(conversationId, first.id, onDismiss = {}) }
        waitFor { findText("编辑完整内容")?.isVisibleToUser == true }
        report("sheet", opened, opened, time(), time())
        visit("request_first", "本次请求")
        backToContent()
        visit("request_again", "本次请求")
        saveRecord("archive-first")
        visit("records_first", "请求记录", "archive-first")
        backToContent()
        visit("records_again", "请求记录", "archive-first")
        backToContent()
        saveRecord("archive-updated")
        visit("records_changed", "请求记录", "archive-updated")
        assertTrue(findText("archive-first", substring = true)?.isVisibleToUser != true)
        // After all timing samples, check the actual body and both mode controls.
        click("原始正文")
        waitFor {
            val raw = findText("archive sample", substring = true)
            raw?.isVisibleToUser == true && raw.text?.contains("archive-updated") == true
        }
        click("结构视图")
        waitFor { findText("Request")?.isVisibleToUser == true }
        assertEquals(2, store.observe(conversationId).first().size)
        assertEquals(history.map { it.id }, service.getConversation(conversationId)!!.currentMessages.map { it.id })
    }

    private fun adjustmentWorkbench(target: Conversation, anchor: String = "这个分支定为湖蓝色") {
        reopenReplayTarget(target, anchor)
        openMessageMenu(anchor)
        click("上下文工作台 / Inspector")
        waitFor { findText("核心助手调整") != null }
    }

    private fun includeOpening(reference: Boolean, draft: Boolean = false) {
        click("选择范围")
        waitFor { findText("确认范围") != null }
        setText("", "样张只需要")
        waitFor { findText("匹配 1 条消息") != null && findText("样张只需要一个主色。") != null }
        assertNull(findText("整条参考"))
        assertNull(findText("第 2 条", true))
        click("样张只需要一个主色。")
        if (draft) {
            waitFor { findText("整条参考") != null }
            assertNull(findText("整条修改"))
            assertNull(findText("要改"))
        }
        click(if (reference) "整条参考" else "整条修改")
        waitFor { findText(if (reference) "要改 1 项 · 参考 1 项" else "要改 2 项 · 参考 0 项") != null }
        screenshot(if (draft) "adjust-draft-reference.png" else if (reference) "adjust-reference.png" else "adjust-multi.png")
        click("确认范围")
    }

    @Test fun workbenchCoreAdjustsSelectedMessagesAfterPreviewOnOneBranchOnly() = runBlocking {
        withContacts { sender, receiver, origin, target ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val sibling = repo.getConversationTree(target.id).branches.single { !it.active }.id
            val archived = repo.getBranchConversation(target.id, sibling)!!.currentMessages
            val before = target.currentMessages
            val desk = repo.getConversationById(origin.id)!!.currentMessages
            val chats = repo.libraryPage(null, "", 0, 30).size
            adjustmentWorkbench(target)
            screenshot("adjust-entry.png")
            click("核心助手调整")
            includeOpening(reference = true)
            click("统一称呼")
            screenshot("adjust-instruction.png")
            assertTrue(sender.requests().isEmpty())
            sender.text("""{"edits":[{"id":1,"text":"只做预览，不应写入。"}]}""")
            click("生成建议")
            waitFor { findText("只做预览，不应写入。") != null }
            val request = sender.requests().single()
            val content = request["messages"].toString()
            assertEquals("core-sender", request.getValue("model").jsonPrimitive.content)
            assertTrue("样张只需要一个主色" in content && "这个分支定为湖蓝色" in content && "reference_only" in content)
            assertTrue("SENDER_PRIVATE" in content && "统一人物称呼" in content)
            assertFalse("HIDDEN_CORAL" in content || "RECEIVER_PRIVATE" in content || "本周要整理" in content)
            assertTrue(request["tools"]?.jsonArray.isNullOrEmpty())
            click("取消调整")
            waitFor { findText("上下文工作台") != null }
            assertEquals(before, repo.getConversationById(target.id)!!.currentMessages)
            click("核心助手调整")
            includeOpening(reference = false)
            sender.text("""{"edits":[{"id":1,"text":"样张只用一种颜色。"},{"id":2,"text":"分支选湖蓝色。"}]}""")
            click("精简表述")
            click("生成建议")
            waitFor { findText("保存修改 · 2") != null }
            setText("样张只用一种颜色。", "样张只用一个主色。")
            click("继续调整")
            sender.text("""{"edits":[{"id":2,"text":"本版选松绿。"}]}""")
            setText("", "第二条改为松绿。")
            click("生成建议")
            waitFor { findText("本版选松绿。") != null && findText("保存修改 · 2") != null }
            val refined = sender.requests().last()["messages"].toString()
            assertTrue("样张只用一个主色" in refined && "分支选湖蓝色" in refined && "第二条改为松绿" in refined)
            assertEquals(before, repo.getConversationById(target.id)!!.currentMessages)
            screenshot("adjust-preview.png")
            click("保存修改 · 2")
            waitFor { findText("已更新 2 条消息") != null }
            screenshot("adjust-saved.png")
            val saved = repo.getConversationById(target.id)!!.currentMessages
            assertEquals(listOf("样张只用一个主色。", "本版选松绿。"), saved.map { it.toText() })
            assertNotEquals(before.first().id, saved.first().id)
            assertEquals(archived, repo.getBranchConversation(target.id, sibling)!!.currentMessages)
            assertEquals(desk, repo.getConversationById(origin.id)!!.currentMessages)
            assertEquals(chats, repo.libraryPage(null, "", 0, 30).size)
            reopenReplayTarget(target, "本版选松绿")
            waitFor { findText("样张只用一个主色", true) != null }
            assertEquals(3, sender.requests().size)
            assertTrue(receiver.requests().isEmpty())
            assertTrue(service.contextRequestStore.observe(target.id).first().isEmpty())
        }
    }

    @Test fun workbenchCoreAdjustsOnlySelectedDraftTextWithUndoBeforeSave() = runBlocking {
        withContacts { sender, receiver, _, target ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val draft = "未保存🌿 旧字 {{user}} 旧字 尾注"
            val wanted = "未保存🌿 旧字 {{user}} 新字 尾注"
            adjustmentWorkbench(target)
            click("编辑完整内容")
            setText("这个分支定为湖蓝色。", draft)
            repeat(2) { pass ->
                val start = draft.lastIndexOf("旧字")
                waitFor {
                    findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                        it.isEditable && it.text?.toString() == draft
                    }?.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + 2)
                    }) == true
                }
                waitFor { findText("核心助手调整第 1 项选区") != null }
                if (pass == 0) screenshot("adjust-selection.png")
                click("核心助手调整第 1 项选区")
                if (pass == 1) includeOpening(reference = true, draft = true)
                sender.text("""{"edits":[{"id":1,"text":"新字"}]}""")
                click("修正错字")
                if (pass == 0) screenshot("adjust-excerpt.png")
                click("生成建议")
                click("采纳到草稿 · 1")
                waitFor { findText(wanted) != null }
                val messages = sender.requests().last()["messages"].toString()
                assertTrue("旧字" in messages && "partial" in messages)
                assertFalse("未保存" in messages || "尾注" in messages || "湖蓝色" in messages || "HIDDEN_CORAL" in messages)
                assertEquals(pass == 1, "样张只需要" in messages && "reference_only" in messages)
                if (pass == 0) assertFalse("样张只需要" in messages)
                assertEquals(target.currentMessages, repo.getConversationById(target.id)!!.currentMessages)
                if (pass == 0) {
                    click("撤销上一步")
                    waitFor { findText(draft) != null }
                }
            }
            screenshot("adjust-draft.png")
            click("保存")
            waitFor { findText("编辑消息") == null && findText("上下文工作台") != null }
            assertEquals(wanted, repo.getConversationById(target.id)!!.currentMessages.last().toText())
            assertEquals(2, sender.requests().size)
            assertTrue(receiver.requests().isEmpty())
        }
    }

    @Test fun workbenchCoreLocalModelRevisesLiteralContextAndPersistsAfterReview() = runBlocking {
        withLocalCore { owner, repo, _ ->
            val original = "色卡 B-709 的底色是湖蓝。"
            val sample = extraConversation("色卡校对", owner, listOf(UIMessage.assistant(original)))
            adjustmentWorkbench(sample, "色卡 B-709")
            click("核心助手调整")
            waitFor { findText("生成建议") != null }
            setText("", "请只把「湖蓝」替换为「松绿」，其他文字、标点和编号全部保留。")
            screenshot("adjust-local-request.png")
            click("生成建议", waitForIdle = false)
            if (withTimeoutOrNull(180_000) {
                    while (findText("预览修改") == null && findText("重试", true) == null) delay(150)
                } == null || findText("预览修改") == null) {
                screenshot("adjust-local-failure.png")
                error("No usable suggestion from local model")
            }
            screenshot("adjust-local-preview.png")
            assertEquals(original, repo.getConversationById(sample.id)!!.currentMessages.single().toText())
            click("保存修改 · 1")
            waitFor { findText("已更新 1 条消息") != null }
            assertEquals("色卡 B-709 的底色是松绿。", repo.getConversationById(sample.id)!!.currentMessages.single().toText())
            reopenReplayTarget(sample, "底色是松绿")
            screenshot("adjust-local-reopened.png")
        }
    }

    @Test fun workbenchCoreEnablesInPlaceAndRevisesOnlySelectedToolResult() = runBlocking {
        val old = settings.awaitLoaded()
        check(old.assistants.none { it.id == CORE_ASSISTANT_ID })
        val repo = GlobalContext.get().get<ConversationRepository>()
        val selected = "夹页{{user}}"
        val whole = "未选中标记🌿" + selected + "尾注内容"
        val input = """{"text":"EXCLUDED_CALL"}"""
        val tool = UIMessagePart.Tool("old-call", "lookup", input, listOf(UIMessagePart.Text(whole)), toolBatchId = Uuid.random())
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool, UIMessagePart.Text("这是工作台工具样稿。")))
        val owner = Assistant(name = "书店校对", systemPrompt = "UNSELECTED_PROMPT")
        val sample = extraConversation("历史结果校对", owner.id, listOf(source))
        val first = Model(modelId = "ordinary", displayName = "常用模型")
        val second = Model(modelId = "one-off", displayName = "临时校对")
        fun completion(edits: String) =
            """{"id":"chatcmpl-edit","model":"one-off","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant","content":""" +
                JsonPrimitive(edits) + """},"finish_reason":"stop"}]}"""
        val queue = java.util.concurrent.LinkedBlockingQueue(listOf(
            completion("""{"edits":[{"id":2,"text":"越界内容"}]}"""),
            completion("""{"edits":[{"id":1,"text":"扉页"}]}"""),
        ))
        LoopbackProvider("", nextResponse = { queue.poll() ?: completion("unexpected") }).use { wire ->
            val provider = ProviderSetting.OpenAI(name = "本机测试", baseUrl = wire.baseUrl, apiKey = "fixture", models = listOf(first, second))
            settings.update { it.copy(providers = listOf(provider), assistants = listOf(owner),
                assistantId = owner.id, chatModelId = first.id, enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                adjustmentWorkbench(sample, "工作台工具样稿")
                click("工具调用 · " + instrumentation.targetContext.getString(R.string.more_options))
                click("请核心助手调整此项")
                screenshot("adjust-first-use.png")
                click("启用核心助手")
                waitFor { findText("生成建议") != null }
                assertEquals(owner.id, settings.awaitLoaded().assistantId)
                assertTrue(wire.bodies.isEmpty())
                val mode = PromptInjection.ModeInjection(name = "校对", content = "LIVE_INJECTION")
                val writer = Assistant(name = "提示词样本", systemPrompt = "LINKED_PROMPT", modeInjectionIds = setOf(mode.id))
                settings.update { it.copy(
                    assistants = it.assistants.map { a -> if (a.id == CORE_ASSISTANT_ID) a.copy(streamOutput = false) else a } + writer,
                    modeInjections = it.modeInjections + mode,
                    coreAssistant = it.coreAssistant.copy(promptSourceId = writer.id, injectionSourceId = writer.id),
                ) }
                click("常用模型")
                click("临时校对")
                waitFor { findText("仅本次调整使用") != null }
                click("选择范围")
                click("清除")
                setText("", "夹页")
                waitFor { findText("片段 1 · 工具结果 1") != null && findText("工具参数", true) == null }
                click("选取文字")
                waitFor { findText("长按并拖动手柄", true) != null }
                click(whole)
                waitFor {
                    findNode(instrumentation.uiAutomation.rootInActiveWindow) { node ->
                        node.text?.toString() == whole && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }
                    }?.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, whole.indexOf(selected))
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, whole.indexOf(selected) + selected.length)
                    }) == true
                }
                waitFor { findText("已选 ", true) != null }
                screenshot("adjust-range.png")
                click("要改")
                waitFor { findText("调整选区") != null }
                click("确认范围")
                click("修正错字")
                screenshot("adjust-tool.png")
                click("生成建议")
                waitFor { findText("建议指向未选择的内容", true) != null }
                assertEquals(sample.currentMessages, repo.getConversationById(sample.id)!!.currentMessages)
                screenshot("adjust-rejected.png")
                click("生成建议")
                click("保存修改 · 1")
                waitFor { findText("已更新 1 条消息") != null }
                val saved = repo.getConversationById(sample.id)!!.currentMessages.single()
                assertEquals(source.parts.last(), saved.parts.last())
                assertEquals(tool.copy(output = listOf(UIMessagePart.Text(whole.replace(selected, "扉页")))), saved.parts.first())
                assertEquals(2, wire.bodies.size)
                wire.bodies.forEach { body ->
                    val request = Json.parseToJsonElement(body).jsonObject
                    assertEquals("one-off", request.getValue("model").jsonPrimitive.content)
                    assertTrue(request["tools"]?.jsonArray.isNullOrEmpty())
                    val messages = request.getValue("messages").toString()
                    assertTrue(selected in messages && "partial" in messages && "LIVE_INJECTION" in messages && "LINKED_PROMPT" in messages)
                    assertFalse(listOf("未选中标记", "尾注内容", "EXCLUDED_CALL", "UNSELECTED_PROMPT", "工作台工具样稿").any { it in messages })
                }
                val settingsAfter = settings.awaitLoaded()
                assertEquals(first.id, settingsAfter.chatModelId)
                assertNull(settingsAfter.assistants.single { it.id == CORE_ASSISTANT_ID }.chatModelId)
                assertEquals(owner.id, settingsAfter.assistantId)
                assertNull(service.getGenerationJobStateFlow(sample.id).first())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { old }
            }
        }
    }

    @Test fun workbenchCoreRechecksBothBranchAndAllEditedVersionsBeforeSaving() = runBlocking {
        withContacts { sender, receiver, _, target ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val branches = repo.getConversationTree(target.id).branches
            val sibling = branches.single { !it.active }.id
            val active = branches.single { it.active }.id
            val archived = repo.getBranchConversation(target.id, sibling)!!.currentMessages
            adjustmentWorkbench(target)
            click("核心助手调整")
            includeOpening(reference = false)
            sender.text("""{"edits":[{"id":1,"text":"不能部分写入。"},{"id":2,"text":"不能覆盖后来的修改。"}]}""")
            click("精简表述")
            click("生成建议")
            waitFor { findText("保存修改 · 2") != null }
            fun toggle(checked: Boolean) {
                waitFor {
                    findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                        it.isCheckable && it.isChecked == checked && it.isClickable
                    }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
            }
            toggle(true)
            waitFor { findText("保存修改 · 1") != null }
            screenshot("adjust-choose.png")
            toggle(false)
            waitFor { findText("保存修改 · 2") != null }
            service.switchConversationBranch(target.id, sibling)
            click("保存修改 · 2")
            waitFor { findText("会话已切换分支", true) != null }
            assertEquals(archived, repo.getConversationById(target.id)!!.currentMessages)
            assertEquals(target.currentMessages, repo.getBranchConversation(target.id, active)!!.currentMessages)
            service.switchConversationBranch(target.id, active)
            service.saveContextMessage(target.id, target.currentMessages.last().id, listOf(UIMessagePart.Text("稍后手动写入。")))
            val latest = repo.getConversationById(target.id)!!.currentMessages
            click("保存修改 · 2")
            waitFor { findText("所选消息已变化", true) != null }
            screenshot("adjust-stale.png")
            assertEquals(latest, repo.getConversationById(target.id)!!.currentMessages)
            assertEquals(target.currentMessages.first(), latest.first())
            assertEquals(archived, repo.getBranchConversation(target.id, sibling)!!.currentMessages)
            assertEquals(1, sender.requests().size)
            assertTrue(receiver.requests().isEmpty())
        }
    }

    @Test fun workbenchCoreFillsNewMessageUsingSelectedReferenceAtInsertionPoint() = runBlocking {
        withContacts { sender, receiver, _, target ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val sibling = repo.getConversationTree(target.id).branches.single { !it.active }.id
            val original = repo.getBranchConversation(target.id, sibling)!!.currentMessages
            adjustmentWorkbench(target)
            click(instrumentation.targetContext.getString(R.string.more_options))
            click("插入消息之前")
            click("新建上下文")
            click("添加内容")
            click("正文")
            click("核心助手调整第 1 项")
            includeOpening(reference = true, draft = true)
            sender.text("""{"edits":[{"id":1,"text":"请从单色方案里选一种。"}]}""")
            setText("", "根据参考补一句简短的请求。")
            click("生成建议")
            click("采纳到草稿 · 1")
            waitFor { findText("请从单色方案里选一种。") != null }
            screenshot("adjust-insert.png")
            assertEquals(target.currentMessages, repo.getConversationById(target.id)!!.currentMessages)
            click("保存")
            waitFor { findText("上下文工作台") != null && findText("新建上下文") == null }
            val result = repo.getConversationById(target.id)!!.currentMessages
            assertEquals(listOf("样张只需要一个主色。", "请从单色方案里选一种。", "这个分支定为湖蓝色。"), result.map { it.toText() })
            assertEquals(MessageRole.USER, result[1].role)
            assertEquals(original, repo.getBranchConversation(target.id, sibling)!!.currentMessages)
            val content = sender.requests().single()["messages"].toString()
            assertTrue("样张只需要" in content && "reference_only" in content)
            assertFalse("湖蓝色" in content || "HIDDEN_CORAL" in content)
            assertTrue(receiver.requests().isEmpty())
        }
    }

    private class ContactWire : java.io.Closeable {
        private val replies = java.util.concurrent.LinkedBlockingQueue<String>()
        val server = LoopbackProvider("", stream = true, nextResponse = {
            replies.poll() ?: chunk("""{"role":"assistant","content":"Unexpected contact request"}""", "stop")
        })
        private fun chunk(delta: String, reason: String): String {
            fun part(body: String, end: String) =
                """data: {"id":"chatcmpl-contact","object":"chat.completion.chunk","created":1700000000,"model":"contact-test","choices":[{"index":0,"delta":$body,"finish_reason":$end}]}""" + "\n\n"
            return part(delta, "null") + part("{}", JsonPrimitive(reason).toString()) + "data: [DONE]\n\n"
        }
        fun text(text: String) {
            replies.add(chunk("""{"role":"assistant","content":""" + JsonPrimitive(text) + "}", "stop"))
        }
        fun call(name: String, json: String) {
            val args = JsonPrimitive(Json.parseToJsonElement(json).toString())
            val id = "call_" + Uuid.random().toString().take(10)
            replies.add(chunk("""{"role":"assistant","tool_calls":[{"index":0,"type":"function","id":"$id","function":{"name":"$name","arguments":$args}}]}""", "tool_calls"))
        }
        fun plan(step: Int) = call("rikka_plan", """{"current":$step,"steps":[
            {"title":"请校对助手核对","prompt":"限定在当前稿件中查明色号"},
            {"title":"汇总回复","prompt":"核对来信中的最终选择并写一行结论"}
        ]}""")
        fun requests() = server.bodies.toList().map { Json.parseToJsonElement(it).jsonObject }
        override fun close() = server.close()
    }

    private suspend fun withContacts(block: suspend (ContactWire, ContactWire, Conversation, Conversation) -> Unit) {
        val old = settings.awaitLoaded()
        val repo = GlobalContext.get().get<ConversationRepository>()
        check(old.assistants.none { it.id == CORE_ASSISTANT_ID } && contactTasks.tasks.first().isEmpty())
        ContactWire().use { first -> ContactWire().use { second ->
            val coordinator = Model(modelId = "core-sender", displayName = "协调", abilities = listOf(ModelAbility.TOOL))
            val receiver = Model(modelId = "proofreader", displayName = "核对", abilities = listOf(ModelAbility.TOOL))
            val agents = listOf(
                Assistant(id = CORE_ASSISTANT_ID, name = "核心助手", useAssistantAvatar = true, systemPrompt = "SENDER_PRIVATE", chatModelId = coordinator.id),
                Assistant(name = "校对助手", useAssistantAvatar = true, systemPrompt = "RECEIVER_PRIVATE", chatModelId = receiver.id,
                    localTools = listOf(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.AskUser)),
            )
            val providers = listOf(
                ProviderSetting.OpenAI(name = "Sender", baseUrl = first.server.baseUrl, apiKey = "fixture", models = listOf(coordinator)),
                ProviderSetting.OpenAI(name = "Receiver", baseUrl = second.server.baseUrl, apiKey = "fixture", models = listOf(receiver)),
            )
            settings.update { it.copy(
                assistants = it.assistants + agents, providers = providers, assistantId = CORE_ASSISTANT_ID, chatModelId = coordinator.id,
                coreAssistant = it.coreAssistant.copy(enabled = true), enableAutoTitle = false, enableAutoCompress = false,
                enableSuggestion = false,
            ) }
            val origin = extraConversation("编排台", CORE_ASSISTANT_ID, listOf(UIMessage.assistant("本周要整理哪些事情？")))
            val shared = UIMessage.user("样张只需要一个主色。")
            val dest = extraConversation("周五样张", agents.last().id, listOf(shared, UIMessage.assistant("HIDDEN_CORAL")))
            service.createConversationBranch(dest.id, shared.id)
            service.insertContextMessages(dest.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("这个分支定为湖蓝色。")))
            val archived = repo.getConversationTree(dest.id).branches.single { !it.active }
            try {
                reopenReplayTarget(origin, "本周要整理")
                block(first, second, origin, checkNotNull(repo.getConversationById(dest.id)))
                assertEquals("HIDDEN_CORAL", repo.getBranchConversation(dest.id, archived.id)?.currentMessages?.last()?.toText())
                assertEquals(agents.last().id, repo.getConversationById(dest.id)?.assistantId)
                assertEquals(agents.last().chatModelId, repo.getConversationById(dest.id)?.config?.chatModelId)
                assertTrue(first.server.requestLines.all { it == "POST /v1/chat/completions HTTP/1.1" })
                assertTrue(second.server.requestLines.all { it == "POST /v1/chat/completions HTTP/1.1" })
            } finally {
                scenario?.close()
                scenario = null
                for (task in contactTasks.tasks.first()) {
                    if (task.status == CoreTaskStatus.Running) service.stopGeneration(task.chatId)
                    if (contactTasks.tasks.first().any { it.id == task.id && it.status != CoreTaskStatus.Running }) contactTasks.remove(task.id)
                    if (task.conversationId == task.id) service.deleteConversation(task.id)
                }
                settings.update { old }
            }
        } }
    }

    private suspend fun awaitContact(status: CoreTaskStatus): CoreTask {
        val result = withTimeoutOrNull(30_000) { contactTasks.tasks.first { it.any { entry -> entry.status == status } } }
        if (result == null) {
            screenshot("contact-timeout.png")
            error("Expected $status, got " + contactTasks.tasks.first().map { it.status to it.detail })
        }
        return result.first { it.status == status }
    }

    private fun sendContactPrompt(text: String) {
        // In a regular conversation the composer is the only editable field. Some Android versions
        // expose its placeholder as text even though the draft is empty.
        waitFor {
            findNode(instrumentation.uiAutomation.rootInActiveWindow) { it.isEditable && it.isVisibleToUser }
                ?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }) == true
        }
        click(instrumentation.targetContext.getString(R.string.send))
    }

    private fun approveContact() = click(instrumentation.targetContext.getString(R.string.chat_message_tool_approve))
    private fun contactHub() {
        click(instrumentation.targetContext.getString(R.string.chat_page_open_conversation_list))
        click("核心助手")
        waitFor { findText("发往其他会话") != null }
    }

    @Test fun corePanelHandsARequestToAnotherAssistantInPlace() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val body = "看一下主色定了什么。"
            receiver.text("样张现在用湖蓝色。")
            contactHub()
            screenshot("contact-hub.png")
            click("发往其他会话")
            waitFor { findText("选择接收会话") != null }
            setText("", "周五")
            waitFor { findText(destination.title) != null && findText(origin.title) == null }
            screenshot("contact-picker.png")
            click(destination.title)
            waitFor { findText("要处理的工作", true) != null }
            setText("", body)
            screenshot("contact-editor.png")
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
            click("立即发送")
            val saved = awaitContact(CoreTaskStatus.Completed)
            assertFalse(saved.draft.background)
            assertEquals(destination.id, saved.conversationId)
            assertEquals(CORE_ASSISTANT_ID, settings.awaitLoaded().assistantId)
            assertEquals(origin.currentMessages, repo.getConversationById(origin.id)?.currentMessages)
            assertTrue(sender.requests().isEmpty())
            val request = receiver.requests().single()
            assertEquals("proofreader", request.getValue("model").jsonPrimitive.content)
            val messages = request.getValue("messages").toString()
            assertTrue("RECEIVER_PRIVATE" in messages && "湖蓝色" in messages && body in messages)
            assertFalse("SENDER_PRIVATE" in messages || "HIDDEN_CORAL" in messages || "rikka_send" in request.toString())
            val history = checkNotNull(repo.getConversationById(destination.id)).currentMessages
            assertTrue(history[history.lastIndex - 1].isNoticeOnly)
            assertEquals("样张现在用湖蓝色。", history.last().toText())
            waitFor { findText("已完成") != null }
            screenshot("contact-list.png")
            click(body)
            waitFor { findText("来自核心助手") != null && findText("样张现在用湖蓝色", true) != null }
            screenshot("contact-delivery.png")
            assertEquals(destination.assistantId, settings.awaitLoaded().assistantId)
        }
    }

    @Test fun corePlanDelegatesAfterApprovalAndConsumesOnlyTheNewAnswer() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val nonce = Uuid.random().toString().take(8)
            val result = "校对记录 $nonce · 湖蓝"
            sender.plan(1)
            sender.call("rikka_send", """{"conversation_id":"${destination.id}","kind":"agent","prompt":"校样最后用了什么颜色？"}""")
            receiver.text(result)
            sender.plan(2)
            sender.plan(0)
            sender.text("已按湖蓝色整理。")
            sendContactPrompt("请校对助手核对周五的样张，再汇总给我。")
            waitFor { findText("委托另一会话的助手", true) != null && findText("校对助手 · 周五样张", true) != null }
            screenshot("contact-confirm.png")
            assertTrue(receiver.requests().isEmpty() && contactTasks.tasks.first().isEmpty())
            assertEquals(destination.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
            approveContact()
            waitFor { findText("已按湖蓝色整理", true) != null }
            val output = sender.requests()
            assertEquals(5, output.size)
            fun messages(step: Int) = output[step].getValue("messages").toString()
            assertTrue("rikka_plan" in output.first()["tools"].toString() && "ask_user" in output.first()["tools"].toString())
            assertTrue("第 1/2 步" in messages(1))
            assertTrue(nonce in messages(2) && "replied" in messages(2))
            assertTrue("第 2/2 步" in messages(3) && "第 1/2 步" !in messages(3))
            assertFalse("助手本轮公开计划" in messages(4))
            assertFalse("RECEIVER_PRIVATE" in messages(4) || "HIDDEN_CORAL" in messages(4))
            assertEquals(1, receiver.requests().size)
            val reply = checkNotNull(repo.getConversationById(origin.id)).currentMessages.last()
            assertTrue(currentCorePlan(reply)?.completed == true)
            assertFalse("助手本轮公开计划" in reply.toText())
            reopenReplayTarget(origin, "已按湖蓝色整理")
            click("工作计划")
            waitFor { findText("核对来信中的最终选择", true) != null }
            screenshot("contact-plan.png")
            reopenReplayTarget(destination, nonce)
            waitFor { findText("来自核心助手") != null }
            screenshot("contact-recipient.png")
            click("打开来源会话")
            waitFor { findText(origin.title) != null && findText("已按湖蓝色整理", true) != null }
        }
    }

    @Test fun coreQuestionWithListedOptionsMatchesPreviewAndWaitsForSubmit() = runBlocking {
        verifyListedQuestion("选项：\n- 棉纸\n- 宣纸", "contact-menu")
    }

    @Test fun coreQuestionWithEmbeddedOptionsMatchesPreviewAndWaitsForSubmit() = runBlocking {
        verifyListedQuestion("options: [\"棉纸\", \"宣纸\"]", "contact-array")
    }

    private suspend fun verifyListedQuestion(menu: String, shot: String) {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val title = "打样用哪种纸？"
            sender.call("rikka_send", buildJsonObject {
                put("conversation_id", destination.id.toString())
                put("kind", "question")
                put("prompt", "$title\n$menu")
            }.toString())
            sender.text("等你选好后再核对。")
            sender.text("已收到选纸结果。")
            sendContactPrompt("在周五样张里问我打样用哪种纸。")
            waitFor { findText("单选 · 棉纸 / 宣纸", true) != null }
            screenshot("$shot-proposal.png")
            assertEquals(destination.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
            approveContact()
            val waiting = awaitContact(CoreTaskStatus.WaitingReply)
            waitFor { findText("等你选好后再核对", true) != null }
            val before = checkNotNull(repo.getConversationById(origin.id))
            reopenReplayTarget(destination, title)
            click("宣纸")
            screenshot("$shot-select.png")
            assertEquals(before.currentMessages, repo.getConversationById(origin.id)?.currentMessages)
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val done = awaitContact(CoreTaskStatus.Completed)
            assertEquals(waiting.id, done.id)
            assertEquals(3, sender.requests().size)
            assertTrue("宣纸" in sender.requests().last().getValue("messages").jsonArray.last().toString())
            assertTrue(receiver.requests().isEmpty())
        }
    }

    @Test fun coreQuestionReturnsFromAnotherSessionOnlyWhenAnswered() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val question = "周五交哪一版？"
            val chosen = "交湖蓝色版本"
            sender.call("rikka_send", """{"conversation_id":"${destination.id}","kind":"question","prompt":"$question","options":["$chosen","推迟一天，和设计组重新商量配色方案"],"after_reply":"收到选择后只生成一行交付记录"}""")
            sender.text("已在周五样张里提问，等你选好。")
            sender.text("已记录本周交付湖蓝色版本。")
            sendContactPrompt("去周五样张问我要交哪一版，把答案带回来。")
            waitFor { findText("到另一会话提问", true) != null }
            approveContact()
            val task = awaitContact(CoreTaskStatus.WaitingReply)
            waitFor { findText("等你选好", true) != null }
            assertEquals(2, sender.requests().size)
            assertTrue(receiver.requests().isEmpty())
            assertTrue("waiting_reply" in sender.requests()[1].getValue("messages").toString())
            assertTrue(checkNotNull(repo.getConversationById(destination.id)).currentMessages.last().getTools().single().isPending)
            reopenReplayTarget(destination, question)
            click(chosen)
            screenshot("contact-question.png")
            assertEquals(2, sender.requests().size)
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val completed = awaitContact(CoreTaskStatus.Completed)
            assertEquals(task.id, completed.id)
            assertTrue(receiver.requests().isEmpty())
            assertEquals(3, sender.requests().size)
            val back = sender.requests().last().getValue("messages").jsonArray.last().toString()
            assertTrue(chosen in back && "收到选择后" in back)
            assertFalse("RECEIVER_PRIVATE" in back || "HIDDEN_CORAL" in back)
            val reply = checkNotNull(repo.getConversationById(destination.id)).currentMessages.last().getTools().single()
            assertFalse(reply.isPending)
            assertTrue(reply.isExecuted && reply.output.toString().contains(chosen))
            assertEquals(destination.assistantId, settings.awaitLoaded().assistantId)
            reopenReplayTarget(origin, "已记录本周交付")
            waitFor { findText("来自其他会话") != null }
            screenshot("contact-return.png")
        }
    }


    @Test fun coreRefusalAndMessageNeverRunRecipient() = runBlocking {
        withContacts { sender, receiver, _, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val denied = "不应送达"
            val message = "今天试印时留一份色卡。"
            val context = instrumentation.targetContext
            sender.call("rikka_send", """{"conversation_id":"${destination.id}","kind":"message","prompt":"$denied"}""")
            sender.text("这次没有发出。")
            sendContactPrompt("先准备一条留言。")
            val deny = context.getString(R.string.chat_message_tool_deny)
            click(deny)
            waitFor { findText(context.getString(R.string.chat_message_tool_deny_dialog_title)) != null }
            click(deny)
            waitFor { findText("这次没有发出", true) != null }
            assertTrue(contactTasks.tasks.first().isEmpty())
            assertEquals(destination.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
            sender.call("rikka_send", """{"conversation_id":"${destination.id}","kind":"message","prompt":"$message"}""")
            sender.text("已经留言。")
            sendContactPrompt("请把这句原样留在周五样张中。")
            waitFor { findText(message, true) != null }
            approveContact()
            waitFor { findText("已经留言", true) != null }
            val sent = awaitContact(CoreTaskStatus.Completed)
            assertTrue(contactTasks.deliver(sent.id, sent.occurrence))
            val stored = checkNotNull(repo.getConversationById(destination.id)).currentMessages
            assertEquals(destination.currentMessages.size + 1, stored.size)
            assertEquals(message, stored.last().toText())
            assertEquals(MessageRole.ASSISTANT, stored.last().role)
            assertFalse(stored.toString().contains(denied))
            assertTrue(receiver.requests().isEmpty())
            reopenReplayTarget(destination, message)
            waitFor { findText("来自核心助手") != null }
            screenshot("contact-note.png")
            // An explicit later turn is the first request to this recipient. A received note belongs
            // to the core assistant, even when both it and the target's previous answer use role=assistant.
            receiver.text("收到了核心助手的留言。")
            sendContactPrompt("上一条留言来自哪里？")
            waitFor { findText("收到了核心助手的留言", true) != null }
            val history = receiver.requests().single().getValue("messages").jsonArray
            val note = history.single { message in it.toString() }.toString()
            assertTrue("Missing sender in the request", "来自核心助手" in note)
            assertFalse("SENDER_PRIVATE" in history.toString() || "HIDDEN_CORAL" in history.toString())
            assertEquals(message, checkNotNull(repo.getConversationById(destination.id)).currentMessages[stored.lastIndex].toText())
        }
    }

    @Test fun coreQuestionTemplatesWaitForAnAnswerAndUpdateThePlan() = runBlocking {
        withContacts { sender, receiver, _, _ ->
            contactHub()
            click("主动任务")
            waitFor { findText("进度跟进") != null }
            screenshot("contact-examples.png")
            click("进度跟进")
            waitFor { findText("保存任务") != null }
            screenshot("contact-template.png")
            click("保存任务")
            val task = awaitContact(CoreTaskStatus.WaitingReply)
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
            waitFor { findText("去回复") != null }
            screenshot("contact-inbox.png")
            click("去回复")
            sender.plan(1)
            sender.call("ask_user", """{"questions":[{"id":"color","question":"先核查哪一项？","selection_type":"single","options":["主色","纸张"]}]}""")
            sender.plan(2)
            sender.plan(0)
            sender.text("按你的选择先核对主色，再交付一行结论。")
            click("遇到困难")
            val submit = instrumentation.targetContext.getString(R.string.chat_message_tool_submit)
            click(submit)
            waitFor { findText("先核查哪一项？") != null }
            val waiting = awaitContact(CoreTaskStatus.WaitingReply)
            assertEquals(task.id, waiting.id)
            assertNotEquals(task.pending, waiting.pending)
            assertTrue(sender.requests().first()["messages"].toString().contains("遇到困难"))
            assertEquals(2, sender.requests().size)
            val chat = requireNotNull(service.getConversation(task.chatId))
            reopenReplayTarget(chat, "先核查哪一项")
            click("主色")
            screenshot("contact-plan-ask.png")
            click(submit)
            awaitContact(CoreTaskStatus.Completed)
            waitFor { findText("按你的选择先核对主色", true) != null }
            val sent = sender.requests()
            assertEquals(5, sent.size)
            assertTrue("已有新的工具反馈" in sent[2]["messages"].toString())
            // An assistant-only suffix is treated as prefill by several Chat Completions
            // endpoints. The active step belongs to the plan tool result on the wire.
            val stepRequest = sent[1].getValue("messages").jsonArray.last().jsonObject
            assertEquals("tool", stepRequest.getValue("role").jsonPrimitive.content)
            assertTrue("第 1/2 步" in stepRequest.toString())
            val resumed = sent[2].getValue("messages").jsonArray.last().jsonObject
            assertEquals("tool", resumed.getValue("role").jsonPrimitive.content)
            assertTrue("主色" in resumed.toString())
            assertFalse("助手本轮公开计划" in resumed.toString())
            assertTrue("第 2/2 步" in sent[3]["messages"].toString())
            assertFalse("助手本轮公开计划" in sent[4]["messages"].toString())
            assertTrue(receiver.requests().isEmpty())
        }
    }

    @Test fun coreBackgroundDeliveryAndMissedForegroundTickStayIsolated() = runBlocking {
        withContacts { sender, receiver, _, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val base = CoreTaskDraft("排版跟进", "前台心跳", CoreTaskKind.Message,
                targetId = destination.id, repeat = CoreRepeat.Interval, intervalMinutes = 1)
            scenario!!.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            delay(1_200)
            val front = contactTasks.save(base.copy(at = System.currentTimeMillis() + 1_000))
            val back = contactTasks.save(base.copy(
                title = "后台测试", prompt = "后台送达", at = System.currentTimeMillis() + 2_000,
                background = true, repeat = CoreRepeat.Once,
            ))
            val done = awaitContact(CoreTaskStatus.Completed)
            assertEquals(back.id, done.id)
            assertEquals("后台送达", repo.getConversationById(destination.id)?.currentMessages?.last()?.toText())
            assertEquals(front, contactTasks.tasks.first().single { it.id == front.id })
            val notifications = instrumentation.targetContext.getSystemService(android.app.NotificationManager::class.java)
            waitFor { notifications.activeNotifications.any { it.notification.channelId == "core_contacts" } }
            val alert = notifications.activeNotifications.first { it.notification.channelId == "core_contacts" }.notification
            assertFalse(alert.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("后台送达"))
            scenario!!.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            val next = withTimeout(20_000) {
                contactTasks.tasks.first { list -> list.any {
                    it.id == front.id && it.status == CoreTaskStatus.Scheduled && it.occurrence != front.occurrence
                } }.single { it.id == front.id }
            }
            assertEquals(front.draft.at + 60_000, next.nextAt)
            contactTasks.pause(front.id)
            assertTrue(contactTasks.deliver(front.id, front.occurrence))
            assertTrue(contactTasks.deliver(next.id, next.occurrence))
            val latest = requireNotNull(repo.getConversationById(destination.id))
            assertEquals(listOf("后台送达", "前台心跳"), latest.currentMessages.drop(destination.currentMessages.size).map { it.toText() })
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
            assertEquals(CoreTaskStatus.Paused, contactTasks.tasks.first().first { it.id == front.id }.status)
            contactHub()
            click("主动任务")
            waitFor { findText("已暂停") != null }
            screenshot("contact-heartbeat.png")
        }
    }

    @Test fun coreReplyStaysWithTheOriginalWhenTheSenderCreatesItsFirstFork() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            assertTrue(repo.getConversationTree(origin.id).branches.isEmpty())
            val question = "试印需要几份？"
            val reply = contactTasks.send(origin.id, destination.id, CoreTaskKind.Question, question, listOf("两份", "三份"), "")
            assertEquals("waiting_reply", reply.getValue("status").jsonPrimitive.content)
            val waiting = awaitContact(CoreTaskStatus.WaitingReply)
            // A previously linear history gains branch IDs only on its first fork.
            service.createConversationBranch(origin.id, origin.currentMessages.single().id)
            service.insertContextMessages(origin.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("另一个方案")))
            val branches = repo.getConversationTree(origin.id).branches
            val other = branches.single { it.active }
            val original = branches.single { !it.active }
            val untouched = checkNotNull(repo.getConversationById(origin.id)).currentMessages
            reopenReplayTarget(destination, question)
            click("三份")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val failed = awaitContact(CoreTaskStatus.Failed)
            assertEquals(waiting.id, failed.id)
            assertTrue("分支" in failed.detail)
            assertEquals(untouched, repo.getConversationById(origin.id)?.currentMessages)
            assertEquals(origin.currentMessages, repo.getBranchConversation(origin.id, original.id)?.currentMessages)
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
            val answered = checkNotNull(repo.getConversationById(destination.id)).currentMessages
            assertTrue(answered.last().getTools().single().isExecuted)
            service.switchConversationBranch(origin.id, original.id)
            sender.text("按三份安排。")
            contactTasks.runNow(failed.id)
            val settled = withTimeout(20_000) {
                contactTasks.tasks.first { items -> items.single().let { task ->
                    task.occurrence != failed.occurrence &&
                        (task.status == CoreTaskStatus.Completed || task.status == CoreTaskStatus.Failed)
                } }.single()
            }
            assertEquals(settled.detail, CoreTaskStatus.Completed, settled.status)
            assertEquals(1, sender.requests().size)
            assertTrue("三份" in sender.requests().single().getValue("messages").toString())
            assertTrue(receiver.requests().isEmpty())
            assertEquals(untouched, repo.getBranchConversation(origin.id, other.id)?.currentMessages)
            assertEquals(answered, repo.getConversationById(destination.id)?.currentMessages)
            val delivered = checkNotNull(repo.getConversationById(origin.id))
            assertEquals("按三份安排。", delivered.currentMessages.last().toText())
            assertEquals(1, delivered.currentMessages.count { it.isNoticeOnly })
            reopenReplayTarget(delivered, "按三份安排")
            screenshot("contact-return-branch.png")
        }
    }

    @Test fun coreScheduledContactNeverFollowsAnUnrelatedBranch() = runBlocking {
        withContacts { sender, receiver, _, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val job = contactTasks.save(CoreTaskDraft("校对", "不要进入别的分支", CoreTaskKind.Message,
                at = System.currentTimeMillis() + 600_000L, targetId = destination.id))
            val branches = repo.getConversationTree(destination.id).branches
            val other = branches.single { !it.active }
            val original = branches.single { it.active }
            service.switchConversationBranch(destination.id, other.id)
            contactTasks.runNow(job.id)
            val failure = awaitContact(CoreTaskStatus.Failed)
            assertTrue("分支" in failure.detail)
            assertEquals("HIDDEN_CORAL", repo.getConversationById(destination.id)?.currentMessages?.last()?.toText())
            assertEquals(destination.currentMessages, repo.getBranchConversation(destination.id, original.id)?.currentMessages)
            service.switchConversationBranch(destination.id, original.id)
            contactTasks.runNow(job.id)
            awaitContact(CoreTaskStatus.Completed)
            assertEquals(job.draft.prompt, repo.getConversationById(destination.id)?.currentMessages?.last()?.toText())
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
        }
    }

    @Test fun coreWritesAndWaitsAtAnExistingChatThenSkipsQuietHeartbeat() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val prompt = "按照上次的进度问我今天要交哪一张样稿，已确认就别打扰。"
            val question = "今天你想先交哪张样稿？"
            sender.text(question)
            sender.text("已记下封面稿。")
            sender.text("本次无需打扰")
            contactHub()
            click("发往其他会话")
            click(destination.title)
            click("主动提问")
            click("核心助手撰写")
            waitFor { findText("立即撰写") != null }
            setText("", prompt)
            waitFor { findText(prompt, true) != null }
            var field = 0
            val choices = checkNotNull(findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                it.isEditable && ++field == 2
            })
            assertTrue(choices.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "封面稿\n内页稿")
            }))
            waitFor { findText("内页稿", true) != null && findText(prompt, true) != null }
            screenshot("contact-compose.png")
            revealText("心跳")
            click("心跳")
            revealText("至少 1 分钟", true)
            setText("30", "1")
            screenshot("contact-interval.png")
            assertTrue(sender.requests().isEmpty() && receiver.requests().isEmpty())
            click("开始心跳")
            val waiting = awaitContact(CoreTaskStatus.WaitingReply)
            assertEquals(1, waiting.draft.intervalMinutes)
            assertTrue(waiting.draft.writeWithCore && !waiting.draft.writingTools && !waiting.draft.background)
            val writer = checkNotNull(waiting.origin)
            assertEquals(CORE_ASSISTANT_ID, writer.assistantId)
            extraConversations += writer.id
            assertNotEquals(origin.id, writer.id)
            assertEquals(destination.id, waiting.conversationId)
            assertEquals(1, sender.requests().size)
            val firstRequest = sender.requests().first()
            assertTrue(prompt in firstRequest["messages"].toString())
            assertTrue("SENDER_PRIVATE" in firstRequest["messages"].toString())
            assertTrue("tools" !in firstRequest && "rikka_send" !in firstRequest["messages"].toString())
            val before = checkNotNull(repo.getConversationById(destination.id))
            assertFalse(prompt in before.currentMessages.toString())
            assertTrue(question in before.currentMessages.last().getTools().single().input)
            click("去回复")
            waitFor { findText(question) != null }
            click("封面稿")
            screenshot("contact-written.png")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val recurring = withTimeout(25_000) {
                contactTasks.tasks.first { it.single().let { task ->
                    task.writing && task.status == CoreTaskStatus.Scheduled
                } }.single()
            }
            assertEquals(waiting.draft.at + 60_000, recurring.nextAt)
            assertEquals(writer.id, recurring.chatId)
            assertNotNull(recurring.lastSentAt)
            assertEquals(2, sender.requests().size)
            val delivered = checkNotNull(repo.getConversationById(destination.id))
            val receipt = sender.requests().last()["messages"].toString()
            assertTrue(question in receipt && "封面稿" in receipt)
            assertTrue("rikka_find" in sender.requests().last()["tools"].toString())
            assertTrue(receiver.requests().isEmpty())
            val next = withTimeout(86_000) {
                contactTasks.tasks.first { it.single().let { task ->
                    task.status == CoreTaskStatus.Scheduled && task.nextAt > recurring.nextAt
                } }.single()
            }
            assertTrue("无需打扰" in next.detail)
            assertEquals(recurring.lastSentAt, next.lastSentAt)
            assertTrue("送达记录为空" in sender.requests().first()["messages"].toString())
            assertTrue("上一条已成功送达" in sender.requests().last()["messages"].toString())
            contactTasks.pause(next.id)
            assertEquals(3, sender.requests().size)
            assertTrue("已记下封面稿" in sender.requests().last()["messages"].toString())
            assertTrue(receiver.requests().isEmpty())
            assertEquals(delivered.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
            assertEquals(origin.currentMessages, repo.getConversationById(origin.id)?.currentMessages)
            reopenReplayTarget(checkNotNull(repo.getConversationById(writer.id)), "已记下封面稿")
            screenshot("contact-writing-thread.png")
            assertTrue("tools" !in sender.requests().last())
            // Enable tools only for the next writing attempt. A task edit must preserve
            // its writing history, its last real delivery and the recipient.
            contactHub()
            click("主动任务")
            click("任务操作")
            click("编辑任务")
            revealText("现在")
            click("现在")
            revealText("撰写时使用工具")
            click("撰写时使用工具")
            // The switch row exposes its own accessibility label. Check the stored
            // flag and next request below instead of relying on a decorative subtitle.
            screenshot("contact-writing-tools.png")
            sender.text("本次无需打扰")
            click("开始心跳")
            val enabled = withTimeout(25_000) {
                contactTasks.tasks.first { it.single().let { task ->
                    task.draft.writingTools && task.status == CoreTaskStatus.Scheduled && "无需打扰" in task.detail
                } }.single()
            }
            contactTasks.pause(enabled.id)
            assertEquals(writer.id, enabled.chatId)
            assertEquals(next.lastSentAt, enabled.lastSentAt)
            assertEquals(4, sender.requests().size)
            assertTrue("rikka_find" in sender.requests().last()["tools"].toString())
            assertTrue("已记下封面稿" in sender.requests().last()["messages"].toString())
            assertEquals(delivered.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
            assertTrue(receiver.requests().isEmpty())
        }
    }

    private fun coldFixture() = instrumentation.targetContext.noBackupFilesDir.resolve("test-core-round-trip").also {
        org.junit.Assume.assumeTrue(
            android.os.Build.MODEL.startsWith("sdk") &&
                InstrumentationRegistry.getArguments().getString("coreUpgrade") == "true"
        )
    }

    /** Run the two methods in separate instrumentation invocations in an empty, disposable emulator. */
    @Test fun coreContactColdSeed() = runBlocking {
        val marker = coldFixture()
        val repo = GlobalContext.get().get<ConversationRepository>()
        check(repo.libraryPage(null, "", 0, 1).isEmpty() && contactTasks.tasks.first().isEmpty() && !marker.exists())
        check(settings.awaitLoaded().assistants.none { it.id == CORE_ASSISTANT_ID })
        val model = Model(modelId = "cold-core", abilities = listOf(ModelAbility.TOOL))
        val offline = ProviderSetting.OpenAI(name = "Cold", baseUrl = "http://127.0.0.1:1/v1", apiKey = "fixture", models = listOf(model))
        val core = Assistant(id = CORE_ASSISTANT_ID, name = "核心助手", chatModelId = model.id)
        val local = Assistant(name = "校样", chatModelId = model.id)
        settings.update { it.copy(assistants = it.assistants + core + local, assistantId = core.id,
            providers = listOf(offline), chatModelId = model.id, enableAutoTitle = false, enableSuggestion = false,
            enableAutoCompress = false, coreAssistant = it.coreAssistant.copy(enabled = true)) }
        suspend fun insert(owner: Uuid, title: String): Conversation {
            val chat = Conversation.ofId(Uuid.random(), assistantId = owner, messages = listOf(MessageNode.of(UIMessage.assistant("待办"))))
                .copy(title = title)
            repo.insertConversation(chat)
            return chat
        }
        val origin = insert(core.id, "返程")
        val to = insert(local.id, "样张交付")
        val receipt = contactTasks.send(origin.id, to.id, CoreTaskKind.Question, "先交付哪一张？", listOf("第一张", "第二张"), "给出下一步")
        assertEquals("waiting_reply", receipt.getValue("status").jsonPrimitive.content)
        val task = awaitContact(CoreTaskStatus.WaitingReply)
        check(checkNotNull(repo.getConversationById(to.id)).currentMessages.last().getTools().single().isPending)
        marker.writeText(listOf(android.os.Process.myPid(), task.id, task.occurrence, to.id, origin.id).joinToString("\n"))
    }

    @Test fun coreContactColdResume() = runBlocking {
        val marker = coldFixture()
        val old = marker.readLines()
        check(old.size == 5)
        assertNotEquals(android.os.Process.myPid(), old[0].toInt())
        val repo = GlobalContext.get().get<ConversationRepository>()
        val task = contactTasks.tasks.first().single()
        assertEquals(CoreTaskStatus.WaitingReply, task.status)
        assertEquals(old[1], task.id.toString())
        assertEquals(old[2], task.occurrence.toString())
        assertEquals(old[3], task.conversationId.toString())
        assertEquals(old[4], task.origin?.id.toString())
        val to = checkNotNull(repo.getConversationById(task.chatId))
        val origin = checkNotNull(task.origin)
        val provider = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>().single { it.name == "Cold" }
        assertEquals("Cold", provider.name)
        ContactWire().use { wire ->
            settings.update { it.copy(providers = listOf(provider.copy(baseUrl = wire.server.baseUrl))) }
            wire.text("下一步交付第二张。")
            val start = checkNotNull(repo.getConversationById(origin.id))
            reopenReplayTarget(start, "待办")
            click(instrumentation.targetContext.getString(R.string.chat_page_open_conversation_list))
            waitFor { findText("核心助手") != null }
            screenshot("contact-badge.png")
            click("核心助手")
            waitFor { findText("1 项待回复", true) != null }
            click("主动任务")
            click("去回复")
            waitFor { findText("先交付哪一张？") != null }
            assertTrue(wire.requests().isEmpty())
            click("第二张")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            awaitContact(CoreTaskStatus.Completed)
            assertTrue(contactTasks.deliver(task.id, task.occurrence))
            val messages = wire.requests().single().getValue("messages").toString()
            assertTrue("第二张" in messages && "给出下一步" in messages)
            val returned = checkNotNull(repo.getConversationById(origin.id))
            assertEquals(start.currentMessages.size + 2, returned.currentMessages.size)
            assertEquals(1, returned.currentMessages.count { it.isNoticeOnly })
            val receiver = checkNotNull(repo.getConversationById(to.id))
            assertEquals(to.currentMessages.size, receiver.currentMessages.size)
            assertTrue(receiver.currentMessages.last().getTools().single().isExecuted)
            reopenReplayTarget(returned, "下一步交付第二张")
            screenshot("contact-cold-return.png")
        }
        Unit
    }

    @Test fun coreLocalModelWritesOnlyThePublicTextAndCanStayQuiet() = runBlocking {
        withLocalCore { owner, repo, _ ->
            val target = extraConversation("收件匣", owner, listOf(UIMessage.assistant("请在这里留言。")))
            val taskPrompt = "如果还没提醒过，请用一句温和的中文提醒我今天给窗边的兰花浇水，句子必须包含兰花和浇水。如果在这段撰写对话里你已经发过提醒，今天就无需再打扰。不要使用工具。"
            reopenReplayTarget(target, "请在这里留言")
            val task = contactTasks.save(CoreTaskDraft(
                title = "花房例行检查", prompt = taskPrompt, kind = CoreTaskKind.Message,
                writeWithCore = true, targetId = target.id,
            ))
            extraConversations += task.dedicatedId
            try {
                suspend fun settled(): CoreTask = withTimeout(900_000) {
                    contactTasks.tasks.first { entries -> entries.any { item ->
                        item.id == task.id && item.status != CoreTaskStatus.Running && item.status != CoreTaskStatus.Scheduled
                    } }.single { it.id == task.id }
                }
                val written = settled()
                assertEquals(CoreTaskStatus.Completed, written.status)
                val before = checkNotNull(repo.getConversationById(target.id))
                assertNotNull("No delivery: " + written.detail, written.lastSentAt)
                assertEquals(target.currentMessages.size + 1, before.currentMessages.size)
                val body = before.currentMessages.last().toText()
                assertTrue("兰花" in body && "浇水" in body && "撰写对话" !in body)
                assertFalse(taskPrompt in before.currentMessages.toString())
                waitFor { findText("兰花", true) != null }
                screenshot("contact-live-written.png")
                contactTasks.runNow(task.id)
                val quiet = settled()
                assertEquals(CoreTaskStatus.Completed, quiet.status)
                assertTrue("无需打扰" in quiet.detail)
                assertEquals(written.lastSentAt, quiet.lastSentAt)
                assertEquals(before.currentMessages, repo.getConversationById(target.id)?.currentMessages)
                val writer = checkNotNull(repo.getConversationById(task.dedicatedId))
                assertEquals(2, writer.currentMessages.count { it.isNoticeOnly })
                reopenReplayTarget(writer, "本次无需打扰")
                screenshot("contact-live-quiet.png")
            } finally {
                if (contactTasks.tasks.first().singleOrNull { it.id == task.id }?.status != CoreTaskStatus.Running) {
                    contactTasks.remove(task.id)
                }
            }
        }
    }

    @Test fun coreSchedulesAHeartbeatThroughChatAndPausesBeforeItRuns() = runBlocking {
        withContacts { sender, receiver, _, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val prompt = "每次根据上次答复决定是否问进度，已完成就不要打扰。"
            sender.call("rikka_followup", """{"action":"create","title":"样张跟进","conversation_id":"${destination.id}","kind":"question","compose":true,"prompt":"$prompt","in_minutes":15,"repeat":"interval","interval_minutes":30}""")
            sender.text("安排好了，十五分钟后开始。")
            sendContactPrompt("十五分钟后开始，每半小时在周五样张按进度主动问我。")
            waitFor { findText("安排主动联系", true) != null && findText("每 30 分钟", true) != null }
            assertNotNull(findText("校对助手 · 周五样张", true))
            assertNotNull(findText("核心助手撰写问题", true))
            screenshot("contact-schedule-proposal.png")
            assertTrue(contactTasks.tasks.first().isEmpty())
            approveContact()
            waitFor { findText("安排好了", true) != null }
            val task = awaitContact(CoreTaskStatus.Scheduled)
            assertTrue(task.writing && task.draft.writeWithCore && !task.draft.writingTools && !task.draft.background)
            assertEquals(destination.id, task.destination?.id)
            assertEquals(30, task.draft.intervalMinutes)
            assertTrue(task.nextAt > System.currentTimeMillis() + 14 * 60_000)
            assertEquals(2, sender.requests().size)
            sender.call("rikka_followup", """{"action":"list"}""")
            sender.call("rikka_followup", """{"action":"pause","id":"${task.id}"}""")
            sender.text("已暂停这项跟进。")
            sendContactPrompt("查一下任务，把刚才那项暂停。")
            waitFor { findText("暂停主动任务", true) != null }
            assertEquals(task, contactTasks.tasks.first().single())
            val list = sender.requests().last().getValue("messages").jsonArray.last().toString()
            assertTrue(task.id.toString() in list && prompt !in list)
            approveContact()
            waitFor { findText("已暂停这项", true) != null }
            assertEquals(CoreTaskStatus.Paused, contactTasks.tasks.first().single().status)
            assertTrue(contactTasks.deliver(task.id, task.occurrence))
            assertTrue(receiver.requests().isEmpty())
            assertEquals(destination.currentMessages, repo.getConversationById(destination.id)?.currentMessages)
        }
    }

    @Test fun coreLocalModelBuildsAPlanAndContinuesAfterAnActualChoice() = runBlocking {
        withLocalCore { _, repo, _ ->
            val desk = extraConversation("书签设计", CORE_ASSISTANT_ID, listOf(UIMessage.assistant("先来确定一个设计。")))
            reopenReplayTarget(desk, "确定一个设计")
            sendContactPrompt("请帮我确定书签设计。先用应用的工作计划工具公开两步计划，第一步确认底色，第二步给出书签标题。请在第一步用交互式单选工具询问我底色，选项是「雾蓝」和「苔绿」，等我选择。收到选择后更新计划，完成第二步，再用计划工具标记全部完成，最后给出一条包含我选的颜色的标题。不要仅用文字模拟卡片。")
            suspend fun settled(callId: String? = null): UIMessage = withTimeout(1_150_000) {
                service.getConversationFlow(desk.id).first { chat ->
                    chat.currentMessages.size > 2 && chat.currentMessages.last().let { message ->
                        message.role == MessageRole.ASSISTANT && message.parts.isNotEmpty() &&
                            (callId == null || message.getTools().any { it.toolCallId == callId && it.isExecuted })
                    }
                }
                service.getGenerationJobStateFlow(desk.id).first { it == null }
                checkNotNull(repo.getConversationById(desk.id)).currentMessages.last()
            }
            val proposal = settled()
            screenshot("contact-live-choice.png")
            assertEquals(1, me.rerere.rikkahub.data.ai.coreassistant.currentCorePlan(proposal)?.current)
            val question = proposal.getTools().single { it.isPending }
            assertEquals("ask_user", question.toolName)
            val offered = question.inputAsJson().jsonObject.getValue("questions").jsonArray.single()
                .jsonObject.getValue("options").jsonArray.map { it.jsonPrimitive.content }
            assertTrue(offered.any { "雾蓝" in it })
            click(offered.single { "苔绿" in it })
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val result = settled(question.toolCallId)
            screenshot("contact-live-plan.png")
            val updates = result.getTools().filter { it.toolName == "rikka_plan" && it.isExecuted }
            assertTrue(updates.size >= 2)
            assertTrue(me.rerere.rikkahub.data.ai.coreassistant.currentCorePlan(result)?.completed == true)
            assertTrue("苔绿" in result.parts.filterIsInstance<UIMessagePart.Text>().last().text)
            assertFalse(result.getTools().any { it.isPending })
        }
    }

    @Test fun coreSkippedAndRemovedQuestionsNeverContactEitherModel() = runBlocking {
        withContacts { first, second, origin, destination ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            suspend fun ask(prompt: String): CoreTask {
                val reply = contactTasks.send(origin.id, destination.id, CoreTaskKind.Question, prompt, listOf("今天", "明天"), "")
                assertEquals("waiting_reply", reply.getValue("status").jsonPrimitive.content)
                val item = awaitContact(CoreTaskStatus.WaitingReply)
                reopenReplayTarget(destination, prompt)
                return item
            }
            val skipped = ask("要为展柜做卡片吗？")
            click("跳过这次")
            val done = awaitContact(CoreTaskStatus.Completed)
            assertEquals(skipped.id, done.id)
            assertTrue("跳过" in done.detail)
            val skippedCall = checkNotNull(repo.getConversationById(destination.id)).currentMessages.last().getTools().single()
            assertTrue(skippedCall.isExecuted && skippedCall.approvalState is ToolApprovalState.Denied)
            withTimeout(8_000) { service.getGenerationJobStateFlow(destination.id).first { it == null } }
            val pending = ask("准备什么时候布展？")
            contactTasks.remove(pending.id)
            waitFor { findText("这次回复仅保存在当前会话。") != null }
            click("明天")
            screenshot("contact-detached.png")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            withTimeout(8_000) {
                service.getConversationFlow(destination.id).first { it.currentMessages.last().getTools().any { call ->
                    call.toolCallId in pending.pending && call.isExecuted
                } }
                service.getGenerationJobStateFlow(destination.id).first { it == null }
            }
            val answer = checkNotNull(repo.getConversationById(destination.id)).currentMessages.last().getTools().single()
            assertTrue("明天" in answer.output.toString())
            val disabled = ask("周几确定打样？")
            settings.update { it.copy(coreAssistant = it.coreAssistant.copy(enabled = false)) }
            waitFor { findText("这次回复仅保存在当前会话。") != null }
            click("今天")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val finished = withTimeout(8_000) {
                contactTasks.tasks.first { list -> list.any { it.id == disabled.id && it.status == CoreTaskStatus.Completed } }
                    .single { it.id == disabled.id }
            }
            assertTrue("仅保存" in finished.detail)
            assertTrue("今天" in checkNotNull(repo.getConversationById(destination.id)).currentMessages.last().getTools().single().output.toString())
            assertEquals(origin.currentMessages, checkNotNull(repo.getConversationById(origin.id)).currentMessages)
            assertTrue(first.requests().isEmpty() && second.requests().isEmpty())
        }
    }

    @Test fun coreDelegateCanAskForClarificationBeforeReturningOnlyTheResult() = runBlocking {
        withContacts { sender, receiver, origin, destination ->
            sender.call("rikka_send", """{"conversation_id":"${destination.id}","kind":"agent","prompt":"请检查稿件并给我最终交付建议。"}""")
            sender.text("对方还需要你说明纸张。")
            sender.text("建议已收到，按铜版纸交付。")
            receiver.call("ask_user", """{"questions":[{"id":"paper","question":"样张用哪种纸？","selection_type":"single","options":["铜版纸","白卡纸"]}]}""")
            receiver.text("最终建议为铜版纸。")
            sendContactPrompt("交给对方助手检查，等最终建议。")
            waitFor { findText("委托另一会话的助手", true) != null }
            approveContact()
            val pending = awaitContact(CoreTaskStatus.WaitingReply)
            waitFor { findText("对方还需要", true) != null }
            assertEquals(1, receiver.requests().size)
            assertEquals(2, sender.requests().size)
            assertTrue("来自核心助手的委托" in receiver.requests().first().getValue("messages").toString())
            assertFalse("样张用哪种纸" in sender.requests().last().getValue("messages").toString())
            reopenReplayTarget(destination, "样张用哪种纸")
            click("铜版纸")
            click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
            val completed = awaitContact(CoreTaskStatus.Completed)
            assertEquals(pending.id, completed.id)
            assertEquals(2, receiver.requests().size)
            assertEquals(3, sender.requests().size)
            val back = sender.requests().last().getValue("messages").jsonArray.last().toString()
            assertTrue("最终建议为铜版纸" in back)
            assertFalse("样张用哪种纸" in back || "白卡纸" in back || "HIDDEN_CORAL" in back || "RECEIVER_PRIVATE" in back)
            reopenReplayTarget(origin, "建议已收到")
            screenshot("contact-clarification.png")
        }
    }

    @Test fun coreLocalModelAsksInOtherChatAndContinuesOnlyAfterSubmit() = runBlocking {
        withLocalCore { owner, repo, _ ->
            val target = extraConversation("装帧试样", owner, listOf(UIMessage.assistant("纸样在这里登记。")))
            val desk = extraConversation("选纸工作台", CORE_ASSISTANT_ID, listOf(UIMessage.assistant("要联系哪个会话？")))
            try {
                reopenReplayTarget(desk, "要联系哪个会话")
                sendContactPrompt("请去已有会话《装帧试样》给我发一个单选问题，问我打样用哪种纸。两个选项是「棉纸」和「宣纸」。我要在那边亲自选，收到我的回复后再把选中的材料告诉这里。")
                val proposal = withTimeout(1_100_000) {
                    service.getConversationFlow(desk.id).first { chat ->
                        chat.currentMessages.size > 2 && chat.currentMessages.last().let { message ->
                            message.role == MessageRole.ASSISTANT && message.parts.isNotEmpty()
                        }
                    }
                    service.getGenerationJobStateFlow(desk.id).first { it == null }
                    checkNotNull(repo.getConversationById(desk.id)).currentMessages.last()
                }
                screenshot("contact-live-ask-proposal.png")
                assertTrue(proposal.getTools().any { it.toolName == "rikka_find" && it.isExecuted })
                val pending = proposal.getTools().single { it.isPending }
                assertEquals("rikka_send", pending.toolName)
                val args = pending.inputAsJson().jsonObject
                assertEquals(target.id.toString(), args.getValue("conversation_id").jsonPrimitive.content)
                assertEquals("question", args.getValue("kind").jsonPrimitive.content)
                assertEquals(target.currentMessages, repo.getConversationById(target.id)?.currentMessages)
                approveContact()
                val waiting = awaitContact(CoreTaskStatus.WaitingReply)
                withTimeout(1_100_000) { service.getGenerationJobStateFlow(desk.id).first { it == null } }
                val before = checkNotNull(repo.getConversationById(desk.id)).currentMessages
                assertFalse(before.last().getTools().any { it.isPending || it.toolName == "ask_user" })
                val inbox = checkNotNull(repo.getConversationById(target.id))
                val question = inbox.currentMessages.last().getTools().single { it.isPending }
                assertEquals("ask_user", question.toolName)
                val options = question.inputAsJson().jsonObject.getValue("questions").jsonArray.single()
                    .jsonObject.getValue("options").jsonArray.map { it.jsonPrimitive.content }
                assertEquals(setOf("棉纸", "宣纸"), options.toSet())
                val choice = options.random()
                reopenReplayTarget(inbox, choice)
                click(choice)
                screenshot("contact-live-ask-waiting.png")
                assertEquals(before, repo.getConversationById(desk.id)?.currentMessages)
                click(instrumentation.targetContext.getString(R.string.chat_message_tool_submit))
                val done = withTimeout(1_100_000) {
                    contactTasks.tasks.first { list -> list.single().let { item ->
                        item.status == CoreTaskStatus.Completed || item.status == CoreTaskStatus.Failed || item.waiting && item.occurrence != waiting.occurrence
                    } }.single()
                }
                assertEquals(done.detail, CoreTaskStatus.Completed, done.status)
                val returned = checkNotNull(repo.getConversationById(desk.id))
                assertEquals(before.size + 2, returned.currentMessages.size)
                val notice = returned.currentMessages[before.size].parts.single() as UIMessagePart.Notice
                assertTrue(choice in notice.text)
                assertTrue(choice in returned.currentMessages.last().toText())
                assertEquals(1, returned.currentMessages.flatMap { it.getTools() }.count { it.toolName == "rikka_send" })
                val resolved = checkNotNull(repo.getConversationById(target.id)).currentMessages
                assertEquals(inbox.currentMessages.size, resolved.size)
                val reply = resolved.last().getTools().single()
                assertEquals(question.toolCallId, reply.toolCallId)
                assertTrue(reply.isExecuted && choice in reply.output.toString())
                reopenReplayTarget(returned, choice)
                screenshot("contact-live-ask-done.png")
            } finally {
                for (task in contactTasks.tasks.first().filter { it.draft.targetId == target.id }) {
                    if (task.status != CoreTaskStatus.Running) contactTasks.remove(task.id)
                }
            }
        }
    }

    @Test fun coreLocalModelDelegatesThroughChatAndGetsFreshReply() = runBlocking {
        withLocalCore { owner, repo, _ ->
            val code = Uuid.random().toString().take(7).uppercase()
            val receiver = extraConversation("木版画仓库", owner, listOf(
                UIMessage.user("这批版画的装箱登记码是 $code ，有人来问就只给出登记码。"),
                UIMessage.assistant("收到，已经登记。"),
            ))
            val desk = extraConversation("工作联络", CORE_ASSISTANT_ID, listOf(UIMessage.assistant("今天想让我联络谁？")))
            try {
                reopenReplayTarget(desk, "今天想让我联络")
                sendContactPrompt("请直接给另一段已有会话《木版画仓库》的助手发消息，委托它回复这批版画的装箱登记码。请等待对方作答，把它的原话告诉我。不要自行读取仓库的历史内容代替向对方提问。")
                suspend fun reply() = withTimeout(1_100_000) {
                    service.getConversationFlow(desk.id).first {
                        it.currentMessages.size > 2 && it.currentMessages.last().let { message ->
                            message.role == MessageRole.ASSISTANT && message.parts.isNotEmpty()
                        }
                    }
                    service.getGenerationJobStateFlow(desk.id).first { it == null }
                    checkNotNull(service.getConversation(desk.id)).currentMessages.last()
                }
                val previous = reply()
                screenshot("contact-live-proposal.png")
                assertTrue(previous.getTools().any { it.toolName == "rikka_find" && it.isExecuted })
                val proposal = previous.getTools().single { it.isPending }
                assertEquals("rikka_send", proposal.toolName)
                val args = proposal.inputAsJson().jsonObject
                assertEquals(receiver.id.toString(), args.getValue("conversation_id").jsonPrimitive.content)
                assertEquals("agent", args.getValue("kind").jsonPrimitive.content)
                assertFalse(code in proposal.input)
                assertEquals(receiver.currentMessages, repo.getConversationById(receiver.id)?.currentMessages)
                approveContact()
                val answer = withTimeout(1_100_000) {
                    service.getConversationFlow(desk.id).first { it.currentMessages.last().getTools().any { tool ->
                        tool.toolCallId == proposal.toolCallId && tool.isExecuted
                    } }
                    service.getGenerationJobStateFlow(desk.id).first { it == null }
                    checkNotNull(repo.getConversationById(desk.id)).currentMessages.last()
                }
                screenshot("contact-live-done.png")
                val stored = checkNotNull(repo.getConversationById(receiver.id))
                assertEquals(receiver.currentMessages.size + 2, stored.currentMessages.size)
                assertTrue(stored.currentMessages[receiver.currentMessages.size].isNoticeOnly)
                assertTrue(code in stored.currentMessages.last().toText())
                assertTrue(code in answer.toText())
                assertFalse(answer.getTools().any { it.toolName == "rikka_read" })
                assertEquals(1, answer.getTools().count { it.toolName == "rikka_send" })
                reopenReplayTarget(stored, code)
                screenshot("contact-live-receiver.png")
            } finally {
                for (task in contactTasks.tasks.first().filter { it.draft.targetId == receiver.id }) {
                    if (task.status != CoreTaskStatus.Running) contactTasks.remove(task.id)
                }
            }
        }
    }

    @Test
    fun insertFromCurrentConversationWithoutCreatingABranch() = runBlocking {
        val repo = GlobalContext.get().get<ConversationRepository>()
        val first = UIMessage.user("Seed on this path")
        val anchor = UIMessage.assistant("Unbranched destination")
        val chat = extraConversation("Current source fixture", settings.awaitLoaded().assistantId, listOf(first, anchor))
        val before = checkNotNull(repo.getConversationById(chat.id))
        val branch = repo.activeBranchId(chat.id)
        reopenReplayTarget(chat, "Unbranched destination")
        openMessageMenu("Unbranched destination")
        click("在此之前插入上下文")
        click("从本会话复制")
        click("选择消息")
        click("Seed on this path", substring = true)
        click("使用 1 条")
        click("预览复制")
        waitFor { findText("预览本会话复制") != null }
        click("复制到此位置")
        waitFor { service.getConversationFlow(chat.id).value.messageNodes.size == 3 }
        val saved = checkNotNull(repo.getConversationById(chat.id))
        assertEquals(branch, repo.activeBranchId(chat.id))
        assertEquals(before.messageNodes, listOf(saved.messageNodes.first(), saved.messageNodes.last()))
        assertEquals(first.parts, saved.currentMessages[1].parts)
        assertTrue(first.id != saved.currentMessages[1].id)
        assertEquals(first.id.toString(), saved.currentMessages[1].contextState.sources.single().messageId)
        assertTrue(service.contextRequestStore.observe(chat.id).first().isEmpty())
    }

    @Test fun rawRequestWorkbenchPreviewInsertReopenEditSendAndReuseArchive() = runBlocking {
        runRawWorkbenchReplay(admissionRetry = false)
    }

    @Test fun reviewedRawBodySurvivesOpenRouterAdmissionRetry() = runBlocking {
        runRawWorkbenchReplay(admissionRetry = true)
    }

    private suspend fun runRawWorkbenchReplay(admissionRetry: Boolean) {
        check(android.os.Build.MODEL.startsWith("sdk"))
        val original = settings.awaitLoaded()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val reply = "Synthetic receipt"
        val response = """{"id":"resp_raw","model":"raw-replay","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$reply","annotations":[]}]}]}"""
        val stream = responseTextDelta(reply) + responseCompleted(reply, "raw-replay")
        var attempts = 0
        lateinit var wire: LoopbackProvider
        wire = LoopbackProvider(response, stream = admissionRetry, nextResponse = {
            if (admissionRetry && attempts++ == 0) {
                wire.responseCode = 429
                """{"error":{"message":"PRIVATE_RETRY_FIXTURE","code":429,"metadata":{"limit_source":"openrouter_admission_control"}}}"""
            } else {
                wire.responseCode = 200
                if (admissionRetry) stream else response
            }
        })
        wire.use { server ->
            val model = Model(modelId = "raw-replay", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Local Responses", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val owner = Assistant(name = "Desk", chatModelId = model.id, systemPrompt = "Base instruction",
                streamOutput = admissionRetry, localTools = emptyList())
            extraAssistants += owner.id
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + owner,
                assistantId = owner.id, chatModelId = model.id, networkSetting = it.networkSetting.copy(enableAutoRetry = true),
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
            try {
                val head = UIMessage.user("Compare the colors")
                val chat = extraConversation("Color notebook", owner.id, listOf(head, UIMessage.assistant("Unselected sibling")))
                service.addConversationReference(chat.id)
                service.createConversationBranch(chat.id, head.id)
                service.insertContextMessages(chat.id, ContextInsertionPosition.End, listOf(UIMessage.user("Keep this tail")))
                val branches = repo.getConversationTree(chat.id).branches
                val active = branches.single { it.active }.id
                val other = branches.single { !it.active }.id
                val before = checkNotNull(repo.getBranchConversation(chat.id, active)).messageNodes
                val sibling = checkNotNull(repo.getBranchConversation(chat.id, other)).messageNodes
                val store = service.contextRequestStore
                val raw = """
                    {"model":"unrelated","instructions":"Imported instruction","input":[
                      {"role":"user","content":"Choose both samples"},
                      {"type":"function_call","call_id":"a","name":"palette","arguments":"{\"key\":\"A\"}"},
                      {"type":"function_call","call_id":"b","name":"palette","arguments":"{\"key\":\"B\"}"},
                      {"type":"function_call_output","call_id":"b","output":"RAW_TEAL"},
                      {"type":"function_call_output","call_id":"a","output":"RAW_ORANGE"},
                      {"role":"assistant","content":"Exclude this row"}
                    ]}
                """.trimIndent()
                reopenReplayTarget(chat, "Keep this tail")
                openMessageMenu("Compare the colors")
                click("上下文工作台 / Inspector")
                click("本次请求")
                waitFor { findText("本次携带内容") != null }
                click("查看请求")
                waitFor { findText("Compare the colors", substring = true)?.text?.contains("Base instruction") == true }
                assertFalse(findText("Compare the colors", substring = true)!!.text.contains("Keep this tail"))
                click("关闭请求")
                click("内容")
                click("导入原始请求")
                val orphan = """{"type":"function_call_output","call_id":"a","output":"alone"}"""
                setText("", orphan)
                click("预览导入")
                waitFor { findText("工具结果没有匹配的调用", substring = true) != null }
                setText(orphan, raw)
                click("预览导入")
                waitFor { findText("已选 4 / 4", substring = true) != null }
                click("取消导入")
                waitFor { findText("编辑完整内容") != null }
                assertEquals(before, repo.getBranchConversation(chat.id, active)!!.messageNodes)
                click("导入原始请求")
                setText("", raw)
                click("预览导入")
                waitFor { findText("已选 4 / 4", substring = true) != null }
                revealText("Exclude this row", substring = true)
                click("Exclude this row", substring = true)
                waitFor { findText("已选 3 / 4", substring = true) != null }
                click("插入位置")
                click("插在第 2 条之前")
                waitFor { findText("第 2 条 · 用户之前", substring = true) != null }
                screenshot("raw-workbench-selection.png")
                click("查看插入后请求")
                waitFor { findText("RAW_ORANGE", substring = true)?.text?.contains("Keep this tail") == true }
                val tentative = findText("RAW_ORANGE", substring = true)!!.text.toString()
                assertFalse(tentative.contains("Exclude this row"))
                assertTrue(tentative.indexOf("RAW_TEAL") in 1 until tentative.indexOf("Keep this tail"))
                click("关闭请求")
                waitFor { findText("插入所选消息") != null }
                assertEquals(before, repo.getBranchConversation(chat.id, active)!!.messageNodes)
                assertTrue(server.requestLines.isEmpty())
                click("插入所选消息")
                waitFor { service.getConversationFlow(chat.id).value.messageNodes.size == 5 }
                val saved = checkNotNull(repo.getBranchConversation(chat.id, active))
                assertEquals(before, listOf(saved.messageNodes.first(), saved.messageNodes.last()))
                assertEquals(MessageRole.SYSTEM, saved.currentMessages[1].role)
                val tools = saved.currentMessages[3].getTools()
                assertEquals(listOf("RAW_ORANGE", "RAW_TEAL"), tools.map { (it.output.single() as UIMessagePart.Text).text })
                assertEquals(2, tools.map { it.toolCallId }.distinct().size)
                assertTrue(tools.all { it.isExecuted })
                assertEquals(sibling, repo.getBranchConversation(chat.id, other)!!.messageNodes)
                assertTrue(store.observe(chat.id).first().isEmpty())
                assertTrue(server.requestLines.isEmpty())

                reopenReplayTarget(chat, "Keep this tail")
                openMessageMenu("Keep this tail")
                click("上下文工作台 / Inspector")
                click("本次请求")
                waitFor { findText("本次携带内容") != null }
                click("查看请求")
                waitFor { findText("RAW_ORANGE", substring = true)?.text?.contains("RAW_TEAL") == true }
                val preview = findText("RAW_ORANGE", substring = true)!!.text.toString()
                assertEquals(Json.parseToJsonElement(tentative).jsonObject["input"], Json.parseToJsonElement(preview).jsonObject["input"])
                assertTrue(preview.contains("Imported instruction"))
                assertTrue(preview.contains("Base instruction"))
                assertTrue(preview.contains("Choose both samples"))
                assertTrue(preview.contains("Keep this tail"))
                assertFalse(preview.contains("Unselected sibling"))
                assertFalse(preview.contains("Exclude this row"))
                assertFalse(preview.contains("unrelated"))
                screenshot("raw-workbench-preview.png")
                click("关闭请求")
                waitFor { findText("本次携带内容") != null }
                assertTrue(store.observe(chat.id).first().isEmpty())
                assertTrue(server.requestLines.isEmpty())
                click("预览继续", waitForIdle = false)
                // A pending generation updates its clock continuously. Wait for the actual control instead of an idle UI thread.
                waitFor(waitForIdle = false) { findText("openai_responses") != null && findText("RAW_ORANGE", substring = true)?.isEditable == true }
                val editable = findText("RAW_ORANGE", substring = true)!!.text.toString()
                val rendered = Json.parseToJsonElement(editable).jsonObject
                assertEquals(Json.parseToJsonElement(preview).jsonObject["input"], rendered["input"])
                val replacement = JsonObject(mapOf("custom_field" to JsonPrimitive("Local addition")) + rendered).toString()
                setText(editable, replacement, waitForIdle = false)
                waitFor(waitForIdle = false) { findText("Local addition", substring = true)?.isEditable == true }
                click("结构视图", waitForIdle = false)
                click("Request", waitForIdle = false)
                waitFor(waitForIdle = false) { findText("custom_field")?.isVisibleToUser == true }
                screenshot("raw-send-tree.png", waitForIdle = false)
                assertTrue(server.requestLines.isEmpty())
                click("确认发送", waitForIdle = false)
                val actual = checkNotNull(withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) })
                assertEquals("POST /v1/responses HTTP/1.1", server.requestLines.poll())
                assertEquals(replacement, actual)
                if (admissionRetry) {
                    val second = withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }
                    assertTrue("Retry must keep the approved JSON", second == actual)
                    assertEquals("POST /v1/responses HTTP/1.1", server.requestLines.poll())
                }
                waitFor { findText(reply, substring = true) != null }
                withTimeout(12_000) { service.getGenerationJobStateFlow(chat.id).first { it == null } }
                val records = store.observe(chat.id).first()
                assertEquals(if (admissionRetry) listOf(200, 429) else listOf(200), records.map { it.responseCode }.sortedBy { it })
                for (record in records) {
                    assertTrue(record.rawEdited)
                    assertEquals(actual, store.body(record.id))
                }
                val final = repo.getBranchConversation(chat.id, active)!!.messageNodes
                openMessageMenu(reply)
                click("上下文工作台 / Inspector")
                click("请求记录")
                waitFor { findText("从此请求导入")?.isVisibleToUser == true }
                screenshot("raw-archive.png")
                click("从此请求导入")
                waitFor { findText("Local addition", substring = true)?.isEditable == true }
                click("预览导入")
                waitFor { findText("插入所选消息") != null }
                click("取消导入")
                waitFor { findText("从此请求导入") != null }
                assertEquals(final, repo.getBranchConversation(chat.id, active)!!.messageNodes)
                assertEquals(sibling, repo.getBranchConversation(chat.id, other)!!.messageNodes)
                assertEquals(active, repo.activeBranchId(chat.id))
                assertTrue(server.requestLines.isEmpty())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                    assistantId = original.assistantId, chatModelId = original.chatModelId, networkSetting = original.networkSetting,
                    enableAutoTitle = original.enableAutoTitle, enableSuggestion = original.enableSuggestion, enableAutoCompress = original.enableAutoCompress) }
            }
        }
    }

    @Test fun rawAssistantInstructionsAndPreloadRemainSeparateAndOpenInNewChat() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk"))
        val previous = settings.awaitLoaded()
        val original = UIMessage.assistant("Original introduction")
        val raw = """
            {"systemInstruction":{"parts":[{"text":"Listen carefully."}]},
              "contents":[{"role":"user","parts":[{"text":"Choose a river"}]},
              {"role":"model","parts":[{"text":"Compare the bridges.","thought":true},{"text":"River Avon"}]}]}
        """.trimIndent()
        LoopbackProvider("{}").use { server ->
            val model = Model(modelId = "preview")
            val provider = ProviderSetting.OpenAI(name = "Preview loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val owner = Assistant(name = "Travel notes", systemPrompt = "Initial instruction.", chatModelId = model.id,
                presetMessages = listOf(original), streamOutput = false, localTools = emptyList())
            extraAssistants += owner.id
            fun current() = settings.settingsFlow.value.assistants.single { it.id == owner.id }
            try {
                settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + owner,
                    assistantId = owner.id, chatModelId = model.id) }
                show {
                    CompositionLocalProvider(LocalTTSState provides rememberCustomTtsState()) {
                        me.rerere.rikkahub.ui.pages.assistant.detail.AssistantPromptPage(owner.id.toString())
                    }
                }
                waitFor { findText("Initial instruction.", substring = true) != null }
                click("从请求提取指令")
                setText("", raw)
                click("预览导入")
                waitFor { findText("已选 1 / 3", substring = true) != null }
                click("追加到提示词")
                val prompt = "Initial instruction.\n\nListen carefully."
                waitFor { current().systemPrompt == prompt }
                assertEquals(listOf(original), current().presetMessages)
                revealText("导入原始请求")
                click("导入原始请求")
                setText("", raw)
                click("预览导入")
                waitFor { findText("已选 2 / 3", substring = true) != null }
                screenshot("raw-preset.png")
                click("追加到预填充")
                waitFor { current().presetMessages.size == 3 && findText("取消导入") == null }
                val expected = current().presetMessages
                assertEquals(prompt, current().systemPrompt)
                assertEquals(original, expected[0])
                assertEquals(MessageRole.USER, expected[1].role)
                assertEquals(MessageRole.ASSISTANT, expected[2].role)
                assertEquals("Compare the bridges.", (expected[2].parts.first() as UIMessagePart.Reasoning).reasoning)
                click("查看请求")
                waitFor { findText("River Avon", substring = true)?.text?.contains("Original introduction") == true }
                click("完整请求")
                waitFor { findText("River Avon", substring = true)?.text?.contains("Listen carefully.") == true }
                val body = findText("River Avon", substring = true)!!.text.toString()
                assertEquals(1, Regex("Listen carefully").findAll(body).count())
                assertTrue(body.contains("Compare the bridges."))
                assertTrue(body.contains("Choose a river"))
                screenshot("raw-preset-preview.png")
                click("关闭请求")
                scenario?.close()
                scenario = null
                service.addConversationReference(conversationId)
                service.initializeConversation(conversationId)
                createdConversation = true
                assertEquals(expected, checkNotNull(service.getConversation(conversationId)).currentMessages)
                assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
                assertTrue(server.requestLines.isEmpty())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                    assistantId = previous.assistantId, chatModelId = previous.chatModelId) }
            }
        }
    }

    @Test fun rawMessageClipboardReplaceUndoThenSaveAnAppend() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk"))
        val existing = UIMessage.assistant("Existing greeting")
        val repo = GlobalContext.get().get<ConversationRepository>()
        settings.awaitLoaded()
        persist(listOf(existing, UIMessage.user("Keep later message")))
        val original = checkNotNull(repo.getConversationById(conversationId)).messageNodes
        val raw = """{"role":"assistant","content":[{"type":"thinking","thinking":"Choose a trail"},{"type":"text","text":"Ask the guide."}]}"""
        show { ContextWorkbench(conversationId, existing.id, onDismiss = {}) }
        click("编辑完整内容")
        waitFor { findText("取消编辑") != null }
        val clipboard = instrumentation.targetContext.getSystemService(android.content.ClipboardManager::class.java)
        instrumentation.runOnMainSync { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("receipt", raw)) }
        fun fillFromClipboard() {
            click("导入原始请求")
            click("粘贴 JSON")
            waitFor { findText(raw, substring = true)?.isEditable == true }
            click("预览导入")
            waitFor { findText("替换草稿内容") != null }
        }
        fillFromClipboard()
        click("替换草稿内容")
        waitFor { findText("撤销上一步") != null }
        click("查看请求")
        waitFor { findText("Ask the guide.", substring = true) != null }
        assertFalse(findText("Ask the guide.", substring = true)!!.text.contains("Existing greeting"))
        click("关闭请求")
        click("撤销上一步")
        waitFor { findText("Existing greeting", substring = true) != null }
        assertEquals(original, repo.getConversationById(conversationId)!!.messageNodes)
        fillFromClipboard()
        click("追加到末尾")
        waitFor { findText("撤销上一步") != null }
        click("查看请求")
        waitFor { findText("Ask the guide.", substring = true)?.text?.contains("Existing greeting") == true }
        screenshot("raw-editor-fragment.png")
        click("用此正文导入")
        waitFor { findText("Existing greeting", substring = true)?.isEditable == true }
        click("取消导入")
        click("保存")
        waitFor { findText("编辑完整内容") != null && findText("取消编辑") == null }
        val stored = checkNotNull(repo.getConversationById(conversationId))
        assertEquals(original.last(), stored.messageNodes.last())
        val edited = stored.currentMessages.first()
        assertEquals(existing.id, edited.id)
        assertEquals("Existing greeting", (edited.parts[0] as UIMessagePart.Text).text)
        assertEquals("Choose a trail", (edited.parts[1] as UIMessagePart.Reasoning).reasoning)
        assertEquals("Ask the guide.", (edited.parts[2] as UIMessagePart.Text).text)
        assertEquals(existing.parts, edited.contextState.originalParts)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
        assertNull(service.getGenerationJobStateFlow(conversationId).first())
    }

    @Test fun rawInteractionsCreatesNewChatOnlyWhenCommitted() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk"))
        val context = instrumentation.targetContext
        val repo = GlobalContext.get().get<ConversationRepository>()
        val before = settings.awaitLoaded()
        val raw = """
            {"system_instruction":"policy","input":[
              {"type":"user_input","content":[{"type":"text","text":"start"}]},
              {"type":"thought","summary":[{"type":"text","text":"plan"}]},
              {"type":"function_call","id":"a","name":"find","arguments":{"n":1}},
              {"type":"function_call","id":"b","name":"find","arguments":{"n":2}},
              {"type":"function_result","call_id":"b","name":"find","result":[{"type":"text","text":"two"}]},
              {"type":"function_result","call_id":"a","name":"find","result":[{"type":"text","text":"one"}]},
              {"type":"model_output","content":[{"type":"text","text":"done"}]}]}
        """.trimIndent()
        LoopbackProvider("{}").use { server ->
            val model = Model(modelId = "fresh")
            val provider = ProviderSetting.OpenAI(name = "Empty history", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val owner = Assistant(name = "Fresh notebook", chatModelId = model.id, localTools = emptyList())
            extraAssistants += owner.id
            try {
                settings.update { it.copy(assistants = it.assistants + owner, assistantId = owner.id,
                    providers = it.providers + provider, chatModelId = model.id, enableAutoTitle = false,
                    enableSuggestion = false, enableAutoCompress = false) }
                service.addConversationReference(conversationId)
                service.initializeConversation(conversationId, owner.id)
                createdConversation = true
                assertTrue(service.getConversationFlow(conversationId).value.newConversation)
                scenario = ActivityScenario.launch(conversationIntent(context, conversationId.toString()))
                click(context.getString(R.string.more_options))
                click("导入原始请求")
                waitFor { findText("预览导入") != null }
                setText("", raw)
                click("预览导入")
                waitFor { findText("已选 4 / 4", substring = true) != null }
                click("查看插入后请求")
                waitFor { findText("function_call_output", substring = true)?.text?.contains("policy") == true }
                screenshot("raw-empty-preview.png")
                click("关闭请求")
                assertNull(repo.getConversationById(conversationId))
                click("插入所选消息")
                waitFor { findText("取消导入") == null && service.getConversationFlow(conversationId).value.currentMessages.size == 4 }
                val saved = checkNotNull(repo.getConversationById(conversationId))
                assertEquals(owner.id, saved.assistantId)
                assertEquals("policy", saved.currentMessages.first().toText())
                assertEquals("done", saved.currentMessages.last().toText())
                val tools = saved.currentMessages[2].getTools()
                assertEquals(2, tools.map { it.toolCallId }.distinct().size)
                assertEquals(listOf("one", "two"), tools.map { (it.output.single() as UIMessagePart.Text).text })
                assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
                assertTrue(server.requestLines.isEmpty())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                    assistantId = before.assistantId, chatModelId = before.chatModelId,
                    enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion, enableAutoCompress = before.enableAutoCompress) }
            }
        }
    }

    @Test fun rawConversationInstructionsOverrideOnlyAfterSavingThisChat() = runBlocking {
        val context = instrumentation.targetContext
        val repo = GlobalContext.get().get<ConversationRepository>()
        val before = settings.awaitLoaded()
        val reply = "Instruction received"
        val mock = """{"id":"resp_system","model":"system","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$reply","annotations":[]}]}]}"""
        LoopbackProvider(mock).use { server ->
            val model = Model(modelId = "system")
            val provider = ProviderSetting.OpenAI(name = "Instructions loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val owner = Assistant(name = "Instructions", chatModelId = model.id, streamOutput = false,
                systemPrompt = "Default for both chats", allowConversationSystemPrompt = true, localTools = emptyList())
            extraAssistants += owner.id
            val prompt = "Explain by drawing a comparison."
            val initial = "Start the example."
            try {
                settings.update { it.copy(assistants = it.assistants + owner, assistantId = owner.id,
                    providers = it.providers + provider, chatModelId = model.id, enableAutoTitle = false,
                    enableSuggestion = false, enableAutoCompress = false) }
                val target = extraConversation("First example", owner.id, listOf(UIMessage.user(initial)))
                val other = extraConversation("Second example", owner.id, listOf(UIMessage.user("Keep the default.")))
                reopenReplayTarget(target, initial)
                click(context.getString(R.string.chat_page_conversation_system_prompt))
                click("从请求提取指令")
                waitFor { findText("导入原始请求") != null && findText("预览导入") != null }
                val request = """{"instructions":"$prompt","input":"Do not copy this question."}"""
                setText("", request)
                waitFor { findText(request)?.isEditable == true }
                click("预览导入")
                click("填入提示词")
                waitFor { findText(prompt)?.isEditable == true }
                click("查看完整请求")
                waitFor { findText(prompt, substring = true)?.text?.contains(initial) == true }
                val preview = Json.parseToJsonElement(findText(prompt, substring = true)!!.text.toString()).jsonObject
                assertFalse(preview.toString().contains(owner.systemPrompt))
                assertFalse(preview.toString().contains("Do not copy this question."))
                screenshot("raw-single-chat-system.png")
                click("关闭请求")
                assertNull(repo.getConversationById(target.id)!!.customSystemPrompt)
                click(context.getString(R.string.chat_page_conversation_system_prompt_save))
                waitFor { service.getConversationFlow(target.id).value.customSystemPrompt == prompt }
                withTimeout(5_000) { while (repo.getConversationById(target.id)?.customSystemPrompt != prompt) delay(40) }
                assertTrue(server.requestLines.isEmpty())
                assertNull(repo.getConversationById(other.id)!!.customSystemPrompt)
                assertEquals(owner.systemPrompt, settings.settingsFlow.value.assistants.single { it.id == owner.id }.systemPrompt)
                reopenReplayTarget(target, initial)
                val sent = sendReplayFollowUp(target.id, "Show an analogy", reply, server)
                assertTrue(sent.toString().contains(prompt))
                assertFalse(sent.toString().contains(owner.systemPrompt))
                assertEquals(preview["instructions"], sent["instructions"])
                assertTrue(server.requestLines.isEmpty())
            } finally {
                scenario?.close()
                scenario = null
                settings.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                    assistantId = before.assistantId, chatModelId = before.chatModelId,
                    enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion, enableAutoCompress = before.enableAutoCompress) }
            }
        }
    }

    @Test fun rawFileImportAndComposerPreviewKeepUnsentInputUntilSend() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk"))
        val context = instrumentation.targetContext
        val repo = GlobalContext.get().get<ConversationRepository>()
        val before = settings.awaitLoaded()
        val name = "sample-" + Uuid.random().toString().take(5) + ".json"
        val marker = "Imported from Android"
        val draft = "Describe this sample"
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val prefix = """{"padding":""" + '"'
        val slots = (0..42).joinToString(",")
        val json = prefix + "x".repeat(32 * 1024 - prefix.length - 1) + """🔖","slots":[$slots],"messages":[{"role":"user","content":[{"type":"text","text":"$marker"},{"type":"image_url","image_url":{"url":"data:image/png;base64,$pixel"}}]}]}"""
        val downloads = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val resolver = context.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val file = checkNotNull(resolver.insert(downloads, values))
        val reply = "Received sample"
        val mock = """{"id":"resp_sample","model":"reader","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$reply","annotations":[]}]}]}"""
        LoopbackProvider(mock).use { server ->
            val model = Model(modelId = "reader", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val provider = ProviderSetting.OpenAI(name = "Reader loopback", baseUrl = server.baseUrl,
                apiKey = "fixture", useResponseApi = true, models = listOf(model))
            val owner = Assistant(name = "Reader", chatModelId = model.id, streamOutput = false, localTools = emptyList())
            extraAssistants += owner.id
            try {
                checkNotNull(resolver.openOutputStream(file)).bufferedWriter().use { it.write("\uFEFF$json") }
                values.clear()
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(file, values, null, null)
                settings.update { it.copy(assistants = it.assistants + owner, assistantId = owner.id,
                    providers = it.providers + provider, chatModelId = model.id, enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false) }
                val chat = extraConversation("File sample", owner.id, listOf(UIMessage.assistant("Ready for the file")))
                reopenReplayTarget(chat, "Ready for the file")
                fun openMenu() {
                    waitFor {
                        val title = Rect().also { (findText(chat.title) ?: return@waitFor false).getBoundsInScreen(it) }
                        var target = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                            it.contentDescription?.toString() == context.getString(R.string.more_options) && it.isVisibleToUser &&
                                Rect().also(it::getBoundsInScreen).centerY() in title.top..title.bottom
                        } ?: return@waitFor false
                        while (!target.isClickable && target.parent != null) target = target.parent
                        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    waitFor { findText("查看对话请求") != null }
                }
                fun openDocument(filename: String) {
                    click("打开 JSON 文件")
                    waitFor { findText(filename, substring = true)?.isVisibleToUser == true }
                    // In the Downloads grid the inner preview launches ACTION_VIEW. Select the entire row.
                    val list = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                        it.isVisibleToUser && it.isClickable && (it.contentDescription?.toString() in setOf(
                            "List view", "Switch to list view", "列表视图", "切换到列表视图",
                        ) || it.viewIdResourceName?.endsWith("/option_menu_list") == true)
                    }
                    if (list != null) {
                        list.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        instrumentation.uiAutomation.waitForIdle(300, 4_000)
                    }
                    waitFor {
                        val name = findText(filename, substring = true) ?: return@waitFor false
                        val row = generateSequence(name) { it.parent }.takeWhile { !it.isScrollable }
                            .lastOrNull { it.isClickable && it.isVisibleToUser } ?: return@waitFor false
                        row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    waitFor { findText("第 1 / 2 段", substring = true) != null }
                }
                openMenu()
                screenshot("raw-chat-menu.png")
                click("导入原始请求")
                openDocument(name)
                click("下一段")
                waitFor { findText(marker, substring = true)?.text?.contains("🔖") == true }
                screenshot("raw-file-paged.png")
                click("结构视图")
                click("Request")
                click("slots")
                click("下一组")
                waitFor { findText("41–43 / 43") != null }
                screenshot("raw-tree-paged.png")
                click("编辑正文")
                val export = "round-" + Uuid.random().toString().take(5) + ".json"
                click("保存 JSON 文件")
                setText("request.json", export)
                waitFor {
                    findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                        it.isVisibleToUser && it.isClickable && it.isEnabled &&
                            (it.text?.toString()?.equals("Save", true) == true || it.text?.toString() == "保存")
                    }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                waitFor { findText("打开 JSON 文件")?.isEnabled == true }
                click("取消导入")
                openMenu()
                click("导入原始请求")
                openDocument(export)
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                click("复制完整正文")
                waitFor { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == json }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                clipboard.clearPrimaryClip()
                click("预览导入")
                waitFor { findText("已选 1 / 1", substring = true) != null }
                assertEquals(1, repo.getConversationById(chat.id)!!.currentMessages.size)
                click("插入所选消息")
                waitFor { service.getConversationFlow(chat.id).value.currentMessages.size == 2 && findText("取消导入") == null }
                val stored = repo.getConversationById(chat.id)!!.currentMessages
                val image = stored.last().parts.filterIsInstance<UIMessagePart.Image>().single()
                assertTrue(image.url.startsWith("file:"))
                assertArrayEquals(android.util.Base64.decode(pixel, android.util.Base64.DEFAULT), File(java.net.URI(image.url)).readBytes())
                setText("", draft)
                openMenu()
                click("查看对话请求")
                waitFor { findText(marker, substring = true)?.text?.contains(draft) == true }
                val preview = Json.parseToJsonElement(findText(marker, substring = true)!!.text.toString()).jsonObject
                assertTrue(preview.toString().contains("input_image"))
                assertFalse(preview.toString().contains("file:"))
                screenshot("raw-chat-draft.png")
                click("关闭请求")
                waitFor { findText(draft)?.isEditable == true }
                assertEquals(stored, repo.getConversationById(chat.id)!!.currentMessages)
                assertTrue(service.contextRequestStore.observe(chat.id).first().isEmpty())
                assertTrue(server.requestLines.isEmpty())
                click(context.getString(R.string.send))
                val actual = receiveResponsesRequest(server)
                assertEquals(preview["input"], actual["input"])
                waitFor { findText(reply, substring = true) != null }
                withTimeout(12_000) { service.getGenerationJobStateFlow(chat.id).first { it == null } }
                assertTrue(server.requestLines.isEmpty())
            } finally {
                scenario?.close()
                scenario = null
                resolver.delete(file, null, null)
                settings.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                    assistantId = before.assistantId, chatModelId = before.chatModelId,
                    enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion, enableAutoCompress = before.enableAutoCompress) }
            }
        }
    }

    @Test fun insertLocalHistoryPreviewsSiblingAndCopiesOnlySelectedMessagesWithoutDispatch() = runBlocking {
        val assistantId = settings.awaitLoaded().assistantId
        val repo = GlobalContext.get().get<ConversationRepository>()
        val shared = UIMessage.user("Local shared opening")
        val batch = Uuid.random()
        val tools = listOf("alpha", "beta").map { key ->
            UIMessagePart.Tool("local_$key", "lookup", """{"key":"$key"}""",
                output = listOf(UIMessagePart.Text("result-$key")), toolBatchId = batch)
        }
        val archived = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Local archived batch")) + tools)
        val chat = extraConversation("Local copy fixture", assistantId, listOf(shared, UIMessage.user("Local omitted"), archived))
        service.addConversationReference(chat.id)
        service.createConversationBranch(chat.id, shared.id)
        val anchor = UIMessage.assistant("Local active anchor")
        service.insertContextMessages(chat.id, ContextInsertionPosition.End, listOf(anchor))
        val branches = repo.getConversationTree(chat.id).branches
        val active = branches.single { it.active }.id
        val sibling = branches.single { !it.active }.id
        val before = repo.getBranchConversation(chat.id, active)!!.messageNodes
        val original = repo.getBranchConversation(chat.id, sibling)!!.messageNodes

        reopenReplayTarget(chat, "Local active anchor")
        openMessageMenu("Local active anchor")
        click("在此之前插入上下文")
        click("从本会话复制")
        click(instrumentation.targetContext.getString(R.string.chat_branch_tree_source))
        click("Local archived batch", substring = true)
        waitFor { findText("选择来源消息") != null }
        click("Local archived batch", substring = true)
        click("Local shared opening")
        click("使用 2 条")
        click("预览复制")
        waitFor { findText("预览本会话复制") != null && findText("result-beta", substring = true) != null }
        screenshot("context-local-copy-preview.png")
        click("取消预览")
        waitFor { findText("预览复制") != null }
        assertEquals(before, repo.getConversationById(chat.id)!!.messageNodes)
        assertEquals(original, repo.getBranchConversation(chat.id, sibling)!!.messageNodes)
        click("预览复制")
        click("复制到此位置")
        waitFor { service.getConversationFlow(chat.id).value.messageNodes.size == 4 }
        val saved = repo.getConversationById(chat.id)!!
        assertEquals(before, listOf(saved.messageNodes.first(), saved.messageNodes.last()))
        assertEquals(active, repo.getConversationTree(chat.id).branches.single { it.active }.id)
        assertEquals(original, repo.getBranchConversation(chat.id, sibling)!!.messageNodes)
        assertEquals(4, saved.messageNodes.map { it.id }.distinct().size)
        val copies = saved.currentMessages.subList(1, 3)
        assertEquals(shared.parts, copies.first().parts)
        assertEquals(listOf(shared.id, archived.id).map { it.toString() }, copies.map { it.contextState.sources.single().messageId })
        assertTrue(copies.none { copy -> (original + before).any { it.currentMessage.id == copy.id } })
        val copiedTools = copies.last().getTools()
        assertTrue(copies.last().contextState.manualToolExecution)
        assertEquals(2, copiedTools.map { it.toolCallId }.distinct().size)
        assertTrue(copiedTools.all { copy -> copy.isExecuted && tools.none { it.toolCallId == copy.toolCallId } })
        assertEquals(tools.map { it.input to it.output }, copiedTools.map { it.input to it.output })
        assertEquals(listOf(batch, batch), copiedTools.map { it.toolBatchId })
        assertTrue(service.contextRequestStore.observe(chat.id).first().isEmpty())
    }

    private fun findNode(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        node ?: return null
        if (predicate(node)) return node
        repeat(node.childCount) { index -> findNode(node.getChild(index), predicate)?.let { return it } }
        return null
    }
    private fun findText(text: String, substring: Boolean = false) = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
        val value = it.text?.toString() ?: it.contentDescription?.toString().orEmpty()
        if (substring) value.contains(text) else value == text
    }

    private fun revealText(text: String, substring: Boolean = false) {
        waitFor {
            if (findText(text, substring)?.isVisibleToUser == true) return@waitFor true
            findNode(instrumentation.uiAutomation.rootInActiveWindow) {
                it.isVisibleToUser && it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
            }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            false
        }
    }

    private fun waitFor(
        waitForIdle: Boolean = true,
        failureScreenshot: String = "context-v2-ui-failure.png",
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            if (SystemClock.uptimeMillis() >= deadline) {
                screenshot(failureScreenshot, waitForIdle)
                error("UI condition timed out")
            }
            SystemClock.sleep(50)
        }
        if (waitForIdle) instrumentation.waitForIdleSync()
    }
    private fun setText(before: String, after: String, waitForIdle: Boolean = true) {
        var node: AccessibilityNodeInfo? = null
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (node == null && SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            node = findNode(root) {
                val visible = it.text?.toString().orEmpty()
                it.isEditable && (visible == before || (before.isEmpty() && it.isShowingHintText))
            }
            if (node == null) {
                findNode(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                SystemClock.sleep(100)
            }
        }
        if (node == null) screenshot("context-v4-ui-failure.png", waitForIdle)
        assertNotNull("Editable field '$before' was not found", node)
        assertTrue(node!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, after) }))
        if (waitForIdle) instrumentation.waitForIdleSync()
    }
    private fun openMessageMenu(message: String) {
        waitFor { findText(message, substring = true) != null }
        val bounds = Rect()
        checkNotNull(findText(message, substring = true)).getBoundsInScreen(bounds)
        val description = instrumentation.targetContext.getString(R.string.more_options)
        fun findAction() = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
            if (it.contentDescription?.toString() != description || !it.isVisibleToUser) {
                false
            } else {
                val button = Rect()
                it.getBoundsInScreen(button)
                button.centerY() >= bounds.centerY()
            }
        }
        waitFor { findAction() != null }
        var action = checkNotNull(findAction())
        while (!action.isClickable && action.parent != null) action = action.parent
        assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
    private fun click(text: String, substring: Boolean = false, waitForIdle: Boolean = true) {
        waitFor(waitForIdle) {
            var node = findText(text, substring) ?: return@waitFor false
            while (!node.isClickable && node.parent != null) node = node.parent
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }
    private fun screenshot(name: String, waitForIdle: Boolean = true) {
        if (waitForIdle) instrumentation.waitForIdleSync()
        SystemClock.sleep(500)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun reorderInsideToolBatchAndExtractOnlyTheSelectedResult() = runBlocking {
        settings.awaitLoaded()
        val batch = Uuid.random()
        val calls = listOf("A", "B", "C").map {
            UIMessagePart.Tool(
                toolCallId = "old-$it", toolName = "use_skill", input = """{"name":"demo","path":"references/$it.md"}""",
                output = listOf(UIMessagePart.Text("Result $it")), toolBatchId = batch,
            )
        }
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = calls)
        persist(message)
        show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }
        click("排序")
        click("批次内排序")
        click("下移第 1 项")
        waitFor { findText("demo / references/B.md") != null }
        screenshot("context-batch.png")
        click("应用排序")
        waitFor { findText("调整顺序") != null }
        click("应用排序")
        click("更改第 1 项类型")
        click("正文")
        click("只取结果")
        waitFor { findText("Result B") != null }
        click("应用转换")
        click("保存")
        waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
        val saved = checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(conversationId)).currentMessages.single()
        assertEquals(listOf(UIMessagePart.Text("Result B"), calls[0], calls[2]), saved.parts)
        assertEquals(message.parts, saved.contextState.originalParts)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun dragUndoAndConvertSignedThoughtWithoutLeakingItsSignature() = runBlocking {
        settings.awaitLoaded()
        val thought = UIMessagePart.Reasoning("Visible thought", metadata = buildJsonObject { put("signature", "fixture-signature") })
        val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(thought, UIMessagePart.Text("Last paragraph")))
        persist(original)
        show { ContextWorkbench(conversationId, original.id, onDismiss = {}) }
        click("排序")
        waitFor { findText("拖动第 2 项") != null }
        fun bounds(label: String) = Rect().also { checkNotNull(findText(label)).getBoundsInScreen(it) }
        val from = bounds("拖动第 1 项")
        val to = bounds("拖动第 2 项")
        val swipe = "input swipe " + listOf(from.centerX(), from.centerY(), to.centerX(), to.centerY() + to.height() / 4, 650).joinToString(" ")
        instrumentation.uiAutomation.executeShellCommand(swipe).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
        }
        waitFor { bounds("Visible thought").top > bounds("Last paragraph").top }
        screenshot("context-drag.png")
        click("应用排序")
        click("撤销上一步")
        click("更改第 1 项类型")
        click("正文")
        waitFor { findText("Visible thought") != null }
        assertNull(findText("fixture-signature", substring = true))
        click("应用转换")
        click("保存")
        waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
        val saved = checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(conversationId)).currentMessages.single()
        assertEquals(listOf(UIMessagePart.Text("Visible thought"), original.parts.last()), saved.parts)
        assertEquals(original.parts, saved.contextState.originalParts)
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    @Test fun workbenchConvertsAndMovesExcludedTextAcrossAnIntactToolBatch() = runBlocking {
        settings.awaitLoaded()
        val batch = Uuid.random()
        val calls = listOf("alpha", "beta").map { key ->
            UIMessagePart.Tool(
                toolCallId = "call-$key", toolName = "fixture_lookup", input = """{"key":"$key"}""",
                output = listOf(UIMessagePart.Text("Result $key")), toolBatchId = batch,
            )
        }
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Move me"), calls[0], calls[1], UIMessagePart.Text("Leave me")),
            contextState = me.rerere.ai.context.ContextMessageState(excludedParts = setOf(0)),
        )
        persist(message)
        val repo = GlobalContext.get().get<ConversationRepository>()
        show { ContextWorkbench(conversationId, message.id, onDismiss = {}) }
        waitFor { findText("编辑完整内容") != null }
        val convert = "更改第 1 项类型"
        if (findText(convert) == null) click("编辑完整内容")
        revealText(convert)
        click(convert)
        click("思考")
        waitFor { findText("应用转换") != null && findText("Move me", substring = true) != null }
        screenshot("context-type-preview.png")
        click("应用转换")
        waitFor { findText("编辑消息") != null }
        click("排序")
        click("移动第 1 项")
        waitFor { findText("移动") != null }
        setText("", "3")
        click("移动")
        waitFor { findText("应用排序") != null && findText("移动") == null }
        screenshot("context-order.png")
        assertEquals(message.parts, checkNotNull(repo.getConversationById(conversationId)).currentMessages.single().parts)
        click("应用排序")
        waitFor { findText("编辑消息") != null }
        click("保存")
        waitFor { findText("上下文工作台") != null && findText("编辑消息") == null }
        val saved = checkNotNull(repo.getConversationById(conversationId)).currentMessages.single()
        assertEquals(message.id, saved.id)
        assertEquals(4, saved.parts.size)
        assertEquals(calls, saved.parts.take(2))
        assertEquals(UIMessagePart.Text("Leave me"), saved.parts[2])
        val thought = saved.parts.last() as UIMessagePart.Reasoning
        assertEquals("Move me", thought.reasoning)
        assertEquals(JsonPrimitive(true), thought.metadata?.get(me.rerere.ai.context.USER_AUTHORED_REASONING))
        assertEquals(setOf(3), saved.contextState.excludedParts)
        assertEquals(message.parts, saved.contextState.originalParts)
        assertNull(service.getGenerationJobStateFlow(conversationId).first())
        assertTrue(service.contextRequestStore.observe(conversationId).first().isEmpty())
    }

    private fun openComposerExtensions() {
        val context = instrumentation.targetContext
        val more = context.getString(R.string.more_options)
        waitFor {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitFor false
            val input = findNode(root) { it.isEditable && it.isVisibleToUser } ?: return@waitFor false
            val composerTop = Rect().also { input.getBoundsInScreen(it) }.top
            var control = findNode(root) { n ->
                n.isVisibleToUser && n.contentDescription?.toString() == more &&
                    Rect().also { n.getBoundsInScreen(it) }.centerY() >= composerTop
            } ?: return@waitFor false
            while (!control.isClickable && control.parent != null) control = control.parent
            control.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        click(context.getString(R.string.assistant_page_tab_extensions))
    }

    @Test fun modeCreatedFromChatSendsOnlyOnUserAction() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk")) { "Use a disposable emulator only" }
        val context = instrumentation.targetContext
        val previous = settings.awaitLoaded()
        val response = """{"id":"dr1","model":"mode","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Mode applied","annotations":[]}]}]}"""
        LoopbackProvider(response).use { wire ->
            val model = Model(modelId = "mode", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Desk loopback", baseUrl = wire.baseUrl,
                apiKey = "fixture", models = listOf(model), useResponseApi = true)
            val owner = Assistant(name = "Desk", chatModelId = model.id, streamOutput = false,
                localTools = listOf(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.JavascriptEngine))
            try {
                settings.update {
                    it.copy(providers = it.providers + provider, assistants = it.assistants + owner,
                        assistantId = owner.id, chatModelId = model.id, enableAutoTitle = false,
                        enableSuggestion = false, enableAutoCompress = false)
                }
                val chat = extraConversation("Mode desk", owner.id, listOf(UIMessage.assistant("Ready to pick")))
                reopenReplayTarget(chat, "Ready to pick")
                fun modes() {
                    openComposerExtensions()
                    click(context.getString(R.string.extension_selector_tab_mode_injections))
                }
                modes()
                val manage = context.getString(if (previous.modeInjections.isEmpty()) {
                    R.string.extension_selector_go_to_extensions
                } else R.string.extension_content_manage)
                // All extension pages have a Manage button. Wait for the mode page, without
                // scrolling the horizontal pager to a different tab.
                val modePage = previous.modeInjections.firstOrNull()?.name
                    ?: context.getString(R.string.extension_selector_mode_injections_empty)
                waitFor { findText(modePage)?.isVisibleToUser == true && findText(manage)?.isVisibleToUser == true }
                screenshot("mode-route-menu.png")
                click(manage)
                click(context.getString(R.string.prompt_page_add_mode_injection))
                waitFor { findText("会话 · Mode desk") != null }
                setText("", "Desk mode")
                waitFor { findText("Desk mode") != null }
                screenshot("mode-route-entry.png")
                click("选择工具")
                click("eval_javascript", substring = true)
                revealText("按字段填写")
                click("按字段填写")
                waitFor { findText("填写参数") != null }
                setText("", "'{{last_user}}'.length")
                click("应用参数")
                revealText("已有工具结果")
                setText("", "Handwritten response")
                click("保存")
                waitFor { findText("预览顺序") != null }
                assertTrue(wire.bodies.isEmpty())
                click(context.getString(R.string.prompt_page_confirm))
                val mode = withTimeout(10_000) {
                    settings.settingsFlow.first { state -> state.modeInjections.any { it.name == "Desk mode" } }
                }.modeInjections.single { it.name == "Desk mode" }
                click(context.getString(R.string.back))
                waitFor { findText("Ready to pick", substring = true) != null }
                modes()
                waitFor { findText(mode.name)?.isVisibleToUser == true }
                click(mode.name)
                val repo = GlobalContext.get().get<ConversationRepository>()
                withTimeout(10_000) {
                    while (mode.id !in requireNotNull(repo.getConversationById(chat.id)).modeInjectionIds) delay(100)
                }
                screenshot("mode-route-enabled.png")
                reopenReplayTarget(chat, "Ready to pick")
                assertTrue(wire.bodies.isEmpty())
                assertTrue(service.contextRequestStore.observe(chat.id).first().isEmpty())
                val sent = sendReplayFollowUp(chat.id, "New question", "Mode applied", wire)
                val rows = sent.getValue("input").jsonArray.map { it.jsonObject }.takeLast(3)
                assertEquals("user", rows[0].getValue("role").jsonPrimitive.content)
                assertEquals("New question", rows[0].getValue("content").jsonPrimitive.content)
                assertEquals("function_call", rows[1].getValue("type").jsonPrimitive.content)
                assertEquals("eval_javascript", rows[1].getValue("name").jsonPrimitive.content)
                val args = Json.parseToJsonElement(rows[1].getValue("arguments").jsonPrimitive.content)
                assertEquals("'New question'.length", args.jsonObject.getValue("code").jsonPrimitive.content)
                assertEquals(rows[1].getValue("call_id"), rows[2].getValue("call_id"))
                assertEquals("function_call_output", rows[2].getValue("type").jsonPrimitive.content)
                assertEquals("Handwritten response", rows[2].getValue("output").jsonPrimitive.content)
                assertTrue(wire.bodies.isEmpty())
                assertTrue(requireNotNull(service.getConversation(chat.id)).currentMessages.none { it.getTools().isNotEmpty() })
                assertFalse(mode.id in settings.settingsFlow.value.assistants.single { it.id == owner.id }.modeInjectionIds)
                screenshot("mode-route-reply.png")
            } finally {
                scenario?.close()
                scenario = null
                settings.update {
                    it.copy(providers = it.providers.filterNot { p -> p.id == provider.id },
                        assistants = it.assistants.filterNot { a -> a.id == owner.id },
                        assistantId = previous.assistantId, chatModelId = previous.chatModelId,
                        enableAutoTitle = previous.enableAutoTitle, enableSuggestion = previous.enableSuggestion,
                        enableAutoCompress = previous.enableAutoCompress, modeInjections = previous.modeInjections)
                }
            }
        }
        Unit
    }

    @Test fun ordinaryAssistantReadsReferenceAndRegistersOnlyTheApprovedSkillDraft() = runBlocking {
        check(android.os.Build.MODEL.startsWith("sdk")) { "Use a disposable emulator only" }
        val context = instrumentation.targetContext
        val previous = settings.awaitLoaded()
        val manager = GlobalContext.get().get<SkillManager>()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val source = "source-$conversationId"
        val target = "draft-$conversationId"
        val sourceDir = manager.getSkillsDir().resolve(source)
        val targetDir = manager.getSkillsDir().resolve(target)
        val guide = "references/examples/seed.md"
        val nested = "references/examples/new.txt"
        val seedBody = "Start with a sample. [Guide]($guide)"
        val seedDoc = "---\nname: $source\ndescription: Sample guide\n---\n$seedBody"
        val seedText = "Sample code $conversationId"
        val description = "Compose a short example"
        val replies = java.util.concurrent.LinkedBlockingQueue<String>()
        fun completion(payload: String, reason: String) =
            """{"id":"chatcmpl-skill","model":"writer","created":1700000000,"choices":[{"index":0,"message":{"role":"assistant",$payload},"finish_reason":"$reason"}]}"""
        fun tool(id: String, name: String, args: JsonObject) = completion(
            """"tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args.toString())}}}]""",
            "tool_calls",
        )
        fun proposal(version: String) = tool("proposal_$version", "propose_skill", buildJsonObject {
            put("name", target)
            put("description", description)
            put("body", "$version instructions. [Example]($nested)")
            put("references", JsonArray(listOf(buildJsonObject {
                put("path", nested)
                put("content", "$version example")
            })))
        })
        fun assertNoDraft() {
            assertFalse(targetDir.exists())
            assertNull(manager.findSkill(target))
        }
        fun preview(version: String) {
            click("查看技能草稿")
            waitFor { findText("批准并注册") != null && findText("$version instructions", true) != null }
            if (version == "Revised") {
                screenshot("proposal-review.png")
                click(nested)
                waitFor { findText("Revised example", true) != null }
                screenshot("proposal-reference.png")
            }
            assertNoDraft()
        }
        assertNoDraft()
        check(manager.findSkill(source) == null && sourceDir.mkdir())
        try {
            sourceDir.resolve("SKILL.md").writeText(seedDoc)
            sourceDir.resolve(guide).apply { check(parentFile!!.mkdirs()); writeText(seedText) }
            assertNotNull(manager.findSkill(source))
            val unexpected = completion(""""content":"Unexpected request"""", "stop")
            LoopbackProvider(unexpected, nextResponse = { replies.poll() ?: unexpected }).use { wire ->
                val model = Model(modelId = "writer", abilities = listOf(ModelAbility.TOOL))
                val provider = ProviderSetting.OpenAI(name = "Writer fixture", baseUrl = wire.baseUrl, apiKey = "fixture", models = listOf(model))
                val writer = Assistant(name = "Writer", chatModelId = model.id, streamOutput = false,
                    enabledSkills = setOf(source), localTools = emptyList())
                settings.update {
                    it.copy(providers = it.providers + provider, assistants = it.assistants + writer,
                        assistantId = writer.id, chatModelId = model.id,
                        enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false)
                }
                val chat = extraConversation("Writing desk", writer.id, listOf(UIMessage.assistant("Ready to write")))
                reopenReplayTarget(chat, "Ready to write")
                fun showSkills() {
                    openComposerExtensions()
                    click(context.getString(R.string.extension_selector_tab_skills))
                    waitFor { findText("让助手编写技能") != null }
                }
                showSkills()
                click("让助手编写技能")
                withTimeout(15_000) {
                    while (repo.getConversationById(chat.id)?.config?.enableSkillAuthoring != true) delay(100)
                }
                screenshot("skill-switch.png")
                assertFalse(settings.settingsFlow.value.assistants.single { it.id == writer.id }.enableSkillAuthoring)
                reopenReplayTarget(chat, "Ready to write")
                fun lastMessage(): JsonObject {
                    assertEquals("POST /v1/chat/completions HTTP/1.1", wire.requestLines.remove())
                    val body = Json.parseToJsonElement(wire.bodies.remove()).jsonObject
                    val tools = body.getValue("tools").jsonArray.map {
                        it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
                    }
                    assertEquals(setOf("read_skill_source", "propose_skill", "use_skill"), tools.toSet())
                    return body.getValue("messages").jsonArray.last().jsonObject
                }
                fun result(id: String): String {
                    val row = lastMessage()
                    assertEquals(JsonPrimitive("tool"), row["role"])
                    assertEquals(JsonPrimitive(id), row["tool_call_id"])
                    return row.getValue("content").jsonPrimitive.content
                }
                replies.add(tool("read_main", "read_skill_source", buildJsonObject { put("name", source) }))
                replies.add(tool("read_guide", "read_skill_source", buildJsonObject { put("name", source); put("path", guide) }))
                replies.add(proposal("First"))
                replies.add(completion(""""content":"Draft declined"""", "stop"))
                sendContactPrompt("Read the sample and propose a skill")
                preview("First")
                assertTrue(lastMessage().toString().contains("Read the sample and propose a skill"))
                val main = Json.parseToJsonElement(result("read_main")).jsonObject
                assertEquals(JsonPrimitive(seedBody), main["content"])
                assertEquals(JsonArray(listOf(JsonPrimitive(guide))), main["references"])
                val ref = Json.parseToJsonElement(result("read_guide")).jsonObject
                assertEquals(JsonPrimitive(guide), ref["path"])
                assertEquals(JsonPrimitive(seedText), ref["content"])
                assertTrue(wire.bodies.isEmpty())
                click("关闭")
                val deny = context.getString(R.string.chat_message_tool_deny)
                click(deny)
                waitFor { findText(context.getString(R.string.chat_message_tool_deny_dialog_title)) != null }
                click(deny)
                waitFor { findText("Draft declined", true) != null }
                assertTrue(result("proposal_First").contains("denied by user"))
                assertNoDraft()

                replies.add(proposal("Revised"))
                replies.add(completion(""""content":"Draft registered"""", "stop"))
                sendContactPrompt("Revise and resubmit")
                preview("Revised")
                assertTrue(lastMessage().toString().contains("Revise and resubmit"))
                assertTrue(wire.bodies.isEmpty())
                click("批准并注册")
                waitFor { findText("Draft registered", true) != null }
                val receipt = Json.parseToJsonElement(result("proposal_Revised")).jsonObject
                assertEquals(JsonPrimitive(true), receipt["registered"])
                assertEquals(JsonPrimitive(target), receipt["name"])
                assertTrue(wire.bodies.isEmpty())
                val skill = checkNotNull(manager.findSkill(target))
                assertEquals(description, skill.description)
                assertEquals("Revised instructions. [Example]($nested)",
                    me.rerere.rikkahub.data.skills.SkillFrontmatterParser.extractBody(skill.skillFile.readText()).trimEnd())
                assertEquals("Revised example", skill.skillDir.resolve(nested).readText())
                assertEquals(seedDoc, sourceDir.resolve("SKILL.md").readText())
                assertEquals(seedText, sourceDir.resolve(guide).readText())
                assertEquals(setOf(source), settings.settingsFlow.value.assistants.single { it.id == writer.id }.enabledSkills)
                assertEquals(setOf(source), repo.getConversationById(chat.id)?.config?.enabledSkills)
                showSkills()
                waitFor { findText(target) != null }
                screenshot("skill-registered.png")
            }
        } finally {
            try {
                scenario?.close()
                scenario = null
                settings.update { previous }
            } finally {
                val removedSource = sourceDir.deleteRecursively()
                val removedTarget = !targetDir.exists() || targetDir.deleteRecursively()
                check(removedSource && removedTarget)
            }
        }
    }
}
