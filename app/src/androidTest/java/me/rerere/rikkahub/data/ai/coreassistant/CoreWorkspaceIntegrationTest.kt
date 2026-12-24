package me.rerere.rikkahub.data.ai.coreassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreWorkspaceIntegrationTest {
    @Test
    fun realCoreToolsRespectAssistantBoundariesSkillsAndMemoryVersions() = runBlocking {
        val koin = GlobalContext.get()
        val service = koin.get<ChatService>()
        val store = koin.get<SettingsStore>()
        val repo = koin.get<ConversationRepository>()
        val skills = koin.get<SkillManager>()
        val memory = koin.get<MemoryRepository>()
        val initial = store.awaitLoaded()
        require(initial.assistants.none { it.id == CORE_ASSISTANT_ID })
        val model = Model("core-test", abilities = listOf(ModelAbility.TOOL))
        val local = ProviderSetting.OpenAI(name = "Local test", baseUrl = "http://127.0.0.1:1/v1", models = listOf(model))
        val assistant = Assistant(name = "Core Library Example", chatModelId = model.id, enableMemory = true, autoConsolidateMemory = false)
        val skillName = "core-test-" + Uuid.random().toString().take(8)
        check(skills.findSkill(skillName) == null)
        store.update { old ->
            old.copy(providers = old.providers + local, chatModelId = model.id, assistants = old.assistants + assistant)
                .enableCoreAssistant(CoreAssistantConfig(), select = false)
        }
        fun chat(owner: Uuid) = Conversation(assistantId = owner, messageNodes = listOf(MessageNode.of(UIMessage.user("Fixture"))))
            .bindConfig(store.settingsFlow.value)
        val target = chat(assistant.id)
        val manager = chat(CORE_ASSISTANT_ID)
        try {
            repo.insertConversation(target)
            repo.insertConversation(manager)
            val tools = service.authorizedContextTools(manager.id)
            val owner = """"assistant_id":"${assistant.id}""""
            val subject = """"conversation_id":"${target.id}""""
            val skill = """"name":"$skillName""""
            suspend fun call(key: String, input: String, write: Boolean = false): String {
                val operation = tools.single { it.name == "rikka_$key" }
                val args = Json.parseToJsonElement(input)
                assertEquals(write, operation.needsApproval(args))
                return (operation.execute(args).single() as UIMessagePart.Text).text
            }
            val sequence = """[{"role":"assistant","parts":[{"kind":"reasoning","text":"Compare"},{"kind":"tool","toolName":"catalog","result":"Done"}]}]"""
            val encoded = kotlinx.serialization.json.JsonPrimitive(sequence)
            val operation = """"section":"modes","action":"create","name":"Library example","position":"AFTER_LAST_USER""""
            val created = call("prompt_write", """{$operation,"sequenceJson":$encoded}""", true)
            val modeId = Json.parseToJsonElement(created).jsonObject.getValue("id")
            val lookup = """"section":"modes","id":$modeId"""
            val detail = Json.parseToJsonElement(call("settings_read", """{$lookup}""")).jsonObject
            val rows = detail.getValue("sequenceJson").jsonPrimitive.content
            assertTrue(rows.contains("Compare") && rows.contains("catalog") && rows.contains("Done"))
            val updateMode = """{$lookup,"action":"update","content":"plain"}"""
            assertTrue(runCatching { call("prompt_write", updateMode, true) }.isFailure)
            call("prompt_write", """{$lookup,"action":"update","priority":42}""", true)
            val saved = store.awaitLoaded().modeInjections.single { it.id.toString() == modeId.jsonPrimitive.content }
            assertEquals(42, saved.priority)
            assertEquals("Done", saved.sequence.single().parts.last().result)

            val marker = "memory-isolated"
            val path = """"path":"/preferences.md""""
            val create = """{"action":"write",$owner,$path,"content":"$marker","if_version":"new"}"""
            val wrote = Json.parseToJsonElement(call("memory", create, write = true)).jsonObject
            val version = wrote.getValue("result").jsonObject.getValue("version").jsonPrimitive.content
            assertTrue(call("memory", """{"action":"read",$owner,$path}""").contains(marker))
            assertTrue(call("memory", create, write = true).contains("current_version"))
            assertEquals(marker, memory.getFile(assistant.id.toString(), "/preferences.md")?.content)
            assertNull(memory.getFile(CORE_ASSISTANT_ID.toString(), "/preferences.md"))
            call("memory", """{"action":"append",$owner,$path,"content":"-two","if_version":"$version"}""", true)
            assertTrue(memory.getFile(assistant.id.toString(), "/preferences.md")!!.content.contains("-two"))

            call("skill", """{"action":"create",$skill,"description":"A fixture","content":"Local guidance"}""", true)
            val ref = """"path":"references/nested/note.md""""
            call("skill", """{"action":"add_reference",$skill,$ref,"content":"One word"}""", true)
            assertTrue(call("skill", """{"action":"read",$skill}""").contains("references/nested/note.md"))
            call("skill", """{"action":"replace",$skill,$ref,"old_text":"One","new_text":"Another"}""", true)
            assertTrue(call("skill", """{"action":"read",$skill,$ref}""").contains("Another word"))
            call("skill", """{"action":"enable",$skill,$subject}""", true)
            assertEquals(setOf(skillName), repo.getConversationById(target.id)?.config?.enabledSkills)
            assertTrue(store.awaitLoaded().assistants.single { it.id == assistant.id }.enabledSkills.isEmpty())
            assertTrue(call("read", """{$subject,"view":"config"}""").contains(skillName))
            assertTrue(service.authorizedContextTools(target.id).any { it.name == "use_skill" })
            assertFalse(service.authorizedContextTools(target.id).any { it.name.startsWith("rikka_") })
            call("skill", """{"action":"disable",$skill,$subject}""", true)
            call("skill", """{"action":"enable",$skill,$owner}""", true)
            assertEquals(setOf(skillName), store.awaitLoaded().assistants.single { it.id == assistant.id }.enabledSkills)
            assertTrue(repo.getConversationById(target.id)!!.config!!.enabledSkills.isEmpty())
            service.moveConversationToAssistant(manager.id, assistant.id)
            assertTrue(runCatching { call("find", "{}") }.isFailure)
            assertFalse(service.authorizedContextTools(manager.id).any { it.name.startsWith("rikka_") })
        } finally {
            skills.findSkill(skillName)?.let { skills.deleteSkill(it) }
            memory.deleteFilesOfAssistant(assistant.id.toString())
            service.deleteConversation(manager.id)
            service.deleteConversation(target.id)
            store.update { initial }
        }
        Unit
    }
}
