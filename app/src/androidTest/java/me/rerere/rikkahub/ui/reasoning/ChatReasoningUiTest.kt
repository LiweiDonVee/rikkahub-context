package me.rerere.rikkahub.ui.reasoning

import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.LoopbackProvider
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** Chinese Android 15 disposable debug AVD. Exercises the ordinary chat composer and Room. */
@RunWith(AndroidJUnit4::class)
class ChatReasoningUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = GlobalContext.get().get<SettingsStore>()
    private val chats = GlobalContext.get().get<ConversationRepository>()
    private val service = GlobalContext.get().get<ChatService>()
    private val id = Uuid.random()
    private val model = Model(modelId = "fixture-chat", displayName = "Local Reasoning")
    private val answer = "VisibleAnswer"
    private val history = "SyntheticHistory"
    private val prompt = "SyntheticQuestion"

    @Test
    fun mixedNativeAndSplitTags() {
        fun frame(delta: String, finish: String = "null") =
            """data: {"id":"local","model":"fixture-chat","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{$delta},"finish_reason":$finish}]}""" + "\n\n"
        val prefix = frame(""""role":"assistant","reasoning_content":"NativeMarker"""") +
            listOf("<thi", "nk>Tag", "gedMarker</th", "ink>\n", answer).joinToString("") {
                frame("\"content\":" + JsonPrimitive(it))
            }
        exercise("mixed", listOf("NativeMarker", "TaggedMarker"), frame("", "\"stop\"") + "data: [DONE]\n\n", prefix)
    }

    @Test
    fun closingOnly() {
        val reply = """{"id":"local","model":"fixture-chat","object":"chat.completion","created":1,"choices":[{"index":0,
            "message":{"role":"assistant","content":"OrphanMarker\n</think>\n$answer"},
            "finish_reason":"stop"}]}"""
        exercise("closing", listOf("OrphanMarker"), reply)
    }

    @Test
    fun thinkingArray() {
        val reply = """{"id":"local","model":"fixture-chat","object":"chat.completion","created":1,"choices":[{"index":0,
            "message":{"role":"assistant","content":[{"type":"thinking","thinking":"ArrayMarker"},{"type":"text","text":"$answer"}]},
            "finish_reason":"stop"}]}"""
        exercise("array", listOf("ArrayMarker"), reply)
    }

    private fun exercise(name: String, markers: List<String>, end: String, prefix: String = "") = runBlocking<Unit> {
        val stream = prefix.isNotEmpty()
        val finish = CountDownLatch(1)
        val original = settings.awaitLoaded()
        val assistant = Assistant(name = "Local", chatModelId = model.id, streamOutput = stream, localTools = emptyList())
        LoopbackProvider(prefix + end, stream = stream, writeBody = { output, body ->
            val offset = prefix.toByteArray().size
            if (stream) {
                output.write(body, 0, offset)
                output.flush()
            }
            if (!stream || finish.await(40, TimeUnit.SECONDS)) output.write(body, offset, body.size - offset)
        }).use { server ->
            val provider = ProviderSetting.OpenAI(
                name = "Loopback", baseUrl = server.baseUrl, apiKey = "fixture", models = listOf(model), useResponseApi = false,
            )
            try {
                settings.update {
                    it.copy(
                        providers = listOf(provider) + it.providers,
                        assistants = it.assistants + assistant, assistantId = assistant.id,
                        enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false,
                        displaySetting = it.displaySetting.copy(
                            showThinkingContent = false, chainOfThoughtStyle = ChainOfThoughtStyle.CARD,
                        ),
                    )
                }
                chats.insertConversation(
                    Conversation.ofId(id, assistantId = assistant.id, messages = listOf(MessageNode.of(UIMessage.user(history))))
                        .copy(title = "Local fixture", config = ConversationConfig(chatModelId = model.id)),
                )
                val saved = open().use {
                    try {
                        await("history") { visible(history) }
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
                        }
                        await("composer") {
                            nodes().firstOrNull { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
                        }
                        await("send") {
                            click(nodes().firstOrNull { it.contentDescription?.toString() == context.getString(R.string.send) })
                        }
                        await("local request") { server.bodies.isNotEmpty() }
                        check(server.requestLines.single().startsWith("POST /v1/chat/completions "))
                        val body = Json.parseToJsonElement(server.bodies.single()).jsonObject
                        assertEquals(JsonPrimitive(model.modelId), body["model"])
                        assertEquals(JsonPrimitive(stream), body["stream"] ?: JsonPrimitive(false))
                        check(prompt in body.getValue("messages").toString())
                        if (stream) {
                            collapsed("$name-stream", markers)
                            assertEquals("running", status())
                            finish.countDown()
                        }
                        await("completed generation") { status() == "completed" && service.getGenerationJobStateFlow(id).first() == null }
                        val reply = verifySaved(markers)
                        collapsed("$name-complete", markers)
                        reply
                    } catch (failure: Throwable) {
                        runCatching { screenshot("$name-failure") }
                        throw failure
                    } finally {
                        finish.countDown()
                    }
                }
                open().use {
                    collapsed("$name-reopened", markers)
                    assertEquals(saved, verifySaved(markers))
                    val count = saved.parts.filterIsInstance<UIMessagePart.Reasoning>().size
                    repeat(count) { index ->
                        await("expand step $index") { click(headers().getOrNull(index)) }
                    }
                    await("expanded thoughts") { markers.all { visible(it) } && visible(answer) }
                    screenshot("$name-expanded")
                    assertEquals(1, server.bodies.size)
                    Log.i("ChatReasoningUi", "$name requests=1 stream=$stream steps=$count markers=$markers body=$answer reopened=expanded")
                }
            } finally {
                finish.countDown()
                try {
                    service.deleteConversation(id)
                } finally {
                    settings.update {
                        it.copy(
                            providers = it.providers.filterNot { item -> item.id == provider.id },
                            assistants = it.assistants.filterNot { item -> item.id == assistant.id },
                            assistantId = original.assistantId, chatModelId = original.chatModelId,
                            enableAutoTitle = original.enableAutoTitle, enableSuggestion = original.enableSuggestion,
                            enableAutoCompress = original.enableAutoCompress, displaySetting = original.displaySetting,
                        )
                    }
                }
            }
        }
    }

    private suspend fun status() = service.contextRequestStore.observe(id).first().singleOrNull()?.generationStatus

    private suspend fun verifySaved(markers: List<String>): UIMessage {
        val messages = checkNotNull(chats.getConversationById(id)).messageNodes.map { it.messages.single() }
        assertEquals(3, messages.size)
        assertEquals(history, messages[0].toText())
        assertEquals(prompt, messages[1].toText())
        val reply = messages.last()
        assertEquals(MessageRole.ASSISTANT, reply.role)
        val thoughts = reply.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(markers.joinToString(""), thoughts.joinToString("") { it.reasoning }.filterNot { it.isWhitespace() })
        check(thoughts.all { it.finishedAt != null })
        assertEquals(answer, reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }.trim())
        return reply
    }

    private fun open() = ActivityScenario.launch<RouteActivity>(conversationIntent(context, id.toString()))

    private suspend fun collapsed(stage: String, markers: List<String>) {
        await(stage) { visible(answer) && headers().isNotEmpty() }
        delay(400)
        instrumentation.uiAutomation.clearCache()
        screenshot(stage)
        check(visible(answer) && headers().isNotEmpty())
        check((markers + listOf("<think>", "</think>")).none { visible(it) }) { "Uncollapsed or leaked content at $stage" }
    }

    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo?) {
            node ?: return
            if (node.isVisibleToUser) add(node)
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        visit(instrumentation.uiAutomation.rootInActiveWindow)
    }

    private fun visible(value: String) = nodes().any {
        it.text?.contains(value) == true || it.contentDescription?.contains(value) == true
    }

    private fun headers() = nodes().filter { it.text?.contains("思考了") == true }

    private fun click(node: AccessibilityNodeInfo?): Boolean {
        var action = node ?: return false
        while (!action.isClickable) action = action.parent ?: return false
        return action.isEnabled && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun await(label: String, condition: suspend () -> Boolean) {
        withTimeoutOrNull(20_000) {
            while (!condition()) {
                delay(150)
                instrumentation.uiAutomation.clearCache()
            }
        } ?: error("Timeout waiting for $label")
    }

    private fun screenshot(stage: String) {
        val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir(null), "reasoning-$stage.png").outputStream().use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            frame.recycle()
        }
    }
}
