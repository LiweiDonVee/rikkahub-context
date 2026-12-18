package me.rerere.rikkahub.data.tavern

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import java.io.StringWriter

@RunWith(AndroidJUnit4::class)
class TavernChatTransferIntegrationTest {
    @Test
    fun reopensTavernHistoryAndTransfersBothNativePathsWithoutRequests() = runBlocking {
        val repository = GlobalContext.get().get<ConversationRepository>()
        val chat = GlobalContext.get().get<ChatService>()
        val jsonl = """
            {"chat_metadata":{"integrity":"tavern-synthetic","extensions":{"custom":42}},"user_name":"unused","character_name":"unused"}
            {"name":"Traveler","is_user":true,"mes":"Question"}
            {"name":"Guide","mes":"Chosen","swipes":["Alternative","Chosen"],"swipe_id":1}
            {"name":"Guide","mes":"","tool_calls":[{"id":"call_alpha","name":"alpha","parameters":"{\"a\":1}"},{"id":"call_beta","name":"beta","parameters":"{\"b\":2}"}]}
            {"role":"tool","name":"alpha","is_system":true,"is_user":false,"tool_call_id":"call_alpha","mes":"alpha result"}
            {"role":"tool","name":"beta","is_system":true,"is_user":false,"tool_call_id":"call_beta","mes":"beta result"}
            {"name":"Guide","mes":"Original tail"}
        """.trimIndent()
        val source = TavernChatJsonl.read(jsonl.reader(), DEFAULT_ASSISTANT_ID, "Synthetic Tavern graph")
        var duplicate: Conversation? = null

        try {
            repository.insertConversation(source)
            val loaded = checkNotNull(repository.getConversationById(source.id))
            assertEquals(source.tavernHeader, loaded.tavernHeader)
            assertEquals(listOf("Question", "Chosen", "", "Original tail"), loaded.visibleTranscript())
            assertEquals(listOf("Alternative", "Chosen"), loaded.messageNodes[1].messages.map(UIMessage::toText))
            val alternative = loaded.messageNodes[1].messages.first()
            val active = chat.createConversationBranch(loaded.id, alternative.id)
            val export = StringWriter().also { TavernChatJsonl.write(active, "Guide", it) }.toString()
            assertTrue(export.contains("Alternative"))
            assertTrue("Original tail" !in export)
            assertTrue("call_alpha" !in export)

            val archive = repository.readTavernArchive(source.id)
            val bytes = ByteArrayOutputStream().also(archive::write).toByteArray()
            val (imported, tree) = TavernChatArchive.read(bytes.inputStream()).newChat(DEFAULT_ASSISTANT_ID)
            duplicate = imported
            repository.insertTavernArchive(imported, tree)

            assertNotEquals(source.id, imported.id)
            val restored = checkNotNull(repository.getConversationById(imported.id))
            assertEquals(listOf("Question", "Alternative"), restored.visibleTranscript())
            val restoredTree = repository.getConversationTree(imported.id)
            assertEquals(2, restoredTree.branches.size)
            val originalPath = restoredTree.branches.single { !it.active }
            val history = chat.switchConversationBranch(imported.id, originalPath.id)
            assertEquals(listOf("Question", "Chosen", "", "Original tail"), history.visibleTranscript())
            val calls = history.currentMessages[2].getTools()
            assertEquals(listOf("call_alpha", "call_beta"), calls.map { it.toolCallId })
            assertEquals(listOf("""{"a":1}""", """{"b":2}"""), calls.map { it.input })
            assertEquals(
                listOf("alpha result", "beta result"),
                calls.map { (it.output.single() as UIMessagePart.Text).text }
            )
            assertTrue(calls.all { it.isExecuted && !it.canResumeExecution })
            assertTrue(chat.contextRequestStore.observe(source.id).first().isEmpty())
            val note =
                TavernAuthorNote(prompt = "A synthetic author note", interval = 2, position = 1, depth = 3, role = 0)
            chat.updateTavernAuthorNote(imported.id, note)
            val withNote = checkNotNull(repository.getConversationById(imported.id))
            assertEquals(note, withNote.tavernAuthorNote())
            assertEquals(
                source.tavernHeader?.obj("chat_metadata")?.obj("extensions"),
                withNote.tavernHeader?.obj("chat_metadata")?.obj("extensions")
            )
            assertTrue(chat.contextRequestStore.observe(imported.id).first().isEmpty())
            assertEquals(
                listOf("Question", "Alternative"),
                checkNotNull(repository.getConversationById(source.id)).visibleTranscript()
            )
        } finally {
            chat.deleteConversation(source.id)
            duplicate?.let { chat.deleteConversation(it.id) }
        }
    }

    private fun Conversation.visibleTranscript(): List<String> = currentMessages.map { message ->
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }
}
