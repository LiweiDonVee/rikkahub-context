package me.rerere.rikkahub.ui.mediacreation

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MediaCreationStatus
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.service.ChatService
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/** Disposable Chinese-locale Android 15 AVD. Pre-grant READ_MEDIA_IMAGES and READ_MEDIA_VIDEO. */
@RunWith(AndroidJUnit4::class)
class ChatMediaUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val settings = koin.get<SettingsStore>()
    private val chats = koin.get<ConversationRepository>()
    private val media = koin.get<MediaCreationRepository>()
    private val id = Uuid.random()
    private val chat = Model(modelId = "fixture-chat", displayName = "Studio Chat")
    private val image = Model(modelId = "fixture-image", displayName = "Studio Draw", type = ModelType.IMAGE)
    private val video = MediaGenerationModel("google/veo-3.1", MediaKind.VIDEO, "Studio Motion")
    private val assistant = Assistant(
        name = "Studio", chatModelId = chat.id, streamOutput = false, localTools = emptyList(),
    )
    private val history = "History-only marker"
    private val title = "Studio test"
    private val imagePrompt = "Draw a blue square"
    private val videoPrompt = "Animate the test pattern"

    @Test
    fun explicitImagesRetryAfterUnsupportedChat() = fixture(rejectImageChat = true) { server ->
        open().use {
            await("ordinary chat") { visible(history) }
            val initial = saved().currentMessages.single()
            suspend fun configuredImage() = settings.awaitLoaded().providers.flatMap { it.models }.single { it.id == image.id }
            val original = configuredImage()
            assertEquals(ImageGenerationRoute.CHAT, original.mediaImageRoute)
            select(image.displayName)
            send(imagePrompt)
            val retry = context.getString(R.string.media_retry_images)
            await("manual Images retry offered") {
                visible(retry) && media.getRecordsOfSession(id).singleOrNull()?.status == MediaCreationStatus.FAILED
            }
            val prefix = saved().currentMessages
            assertEquals(2, prefix.size)
            assertEquals(initial.id, prefix.first().id)
            assertEquals(MessageRole.USER, prefix.last().role)
            check(prefix.last().toText() == imagePrompt)
            screenshot("unsupported-chat")
            val chatRoute = "POST /v1/chat/completions"
            val imagesRoute = "POST /v1/images/generations"
            assertEquals(listOf(chatRoute), server.routes())
            val raw = server.requests.single().body
            val body = Json.parseToJsonElement(raw).jsonObject
            assertEquals(JsonPrimitive(image.modelId), body["model"])
            val user = body.getValue("messages").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("user"), user["role"])
            check(imagePrompt in user.getValue("content").toString() && history !in raw)
            click(retry)

            suspend fun verifyReplies(count: Int): UIMessage {
                await("persisted image version $count") {
                    val chat = saved()
                    chat.messageNodes.last().messages.size == count && chat.currentMessages.size == 3 &&
                        visible("chat_media_image") && !visible(retry)
                }
                val result = saved()
                assertEquals(3, result.messageNodes.size)
                assertEquals(prefix.map { it.id }, result.messageNodes.take(2).map { it.messages.single().id })
                check(result.currentMessages[1].toText() == imagePrompt)
                val reply = result.currentMessages.last()
                assertEquals(MessageRole.ASSISTANT, reply.role)
                assertEquals(prefix.last().id, reply.mediaGeneration?.promptId)
                val uri = Uri.parse(reply.parts.filterIsInstance<UIMessagePart.Image>().single().url)
                assertArrayEquals(server.png, File(checkNotNull(uri.path)).readBytes())
                assertEquals(listOf(chatRoute) + List(count) { imagesRoute }, server.routes())
                server.requests.drop(1).forEach { request ->
                    val json = Json.parseToJsonElement(request.body).jsonObject
                    assertEquals(JsonPrimitive(image.modelId), json["model"])
                    check(json["prompt"] == JsonPrimitive(imagePrompt) && "messages" !in json && history !in request.body)
                }
                check(original == configuredImage())
                return reply
            }

            val reply = verifyReplies(1)
            screenshot("manual-images-retry")
            // The two user messages also have regenerate buttons. Only use the one below the output.
            await("regenerate assistant image") {
                val reference = label("chat_media_reference") ?: return@await false
                val bounds = android.graphics.Rect().also { reference.getBoundsInScreen(it) }
                var action = find { node ->
                    node.contentDescription?.toString() == context.getString(R.string.regenerate) &&
                        android.graphics.Rect().also { node.getBoundsInScreen(it) }.centerY() > bounds.centerY()
                } ?: return@await false
                while (!action.isClickable) action = action.parent ?: return@await false
                action.isEnabled && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            val regenerated = verifyReplies(2)
            check(reply.id != regenerated.id)
            assertEquals(listOf(reply.id, regenerated.id), saved().messageNodes.last().messages.map { it.id })
            screenshot("images-regenerated")
            Log.i("ChatMediaUi", "chat=405 autoRetry=0 manualImages=1 regenerateImages=1 userNodes=unchanged preference=CHAT")
        }
    }

    @Test
    fun rawChatMediaImportPreviewAndSend() = fixture(customQuality = true) { server ->
        open().use {
            await("ordinary chat") { visible(history) }
            val initial = saved().currentMessages
            select(image.displayName)
            val prompt = "Raw media sample"
            val raw = """{"model":"ignored","prompt":"Raw media sample","quality":"high","n":1}"""
            click("媒体请求 JSON")
            click("导入原始请求")
            await("single media JSON editor") {
                var editors = 0
                find { it.isEditable && ++editors > 1 }
                visible("预览导入") && editors == 1
            }
            enter(raw)
            await("imported request in editor") { find { it.isEditable && it.text?.toString() == raw } != null }
            click("预览导入")
            await("review media import") { visible("应用到草稿") }
            check(server.requests.isEmpty() && media.getRecordsOfSession(id).isEmpty())
            click("应用到草稿")
            fun draftReady() = visible("chat_media_back") && !visible("关闭媒体请求") &&
                find { it.isEditable && it.text?.toString() == prompt } != null && sendEnabled()
            await("imported prompt in chat composer") { draftReady() }
            click("媒体请求 JSON")
            fun previewField() = find { node ->
                val text = node.text?.toString().orEmpty()
                text.trimStart().startsWith("{") && prompt in text &&
                    node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }
            await("read-only media request") { visible("查看请求") && previewField() != null }
            val preview = Json.parseToJsonElement(checkNotNull(previewField()).text.toString()).jsonObject
            assertEquals(JsonPrimitive(image.modelId), preview["model"])
            assertEquals(JsonPrimitive(prompt), preview["prompt"])
            assertEquals(JsonPrimitive("high"), preview["quality"])
            click("结构视图")
            click("Request")
            await("expanded media parameters") { visible("quality") }
            screenshot("raw-chat-media", prefix = "")
            click("关闭媒体请求")
            await("unchanged draft after closing preview") { draftReady() }
            assertEquals(initial, saved().currentMessages)
            check(server.requests.isEmpty() && media.getRecordsOfSession(id).isEmpty())

            click(context.getString(R.string.send))
            verifyOutput(1, prompt, server.png)
            assertEquals(listOf("POST /v1/images/generations"), server.routes())
            server.verifyPrompt("/v1/images/generations", image.modelId, prompt, history)
            assertEquals(preview, Json.parseToJsonElement(server.requests.single().body).jsonObject)
            Log.i("ChatMediaUi", "rawMedia importRequests=0 previewRequests=0 quality=high selectedModel=true jsonMatched=true generated=1")
        }
    }

    @Test
    fun imageParametersGenerationAndEdit() = fixture(customQuality = true) { server ->
        open().use {
            await("ordinary chat") { visible(history) }
            select(image.displayName)
            val params = context.getString(R.string.media_creation_page_params)
            click(params)
            await("default image settings") { visible("沿用服务默认") }
            click("高")
            await("unsaved quality") { visible("高质量") }
            screenshot("quality")
            click(context.getString(R.string.cancel))
            await("cancelled image settings") { visible("chat_media_back") }
            click(params)
            await("unchanged image settings") { visible("沿用服务默认") }
            click("高")
            click("输出")
            click("WebP")
            enter("80")
            await("compression selected") { visible("高质量 · WebP · 压缩 80") }
            screenshot("parameters")
            click(context.getString(R.string.common_save))
            await("saved image settings") { visible("chat_media_back") }
            check(server.requests.isEmpty() && media.getRecordsOfSession(id).isEmpty())
            assertEquals(1, saved().currentMessages.size)
            send(imagePrompt)
            verifyOutput(1, imagePrompt, server.png)
            server.verifyPrompt("/v1/images/generations", image.modelId, imagePrompt, history)
            val raw = server.requests.single().body
            val json = Json.parseToJsonElement(raw).jsonObject
            check("temperature" !in json && "n" !in json)
            val expected = mapOf(
                "quality" to JsonPrimitive("high"),
                "output_format" to JsonPrimitive("webp"),
                "output_compression" to JsonPrimitive(80),
            )
            expected.forEach { (key, value) ->
                assertEquals(value, json[key])
                assertEquals(1, Regex("\"$key\"\\s*:").findAll(raw).count())
            }
            click(context.getString(R.string.media_creation_page_use_as_reference))
            await("generated reference ready") { visible("chat_media_back") && sendEnabled() }
            val edit = "Draw a frame"
            send(edit)
            verifyOutput(3, edit, server.png)
            assertEquals(listOf("POST /v1/images/generations", "POST /v1/images/edits"), server.routes())
            val multipart = server.requests.last().body
            check(edit in multipart && image.modelId in multipart && history !in multipart && imagePrompt !in multipart)
            check(server.png.toString(Charsets.ISO_8859_1) in multipart)
            assertEquals(1, Regex("filename=").findAll(multipart).count())
            expected.forEach { (key, value) ->
                val part = multipart.split("name=\"$key\"")
                assertEquals(key, 2, part.size)
                assertEquals(value.content, part.last().substringAfter("\r\n\r\n").substringBefore("\r\n"))
            }
            click(params)
            click("高级")
            click("精简请求")
            await("optional controls hidden") { !visible("复杂度") && visible("image[]") }
            screenshot("minimal")
            click(context.getString(R.string.common_save))
            await("minimal request selected") { visible("chat_media_back") }
            val minimal = "Draw a line"
            send(minimal)
            verifyOutput(5, minimal, server.png)
            assertEquals(3, server.requests.size)
            val last = Json.parseToJsonElement(server.requests.last().body).jsonObject
            assertEquals(setOf("prompt", "model"), last.keys)
            assertEquals(JsonPrimitive(minimal), last["prompt"])
            Log.i("ChatMediaUi", "cancel=unchanged saveRequests=0 quality=high format=webp compression=80 JSON+multipart=once minimal=model+prompt")
        }
    }

    @Test
    fun imageVideoAndReturnToChat() = fixture { server ->
        open().use {
            await("ordinary chat") { visible(history) && visible("chat_media_picker") }
            click("chat_media_picker")
            await("saved video model") { visible(video.displayName) }
            screenshot("models")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("dismissed picker") { visible("chat_media_picker") && !visible("chat_media_back") }
            select(image.displayName)
            click("chat_media_back")
            await("cancelled selection") { visible("chat_media_picker") && !visible("chat_media_back") }
            select(image.displayName)
            assertEquals(emptyList<String>(), server.routes())
            assertEquals(1, saved().currentMessages.size)
            send(imagePrompt)
            verifyOutput(1, imagePrompt, server.png)
            server.verifyPrompt("/v1/images/generations", image.modelId, imagePrompt, history)
            screenshot("image")
            select(video.displayName)
            assertEquals(listOf("POST /v1/images/generations"), server.routes())
            send(videoPrompt)
            verifyOutput(3, videoPrompt, server.mp4, isVideo = true)
            server.verifyPrompt("/v1/videos", video.modelId, videoPrompt, history, imagePrompt)
            screenshot("video")
            await("video in chat") { visible("chat_media_video") }
            val chatWindow = checkNotNull(label("chat_media_video")).windowId
            click("chat_media_video")
            await("in-app player with test pattern") {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
                root.windowId != chatWindow && visible(context.getString(R.string.cancel)) &&
                    !visible(context.getString(R.string.video_player_open_with)) && testPatternVisible()
            }
            screenshot("player")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("returned from player") { label("chat_media_video")?.windowId == chatWindow }
            click("chat_media_back")
            await("restored text composer") { visible(context.getString(R.string.chat_media_picker)) && !visible(context.getString(R.string.chat_media_back)) }
        }
        val before = saved().currentMessages
        open().use {
            await("reopened chat") { visible(title) && visible(context.getString(R.string.chat_media_picker)) && visible("chat_media_video") }
            val reopened = saved().currentMessages
            assertEquals(before.map { it.id }, reopened.map { it.id })
            checkFile(reopened[2], server.png, false, imagePrompt)
            checkFile(reopened[4], server.mp4, true, videoPrompt)
            screenshot("reopened")
            val next = "Describe the pattern"
            send(next)
            await("ordinary chat reply") {
                visible("Pattern received") && saved().currentMessages.last().toText() == "Pattern received"
            }
            val last = server.requests.last().body
            assertEquals(chat.modelId, Json.parseToJsonElement(last).jsonObject.getValue("model").jsonPrimitive.content)
            check(next in last && history in last)
            assertEquals(7, saved().currentMessages.size)
            assertEquals(
                listOf(
                    "POST /v1/images/generations", "POST /v1/videos", "GET /v1/videos/clip",
                    "GET /v1/clip.mp4", "POST /v1/chat/completions",
                ),
                server.routes(),
            )
            screenshot("chat")
            Log.i("ChatMediaUi", "cancel=0 chatModel=unchanged reopened=PNG+MP4 messages=7 routes=${server.routes()}")
        }
    }

    @Test
    fun referenceAfterRemovingMediaRecord() = fixture { server ->
        open().use {
            await("ordinary chat") { visible(history) }
            select(image.displayName)
            send(imagePrompt)
            verifyOutput(1, imagePrompt, server.png)
            val record = media.getRecordsOfSession(id).single()
            val output = media.resolve(record.outputs.single().path)
            val reply = saved().currentMessages[2]
            val uri = Uri.parse(reply.parts.filterIsInstance<UIMessagePart.Image>().single().url)
            val original = File(checkNotNull(uri.path))
            media.deleteRecord(record)
            check(media.getRecordsOfSession(id).isEmpty() && !output.exists())
            assertArrayEquals(server.png, original.readBytes())
            click(context.getString(R.string.media_creation_page_use_as_reference))
            await("reference in draft") {
                visible("chat_media_back") && sendEnabled()
            }
            screenshot("reference")
            assertEquals(listOf("POST /v1/images/generations"), server.routes())
            assertEquals(3, saved().currentMessages.size)
            val edit = "Add a silver border"
            send(edit)
            verifyOutput(3, edit, server.png)
            assertEquals(listOf("POST /v1/images/generations", "POST /v1/images/edits"), server.routes())
            val body = server.requests.last().body
            check(edit in body && image.modelId in body && history !in body && imagePrompt !in body)
            assertEquals(1, Regex("filename=").findAll(body).count())
            check(server.png.toString(Charsets.ISO_8859_1) in body)
            val reference = media.getRecordsOfSession(id).single().inputs.single()
            assertArrayEquals(server.png, media.resolve(reference.path).readBytes())
            assertEquals(reply.id, saved().currentMessages[2].id)
            assertArrayEquals(server.png, original.readBytes())
            Log.i("ChatMediaUi", "recordDeleted=true chatPNG=retained referenceRequests=0 editPNG=matched")
        }
    }

    @Test
    fun albumCancelAndSendSelectedImage() = fixture { server ->
        val album = "Studio-${id.toString().take(8)}"
        val red = "coral.png"
        val green = "forest.png"
        val selected = png(Color.GREEN)
        val rows = mutableListOf<Uri>()
        val resolver = context.contentResolver
        fun insert(folder: String, name: String, bytes: ByteArray) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$folder/")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
            rows += uri
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
        }
        try {
            insert(album, red, png(Color.RED))
            insert(album, green, selected)
            insert("Other/$album", green, png(Color.YELLOW))
            open().use {
                await("ordinary chat") { visible(history) }
                select(image.displayName)
                openAlbum()
                click(red)
                await("selected for cancellation") { visible("已选 1") }
                click("取消")
                await("return after album cancellation") { visible("chat_media_picker") }
                openAlbum()
                click("全部相册")
                await("two same-named albums distinguished by path") {
                    visible("Pictures/$album") && visible("Pictures/Other/$album")
                }
                click("Pictures/$album")
                await("two images in album") { visible(red) && visible(green) }
                click("最新优先")
                await("sort direction") { visible("最早优先") }
                enter("1999-01-01")
                await("date filter") { visible("没有匹配的项目") }
                enter("forest")
                await("filename filter") { !visible(red) && visible(green) }
                click(green)
                await("one selected") { visible("已选 1") }
                screenshot("album")
                click("完成")
                await("attachment composer") { visible("chat_media_picker") && sendEnabled() }
                screenshot("attached")
                assertEquals(emptyList<String>(), server.routes())
                send(imagePrompt)
                verifyOutput(1, imagePrompt, server.png)
                assertEquals(listOf("POST /v1/images/edits"), server.routes())
                val body = server.requests.single().body
                check(history !in body && imagePrompt in body && image.modelId in body)
                assertEquals(1, Regex("filename=").findAll(body).count())
                check(selected.toString(Charsets.ISO_8859_1) in body)
                val input = media.getRecordsOfSession(id).single().inputs.single()
                assertArrayEquals(selected, media.resolve(input.path).readBytes())
                screenshot("edit")
                Log.i("ChatMediaUi", "album=filtered cancelled=0 selected=1 originalPNG=matched edits=1")
            }
        } finally {
            val deleted = rows.sumOf { resolver.delete(it, null, null) }
            assertEquals(rows.size, deleted)
        }
    }

    private fun fixture(rejectImageChat: Boolean = false, customQuality: Boolean = false, test: suspend (ChatMediaServer) -> Unit) = runBlocking<Unit> {
        val original = settings.awaitLoaded()
        val mp4 = instrumentation.context.assets.open("chat-media-fixture.mp4").use { it.readBytes() }
        ChatMediaServer(png(Color.BLUE), mp4, rejectImageChat).use { server ->
            val selectedImage = when {
                rejectImageChat -> image.copy(type = ModelType.CHAT, mediaImageRoute = ImageGenerationRoute.CHAT)
                customQuality -> image.copy(
                    customBodies = listOf(
                        me.rerere.ai.provider.CustomBody("quality", JsonPrimitive("low")),
                        me.rerere.ai.provider.CustomBody("temperature", JsonPrimitive(1)),
                    ),
                )
                else -> image
            }
            val unified = ProviderSetting.OpenAI(
                name = "Studio Unified", baseUrl = server.url, apiKey = "fixture", models = listOf(chat, selectedImage),
            )
            val dedicated = MediaGenerationProviderSetting.OpenRouter(
                name = "Studio Video", baseUrl = server.url, apiKey = "fixture", models = listOf(video),
            )
            try {
                settings.update {
                    it.copy(
                        providers = listOf(unified) + it.providers,
                        mediaGenerationProviders = listOf(dedicated) + it.mediaGenerationProviders,
                        assistants = it.assistants + assistant, assistantId = assistant.id,
                        enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false,
                    )
                }
                val seed = Conversation.ofId(
                    id, assistantId = assistant.id, messages = listOf(MessageNode.of(UIMessage.user(history))),
                ).copy(title = title, config = ConversationConfig(chatModelId = chat.id))
                chats.insertConversation(seed)
                test(server)
                assertEquals(original.chatModelId, settings.awaitLoaded().chatModelId)
            } catch (failure: Throwable) {
                Log.e("ChatMediaUi", "routes=${server.routes()} records=${media.getRecordsOfSession(id).map { it.status to it.error }}")
                runCatching { screenshot("failure") }
                throw failure
            } finally {
                try {
                    koin.get<ChatService>().deleteConversation(id)
                    media.deleteSession(id)
                } finally {
                    settings.update {
                        it.copy(
                            providers = it.providers.filterNot { provider -> provider.id == unified.id },
                            mediaGenerationProviders = it.mediaGenerationProviders.filterNot { provider -> provider.id == dedicated.id },
                            assistants = it.assistants.filterNot { item -> item.id == assistant.id },
                            assistantId = original.assistantId, chatModelId = original.chatModelId,
                            enableAutoTitle = original.enableAutoTitle, enableSuggestion = original.enableSuggestion,
                            enableAutoCompress = original.enableAutoCompress,
                        )
                    }
                }
            }
        }
    }

    private fun open() = ActivityScenario.launch<RouteActivity>(conversationIntent(context, id.toString()))

    private suspend fun saved(): Conversation {
        val current = checkNotNull(chats.getConversationById(id))
        val state = settings.awaitLoaded()
        assertEquals(chat.id, current.config?.chatModelId)
        assertEquals(chat.id, state.getChatModelOf(current)?.id)
        assertEquals(chat.id, state.assistants.single { it.id == assistant.id }.chatModelId)
        assertEquals(history, current.currentMessages.first().toText())
        return current
    }

    private suspend fun verifyOutput(index: Int, prompt: String, bytes: ByteArray, isVideo: Boolean = false) {
        await("persisted result for $prompt", 60_000) {
            val record = media.getRecordsOfSession(id).singleOrNull { it.prompt == prompt } ?: return@await false
            if (record.status.isActive) return@await false
            assertEquals(record.error, MediaCreationStatus.SUCCEEDED, record.status)
            saved().currentMessages.size >= index + 2
        }
        val messages = saved().currentMessages
        assertEquals(index + 2, messages.size)
        assertEquals(MessageRole.USER, messages[index].role)
        assertEquals(prompt, messages[index].parts.filterIsInstance<UIMessagePart.Text>().single().text)
        checkFile(messages[index + 1], bytes, isVideo, prompt)
    }

    private suspend fun checkFile(message: UIMessage, bytes: ByteArray, isVideo: Boolean, prompt: String) {
        assertEquals(MessageRole.ASSISTANT, message.role)
        val url = if (isVideo) message.parts.filterIsInstance<UIMessagePart.Video>().single().url
        else message.parts.filterIsInstance<UIMessagePart.Image>().single().url
        val uri = Uri.parse(url)
        assertEquals("file", uri.scheme)
        val file = File(checkNotNull(uri.path))
        val kind = if (isVideo) MediaKind.VIDEO else MediaKind.IMAGE
        val record = media.getRecordsOfSession(id).single { it.kind == kind && it.prompt == prompt }
        check(file.canonicalFile != media.resolve(record.outputs.single().path).canonicalFile)
        assertArrayEquals(bytes, file.readBytes())
    }

    private suspend fun openAlbum() {
        val height = context.resources.displayMetrics.heightPixels
        await("attachment menu") {
            val more = context.getString(R.string.more_options)
            var action = find {
                it.contentDescription?.toString() == more &&
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.centerY() > height / 2
            } ?: return@await false
            while (!action.isClickable) action = action.parent ?: return@await false
            action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        click(context.getString(R.string.photo))
        click("本机相册")
        await("album") { visible("全部相册") }
    }

    private suspend fun select(name: String) {
        click("chat_media_picker")
        await("media picker") { visible(context.getString(R.string.media_creation_page_select_model)) }
        enter(name.dropLast(1))
        click(name)
        await("media composer for $name") { visible("chat_media_back") }
    }

    private fun sendEnabled(): Boolean {
        var button = label(context.getString(R.string.send)) ?: return false
        while (!button.isClickable) button = button.parent ?: return false
        return button.isEnabled
    }

    private suspend fun send(prompt: String) {
        enter(prompt)
        click(context.getString(R.string.send))
    }

    // The fixture's testsrc2 has saturated vertical bars. A blank player or a spinner cannot pass.
    private fun testPatternVisible(): Boolean {
        val frame = instrumentation.uiAutomation.takeScreenshot() ?: return false
        val pixels = if (frame.config == Bitmap.Config.HARDWARE) checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false)) else frame
        try {
            return (1..19).count { index ->
                val pixel = pixels.getPixel(pixels.width * index / 20, pixels.height / 2)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                maxOf(r, g, b) - minOf(r, g, b) > 100
            } >= 6
        } finally {
            if (pixels !== frame) pixels.recycle()
            frame.recycle()
        }
    }

    private suspend fun screenshot(name: String, prefix: String = "chat-media-") {
        delay(500)
        val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.getExternalFilesDir(null), "$prefix$name.png").outputStream().use {
            frame.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        frame.recycle()
    }

    private suspend fun await(description: String, timeout: Long = 24_000, condition: suspend () -> Boolean) {
        withTimeoutOrNull(timeout) {
            while (!condition()) {
                delay(150)
                if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            }
        } ?: run {
            screenshot("timeout")
            error("Timed out waiting for $description")
        }
        instrumentation.waitForIdleSync()
    }

    private fun find(
        node: AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isVisibleToUser && predicate(node)) return node
        repeat(node.childCount) { find(node.getChild(it), predicate)?.let { child -> return child } }
        return null
    }

    private fun label(value: String) = find {
        it.viewIdResourceName == value || (!it.isEditable && it.text?.toString() == value) ||
            it.contentDescription?.toString() == value
    }

    private fun visible(value: String) = label(value) != null

    private suspend fun click(value: String) {
        await("click $value") {
            var node = label(value) ?: return@await false
            while (!node.isClickable) node = node.parent ?: return@await false
            node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private suspend fun enter(value: String) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        await("editable field") {
            find { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }
    }

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }
}

private class ChatMediaServer(val png: ByteArray, val mp4: ByteArray, private val rejectImageChat: Boolean) : Closeable {
    data class Request(val route: String, val body: String)
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}/v1"
    val requests = CopyOnWriteArrayList<Request>()
    fun routes() = requests.map { it.route }

    fun verifyPrompt(path: String, model: String, prompt: String, vararg excluded: String) {
        val request = requests.single { it.route == "POST $path" }
        val json = Json.parseToJsonElement(request.body).jsonObject
        assertEquals(model, json.getValue("model").jsonPrimitive.content)
        assertEquals(prompt, json.getValue("prompt").jsonPrimitive.content)
        check(excluded.none { it in request.body })
        check(json.keys.none { it in setOf("messages", "input", "input_references", "frame_images", "image") })
        check("base64," !in request.body)
    }

    private val worker = thread(name = "chat-media-loopback", isDaemon = true) {
        try {
            while (!socket.isClosed) socket.accept().use { client ->
                client.soTimeout = 10_000
                val input = client.source().buffer()
                val route = input.readUtf8LineStrict().substringBeforeLast(" HTTP/")
                val headers = generateSequence { input.readUtf8LineStrict() }.takeWhile { it.isNotEmpty() }.toList()
                val size = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                    ?.substringAfter(':')?.trim()?.toLong() ?: 0L
                val charset = if (route.endsWith("/edits")) Charsets.ISO_8859_1 else Charsets.UTF_8
                requests += Request(route, input.readString(size, charset))
                if (rejectImageChat && route == "POST /v1/chat/completions") {
                    val error = """{"error":{"code":"unsupported_endpoint","message":"Unsupported endpoint"}}"""
                    client.getOutputStream().apply {
                        write("HTTP/1.1 405 Method Not Allowed\r\nContent-Type: application/json\r\n".toByteArray())
                        write("Content-Length: ${error.length}\r\nConnection: close\r\n\r\n$error".toByteArray())
                        flush()
                    }
                    return@use
                }
                val reply = when (route) {
                    "POST /v1/images/generations", "POST /v1/images/edits" ->
                        """{"data":[{"b64_json":"${Base64.encodeToString(png, Base64.NO_WRAP)}"}]}"""
                    "POST /v1/videos" -> """{"id":"clip","status":"pending"}"""
                    "GET /v1/videos/clip" -> """{"id":"clip","status":"completed","unsigned_urls":["$url/clip.mp4"]}"""
                    "GET /v1/clip.mp4" -> null
                    "POST /v1/chat/completions" -> """{"id":"chat","model":"fixture-chat","object":"chat.completion",
                        "created":1,"choices":[{"index":0,"message":{"role":"assistant","content":"Pattern received"},"finish_reason":"stop"}]}"""
                    else -> """{"error":{"message":"Unexpected fixture route"}}"""
                }
                val bytes = reply?.toByteArray() ?: mp4
                val type = if (reply == null) "video/mp4" else "application/json"
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes)
                    flush()
                }
            }
        } catch (e: SocketException) {
            if (!socket.isClosed) throw e
        }
    }

    override fun close() {
        socket.close()
        worker.join(2_000)
    }
}
