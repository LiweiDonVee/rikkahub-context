package me.rerere.rikkahub.data.ai.coreassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreOrganizeToolsIntegrationTest {
    @Test
    fun approvedChangesPreserveOtherChatsAndOriginalPath() = runBlocking {
        val koin = GlobalContext.get()
        val store = koin.get<SettingsStore>()
        val repo = koin.get<ConversationRepository>()
        val folders = koin.get<FolderRepository>()
        val service = koin.get<ChatService>()
        val models = listOf(Model("manage-a"), Model("manage-b"))
        val provider = ProviderSetting.OpenAI(
            name = "Manage fixture",
            models = models,
            baseUrl = "http://127.0.0.1:1/v1",
            enabled = true,
        )
        val a = Assistant(name = "Manage A", chatModelId = models.first().id)
        val opening = UIMessage.assistant("Opening").copy(
            parts = listOf(UIMessagePart.Reasoning("Opening notes"), UIMessagePart.Text("Hello")),
        )
        val b = Assistant(name = "Manage B", chatModelId = models.first().id, presetMessages = listOf(opening))
        val mode = PromptInjection.ModeInjection(name = "Fixture mode")
        val book = Lorebook(name = "Fixture book")
        val first = UIMessage.user("Synthetic anchor")
        val last = UIMessage.assistant("Synthetic tail")
        val chat = Conversation(
            assistantId = a.id,
            title = "Synthetic",
            messageNodes = listOf(MessageNode.of(first), MessageNode.of(last)),
        )
        val id = chat.id
        val manager = coreOrganizeTools(service, repo, store, folders, Uuid.random()).single()
        val self = coreOrganizeTools(service, repo, store, folders, id).single()
        suspend fun call(action: String, fields: String, current: Boolean = false): String {
            val tool = if (current) self else manager
            val args = Json.parseToJsonElement("""{"action":"$action",$fields}""")
            assertEquals(action != "list_folders", tool.needsApproval(args))
            return (tool.execute(args).single() as UIMessagePart.Text).text
        }
        suspend fun saved() = requireNotNull(repo.getConversationById(id))
        val target = """"conversation_id":"$id""""
        val owner = """"assistant_id":"${b.id}""""
        store.update {
            it.copy(
                providers = it.providers + provider,
                assistants = it.assistants + a + b,
                modeInjections = it.modeInjections + mode,
                lorebooks = it.lorebooks + book,
            )
        }
        try {
            val originalAssistant = store.awaitLoaded().assistants.single { it.id == b.id }
            repo.insertConversation(chat)
            call("create_folder", """$owner,"title":"Folder"""")
            val folder = folders.getFoldersOfAssistant(b.id).first().single().id
            val dest = """"folder_id":"$folder""""
            call("rename_folder", """$dest,"title":"Renamed"""")
            assertTrue(call("list_folders", owner).contains("Renamed"))
            assertTrue(runCatching { call("move", "$target,$dest") }.exceptionOrNull() is IllegalArgumentException)
            assertNull(saved().folderId)
            assertTrue(runCatching { call("move", "$target,$owner,$dest", current = true) }
                .exceptionOrNull() is IllegalArgumentException)
            assertEquals(a.id, saved().assistantId)
            call("move", "$target,$owner,$dest")
            assertEquals(b.id, saved().assistantId)
            assertEquals(folder, saved().folderId)
            call("create_chat", """$owner,$dest,"title":"Independent"""")
            val created = repo.getConversationsOfAssistant(b.id).first().single { it.id != id }
            assertEquals(folder, created.folderId)
            assertEquals(opening.parts, repo.getConversationById(created.id)!!.currentMessages.single().parts)
            assertEquals(listOf(first.id, last.id), saved().currentMessages.map { it.id })
            val pair = """"conversation_ids":["$id","${created.id}"]"""
            val missing = """"conversation_ids":["$id","${Uuid.random()}"]"""
            assertTrue(runCatching { call("unfile", missing) }.isFailure)
            assertEquals(folder, saved().folderId)
            assertTrue(call("unfile", pair).contains(""""succeeded":2"""))
            assertEquals(setOf(id, created.id), repo.libraryPage(b.id, "", 0, 10, "").map { Uuid.parse(it.id) }.toSet())
            assertTrue(call("move", """$pair,"assistant_id":"${a.id}"""").contains(""""failed":0"""))
            assertEquals(a.id, saved().assistantId)
            assertEquals(a.id, repo.getConversationById(created.id)?.assistantId)
            assertTrue(call("move", "$pair,$owner,$dest").contains(""""succeeded":2"""))
            assertEquals(
                setOf(id, created.id),
                repo.libraryPage(b.id, "", 0, 10, folder.toString()).map { Uuid.parse(it.id) }.toSet()
            )
            assertEquals(listOf(first.id, last.id), saved().currentMessages.map { it.id })
            call("rename", """$target,"title":"Updated"""")
            repeat(2) { call("set_pinned", """$target,"pinned":true""") }
            assertTrue(saved().isPinned)
            call("set_pinned", """$target,"pinned":false""")
            assertFalse(saved().isPinned)
            assertEquals("Updated", saved().title)
            call("set_prompt", """$target,"system_prompt":"Local only"""")
            call(
                "configure",
                """$target,"model_id":"${models.last().id}","mode_injection_ids":["${mode.id}"],"lorebook_ids":["${book.id}"]"""
            )
            assertEquals("Local only", saved().customSystemPrompt)
            assertEquals(models.last().id, saved().config?.chatModelId)
            assertEquals(setOf(mode.id), saved().modeInjectionIds)
            assertEquals(setOf(book.id), saved().lorebookIds)
            assertEquals(models.first().id, repo.getConversationById(created.id)?.config?.chatModelId)
            assertEquals(originalAssistant, store.awaitLoaded().assistants.single { it.id == b.id })
            assertTrue(call("dissolve_folder", dest).contains(created.id.toString()))
            assertNull(folders.getFolderById(folder))
            assertNull(saved().folderId)
            assertNull(requireNotNull(repo.getConversationById(created.id)).folderId)

            val split = """$target,"message_id":"${first.id}""""
            assertTrue(runCatching { call("create_branch", split, current = true) }
                .exceptionOrNull() is IllegalArgumentException)
            assertTrue(repo.getConversationTree(id).branches.isEmpty())
            val receipt = call("create_branch", split)
            val original = repo.getConversationTree(id).branches.single { !it.active }
            assertTrue(receipt.contains(original.id))
            assertEquals(listOf(first.id), saved().currentMessages.map { it.id })
            call("switch_branch", """$target,"branch_id":"${original.id}"""")
            call("fork", split)
            val fork = repo.getConversationsOfAssistant(b.id).first().single { it.id != id && it.id != created.id }
            assertEquals(listOf(first.id), repo.getConversationById(fork.id)?.currentMessages?.map { it.id })
            assertEquals(listOf(first.id, last.id), saved().currentMessages.map { it.id })
        } finally {
            for (assistant in listOf(a, b)) {
                repo.getConversationsOfAssistant(assistant.id).first().forEach { service.deleteConversation(it.id) }
                folders.getFoldersOfAssistant(assistant.id).first().forEach { service.deleteFolder(it.id) }
            }
            store.update {
                it.copy(
                    providers = it.providers.filterNot { item -> item.id == provider.id },
                    assistants = it.assistants.filterNot { item -> item.id == a.id || item.id == b.id },
                    modeInjections = it.modeInjections.filterNot { item -> item.id == mode.id },
                    lorebooks = it.lorebooks.filterNot { item -> item.id == book.id },
                )
            }
        }
    }
}
