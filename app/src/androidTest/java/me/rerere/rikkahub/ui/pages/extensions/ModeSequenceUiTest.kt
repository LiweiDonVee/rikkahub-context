package me.rerere.rikkahub.ui.pages.extensions

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.LoopbackProvider
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.ModePartKind
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.ui.toast.rememberToasterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ModeSequenceUiTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val settings get() = GlobalContext.get().get<SettingsStore>()

    @Test
    fun editParallelExampleSaveAndReopen() = runBlocking {
        settings.awaitLoaded()
        val fixture = PromptInjection.ModeInjection(name = "Mode sequence fixture", content = "Legacy fixture")
        val revised = "Fixture closes at 19:30"
        settings.update { it.copy(modeInjections = listOf(fixture) + it.modeInjections) }
        try {
            launchPage().use {
                click(fixture.name)
                click("填入思考与工具示例")
                node("预览顺序")
                click("单段文本")
                node(fixture.content, editable = true, scroll = true)
                click("消息序列", scroll = true)
                click("预览顺序")
                node("并行调用 × 2")
                studioScreenshot("mode-preview")
                click("继续编辑")
                val field = node("今日开放至 18:00。", editable = true, scroll = true)
                assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, revised)
                }))
                node(revised, editable = true)
                studioScreenshot("mode-tool")
                click(instrumentation.targetContext.getString(R.string.prompt_page_confirm))
                val saved = withTimeout(10_000) {
                    settings.settingsFlow.first { state ->
                        state.modeInjections.any { it.id == fixture.id && it.sequence.isNotEmpty() }
                    }
                }.modeInjections.single { it.id == fixture.id }
                assertEquals(InjectionPosition.AFTER_LAST_USER, saved.position)
                assertEquals(fixture.content, saved.content)
                val message = saved.sequence.single()
                assertEquals(MessageRole.ASSISTANT, message.role)
                assertEquals(
                    listOf(ModePartKind.REASONING, ModePartKind.TOOL, ModePartKind.TOOL),
                    message.parts.map { it.kind }
                )
                val tools = message.parts.drop(1)
                assertEquals(listOf("lookup_catalog", "lookup_hours"), tools.map { it.toolName })
                assertEquals(
                    listOf("""{"query":"{{last_user}}"}""", """{"room":"二楼阅览室"}"""),
                    tools.map { it.arguments }
                )
                assertEquals(listOf("示例书目在二楼阅览室。", revised), tools.map { it.result })
                assertEquals(listOf(false, true), tools.map { it.parallel })
            }
            launchPage().use {
                click(fixture.name)
                click("预览顺序")
                node("最新用户消息之后")
                node("并行调用 × 2")
                node(revised, scroll = true)
                click("继续编辑")
                node("lookup_catalog", editable = true, scroll = true)
                node(revised, editable = true, scroll = true)
            }
        } finally {
            settings.update { it.copy(modeInjections = it.modeInjections.filterNot { mode -> mode.id == fixture.id }) }
        }
        Unit
    }

    @Test
    fun pickLocalToolFromBlankModeCancelThenSaveAndReopen() = runBlocking {
        val code = "'{{last_user}}'.length"
        val result = "Synthetic result 42"
        withBlankMode { mode ->
            fun editAndPreview() {
                click(mode.name)
                click("选择工具", scroll = true)
                node("已授权工具")
                node("eval_javascript", scroll = true)
                studioScreenshot("mode-authorized-tools")
                click("eval_javascript")
                click("按字段填写", scroll = true)
                node("填写参数")
                fillEmptyField(code)
                studioScreenshot("mode-code-field")
                click("应用参数")
                node(code, editable = true, scroll = true)
                node("已有工具结果", scroll = true)
                fillEmptyField(result)
                studioScreenshot("mode-local-result")
                click("保存")
                click("预览顺序")
                node("eval_javascript")
                node(code)
                node(result)
                assertUnchanged(mode)
                click("继续编辑")
            }
            launchPage().use {
                editAndPreview()
                click(instrumentation.targetContext.getString(R.string.prompt_page_cancel))
                node(mode.name)
                assertUnchanged(mode)
            }
            launchPage().use {
                editAndPreview()
                val call = confirmMode(mode).parts.single()
                assertEquals(ModePartKind.TOOL, call.kind)
                assertEquals("eval_javascript", call.toolName)
                assertEquals(buildJsonObject { put("code", code) }, Json.parseToJsonElement(call.arguments))
                assertEquals(result, call.result)
            }
            launchPage().use {
                click(mode.name)
                click("预览顺序")
                node("eval_javascript")
                node(code)
                node(result)
                studioScreenshot("mode-local-reopened")
            }
        }
    }

    @Test
    fun pickEnabledSkillAndNestedReferenceFromBlankModeAndReopen() = runBlocking {
        val skills = GlobalContext.get().get<SkillManager>()
        val suffix = Uuid.random().toString().take(8)
        val enabled = "demo-$suffix"
        val disabled = "blocked-$suffix"
        val path = "references/嵌套/guide.md"
        val body = "Main mode fixture"
        val guide = "Nested mode fixture"
        val dirs = mutableListOf<File>()
        fun install(name: String, text: String): File {
            val dir = skills.getSkillsDir().resolve(name)
            check(dir.mkdir())
            dirs += dir
            dir.resolve("SKILL.md").writeText("---\nname: $name\ndescription: Mode test only\n---\n$text")
            checkNotNull(skills.findSkill(name))
            return dir
        }
        try {
            val dir = install(enabled, body)
            install(disabled, "Hidden skill")
            val reference = dir.resolve(path)
            check(reference.parentFile!!.mkdirs())
            reference.writeText(guide)
            withBlankMode(setOf(enabled)) { mode ->
                launchPage().use {
                    click(mode.name)
                    click("选择工具", scroll = true)
                    node("已授权工具")
                    click("use_skill", scroll = true)
                    node(enabled)
                    assertNull(find(instrumentation.uiAutomation.rootInActiveWindow) { it.text?.contains(disabled) == true })
                    click(enabled)
                    click("SKILL.md")
                    click(path)
                    node("已选 2 项")
                    studioScreenshot("mode-skill-files")
                    click("预览所选")
                    node(body, scroll = true)
                    node(guide, scroll = true)
                    studioScreenshot("mode-skill-preview")
                    assertUnchanged(mode)
                    click("填入调用和结果")
                    node("排序")
                    // Re-reading either file at save time would change the selected results.
                    dir.resolve("SKILL.md").appendText(" changed")
                    reference.appendText(" changed")
                    click("保存")
                    node("预览顺序")
                    assertUnchanged(mode)
                    val calls = confirmMode(mode).parts
                    assertEquals(listOf(ModePartKind.TOOL, ModePartKind.TOOL), calls.map { it.kind })
                    assertEquals(listOf(false, true), calls.map { it.parallel })
                    assertEquals(listOf(body, guide), calls.map { it.result })
                    assertEquals(listOf("SKILL.md", path), calls.map { it.skillPath })
                    calls.forEachIndexed { index, call ->
                        assertEquals("use_skill", call.toolName)
                        assertEquals(enabled, call.skillName)
                        assertEquals(buildJsonObject {
                            put("name", enabled)
                            if (index == 1) put("path", path)
                        }, Json.parseToJsonElement(call.arguments))
                    }
                }
                launchPage().use {
                    click(mode.name)
                    click("预览顺序")
                    node("并行调用 × 2")
                    node(path, scroll = true)
                    node(body, scroll = true)
                    node(guide, scroll = true)
                    studioScreenshot("mode-skill-reopened")
                }
            }
        } finally {
            dirs.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun chatOverridesSelectWebSearchWithoutExecutingIt() = runBlocking {
        withBlankMode { mode ->
            val state = settings.awaitLoaded()
            val owner = state.assistants.single { it.id == state.assistantId }
            assertTrue(!owner.enableWebSearch)
            val source = Conversation.ofId(
                Uuid.random(), owner.id, listOf(MessageNode.of(UIMessage.user("Search local fixture")))
            ).copy(title = "Mode search source", config = ConversationConfig(chatModelId = owner.chatModelId, enableWebSearch = true))
            val repo = GlobalContext.get().get<ConversationRepository>()
            repo.insertConversation(source)
            try {
                launchPage(Screen.Chat(source.id.toString())).use {
                    click(mode.name)
                    node("会话 · Mode search source", scroll = true)
                    studioScreenshot("mode-chat-source")
                    click("选择工具", scroll = true)
                    click("search_web", scroll = true)
                    // The parent mode sheet also has a "网页搜索" button. Wait for the query editor itself.
                    node("保存只更新上下文，不会联网搜索。", exact = true)
                    fillEmptyField("Library search")
                    click("已有搜索结果")
                    click("添加结果", scroll = true)
                    node("完成")
                    fillEmptyField("Local source title")
                    click("完成")
                    node("Local source title", scroll = true)
                    studioScreenshot("mode-web-result")
                    click("应用修改")
                    node("编辑模式消息")
                    click("保存")
                    val call = confirmMode(mode).parts.single()
                    assertEquals("search_web", call.toolName)
                    assertEquals("Library search", Json.parseToJsonElement(call.arguments).jsonObject.getValue("query").jsonPrimitive.content)
                    val item = Json.parseToJsonElement(call.result).jsonObject.getValue("items").jsonArray.single().jsonObject
                    assertEquals("Local source title", item.getValue("title").jsonPrimitive.content)
                }
                val after = requireNotNull(repo.getConversationById(source.id))
                assertEquals(source.config, after.config)
                assertEquals(source.currentMessages.single().toText(), after.currentMessages.single().toText())
                assertEquals(owner, settings.settingsFlow.value.assistants.single { it.id == owner.id })
            } finally {
                GlobalContext.get().get<ChatService>().deleteConversation(source.id)
            }
        }
    }

    @Test
    fun chooseConversationAndReuseOnlyTheMatchingHistoricalResult() = runBlocking {
        withBlankMode { mode ->
            val state = settings.awaitLoaded()
            val first = UIMessagePart.Tool(
                "first", "eval_javascript", """{"code":"9 + 8"}""", listOf(UIMessagePart.Text("Earlier result 17"))
            )
            val other = first.copy(
                toolCallId = "second", input = """{"code":"17 * 3"}""", output = listOf(UIMessagePart.Text("Later result 51"))
            )
            val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(first, other))
            val source = Conversation.ofId(
                Uuid.random(), state.assistants.first { it.id != state.assistantId }.id,
                listOf(MessageNode.of(UIMessage.user("two tools")), MessageNode.of(message))
            ).copy(title = "Shared tool sources")
            val repo = GlobalContext.get().get<ConversationRepository>()
            repo.insertConversation(source)
            try {
                val before = requireNotNull(repo.getConversationById(source.id))
                launchPage().use {
                    click(mode.name)
                    click("工具来源", scroll = true)
                    click("从已有会话选择")
                    click(source.title, scroll = true)
                    node("会话 · " + source.title, scroll = true)
                    click("选择工具", scroll = true)
                    click("已有记录")
                    click("Earlier result 17")
                    click("只填参数")
                    click("从记录选结果", scroll = true)
                    click("Later result 51")
                    node("只填结果")
                    studioScreenshot("mode-reuse-result")
                    click("只填结果")
                    node("Later result 51", editable = true, scroll = true)
                    click("保存")
                    val saved = confirmMode(mode).parts.single()
                    assertEquals(first.toolName, saved.toolName)
                    assertEquals(first.input, saved.arguments)
                    assertEquals("Later result 51", saved.result)
                }
                assertEquals(before, repo.getConversationById(source.id))
                assertEquals(state.assistantId, settings.settingsFlow.value.assistantId)
            } finally {
                GlobalContext.get().get<ChatService>().deleteConversation(source.id)
            }
        }
    }

    @Test
    fun importAnInactiveBranchWithThoughtAndTwoPairedTools() = runBlocking {
        withBlankMode { mode ->
            val service = GlobalContext.get().get<ChatService>()
            val repo = GlobalContext.get().get<ConversationRepository>()
            val shared = UIMessage.user("First question")
            val batch = Uuid.random()
            val records = listOf("one", "two").map { key ->
                UIMessagePart.Tool(
                    "source_$key", "lookup", """{"key":"$key"}""",
                    listOf(UIMessagePart.Text("record-$key")), toolBatchId = batch,
                )
            }
            val archived = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("Archived tools"),
                    UIMessagePart.Reasoning("Compare the two entries")
                ) + records,
            )
            val chat = Conversation.ofId(
                Uuid.random(), settings.awaitLoaded().assistantId,
                listOf(MessageNode.of(shared), MessageNode.of(archived))
            ).copy(title = "Mode branches")
            repo.insertConversation(chat)
            service.addConversationReference(chat.id)
            try {
                service.createConversationBranch(chat.id, shared.id)
                service.insertContextMessages(chat.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Keep active")))
                val tree = repo.getConversationTree(chat.id)
                val before = tree.branches.associate { it.id to repo.getBranchConversation(chat.id, it.id)!!.messageNodes }
                launchPage(Screen.Chat(chat.id.toString())).use {
                    click(mode.name)
                    click("选择来源分支", scroll = true)
                    click("Archived tools", scroll = true)
                    click("从会话选消息", scroll = true)
                    node("选择来源消息")
                    click("Archived tools")
                    click("使用 1 条")
                    node("并行调用 × 2")
                    node("record-two")
                    studioScreenshot("mode-branch-copy")
                    assertUnchanged(mode)
                    click("加入模式草稿")
                    node("预览顺序")
                    val saved = confirmMode(mode)
                    assertEquals("Compare the two entries", saved.parts[1].text)
                    assertEquals(listOf("record-one", "record-two"), saved.parts.drop(2).map { it.result })
                    assertEquals(listOf(false, true), saved.parts.drop(2).map { it.parallel })
                }
                val after = repo.getConversationTree(chat.id)
                assertEquals(tree.branches.single { it.active }.id, after.branches.single { it.active }.id)
                assertEquals(before, after.branches.associate { it.id to repo.getBranchConversation(chat.id, it.id)!!.messageNodes })
            } finally {
                service.removeConversationReference(chat.id)
                service.deleteConversation(chat.id)
            }
        }
    }

    @Test
    fun addFirstToolThroughMessageEditorWithoutAnEmptyTextPart() = runBlocking {
        withBlankMode { mode ->
            launchPage().use {
                click(mode.name)
                click("消息序列")
                click("编辑内容", scroll = true)
                node("编辑模式消息")
                click("添加内容", scroll = true)
                // The empty-state explanation also mentions 工具调用 before the menu appears.
                click("工具调用", exact = true)
                click("eval_javascript", scroll = true)
                node("已有工具结果", scroll = true)
                click("保存")
                node("预览顺序")
                val call = confirmMode(mode).parts.single()
                assertEquals("eval_javascript", call.toolName)
                assertEquals("", call.result)
            }
        }
    }

    @Test
    fun replacingAnExistingCallKeepsTheRestOfItsParallelBatch() = runBlocking {
        withBlankMode { mode ->
            launchPage().use {
                click(mode.name)
                click("填入思考与工具示例", scroll = true)
                // The picker is above its name field. Scrolling to the field can hide the first
                // picker's button and leave only the next call's button visible.
                node("2 · 工具", scroll = true, exact = true)
                click("选择已授权工具", scroll = true)
                click("eval_javascript", scroll = true)
                node("eval_javascript", editable = true, scroll = true)
                node("已有工具结果", scroll = true)
                fillEmptyField("Replacement result")
                click("保存")
                click("预览顺序")
                node("并行调用 × 2")
                node("Replacement result", scroll = true)
                studioScreenshot("mode-existing-tool")
                click("继续编辑")
                val parts = confirmMode(mode).parts
                val original = modeExample().single().parts
                assertEquals(3, parts.size)
                assertEquals(original.first(), parts.first())
                assertEquals("eval_javascript", parts[1].toolName)
                assertEquals("{}", parts[1].arguments)
                assertEquals("Replacement result", parts[1].result)
                assertEquals(original.last(), parts.last())
            }
        }
    }

    @Test
    fun reanswerACopiedQuestionInTheModeWithoutChangingTheSource() = runBlocking {
        withBlankMode { mode ->
            val repo = GlobalContext.get().get<ConversationRepository>()
            val input = """{"questions":[{"id":"choice","question":"Which cover?","options":["Blue","Green"],"selection_type":"single"}]}"""
            val original = """{"answers":{"choice":"Blue"}}"""
            val call = UIMessagePart.Tool("ask-local", "ask_user", input, listOf(UIMessagePart.Text(original)))
            val chat = Conversation.ofId(
                Uuid.random(), settings.awaitLoaded().assistantId,
                listOf(MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call))))
            ).copy(title = "Question source")
            repo.insertConversation(chat)
            try {
                val before = repo.getConversationById(chat.id)
                launchPage(Screen.Chat(chat.id.toString())).use {
                    click(mode.name)
                    node("会话 · " + chat.title)
                    click("选择工具")
                    click("已有记录")
                    click("Which cover?", scroll = true)
                    click("填入调用和结果")
                    click("重新回答", scroll = true)
                    node("Which cover?")
                    click("Green")
                    studioScreenshot("mode-ask-options")
                    click("应用回答")
                    node("""{"answers":{"choice":"Green"}}""", editable = true, scroll = true)
                    click("保存")
                    assertUnchanged(mode)
                    click("重新回答", scroll = true)
                    node("Which cover?")
                    click("Blue")
                    click("取消回答")
                    node("预览顺序")
                    val saved = confirmMode(mode).parts.single()
                    assertEquals("ask_user", saved.toolName)
                    assertEquals(input, saved.arguments)
                    assertEquals("""{"answers":{"choice":"Green"}}""", saved.result)
                }
                assertEquals(before, repo.getConversationById(chat.id))
            } finally {
                GlobalContext.get().get<ChatService>().deleteConversation(chat.id)
            }
        }
    }

    @Test
    fun convertTextToAnAuthorizedToolWithoutRetypingItsResult() = runBlocking {
        withBlankMode { mode ->
            val answer = "A result already on the page"
            launchPage().use {
                click(mode.name)
                click("消息序列")
                node("1 · 正文", scroll = true)
                fillEmptyField(answer)
                click("更改类型", scroll = true)
                click("工具调用")
                click("选择已授权工具", scroll = true)
                click("eval_javascript", scroll = true)
                node("eval_javascript", editable = true, scroll = true)
                studioScreenshot("mode-convert-tool")
                click("应用转换")
                node(answer, editable = true, scroll = true)
                click("保存")
                node("预览顺序")
                val call = confirmMode(mode).parts.single()
                assertEquals("eval_javascript", call.toolName)
                assertEquals("{}", call.arguments)
                assertEquals(answer, call.result)
            }
        }
    }

    @Test
    fun addToolAfterThoughtInAnExistingSequence() = runBlocking {
        withBlankMode { mode ->
            val thought = "Check the length before replying."
            launchPage().use {
                click(mode.name)
                click("消息序列")
                click("＋思考", scroll = true)
                node("1 · 思考", scroll = true)
                fillEmptyField(thought)
                node("＋工具", scroll = true)
                studioScreenshot("mode-plus-tool")
                click("＋工具")
                click("eval_javascript", scroll = true)
                node("编辑模式消息")
                click("按字段填写", scroll = true)
                node("填写参数")
                fillEmptyField("'{{last_user}}'.length")
                click("应用参数")
                node("已有工具结果", scroll = true)
                fillEmptyField("Length recorded")
                click("保存")
                click("预览顺序")
                node(thought)
                node("Length recorded", scroll = true)
                studioScreenshot("mode-thought-plus-tool")
                click("继续编辑")
                assertUnchanged(mode)
                val parts = confirmMode(mode).parts
                assertEquals(listOf(ModePartKind.REASONING, ModePartKind.TOOL), parts.map { it.kind })
                assertEquals(thought, parts.first().text)
                assertEquals("eval_javascript", parts.last().toolName)
                assertEquals("Length recorded", parts.last().result)
            }
        }
    }

    @Test
    fun importRawParallelCallsPreviewSaveReopenAndSend() = runBlocking {
        val thought = "Compare both saved lengths."
        val code = "'{{last_user}}'.length"
        val outputs = listOf("Recorded length A", "Recorded length B")
        // Return B first so a positional zip of calls and results cannot pass.
        val raw = """
            {
              "model":"local-picker",
              "messages":[
                {"role":"assistant","content":null,"reasoning_content":"$thought","tool_calls":[
                  {"id":"src_a","type":"function","function":{"name":"eval_javascript","arguments":"{\"code\":\"$code\"}"}},
                  {"id":"src_b","type":"function","function":{"name":"eval_javascript","arguments":"{\"code\":\"'second'.length\"}"}}
                ]},
                {"role":"tool","tool_call_id":"src_b","content":"${outputs[1]}"},
                {"role":"tool","tool_call_id":"src_a","content":"${outputs[0]}"}
              ]
            }
        """.trimIndent()
        withBlankMode { mode ->
            fun previewImport() {
                click("导入原始请求", scroll = true)
                node("取消导入")
                fillEmptyField(raw)
                click("预览导入")
                node("加入模式草稿")
                node(thought, scroll = true)
                node(outputs.last(), scroll = true)
                assertUnchanged(mode)
            }
            launchPage().use {
                click(mode.name)
                previewImport()
                click("返回编辑")
                node(raw, editable = true)
                click("取消导入")
                node("填入思考与工具示例", scroll = true)
                assertUnchanged(mode)

                previewImport()
                studioScreenshot("mode-raw-import")
                click("加入模式草稿")
                click("查看请求", scroll = true)
                node("原始正文")
                val body = node("\"function_call_output\"", scroll = true).text.toString()
                val input = Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
                assertEquals(
                    listOf("reasoning", "function_call", "function_call", "function_call_output", "function_call_output"),
                    input.map { it.getValue("type").jsonPrimitive.content },
                )
                assertTrue(body.contains(thought))
                assertTrue(body.contains(code))
                val calls = input.slice(1..2)
                val results = input.takeLast(2)
                assertEquals(listOf("eval_javascript", "eval_javascript"), calls.map { it.getValue("name").jsonPrimitive.content })
                assertEquals(calls.map { it.getValue("call_id") }, results.map { it.getValue("call_id") })
                assertEquals(outputs, results.map { it.getValue("output").jsonPrimitive.content })
                studioScreenshot("mode-raw-body")
                click("结构视图", scroll = true)
                click("Request", scroll = true)
                node("input", scroll = true)
                studioScreenshot("mode-raw-tree")
                click("原始正文", scroll = true)
                node("\"function_call_output\"", scroll = true)
                click("完整请求", scroll = true)
                node("发送前预览", scroll = true)
                val preview = node("Recorded length A", scroll = true).text.toString()
                val rows = Json.parseToJsonElement(preview).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
                assertTrue(rows.any { it["role"] == JsonPrimitive("user") && it["content"] == JsonPrimitive("示例问题") })
                assertTrue(preview.contains("'示例问题'.length"))
                assertFalse(preview.contains("{{last_user}}"))
                assertEquals(outputs, rows.filter { it["type"] == JsonPrimitive("function_call_output") }.map { it.getValue("output").jsonPrimitive.content })
                studioScreenshot("mode-raw-preview")
                assertUnchanged(mode)
                click("关闭请求")
                node("预览顺序")
                val parts = confirmMode(mode).parts
                assertEquals(listOf(ModePartKind.REASONING, ModePartKind.TOOL, ModePartKind.TOOL), parts.map { it.kind })
                assertEquals(thought, parts.first().text)
                val tools = parts.drop(1)
                assertEquals(listOf(false, true), tools.map { it.parallel })
                assertEquals(listOf("eval_javascript", "eval_javascript"), tools.map { it.toolName })
                assertEquals(
                    listOf(code, "'second'.length").map { buildJsonObject { put("code", it) } },
                    tools.map { Json.parseToJsonElement(it.arguments) },
                )
                assertEquals(outputs, tools.map { it.result })
            }
            launchPage().use {
                click(mode.name)
                click("预览顺序")
                node("并行调用 × 2")
                node(thought, scroll = true)
                outputs.forEach { node(it, scroll = true) }
                studioScreenshot("mode-raw-reopened")
            }
        }
    }

    private suspend fun withBlankMode(
        enabledSkills: Set<String> = emptySet(),
        block: suspend (PromptInjection.ModeInjection) -> Unit,
    ) {
        val previous = settings.awaitLoaded()
        val mode = PromptInjection.ModeInjection(name = "Blank picker fixture")
        val model = Model(modelId = "local-picker", abilities = listOf(ModelAbility.TOOL))
        val assistant = Assistant(
            name = "Mode picker", chatModelId = model.id, streamOutput = false, modeInjectionIds = setOf(mode.id),
            localTools = listOf(LocalToolOption.JavascriptEngine), enabledSkills = enabledSkills,
        )
        val done = """{"id":"picked","model":"local-picker","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done","annotations":[]}]}]}"""
        LoopbackProvider(done).use { server ->
            val provider = ProviderSetting.OpenAI(
                name = "Mode loopback", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model),
                useResponseApi = true,
            )
            try {
                settings.update {
                    it.copy(
                        modeInjections = listOf(mode) + it.modeInjections,
                        assistants = it.assistants + assistant, assistantId = assistant.id,
                        providers = it.providers + provider, chatModelId = model.id,
                    )
                }
                block(mode)
                assertTrue("Unexpected model request", server.requestLines.isEmpty())
                val saved = settings.settingsFlow.value.modeInjections.single { it.id == mode.id }
                assertEquals(InjectionPosition.AFTER_LAST_USER, saved.position)
                verifyPickedOnWire(server, assistant, saved.sequence.single())
            } finally {
                settings.update {
                    it.copy(
                        modeInjections = it.modeInjections.filterNot { item -> item.id == mode.id },
                        assistants = it.assistants.filterNot { item -> item.id == assistant.id },
                        providers = it.providers.filterNot { item -> item.id == provider.id },
                        assistantId = previous.assistantId, chatModelId = previous.chatModelId,
                    )
                }
            }
        }
    }

    // Use the mode actually saved by the UI. The server sees the same inputs as a provider.
    private suspend fun verifyPickedOnWire(server: LoopbackProvider, assistant: Assistant, saved: ModeMessage) =
        withContext(Dispatchers.IO) {
            val service = GlobalContext.get().get<ChatService>()
            val factory = GlobalContext.get().get<ChatRequestFactory>()
            val id = Uuid.random()
            val question = "two \"quotes\"\nand a line break"
            service.addConversationReference(id)
            try {
                service.initializeConversation(id, assistant.id)
                service.insertContextMessages(id, null, listOf(UIMessage.user(question)))
                val chat = requireNotNull(service.getConversation(id))
                val turn = factory.createContext(settings.awaitLoaded(), chat)
                assertEquals(server.baseUrl, (turn.providerSetting as ProviderSetting.OpenAI).baseUrl)
                var executed = 0
                val tools = turn.tools.map { tool ->
                    tool.copy(execute = { executed++; error("Historical tool executed") })
                }
                val (request, hooks) = factory.createAgent(turn.copy(tools = tools), chat.currentMessages, MutableStateFlow(null))
                val event = withTimeout(30_000) { runAgent(request, hooks).last() } as AgentEvent.Finished
                assertEquals(AgentFinishReason.Completed, event.reason)
                assertEquals(0, executed)
                assertTrue(server.requestLines.single().startsWith("POST /v1/responses "))
                val input = Json.parseToJsonElement(server.bodies.single()).jsonObject.getValue("input").jsonArray
                    .map { it.jsonObject }.dropWhile { it["role"]?.jsonPrimitive?.content != "user" }
                assertEquals(question, input.first().getValue("content").jsonPrimitive.content)
                val authored = saved.parts.filter { it.kind == ModePartKind.TOOL }
                if (saved.parts.first().kind == ModePartKind.REASONING) {
                    val thought = input[1]
                    assertEquals("reasoning", thought.getValue("type").jsonPrimitive.content)
                    val text = thought.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
                    assertEquals(saved.parts.first().text, text)
                    assertEquals("function_call", input[2].getValue("type").jsonPrimitive.content)
                }
                val calls = input.filter { it["type"]?.jsonPrimitive?.content == "function_call" }
                val results = input.filter { it["type"]?.jsonPrimitive?.content == "function_call_output" }
                assertEquals(authored.size, calls.size)
                val ids = calls.map { it.getValue("call_id") }
                assertEquals(authored.size, ids.distinct().size)
                assertTrue(ids.all { it.jsonPrimitive.content.startsWith("call_") })
                if (authored.size == 2 && authored[1].parallel) {
                    assertEquals(
                        listOf("function_call", "function_call", "function_call_output", "function_call_output"),
                        input.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it.startsWith("function_call") },
                    )
                }
                assertEquals(ids, results.map { it.getValue("call_id") })
                assertEquals(authored.map { it.toolName }, calls.map { it.getValue("name").jsonPrimitive.content })
                for ((i, part) in authored.withIndex()) {
                    val args = Json.parseToJsonElement(calls[i].getValue("arguments").jsonPrimitive.content)
                    if (part.toolName == "eval_javascript" && "{{last_user}}" in part.arguments) {
                        assertEquals("'$question'.length", args.jsonObject.getValue("code").jsonPrimitive.content)
                    } else {
                        assertEquals(Json.parseToJsonElement(part.arguments), args)
                    }
                    assertEquals(part.result, results[i].getValue("output").jsonPrimitive.content)
                }
                assertEquals(chat.currentMessages, requireNotNull(service.getConversation(id)).currentMessages)
            } finally {
                service.removeConversationReference(id)
                service.deleteConversation(id)
            }
        }

    private fun assertUnchanged(mode: PromptInjection.ModeInjection) {
        assertEquals(mode, settings.settingsFlow.value.modeInjections.single { it.id == mode.id })
    }

    private suspend fun confirmMode(mode: PromptInjection.ModeInjection): ModeMessage {
        assertUnchanged(mode)
        click(instrumentation.targetContext.getString(R.string.prompt_page_confirm))
        val saved = withTimeout(10_000) {
            settings.settingsFlow.first { state ->
                state.modeInjections.any { it.id == mode.id && it.sequence.isNotEmpty() }
            }
        }.modeInjections.single { it.id == mode.id }
        assertEquals("", saved.content)
        return saved.sequence.single().also { assertEquals(MessageRole.ASSISTANT, it.role) }
    }

    private fun fillEmptyField(value: String) {
        val field = node("", editable = true, scroll = true)
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
        instrumentation.waitForIdleSync()
        // ACTION_SET_TEXT may succeed on screen before UiAutomation invalidates the cached
        // text of a non-focused field. Re-read the edited node before scrolling the list.
        if (field.refresh() && field.text?.contains(value) == true) return
        if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        node(value, editable = true, scroll = true)
    }

    private fun launchPage(from: Screen? = null): ActivityScenario<ComponentActivity> {
        val intent = Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityScenario.launch<ComponentActivity>(intent).onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(
                    LocalSettings provides settings.settingsFlow.collectAsState().value,
                    LocalToaster provides rememberToasterState(),
                    LocalNavController provides Navigator(
                        listOfNotNull<androidx.navigation3.runtime.NavKey>(from, Screen.Prompts).toMutableList()
                    )
                ) {
                    RikkahubTheme(ColorMode.LIGHT) { PromptPage() }
                }
            }
        }
    }

    private fun click(label: String, scroll: Boolean = false, exact: Boolean = false) {
        var target = node(label, scroll = scroll, exact = exact)
        while (!target.isClickable && target.parent != null) target = target.parent
        assertTrue("Click $label", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
        if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
    }

    private fun node(
        label: String,
        editable: Boolean = false,
        scroll: Boolean = false,
        exact: Boolean = false,
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 15_000
        var direction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        // Compose updates its accessibility tree after setText and after animated page changes.
        // Search while it settles before leaving a field that has just been edited.
        var nextScroll = SystemClock.uptimeMillis() + 350
        while (SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            find(root) {
                it.isVisibleToUser && it.isEditable == editable && if (editable && label.isEmpty()) {
                    it.text.isNullOrEmpty() || it.isShowingHintText
                } else if (exact) {
                    it.text?.toString() == label || it.contentDescription?.toString() == label
                } else {
                    it.text?.contains(label) == true || it.contentDescription?.contains(label) == true
                }
            }?.let { return it }
            if (scroll && SystemClock.uptimeMillis() >= nextScroll) {
                nextScroll = SystemClock.uptimeMillis() + 650
                val column = find(root) { it.isVisibleToUser && it.isScrollable && !it.isEditable }
                if (column != null && column.actionList.none { it.id == direction }) {
                    direction = if (direction == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    } else {
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    }
                }
                column?.performAction(direction)
            }
            SystemClock.sleep(80)
        }
        studioScreenshot("mode-editor-failure")
        error("Mode editor did not show $label")
    }

    private fun find(node: AccessibilityNodeInfo?, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        node ?: return null
        if (match(node)) return node
        repeat(node.childCount) { find(node.getChild(it), match)?.let { found -> return found } }
        return null
    }
}

internal fun studioScreenshot(label: String) {
    if (InstrumentationRegistry.getArguments().getString("mediaScreenshots") != "true") return
    val inst = InstrumentationRegistry.getInstrumentation()
    inst.waitForIdleSync()
    android.os.SystemClock.sleep(400)
    val bitmap = requireNotNull(inst.uiAutomation.takeScreenshot())
    java.io.File(inst.targetContext.getExternalFilesDir(null), "$label.png").outputStream().use {
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
    }
    bitmap.recycle()
}
