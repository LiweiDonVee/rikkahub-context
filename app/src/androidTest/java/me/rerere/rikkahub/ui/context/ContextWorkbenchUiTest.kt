package me.rerere.rikkahub.ui.context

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
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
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
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.forkConversationTitle
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memoryId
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
    private fun setText(before: String, after: String) {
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
        if (node == null) screenshot("context-v4-ui-failure.png")
        assertNotNull("Editable field '$before' was not found", node)
        assertTrue(node!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, after) }))
        instrumentation.waitForIdleSync()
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
}
