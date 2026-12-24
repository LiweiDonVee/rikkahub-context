package me.rerere.rikkahub.ui.context

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.compileContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.pages.chat.ConversationBranchMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

// Opt in on a disposable emulator. Compare the same test APK against both installed versions.
internal fun requirePerformanceFixture() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("contextPerformance") == "true")
    assumeTrue(Build.MODEL.startsWith("sdk"))
}

internal suspend fun measureContext(name: String, times: Int = 5, prepare: suspend (Int) -> Unit = {}, work: suspend (Int) -> Unit) {
    fun bytes() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L
    val measurements = ArrayList<String>()
    repeat(times + 1) { i ->
        prepare(i)
        val startBytes = bytes()
        val start = SystemClock.elapsedRealtimeNanos()
        work(i)
        val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
        val allocated = bytes() - startBytes
        if (i > 0) measurements += "$micros,$allocated"
    }
    InstrumentationRegistry.getInstrumentation().sendStatus(
        2,
        Bundle().apply { putString("context_measure", "$name " + measurements.joinToString(" ")) },
    )
}

class ContextPerformanceTest {
    @Test
    fun branchSearchAndContextAssembly() = runBlocking {
        requirePerformanceFixture()
        val id = Uuid.random()
        val root = id.toString()
        val history = List(1024) { UIMessage.user("Common text $it") }
        val conversation = Conversation.ofId(id, messages = history.map { MessageNode.of(it) })
        val links = conversation.messageNodes.mapIndexed { n, node ->
            ConversationPathEntity(
                n.toString(), root, if (n == 0) null else (n - 1).toString(),
                node.id.toString(), node.currentMessage.id.toString(), "Common text $n", "USER",
            )
        }
        val ends = List(48) { n ->
            ConversationPathEntity(
                "fork$n", root, links.last().id, "n$n", "m$n", "outcome $n", "ASSISTANT",
            )
        }
        val forks = ends.mapIndexed { n, link -> ConversationBranchEntity("end$n", root, link.id, n == 17) }
        val tree = ConversationTree(links + ends, forks)
        measureContext("branch_open_search_1024x48") {
            val opened = ConversationBranchMap(tree, conversation)
            assertEquals(48, opened.rows(showMessages = false).count { it.endpoint != null })
            val hits = opened.matches("Common", emptyList())
            assertEquals(1024, hits.size)
            assertEquals(1024 * 48, hits.sumOf { it.branches.size })
            assertEquals(18, hits.first().branches.first().number)
        }
        val map = ConversationBranchMap(tree, conversation)
        measureContext("branch_search_1024x48") {
            val hits = map.matches("Common", emptyList())
            assertEquals(1024, hits.size)
            assertEquals(1024 * 48, hits.sumOf { it.branches.size })
            assertEquals(18, hits.last().branches.first().number)
        }
        val normal = ContextSelection()
        val reverse = ContextSelection(messageOrder = history.asReversed().map { it.id.toString() })
        measureContext("context_default_1024x12") {
            repeat(12) { assertEquals(history, compileContext(history, normal).messages) }
        }
        measureContext("context_reverse_1024x12") {
            repeat(12) { assertEquals(history.asReversed(), compileContext(history, reverse).messages) }
        }

        // Run the actual turn preparation, including checkpoint exclusions and input transforms.
        // The endpoint is deliberately unused. This benchmark stops before any send.
        val factory = GlobalContext.get().get<ChatRequestFactory>()
        val settings = GlobalContext.get().get<SettingsStore>().awaitLoaded()
        val model = Model(modelId = "bench-prepare")
        val provider = ProviderSetting.OpenAI(name = "Preparation", baseUrl = "http://127.0.0.1:1/v1", models = listOf(model))
        val turn = factory.createContext(
            settings.copy(providers = settings.providers + provider, chatModelId = model.id),
            conversation,
        )
        val hooks = factory.createAgent(turn, history, MutableStateFlow(null), selection = reverse).second
        measureContext("prepare_step_reverse_1024") {
            val step = hooks.prepareStep(history)
            val users = step.messages.filter { it.role == history.first().role }
            assertEquals(history.size, users.size)
            assertEquals(history.last().id, users.first().id)
            assertEquals(history.first().id, users.last().id)
            assertTrue(step.params.requestControl != null)
        }
    }

    @Test
    fun persistChangesAndArchiveRequests() = runBlocking {
        requirePerformanceFixture()
        val service = GlobalContext.get().get<ChatService>()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val id = Uuid.random()
        val history = List(1024) { UIMessage.user("Order $it") }
        repo.insertConversation(Conversation.ofId(id, messages = history.map { MessageNode.of(it) }))
        service.addConversationReference(id)
        try {
            service.initializeConversation(id)
            service.createConversationBranch(id, history[1022].id)
            val live = UIMessage.assistant("Selected")
            service.insertContextMessages(id, ContextInsertionPosition.End, listOf(live))
            val other = repo.getConversationTree(id).branches.single { !it.active }
            measureContext("branch_edit_tail_1024") { n ->
                service.saveContextMessage(id, live.id, UIMessage.assistant("Updated $n").parts)
            }
            assertEquals("Updated 5", repo.getConversationById(id)!!.currentMessages.last().toText())
            val tree = repo.getConversationTree(id)
            assertEquals("Updated 5", tree.path(tree.branches.single { it.active }.tipId).last().label)
            assertEquals("Order 1023", repo.getBranchConversation(id, other.id)!!.currentMessages.last().toText())
            measureContext("branch_append_1024") { n ->
                service.insertContextMessages(id, ContextInsertionPosition.End, listOf(UIMessage.user("Append $n")))
            }
            val updated = repo.getConversationById(id)!!
            assertEquals(1030, updated.currentMessages.size)
            assertEquals("Append 5", updated.currentMessages.last().toText())
            assertEquals("Order 1023", repo.getBranchConversation(id, other.id)!!.currentMessages.last().toText())
            val text = "Weekly sample. ".repeat(90)
            val rows = List(384) { """{"role":"user","content":"$text $it"}""" }.joinToString(",")
            val body = """{"model":"perf","messages":[$rows],"stream":true,"extra":{"api_key":"SYNTHETIC_ARCHIVE_20"}}"""
            val store = service.contextRequestStore
            measureContext("archive_prepare_384") {
                val control = store.control(id, Uuid.random(), live.id, "unused", history.take(384), ContextSelection(), emptyList())
                assertEquals(body, control.prepare("openai_chat", "https://example.invalid/v1/chat/completions", body))
            }
            val records = store.dao.list(id.toString())
            assertEquals(6, records.size)
            assertTrue(records.all { it.model == "perf" })
            assertEquals(body.replace("SYNTHETIC_ARCHIVE_20", "[REDACTED]"), store.body(records.first().id))
        } finally {
            service.removeConversationReference(id)
            service.deleteConversation(id)
        }
        Unit
    }
}

// Independent from the original .20 timings. Replacing the keyword and the message
// on every pass prevents a cached answer for one input from passing this check.
class ContextChangingHistoryTest {
    @Test
    fun changingSearchTermsAndEditedTurns() = runBlocking {
        requirePerformanceFixture()
        val id = Uuid.random()
        val root = id.toString()
        val history = List(1024) { UIMessage.user("共同上文 · 第 $it 项 · 服务 API 🌿") }
        val conversation = Conversation.ofId(id, messages = history.map { MessageNode.of(it) })
        val links = conversation.messageNodes.mapIndexed { n, node ->
            ConversationPathEntity(
                n.toString(), root, if (n == 0) null else (n - 1).toString(),
                node.id.toString(), node.currentMessage.id.toString(), history[n].toText(), "USER",
            )
        }
        val ends = List(48) { n ->
            ConversationPathEntity("e$n", root, links.last().id, "n$n", "m$n", "结尾 $n", "ASSISTANT")
        }
        val forks = ends.mapIndexed { n, tip -> ConversationBranchEntity("b$n", root, tip.id, n == 17) }
        val map = ConversationBranchMap(ConversationTree(links + ends, forks), conversation)
        val terms = listOf("共", "共同", "共同上文", "服务 aPi", "第 3 项", "🌿")
        measureContext("branch_changing_1024x48") { index ->
            val hits = map.matches(terms[index], emptyList())
            assertEquals(if (index == 4) 1 else 1024, hits.size)
            assertEquals(48 * hits.size, hits.sumOf { it.branches.size })
            assertEquals(18, hits.last().branches.first().number)
        }
        val factory = GlobalContext.get().get<ChatRequestFactory>()
        val settings = GlobalContext.get().get<SettingsStore>().awaitLoaded()
        val model = Model(modelId = "bench-changing")
        val provider = ProviderSetting.OpenAI(name = "Fixture", baseUrl = "http://127.0.0.1:1/v1", models = listOf(model))
        val turn = factory.createContext(settings.copy(providers = settings.providers + provider, chatModelId = model.id), conversation)
        val selection = ContextSelection(messageOrder = history.asReversed().map { it.id.toString() })
        val hooks = factory.createAgent(turn, history, MutableStateFlow(null), selection = selection).second
        val rows = history.toMutableList()
        measureContext("prepare_changed_1024", prepare = { n ->
            rows[rows.lastIndex] = UIMessage.user("第 $n 次修改").copy(id = history.last().id)
        }) { n ->
            val step = hooks.prepareStep(rows)
            val users = step.messages.filter { it.role == history.first().role }
            assertEquals(1024, users.size)
            assertEquals("第 $n 次修改", users.first().toText())
            assertEquals(history.first().id, users.last().id)
            assertTrue(step.params.requestControl != null)
        }
    }
}
