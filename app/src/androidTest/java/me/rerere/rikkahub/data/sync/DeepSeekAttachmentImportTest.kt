package me.rerere.rikkahub.data.sync

import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.importer.DeepSeekMigrator
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class DeepSeekAttachmentImportTest {
    @Test
    fun archivedBranchKeepsHashInAttachmentNameAndBytesAfterRepeatedImport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsStore>()
        val repo = koin.get<ConversationRepository>()
        val service = koin.get<ChatService>()
        val migrator = koin.get<DeepSeekMigrator>()
        val assistant = DeepSeekMigrator.DEEPSEEK_ASSISTANT_ID
        val hadAssistant = settings.awaitLoaded().assistants.any { it.id == assistant }
        val seed = Uuid.random().toString()
        val title = "Attachment migration $seed"
        val fixture = File.createTempFile("deepseek-attachment-", ".zip", context.cacheDir)
        val attachmentName = "C#入门笔记.pdf"
        val attachment = "%PDF-1.4\nSynthetic attachment\n".encodeToByteArray()
        val exportPath = "chat_sessions/fixture_files/$attachmentName"
        val session = """
            {"id":"$seed","title":"$title","current_message_id":2,
             "inserted_at":"2026-11-01T00:00:00Z","updated_at":"2026-11-01T00:00:01Z","messages":[
              {"id":1,"parent_id":null,"role":"USER","fragments":[{"type":"REQUEST","content":"Shared question"}]},
              {"id":2,"parent_id":1,"role":"ASSISTANT","fragments":[{"type":"RESPONSE","content":"Selected reply"}]},
              {"id":3,"parent_id":1,"role":"USER","fragments":[{"type":"FILE","files":[
                {"file_name":"$attachmentName","export_path":"$exportPath","is_image":false}
              ]}]}
             ]}
        """.trimIndent()
        ZipOutputStream(fixture.outputStream()).use { zip ->
            mapOf(
                "manifest.json" to """{"export_format_version":3}""".encodeToByteArray(),
                "chat_sessions/fixture.json" to session.encodeToByteArray(),
                exportPath to attachment,
            ).forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }

        try {
            val imported = migrator.import(fixture.toUri())
            assertEquals(1, imported.importedConversations)
            assertEquals(3, imported.addedMessages)
            assertEquals(0, imported.missingAttachments)
            val entry = repo.getConversationsOfAssistant(assistant).first().single { it.title == title }
            val conversation = repo.getConversationById(entry.id)!!
            val tree = repo.getConversationTree(conversation.id)
            assertEquals(listOf("Shared question", "Selected reply"), conversation.currentMessages.map { it.toText() })
            val archived = repo.getBranchConversation(conversation.id, tree.branches.single { !it.active }.id)!!
            val file = archived.currentMessages.last().parts.filterIsInstance<UIMessagePart.Document>().single()
            assertEquals(attachmentName, file.fileName)
            assertArrayEquals(
                attachment,
                context.contentResolver.openInputStream(file.url.toUri())!!.use { it.readBytes() }
            )
            val repeated = migrator.import(fixture.toUri())
            assertEquals(0, repeated.addedMessages)
            assertEquals(1, repeated.skippedExistingConversations)
            assertEquals(tree, repo.getConversationTree(conversation.id))
            assertTrue(service.contextRequestStore.observe(conversation.id).first().isEmpty())
        } finally {
            repo.getConversationsOfAssistant(assistant).first().filter { it.title == title }.forEach {
                service.deleteConversation(it.id)
            }
            if (!hadAssistant) {
                settings.update {
                    it.copy(assistants = it.assistants.filterNot { option ->
                        option.id ==
                            assistant
                    })
                }
            }
            fixture.delete()
        }
        Unit
    }
}
