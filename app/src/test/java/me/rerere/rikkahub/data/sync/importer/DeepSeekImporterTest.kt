package me.rerere.rikkahub.data.sync.importer

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationTree
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class DeepSeekImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `imports text reasoning searches and attachments with session metadata`() = runBlocking {
        val image = byteArrayOf(1, 2, 3)
        val backup = archive(
            session(
                """
                {"id":1,"parent_id":null,"role":"USER","fragments":[
                  {"type":"FILE","files":[{"file_name":"图片.png","export_path":"chat_sessions/s_files/图片.png","is_image":true}]},
                  {"type":"REQUEST","content":"Describe this"}
                ]},
                {"id":2,"parent_id":1,"role":"ASSISTANT","inserted_at":"2026-11-14T05:56:00Z","fragments":[
                  {"type":"THINK","content":"Thinking","elapsed_secs":1.5},
                  {"type":"TOOL_SEARCH","status":"FINISHED","queries":["query"],"results":[{"url":"https://example.com","title":"Source"}]},
                  {"type":"TOOL_OPEN","status":"TIMEOUT","url":"https://example.com","title":"Source"},
                  {"type":"RESPONSE","content":"Answer"},
                  {"type":"TIP","content":"Notice"}
                ]}
                """.trimIndent(),
                current = 2,
            ),
            attachments = mapOf("chat_sessions/s_files/图片.png" to image),
        )
        val conversations = mutableListOf<Conversation>()
        val attachments = mutableListOf<DeepSeekAttachment>()
        val assistant = Uuid.random()
        val result = DeepSeekImporter.importStreaming(
            backup,
            assistant,
            saveAttachment = {
                attachments += it
                "file:///image.png"
            },
            onConversation = {
                conversations += it.activeConversation()
                true
            },
        )
        assertEquals(DeepSeekImportResult(1, 0, 0, 0, 2), result)
        assertArrayEquals(image, attachments.single().bytes)
        assertEquals("图片.png", attachments.single().fileName)
        assertEquals("image/png", attachments.single().mimeType)
        val conversation = conversations.single()
        assertEquals(assistant, conversation.assistantId)
        assertEquals("Test session", conversation.title)
        assertTrue(conversation.isPinned)
        assertEquals(Instant.parse("2026-11-14T05:55:54Z"), conversation.createAt)
        assertEquals(Instant.parse("2026-11-14T05:56:01Z"), conversation.updateAt)
        assertEquals(MessageRole.USER, conversation.currentMessages.first().role)
        assertEquals(
            "file:///image.png",
            (conversation.currentMessages.first().parts.first() as UIMessagePart.Image).url
        )
        val answer = conversation.currentMessages.last()
        val reasoning = answer.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("Thinking", reasoning.reasoning)
        assertEquals(1500, (reasoning.finishedAt!! - reasoning.createdAt).inWholeMilliseconds.toInt())
        assertEquals(listOf("Answer", "Notice"), answer.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(1, answer.annotations.size)
        val tools = answer.parts.filterIsInstance<UIMessagePart.ServerTool>()
        assertEquals(listOf(ServerToolStatus.COMPLETED, ServerToolStatus.FAILED), tools.map { it.status })
        assertTrue(tools.all { it.isFinished })
        assertTrue(answer.getTools().isEmpty())
    }

    @Test
    fun `keeps every parent link and selects the source path`() = runBlocking {
        val backup = archive(session(
            listOf(
                message(1, null, "USER", "Question"),
                message(2, 1, "ASSISTANT", "Old answer"),
                message(3, 2, "USER", "Old followup"),
                message(4, 3, "ASSISTANT", "Old conclusion"),
                message(5, 1, "ASSISTANT", "Current answer"),
                message(6, 5, "USER", "Current followup"),
                message(7, 6, "ASSISTANT", "Current conclusion"),
                message(8, 1, "ASSISTANT", "Leaf alternative"),
            ).joinToString(),
            current = 7,
        ))
        val first = mutableListOf<DeepSeekHistory>()
        val assistant = Uuid.random()
        DeepSeekImporter.importStreaming(backup, assistant, onConversation = {
            first += it
            true
        })
        val history = first.single()

        // A pre-existing import must still match even if UUID conversion changes.
        fun legacyId(key: String) = java.util.UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        assertEquals(legacyId("deepseek:session:s"), history.conversation.id.toString())
        assertEquals(legacyId("deepseek:session:s:node:7"), history.selectedTip)
        assertEquals(
            legacyId("deepseek:session:s:message:7"),
            history.links.single { it.id == history.selectedTip }.messageId
        )
        assertEquals(
            listOf("Question", "Current answer", "Current followup", "Current conclusion"),
            history.activeConversation().currentMessages.map { it.toText() },
        )
        assertEquals("Test session", history.conversation.title)
        assertEquals(8, history.links.map { it.nodeId }.distinct().size)
        val tree = ConversationTree(history.links, emptyList())
        val oldTip = history.links.single { it.label == "Old conclusion" }.id
        assertEquals(
            listOf("Question", "Old answer", "Old followup", "Old conclusion"),
            tree.path(oldTip).map { it.label }
        )
        val second = mutableListOf<DeepSeekHistory>()
        DeepSeekImporter.importStreaming(backup, assistant, onConversation = {
            second += it
            true
        })
        assertEquals(first, second)

        val skipped = DeepSeekImporter.importStreaming(
            backup,
            assistant,
            knownNodes = { history.conversation.messageNodes.mapTo(mutableSetOf()) { it.id } },
            saveAttachment = { error("Already imported messages must not save attachments") },
            onConversation = { repeated ->
                assertEquals(emptyList<Any>(), repeated.conversation.messageNodes)
                assertEquals(history.links.map { it.id }, repeated.links.map { it.id })
                false
            },
        )
        assertEquals(1, skipped.skippedExistingConversations)
        assertEquals(0, skipped.addedMessages)
    }

    @Test
    fun `keeps descendants and saves attachments outside the selected branch`() = runBlocking {
        val backup = archive(session(
            listOf(
                message(1, null, "USER", "Question"),
                message(2, 1, "ASSISTANT", "Selected answer"),
                message(3, 2, "USER", "Unselected continuation"),
                """{"id":4,"parent_id":1,"role":"USER","fragments":[{"type":"FILE","files":[
                    {"file_name":"old.png","export_path":"old.png","is_image":true}
                ]}]}""",
            ).joinToString(),
            current = 2,
        ), attachments = mapOf("old.png" to byteArrayOf(1)))
        val histories = mutableListOf<DeepSeekHistory>()
        var attachments = 0
        val result = DeepSeekImporter.importStreaming(
            backup,
            Uuid.random(),
            saveAttachment = {
                attachments++
                "file:///alternate.png"
            },
            onConversation = {
                histories += it
                true
            },
        )
        assertEquals(DeepSeekImportResult(1, 0, 0, 0, 4), result)
        val history = histories.single()
        assertEquals(1, attachments)
        assertEquals(
            listOf("Question", "Selected answer"),
            history.activeConversation().currentMessages.map { it.toText() }
        )
        assertEquals(4, history.conversation.messageNodes.size)
        assertTrue(history.conversation.currentMessages.any { msg -> msg.parts.any { it is UIMessagePart.Image } })
    }

    @Test
    fun `retains missing file names and imports documents`() = runBlocking {
        val backup = archive(session(
            """
            {"id":1,"parent_id":null,"role":"USER","fragments":[{"type":"FILE","files":[
              {"file_name":"missing.pdf","export_path":null,"is_image":false},
              {"file_name":"not-found.pdf","export_path":"missing.pdf","is_image":false},
              {"file_name":"notes.txt","export_path":"chat_sessions/s_files/notes.txt","is_image":false},
              {"file_name":"C#入门笔记.pdf","export_path":"chat_sessions/s_files/c.pdf","is_image":false}
            ]}]}
            """.trimIndent(),
            current = 1,
        ), attachments = mapOf(
            "chat_sessions/s_files/notes.txt" to "Notes".encodeToByteArray(),
            "chat_sessions/s_files/c.pdf" to "PDF".encodeToByteArray(),
        ))
        val conversations = mutableListOf<Conversation>()
        val attachments = mutableListOf<DeepSeekAttachment>()
        val result = DeepSeekImporter.importStreaming(
            backup,
            Uuid.random(),
            saveAttachment = {
                attachments += it
                "file:///${it.fileName}"
            },
            onConversation = {
                conversations += it.activeConversation()
                true
            },
        )
        assertEquals(2, result.missingAttachments)
        val message = conversations.single().currentMessages.single()
        assertTrue(message.toText().contains("missing.pdf"))
        assertTrue(message.toText().contains("not-found.pdf"))
        assertEquals(
            listOf("notes.txt", "C#入门笔记.pdf"),
            message.parts.filterIsInstance<UIMessagePart.Document>().map { it.fileName },
        )
        assertEquals(listOf("text/plain", "application/pdf"), attachments.map { it.mimeType })
    }

    @Test
    fun `rejects unsupported formats and invalid parent graphs`() {
        val invalidVersion = archive(session(message(1, null, "USER", "Hello"), 1), version = 2)
        val cyclic = archive(session(message(1, 2, "USER", "One") + "," + message(2, 1, "ASSISTANT", "Two"), 2))
        val missingParent = archive(session(message(1, 99, "USER", "One"), 1))
        val missingCurrent = archive(session(message(1, null, "USER", "One"), 99))
        listOf(invalidVersion, cyclic, missingCurrent).forEach { file ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    DeepSeekImporter.importStreaming(file, Uuid.random(), onConversation = { error("Must not save") })
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                DeepSeekImporter.importStreaming(
                    missingParent,
                    Uuid.random(),
                    onConversation = { error("Must not save") }
                )
            }
        }
    }

    @Test
    fun `skips empty sessions`() = runBlocking {
        val result = DeepSeekImporter.importStreaming(
            archive(session("", 0)),
            Uuid.random(),
            onConversation = { error("Must not save") },
        )
        assertEquals(DeepSeekImportResult(0, 0, 1, 0), result)
    }

    @Test
    fun syntheticBranchedImport() = runBlocking {
        val benchmark = System.getenv("RIKKA_IMPORT_BENCHMARK") == "1"
        val trunk = if (benchmark) 3072 else 32
        val count = if (benchmark) 4096 else 40
        val body = "树🌲".repeat(150)
        val messages = (count downTo 1).joinToString(",") { id ->
            val parent = minOf(trunk, id - 1).takeIf { it > 0 }
            if (id == count || id == count - 1) {
                """{"id":$id,"parent_id":$parent,"role":"USER","fragments":[{"type":"FILE","files":[{"file_name":"shared.pdf","export_path":"shared.pdf"}]}]}"""
            } else {
                message(id, parent, if (id % 2 == 0) "ASSISTANT" else "USER", "$id $body")
            }
        }
        val binary = ByteArray(if (benchmark) 4 * 1024 * 1024 else 8193) { it.toByte() }
        val backup = archive(session(messages, count), attachments = mapOf("shared.pdf" to binary))
        val assistant = Uuid.random()
        val meter = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        suspend fun import(known: Set<Uuid>): DeepSeekHistory {
            var saves = 0
            lateinit var history: DeepSeekHistory
            val before = meter?.currentThreadAllocatedBytes
            val start = System.nanoTime()
            val result = DeepSeekImporter.importStreaming(
                backup,
                assistant,
                knownNodes = { known },
                saveAttachment = {
                    saves++
                    assertArrayEquals(binary, it.bytes)
                    "file:///shared.pdf"
                },
                onConversation = {
                    history = it
                    true
                },
            )
            val elapsed = System.nanoTime() - start
            val allocated = before?.let { requireNotNull(meter).currentThreadAllocatedBytes - it }
            println("DeepSeek synthetic known=${known.size} elapsedNs=$elapsed allocatedBytes=$allocated")
            assertEquals(if (known.isEmpty()) 1 else 0, saves)
            assertEquals(count - known.size, result.addedMessages)
            assertEquals(count, history.links.size)
            return history
        }

        if (benchmark) {
            repeat(3) {
                val warm = import(emptySet())
                import(warm.conversation.messageNodes.dropLast(1).mapTo(mutableSetOf()) { it.id })
            }
        }
        val first = import(emptySet())
        val tree = ConversationTree(first.links, emptyList())
        assertEquals(trunk + 1, tree.path(first.selectedTip).size)
        val fork = tree.path(first.selectedTip).last().parentId
        assertEquals(count - trunk, first.links.count { it.parentId == fork })
        val nodes = first.conversation.messageNodes
        val incremental = import(nodes.dropLast(1).mapTo(mutableSetOf()) { it.id })
        assertEquals(nodes.last(), incremental.conversation.messageNodes.single())
        assertEquals("1 $body", nodes.last().currentMessage.toText())
        assertEquals(first.links.map { it.copy(label = "") }, incremental.links.map { it.copy(label = "") })
        assertEquals(first.selectedTip, incremental.selectedTip)
    }

    private fun DeepSeekHistory.activeConversation(): Conversation {
        val byId = conversation.messageNodes.associateBy { it.id.toString() }
        return conversation.copy(
            messageNodes = ConversationTree(links, emptyList()).path(selectedTip).map { byId.getValue(it.nodeId) }
        )
    }

    private fun message(id: Int, parent: Int?, role: String, text: String): String =
        """{"id":$id,"parent_id":$parent,"role":"$role","fragments":[{"type":"RESPONSE","content":"$text"}]}"""

    private fun session(messages: String, current: Int): String = """
        {"id":"s","title":"Test session","pinned":true,"current_message_id":$current,
         "inserted_at":"2026-11-14T05:55:54Z","updated_at":"2026-11-14T05:56:01Z","messages":[$messages]}
    """.trimIndent()

    private fun archive(session: String, version: Int = 3, attachments: Map<String, ByteArray> = emptyMap()): File {
        val file = temporaryFolder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            val entries = mapOf(
                "manifest.json" to """{"export_format_version":$version}""".encodeToByteArray(),
                "chat_sessions/s.json" to session.encodeToByteArray(),
            ) + attachments
            entries.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }
}
