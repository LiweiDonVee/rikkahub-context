package me.rerere.rikkahub.data.tavern

import android.content.Context
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.pages.chat.managedProjectAttachments
import me.rerere.rikkahub.ui.pages.chat.restoreTavernProject
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TavernProjectTransferIntegrationTest {
    @Test
    fun portableProjectReopensGraphProfileAssetsAndArchivedRequestWithoutDispatch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val koin = GlobalContext.get()
        val files = koin.get<FilesManager>()
        val settings = koin.get<SettingsStore>()
        val repository = koin.get<ConversationRepository>()
        val chat = koin.get<ChatService>()
        val codec = TavernProfileCodec
        val portrait = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII=",
        )
        val note = "Synthetic file on an inactive branch".encodeToByteArray()
        val originalCharx = codec.exportCharx(codec.newCard("Harbor Guide"), cardImage = portrait)
        val ownedFiles = mutableListOf<Long>()
        var originalAssistant: Uuid? = null
        var restoredAssistant: Uuid? = null
        var originalChat: Uuid? = null
        var restoredChat: Uuid? = null

        suspend fun own(bytes: ByteArray, displayName: String, mimeType: String): String {
            val entity = files.saveUploadFromBytes(bytes, displayName, mimeType)
            ownedFiles.add(entity.id)
            return files.getFile(entity).toUri().toString()
        }

        try {
            val originalPortraitUrl = own(portrait, "character.png", "image/png")
            val originalCharxUrl = own(originalCharx, "character.charx", "application/zip")
            val originalNoteUrl = own(note, "note.txt", "text/plain")
            val persona = codec.parsePersona("""{"name":"Traveler","description":"Reads maps"}""")
            val world = codec.parseWorldBook("""{"name":"Harbor","entries":{}}""")
            val preset = codec.parsePreset(
                """{"prompts":[],"prompt_order":[],"temperature":0.4,"prefer_character_prompt":false,
                    "world_info_settings":{"world_info_depth":3},"proxy_password":"excluded-preset-marker"}""",
            )
            val profile = codec.importCard(originalCharx.inputStream()).profile.copy(
                persona = persona,
                preset = preset,
                worldBooks = listOf(world),
                cardImageUri = originalPortraitUrl,
                charxSourceUri = originalCharxUrl,
            )
            val assistant = Assistant(
                name = "Harbor Guide",
                avatar = Avatar.Image(originalPortraitUrl),
                background = originalPortraitUrl,
                tavernProfile = profile,
                presetMessages = listOf(UIMessage.assistant("Native prefill")),
                customHeaders = listOf(CustomHeader("Authorization", "excluded-provider-marker")),
                workspaceId = Uuid.random(),
            )
            originalAssistant = assistant.id
            settings.update { it.copy(assistants = it.assistants + assistant) }

            val root = UIMessage.user("Opening").copy(
                parts = listOf(UIMessagePart.Text("Opening"), UIMessagePart.Image(originalPortraitUrl)),
            )
            val alternative = UIMessage.assistant("Active alternative")
            val tail = UIMessage.assistant("Inactive tail").copy(
                parts = listOf(
                    UIMessagePart.Text("Inactive tail"),
                    UIMessagePart.Document(originalNoteUrl, "note.txt", "text/plain"),
                ),
            )
            val source = Conversation(
                assistantId = assistant.id,
                title = "Synthetic portable project",
                messageNodes = listOf(
                    MessageNode.of(root),
                    MessageNode(messages = listOf(UIMessage.assistant("Original floor"), alternative)),
                    MessageNode.of(tail),
                ),
            )
            originalChat = source.id
            repository.insertConversation(source)
            chat.createConversationBranch(source.id, alternative.id)
            val runId = Uuid.random()
            chat.contextRequestStore.control(
                conversationId = source.id,
                runId = runId,
                responseMessageId = tail.id,
                model = "synthetic",
                messages = listOf(root),
                selection = ContextSelection(),
                exclusions = emptyList(),
            ).prepare(
                "openai_responses",
                "https://synthetic.invalid/v1/responses?api_key=excluded-query-marker",
                """{"model":"synthetic","input":"Opening","api_key":"excluded-request-marker"}""",
            )
            chat.contextRequestStore.finish(runId, source.id, "completed", tail)
            val originalReceipt = chat.contextRequestStore.observe(source.id).first().single()
            val (archive, requests) = repository.readTavernProjectArchive(source.id)
            val packaged = ByteArrayOutputStream().also { out ->
                TavernProjectCodec.write(out, archive, assistant, requests, managedProjectAttachments(context))
            }.toByteArray()

            val entries = ZipInputStream(packaged.inputStream()).use { zip ->
                buildMap {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        put(entry.name, zip.readBytes())
                    }
                }
            }
            assertTrue(entries.keys.containsAll(listOf("project.json", "branches.rikka.json", "chat.jsonl")))
            val activeJsonl = checkNotNull(entries["chat.jsonl"]).decodeToString()
            val compatible = TavernChatJsonl.read(activeJsonl.reader(), DEFAULT_ASSISTANT_ID, "Active")
            assertEquals(listOf("Opening", "Active alternative"), compatible.currentMessages.map(UIMessage::toText))
            assertTrue("assets/" in activeJsonl)
            assertFalse("Inactive tail" in activeJsonl)
            assertFalse(checkNotNull(entries["project.json"]).decodeToString().contains("excluded-"))
            val receiptJson = checkNotNull(entries["requests.rikka.json"]).decodeToString()
            assertTrue("[REDACTED]" in receiptJson)
            assertFalse("excluded-" in receiptJson)

            val newId = restoreTavernProject(packaged.inputStream(), DEFAULT_ASSISTANT_ID, settings, files, repository)
            restoredChat = newId
            val reopened = checkNotNull(repository.getConversationById(newId))
            val adopted = settings.awaitLoaded().assistants.single { it.id == reopened.assistantId }
            restoredAssistant = adopted.id
            val adoptedProfile = checkNotNull(adopted.tavernProfile)
            val adoptedPortraitUrl = checkNotNull(adoptedProfile.cardImageUri)
            val adoptedCharxUrl = checkNotNull(adoptedProfile.charxSourceUri)
            val adoptedFiles = listOf(adoptedPortraitUrl, adoptedCharxUrl)
            adoptedFiles.forEach { url ->
                val relative = "${FileFolders.UPLOAD}/${url.toUri().toFile().name}"
                files.getByRelativePath(relative)?.let { ownedFiles.add(it.id) }
            }
            assertNotEquals(assistant.id, adopted.id)
            assertNotEquals(source.id, reopened.id)
            assertEquals(profile.card, adoptedProfile.card)
            assertEquals(persona, adoptedProfile.persona)
            assertEquals(listOf(world), adoptedProfile.worldBooks)
            assertEquals(JsonPrimitive(false), adoptedProfile.preset?.get("prefer_character_prompt"))
            assertEquals(preset["world_info_settings"], adoptedProfile.preset?.get("world_info_settings"))
            assertEquals(listOf("Native prefill"), adopted.presetMessages.map(UIMessage::toText))
            assertTrue(adopted.customHeaders.isEmpty())
            assertNull(adopted.workspaceId)
            assertNotEquals(originalPortraitUrl, adoptedPortraitUrl)
            assertNotEquals(originalCharxUrl, adoptedCharxUrl)
            assertEquals(Avatar.Image(adoptedPortraitUrl), adopted.avatar)
            assertEquals(adoptedPortraitUrl, adopted.background)
            assertArrayEquals(portrait, adoptedPortraitUrl.toUri().toFile().readBytes())
            assertArrayEquals(originalCharx, adoptedCharxUrl.toUri().toFile().readBytes())

            val chatPortraitUrl = reopened.currentMessages.first().parts.filterIsInstance<UIMessagePart.Image>().single().url
            assertNotEquals(adoptedPortraitUrl, chatPortraitUrl)
            assertArrayEquals(portrait, chatPortraitUrl.toUri().toFile().readBytes())
            val branches = repository.getConversationTree(newId).branches
            assertEquals(2, branches.size)
            val inactive = chat.switchConversationBranch(newId, branches.single { !it.active }.id)
            assertEquals(listOf("Opening", "Original floor", "Inactive tail"), inactive.currentMessages.map { message ->
                message.parts.filterIsInstance<UIMessagePart.Text>().single().text
            })
            val noteUrl = inactive.currentMessages.last().parts.filterIsInstance<UIMessagePart.Document>().single().url
            assertNotEquals(originalNoteUrl, noteUrl)
            assertArrayEquals(note, noteUrl.toUri().toFile().readBytes())
            assertEquals("Active alternative", repository.getConversationById(source.id)?.currentMessages?.last()?.toText())
            assertEquals(originalReceipt, chat.contextRequestStore.observe(source.id).first().single())
            val restoredReceipt = chat.contextRequestStore.observe(newId).first().single()
            assertNotEquals(originalReceipt.id, restoredReceipt.id)
            assertNotEquals(originalReceipt.runId, restoredReceipt.runId)
            assertEquals(inactive.currentMessages.last().id.toString(), restoredReceipt.responseMessageId)
            assertEquals(originalReceipt.bodySha256, restoredReceipt.bodySha256)
            assertEquals(
                chat.contextRequestStore.body(originalReceipt.id),
                chat.contextRequestStore.body(restoredReceipt.id),
            )
            val storedReply = JsonInstant.decodeFromString<UIMessage>(
                chat.contextRequestStore.response(restoredReceipt.runId),
            )
            assertEquals(inactive.currentMessages.last().id, storedReply.id)
            assertEquals(noteUrl, storedReply.parts.filterIsInstance<UIMessagePart.Document>().single().url)
            assertEquals(0, restoredReceipt.attempts)
        } finally {
            restoredChat?.let { chat.deleteConversation(it) }
            originalChat?.let { chat.deleteConversation(it) }
            val testAssistants = setOfNotNull(originalAssistant, restoredAssistant)
            settings.update { it.copy(assistants = it.assistants.filterNot { assistant -> assistant.id in testAssistants }) }
            ownedFiles.distinct().forEach { id -> files.delete(id) }
        }
    }
}
