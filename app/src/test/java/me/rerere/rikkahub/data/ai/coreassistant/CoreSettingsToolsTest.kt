package me.rerere.rikkahub.data.ai.coreassistant

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.copyPresetMessageFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class CoreSettingsToolsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private suspend fun withStore(block: suspend (SettingsStore) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val data = PreferenceDataStoreFactory.create(scope = scope) { File(temp.root, "core.preferences_pb") }
            block(SettingsStore(data, scope))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun SettingsStore.call(name: String, json: String): String {
        val tool = coreSettingsTools(this).single { it.name == "rikka_$name" }
        val args = Json.parseToJsonElement(json).jsonObject
        assertEquals(name != "settings_read", tool.needsApproval(args))
        return tool.execute(args).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
    }

    @Test
    fun createsAndBindsSharedResourcesWithoutReplacingOtherFieldsAcrossRestart() = runBlocking {
        val model = Model(modelId = "synthetic-chat")
        withStore { store ->
            store.update { it.copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(model)))) }
            store.call("prompt_write", """{"action":"create","section":"modes","name":"mode","content":"mode-text"}""")
            store.call("prompt_write", """{"action":"create","section":"lorebooks","name":"synthetic-book"}""")
            store.call("prompt_write", """{"action":"create","section":"quickMessages","name":"quick","content":"text"}""")
            val settings = store.awaitLoaded()
            val book = settings.lorebooks.single().id
            val mode = settings.modeInjections.single { it.name == "mode" }.id
            val quick = settings.quickMessages.single().id
            store.call("prompt_write", """{"action":"create","section":"entries","lorebookId":"$book",
                "name":"entry","content":"entry-text","keywords":["keyword"]}""")
            store.call("assistant_write", """{"action":"create","name":"synthetic","temperature":0.4,
                "modeInjectionIds":["$mode"],"lorebookIds":["$book"],"quickMessageIds":["$quick"]}""")
            val assistant = store.awaitLoaded().assistants.single { it.name == "synthetic" }
            assertFalse(assistant.id == CORE_ASSISTANT_ID)
            store.update { latest ->
                latest.copy(assistants = latest.assistants.map {
                    if (it.id == assistant.id) it.copy(messageTemplate = "kept") else it
                })
            }
            store.call("assistant_write", """{"action":"update","id":"${assistant.id}","systemPrompt":"new-system",
                "chatModelId":"${model.id}","enableMemory":true}""")
            store.call("prompt_write", """{"action":"update","section":"modes","id":"$mode","enabled":false}""")
            store.call("settings_write", """{"sendOnEnter":true,"chatModelId":"${model.id}"}""")
        }
        withStore { store ->
            val s = store.awaitLoaded()
            val a = s.assistants.single { it.name == "synthetic" }
            assertEquals("kept", a.messageTemplate)
            assertEquals("new-system", a.systemPrompt)
            assertEquals(0.4f, a.temperature)
            assertTrue(a.enableMemory)
            assertEquals(model.id, a.chatModelId)
            assertEquals(model.id, s.chatModelId)
            assertTrue(s.displaySetting.sendOnEnter)
            assertFalse(s.modeInjections.single { it.id == a.modeInjectionIds.single() }.enabled)
            assertEquals("text", s.quickMessages.single { it.id == a.quickMessageIds.single() }.content)
            val entry = s.lorebooks.single { it.id == a.lorebookIds.single() }.entries.single()
            assertEquals(listOf("keyword"), entry.keywords)
            assertTrue(store.call("settings_read", """{"section":"entries","lorebookId":"${a.lorebookIds.single()}",
                "id":"${entry.id}"}""").contains("entry-text"))
        }
    }

    @Test
    fun taskPreferencesPersistAndRejectWrongModelTypeAtomically() = runBlocking {
        val chat = Model(modelId = "synthetic-chat")
        val image = Model(modelId = "synthetic-image", type = ModelType.IMAGE)
        val a = Assistant(name = "fixture")
        withStore { store ->
            store.update {
                it.copy(
                    providers = listOf(ProviderSetting.OpenAI(models = listOf(chat, image), apiKey = "secret-key")),
                    assistants = listOf(a),
                )
            }
            store.call("assistant_write", """{"action":"update","id":"${a.id}","allowConversationSystemPrompt":true,
                "enableTimeReminder":true,"timeReminderIntervalMinutes":15,"messageTemplate":"{{ role }}: {{ message }}"}""")
            store.call("task_write", """{"memoryModelId":"${chat.id}","translateModeId":"${chat.id}",
                "ocrModelId":"${chat.id}","imageGenerationModelId":"${image.id}","titlePrompt":"synthetic {content}",
                "suggestionPrompt":"ask {content}","translatePrompt":"translate {source_text}","ocrPrompt":"transcribe",
                "translateTargetLanguage":"en-US","translateThinkingBudget":1000}""")
            store.call("settings_write", """{"showThinkingContent":false,"codeBlockAutoWrap":true}""")
            val tasks = store.call("settings_read", """{"section":"tasks"}""")
            assertTrue(tasks.contains("synthetic {content}") && !tasks.contains("secret-key"))
            val before = store.awaitLoaded()
            assertTrue(runCatching {
                store.call("task_write", """{"titlePrompt":"changed","ocrModelId":"${image.id}"}""")
            }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(before, store.awaitLoaded())
        }
        withStore { store ->
            val s = store.awaitLoaded()
            assertEquals(chat.id, s.memoryModelId)
            assertEquals(chat.id, s.translateModeId)
            assertEquals(chat.id, s.ocrModelId)
            assertEquals(image.id, s.imageGenerationModelId)
            assertEquals("en-US", s.translateTargetLanguage)
            assertEquals("transcribe", s.ocrPrompt)
            assertEquals("ask {content}", s.suggestionPrompt)
            assertEquals("translate {source_text}", s.translatePrompt)
            assertTrue(!s.displaySetting.showThinkingContent && s.displaySetting.codeBlockAutoWrap)
            val assistant = s.assistants.single { it.id == a.id }
            assertTrue(assistant.allowConversationSystemPrompt && assistant.enableTimeReminder)
            assertEquals(15, assistant.timeReminderIntervalMinutes)
            assertEquals("{{ role }}: {{ message }}", assistant.messageTemplate)
            store.call("task_write", """{"memoryModelId":"default","titlePrompt":""}""")
            assertEquals(s.copy(memoryModelId = null, titlePrompt = DEFAULT_TITLE_PROMPT), store.awaitLoaded())
        }
    }

    @Test
    fun presetEditsPreserveOtherPartsAndRejectStaleUpdates() = runBlocking {
        val metadata = Json.parseToJsonElement("""{"signature":"secret-signature"}""").jsonObject
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("visible-thought", metadata = metadata),
                UIMessagePart.Text("before"),
                UIMessagePart.Image("secret-uri"),
                UIMessagePart.Text("untouched"),
            ),
            contextState = ContextMessageState(
                originalParts = listOf(UIMessagePart.Text("secret-draft")),
                excludedParts = setOf(2),
                invalidOpaqueParts = setOf(0),
            ),
        )
        val a = Assistant(name = "fixture", presetMessages = listOf(message))
        withStore { store ->
            store.update { it.copy(assistants = listOf(a)) }
            val detail = store.call("settings_read", """{"section":"presets","assistantId":"${a.id}","id":"${message.id}"}""")
            assertTrue(detail.contains("visible-thought") && detail.contains("before"))
            assertFalse(detail.contains("secret-"))
            val edit = """{"action":"update","assistantId":"${a.id}","messageId":"${message.id}","partIndex":1,
                "expectedText":"before","text":"after"}"""
            store.call("preset_write", edit)
            assertTrue(runCatching { store.call("preset_write", edit) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching {
                store.call("preset_write", edit.replace("Index\":1", "Index\":0"))
            }.exceptionOrNull() is IllegalStateException)
            store.call("preset_write", """{"action":"append","assistantId":"${a.id}","role":"USER","text":"appended"}""")
        }
        withStore { store ->
            val messages = store.awaitLoaded().assistants.single { it.id == a.id }.presetMessages
            assertEquals(2, messages.size)
            assertEquals(message.copy(parts = message.parts.toMutableList().apply {
                set(1, UIMessagePart.Text("after"))
            }), messages.first())
            assertEquals(MessageRole.USER, messages.last().role)
            assertEquals(listOf(UIMessagePart.Text("appended")), messages.last().parts)
        }
    }

    @Test
    fun anApprovedLinkIsLiveButCannotGrantAnotherAssistantTheCoreIdentity() = runBlocking {
        withStore { store ->
            val source = Assistant(name = "persona", systemPrompt = "one", useGlobalMemory = true)
            val other = Assistant(name = "prompts")
            store.update { it.copy(assistants = listOf(source, other)).enableCoreAssistant(CoreAssistantConfig(), select = true) }
            val link = """{"action":"update","id":"$CORE_ASSISTANT_ID","promptSourceId":"${source.id}","injectionSourceId":"${other.id}","systemPrompt":"my own"}"""
            store.call("assistant_write", link)
            val linked = store.awaitLoaded()
            val core = linked.assistants.single { it.id == CORE_ASSISTANT_ID }
            assertTrue(linked.coreInstructions(Uuid.random()).contains("one"))
            assertEquals("my own", core.systemPrompt)
            assertFalse(core.useGlobalMemory)
            assertEquals(other.id, linked.coreAssistant.injectionSourceId)
            val change = """{"action":"update","id":"${source.id}","systemPrompt":"two"}"""
            store.call("assistant_write", change)
            assertTrue(store.awaitLoaded().coreInstructions(Uuid.random()).contains("two"))
            store.update { old -> old.copy(assistants = old.assistants.filterNot { it.id == source.id }) }
            assertEquals(null, store.awaitLoaded().coreAssistant.promptSourceId)
            store.update { old -> old.copy(assistants = listOf(other)) }
            assertFalse(store.awaitLoaded().coreAssistant.enabled)
            assertFalse(store.awaitLoaded().isCoreConversation(
                me.rerere.rikkahub.data.model.Conversation(assistantId = CORE_ASSISTANT_ID, messageNodes = emptyList())))
        }
    }

    @Test
    fun presetReorderingAndEditsSurviveReopenAndNewChatCopy() = runBlocking {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("question")))
        val image = UIMessagePart.Image("file:///synthetic.png")
        val tool = UIMessagePart.Tool(
            toolCallId = "sample-id",
            toolName = "sample",
            input = """{"private":"secret-input"}""",
            output = listOf(image, UIMessagePart.Text("result")),
            metadata = JsonObject(mapOf("signature" to JsonPrimitive("stale"))),
        )
        val answer = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("answer"), image, tool),
            contextState = ContextMessageState(excludedParts = setOf(1)),
        )
        val a = Assistant(name = "fixture", presetMessages = listOf(answer, user))
        withStore { store ->
            store.update { it.copy(assistants = listOf(a)) }
            suspend fun edit(action: String, fields: String, id: Uuid = answer.id) =
                store.call("preset_write", """{"action":"$action","assistantId":"${a.id}","messageId":"$id",$fields}""")
            val insert = """"partType":"reasoning","partIndex":0,"text":"draft""""
            assertTrue(runCatching { edit("insert_part", insert, user.id) }.exceptionOrNull() is IllegalArgumentException)
            edit("insert_part", insert)
            edit("update", """"partIndex":0,"expectedText":"draft","text":"revision"""")
            edit("move_part", """"partIndex":0,"expectedText":"revision","toIndex":1""")
            edit("insert_part", """"partType":"text","partIndex":1,"text":"temporary"""")
            edit("remove_part", """"partIndex":1,"expectedText":"temporary"""")
            edit("move_message", """"messageIndex":0,"toIndex":1""")
            val detail = store.call("settings_read", """{"section":"presets","assistantId":"${a.id}","id":"${answer.id}"}""")
            assertTrue(detail.contains("\"messageIndex\":1") && detail.contains("\"resultIndex\":1"))
            assertFalse(detail.contains("secret-input") || detail.contains("synthetic.png"))
            edit("edit_tool", """"partIndex":3,"resultIndex":1,"expectedText":"result","text":"revised-result"""")
        }
        withStore { store ->
            val messages = store.awaitLoaded().assistants.single { it.id == a.id }.presetMessages
            assertEquals(listOf(user.id, answer.id), messages.map { it.id })
            val inherited = copyPresetMessageFiles(messages) { "file:///owned.png" }.last()
            assertEquals(ContextMessageState(excludedParts = setOf(2)), inherited.contextState)
            assertEquals(UIMessagePart.Text("answer"), inherited.parts[0])
            val thought = inherited.parts[1] as UIMessagePart.Reasoning
            assertTrue(thought.isUserAuthored)
            assertEquals("revision", thought.reasoning)
            val copiedImage = UIMessagePart.Image("file:///owned.png")
            assertEquals(copiedImage, inherited.parts[2])
            val savedTool = inherited.parts[3] as UIMessagePart.Tool
            assertTrue(savedTool.isExecuted && !savedTool.canResumeExecution)
            assertEquals(tool.copy(output = listOf(copiedImage, UIMessagePart.Text("revised-result")), metadata = null), savedTool)
        }
    }

    @Test
    fun presetRejectsBrokenHistoryAndKeepsToolGroupsIntact() = runBlocking {
        val tool = UIMessagePart.Tool("first", "sample", "{}", output = listOf(UIMessagePart.Text("result")))
        val batch = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool, tool.copy(toolCallId = "second")))
        val pending = batch.copy(id = Uuid.random(), parts = listOf(tool.copy(output = emptyList())))
        val a = Assistant(name = "fixture", presetMessages = listOf(batch, pending))
        withStore { store ->
            store.update { it.copy(assistants = listOf(a)) }
            suspend fun reject(message: UIMessage, fields: String) {
                val failure = runCatching {
                    store.call("preset_write", """{"assistantId":"${a.id}","messageId":"${message.id}",$fields}""")
                }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException || failure is IllegalStateException)
                assertEquals(a.presetMessages, store.awaitLoaded().assistants.single { it.id == a.id }.presetMessages)
            }
            reject(batch, """"action":"insert_part","partType":"text","partIndex":1,"text":"split"""")
            reject(batch, """"action":"insert_part","partType":"tool","partIndex":0,"text":"fake"""")
            reject(batch, """"action":"remove_part","partIndex":0,"expectedText":"result"""")
            reject(batch, """"action":"edit_tool","partIndex":0,"resultIndex":0,"expectedText":"stale","text":"x"""")
            reject(pending, """"action":"edit_tool","partIndex":0,"resultIndex":0,"expectedText":"","text":"x"""")
        }
    }

    @Test
    fun privateFieldsNeverProjectedAndInvalidEditsLeaveStateIntact() = runBlocking {
        withStore { store ->
            val headers = listOf(CustomHeader("x-test", "secret-header"))
            val bodies = listOf(CustomBody("private", JsonPrimitive("secret-body")))
            val model = Model(modelId = "synthetic-model", customBodies = bodies, customHeaders = headers)
            val image = Model(modelId = "image", type = ModelType.IMAGE)
            val assistant = Assistant(name = "fixture", customHeaders = headers, customBodies = bodies)
            val core = Assistant(id = CORE_ASSISTANT_ID, name = "core")
            val provider = ProviderSetting.OpenAI(
                apiKey = "secret-key", baseUrl = "https://secret-endpoint.invalid", models = listOf(model, image),
            )
            store.update {
                it.copy(assistants = listOf(assistant, core), providers = listOf(provider), webServerAccessPassword = "secret-pass")
            }
            val start = store.awaitLoaded()
            val detail = store.call("settings_read", """{"section":"assistants","id":"${assistant.id}"}""")
            val models = store.call("settings_read", """{"section":"models","id":"${model.id}"}""")
            val settings = store.call("settings_read", """{"section":"settings"}""")
            assertTrue(detail.contains("fixture") && models.contains("synthetic-model") && settings.contains("sendOnEnter"))
            val providers = store.call("settings_read", """{"section":"providers"}""")
            assertTrue(providers.contains(provider.id.toString()))
            assertFalse((detail + models + settings + providers).contains("secret-"))
            suspend fun rejected(name: String, args: String) {
                val failure = runCatching { store.call(name, args) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException || failure is IllegalStateException)
                assertEquals(start, store.awaitLoaded())
            }
            rejected("assistant_write", """{"action":"create","name":"clone","id":"$CORE_ASSISTANT_ID"}""")
            rejected("assistant_write", """{"action":"update","id":"$CORE_ASSISTANT_ID","name":"renamed"}""")
            rejected("assistant_write", """{"action":"update","id":"${assistant.id}","name":"changed","core":true}""")
            rejected("assistant_write", """{"action":"update","id":"${assistant.id}","name":"changed","temperature":3}""")
            rejected("assistant_write", """{"action":"update","id":"${assistant.id}","name":"changed",
                "modeInjectionIds":["${Uuid.random()}"]}""")
            rejected("settings_write", """{"webServerEnabled":true,"sendOnEnter":true}""")
            rejected("settings_write", """{"chatModelId":"${image.id}"}""")
            rejected("preset_write", """{"action":"append","assistantId":"$CORE_ASSISTANT_ID","role":"USER","text":"x"}""")
            rejected("assistant_write", """{"action":"update","id":"${assistant.id}","timeReminderIntervalMinutes":0}""")
            rejected("task_write", """{"imageGenerationModelId":"${model.id}"}""")
            rejected("model_write", """{"action":"update","id":"${model.id}","customHeaders":[]}""")
            rejected("model_write", """{"action":"update","id":"${model.id}","type":"IMAGE"}""")
            store.call("model_write", """{"action":"update","id":"${model.id}","abilities":["TOOL"],
                "contextLength":65000,"mediaImageRoute":"IMAGES"}""")
            val modified = model.copy(
                abilities = listOf(ModelAbility.TOOL), contextLength = 65000, mediaImageRoute = ImageGenerationRoute.IMAGES,
            )
            val catalog = store.awaitLoaded().providers
            assertEquals(start.providers.filterNot { it.id == provider.id }, catalog.filterNot { it.id == provider.id })
            assertEquals(provider.copy(models = listOf(modified, image)), catalog.single { it.id == provider.id })
            store.call("model_write", """{"action":"create","name":"Another","providerId":"${provider.id}",
                "modelId":"another-fixture","outputModalities":["TEXT","IMAGE"]}""")
        }
        withStore { store ->
            val catalog = store.awaitLoaded().providers.single { p -> p.models.any { it.modelId == "synthetic-model" } } as ProviderSetting.OpenAI
            assertEquals("secret-key", catalog.apiKey)
            assertEquals("secret-header", catalog.models.first().customHeaders.single().value)
            assertEquals(3, catalog.models.size)
            assertTrue(catalog.models.last().outputModalitiesExplicit)
            val readback = store.call("settings_read", """{"section":"models","id":"${catalog.models.first().id}"}""")
            assertTrue(readback.contains("IMAGES") && readback.contains("65000"))
            assertFalse(readback.contains("secret-"))
        }
    }
}
