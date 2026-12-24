package me.rerere.rikkahub.ui.mediacreation

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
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
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.MediaCreationDAO
import me.rerere.rikkahub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkahub.data.model.MediaCreationAsset
import me.rerere.rikkahub.data.model.MediaModelCatalog
import me.rerere.rikkahub.data.model.MediaCreationStatus
import me.rerere.rikkahub.data.model.MediaCreationDraft
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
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

@RunWith(AndroidJUnit4::class)
class MediaModelDiscoveryUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val store = koin.get<SettingsStore>()
    private val repository = koin.get<MediaCreationRepository>()
    private val sessionId = Uuid.random()
    private val providerName = "Fixture-" + sessionId.toString().take(8)

    // The shortcut reuses any empty session. Use the notification route to target only our row.
    private fun open() = ActivityScenario.launch<RouteActivity>(
        Intent(context, RouteActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("mediaSessionId", sessionId.toString()),
    )

    @Test
    fun largeImageGenerationPreviewSaveAndReopen() = runBlocking<Unit> {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        WidePng(context.cacheDir).use { png ->
            val digest = png.hash.joinToString("") { "%02x".format(it) }
            android.util.Log.i("WidePngTest", "maxHeap=${Runtime.getRuntime().maxMemory()} source=9600x5600 bytes=${png.size} sha256=$digest")
            ImageServer(png).use { server ->
                val model = Model(modelId = "relay-x", displayName = "Wide Studio", type = ModelType.IMAGE)
                val provider = ProviderSetting.OpenAI(
                    name = providerName, baseUrl = server.baseUrl, apiKey = "synthetic-key", models = listOf(model),
                )
                val now = System.currentTimeMillis()
                val draft = MediaCreationDraft(prompt = "Draw four vertical bars")
                koin.get<MediaCreationDAO>().insertSession(
                    MediaCreationSessionEntity(sessionId.toString(), providerName, Json.encodeToString(draft), now, now),
                )
                val preview by lazy { context.getString(R.string.media_creation_page_open_image) }
                val save by lazy { context.getString(R.string.media_creation_page_save_to_gallery) }
                try {
                    store.update { it.copy(providers = listOf(provider) + it.providers) }
                    val saved = open().use {
                        await("wide model") { visible(model.displayName) && visible(draft.prompt) }
                        click(context.getString(R.string.media_creation_page_generate))
                        await("large PNG result", 180_000) {
                            val record = repository.getRecordsOfSession(sessionId).singleOrNull()
                            record != null && !record.status.isActive
                        }
                        val record = repository.getRecordsOfSession(sessionId).single()
                        if (record.status != MediaCreationStatus.SUCCEEDED) {
                            screenshot("large-failed")
                            error("Large PNG ${record.status}: ${record.error?.take(240)}")
                        }
                        val output = record.outputs.single()
                        val file = repository.resolve(output.path)
                        assertEquals(png.size, file.length())
                        png.verify(file.inputStream())
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, bounds)
                        assertEquals(png.width, bounds.outWidth)
                        assertEquals(png.height, bounds.outHeight)
                        check(output.width == png.width && output.height == png.height)
                        android.util.Log.i("WidePngTest", "record=original sha256=$digest")
                        await("wide preview tile") { visible(preview) && visible(save) }
                        screenshot("large-result")
                        val window = checkNotNull(label(preview)).windowId
                        click(preview)
                        await("wide image dialog", 30_000) {
                            val active = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
                            active.windowId != window && barsVisible()
                        }
                        screenshot("large-preview")
                        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                        await("back to output") { visible(save) }
                        val before = galleryRows(0L)
                        click(save)
                        await("original in gallery", 30_000) {
                            (galleryRows(png.size) - before).isNotEmpty()
                        }
                        val row = (galleryRows(png.size) - before).single()
                        val resolver = context.contentResolver
                        png.verify(checkNotNull(resolver.openInputStream(row)))
                        assertEquals(1, resolver.delete(row, null, null))
                        check(row !in galleryRows(0L))
                        record
                    }
                    open().use {
                        await("reopened wide image") { visible(preview) && visible(save) }
                        screenshot("large-reopen")
                        assertEquals(saved, repository.getRecordsOfSession(sessionId).single())
                        png.verify(repository.resolve(saved.outputs.single().path).inputStream())
                        assertEquals(listOf("POST /fixture/v1/images/generations HTTP/1.1"), server.requests.map { it.line })
                        val request = Json.parseToJsonElement(server.requests.single().body).jsonObject
                        assertEquals(model.modelId, request.getValue("model").jsonPrimitive.content)
                        assertEquals(draft.prompt, request.getValue("prompt").jsonPrimitive.content)
                        android.util.Log.i("WidePngTest", "output=gallery=reopened=$digest preview=bars galleryDeleted=true posts=1")
                    }
                } finally {
                    store.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id }) }
                    repository.deleteSession(sessionId)
                }
            }
        }
    }

    private fun barsVisible(): Boolean {
        val frame = instrumentation.uiAutomation.takeScreenshot() ?: return false
        try {
            val pixels = if (frame.config == Bitmap.Config.HARDWARE) checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false)) else frame
            try {
                return (0..3).all { index ->
                    val shade = android.graphics.Color.red(pixels.getPixel(pixels.width * (2 * index + 1) / 8, pixels.height / 2))
                    if (index % 2 == 0) shade < 45 else shade > 210
                }
            } finally {
                if (pixels !== frame) pixels.recycle()
            }
        } finally {
            frame.recycle()
        }
    }

    @android.annotation.TargetApi(30)
    private fun galleryRows(size: Long, extension: String = "png"): Set<android.net.Uri> {
        val collection = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val rows = mutableSetOf<android.net.Uri>()
        context.contentResolver.query(
            collection, arrayOf("_id"),
            "owner_package_name = ? AND _display_name LIKE ? AND relative_path = ? AND _size >= ?",
            arrayOf(context.packageName, "RikkaHub_%.$extension", "Pictures/", size.toString()), null,
        )!!.use { cursor ->
            while (cursor.moveToNext()) rows.add(android.content.ContentUris.withAppendedId(collection, cursor.getLong(0)))
        }
        return rows
    }

    @Test
    fun gatewayStatusAndProviderCodesStayDistinctUntilManualUrlRetry() = runBlocking<Unit> {
        ImageServer().use { server ->
            val model = Model(modelId = "status-test", displayName = "Status Studio", type = ModelType.IMAGE)
            val provider = ProviderSetting.OpenAI(
                name = providerName, baseUrl = server.baseUrl, apiKey = "synthetic-key", models = listOf(model),
            )
            val now = System.currentTimeMillis()
            val draft = MediaCreationDraft(prompt = "Draw a mountain")
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Studio", Json.encodeToString(draft), now, now),
            )
            try {
                store.update { it.copy(providers = listOf(provider) + it.providers) }
                open().use {
                    await("image provider") { visible(model.displayName) && visible(draft.prompt) }
                    val retry = context.getString(R.string.media_creation_page_retry)
                    click(context.getString(R.string.media_creation_page_generate))
                    val expected = listOf("HTTP 502", "HTTP 200 / provider 502", "HTTP 200 / read/decode", "HTTP 502")
                    expected.forEachIndexed { i, source ->
                        await("error from $source") {
                            val record = repository.getRecordsOfSession(sessionId).singleOrNull()
                            record?.status == MediaCreationStatus.FAILED && record.error.orEmpty().startsWith(source) &&
                                visible(record.error.orEmpty()) && visible(retry)
                        }
                        val error = repository.getRecordsOfSession(sessionId).single().error.orEmpty()
                        check("synthetic-key" !in error && draft.prompt !in error)
                        check(("回复过大" in error) == (source == "HTTP 502"))
                        screenshot("http-$i")
                        assertEquals(i + 1, server.requests.size)
                        val retryUrl = context.getString(R.string.media_image_retry_url)
                        if (i == 2) check(!visible(retryUrl))
                        if (i == 0 || i == 3) check(visible(retryUrl))
                        click(if (i == 3) retryUrl else retry)
                    }
                    await("explicit URL retry") {
                        repository.getRecordsOfSession(sessionId).singleOrNull()?.status == MediaCreationStatus.SUCCEEDED &&
                            visible(context.getString(R.string.media_creation_page_save_to_gallery))
                    }
                    val record = repository.getRecordsOfSession(sessionId).single()
                    check(server.second.contentEquals(repository.resolve(record.outputs.single().path).readBytes()))
                    val posts = server.requests.filter { it.line.startsWith("POST ") }
                    assertEquals(5, posts.size)
                    check(posts.take(4).none { "response_format" in it.body })
                    check(store.settingsFlow.value.providers.single { it.id == provider.id } == provider)
                    assertEquals(1, server.requests.count { it.line.startsWith("GET ") })
                    screenshot("url-retry")
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun chatMirrorsAndExpiredLinksKeepTheUsableImage() = runBlocking<Unit> {
        ImageServer().use { server ->
            val model = Model(
                modelId = "partial-chat", displayName = "Canvas Chat",
                outputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            )
            val provider = ProviderSetting.OpenAI(
                name = providerName, baseUrl = server.baseUrl, apiKey = "synthetic-key", models = listOf(model),
            )
            val now = System.currentTimeMillis()
            val draft = MediaCreationDraft(prompt = "Gradient")
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Studio", Json.encodeToString(draft), now, now),
            )
            try {
                store.update { it.copy(providers = listOf(provider) + it.providers) }
                open().use {
                    await("chat image provider") { visible(model.displayName) && visible(draft.prompt) }
                    click(context.getString(R.string.media_creation_page_generate))
                    await("partial response", 20_000) {
                        repository.getRecordsOfSession(sessionId).singleOrNull()?.status?.isActive == false
                    }
                    val record = repository.getRecordsOfSession(sessionId).single()
                    screenshot("partial")
                    assertEquals(MediaCreationStatus.SUCCEEDED, record.status)
                    check(server.first.contentEquals(repository.resolve(record.outputs.single().path).readBytes()))
                    val warning = checkNotNull(record.error)
                    check("expired" !in warning && "synthetic-key" !in warning)
                    await("show both partial failure and export") {
                        visible(warning) && visible(context.getString(R.string.media_creation_page_save_to_gallery))
                    }
                    assertEquals(1, server.requests.count { it.line.startsWith("POST ") })
                    assertEquals(1, server.requests.count { "GET /fixture/v1/expired" in it.line })
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun mixedResultsKeepOriginalFormatAndUseSelectedImage() = runBlocking<Unit> {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        ImageServer().use { server ->
            val model = MediaGenerationModel("mixed-test", MediaKind.IMAGE, "Studio")
            val dedicated = MediaGenerationProviderSetting.OpenAI(
                name = providerName, apiKey = "synthetic-key", baseUrl = server.baseUrl, models = listOf(model),
            )
            val now = System.currentTimeMillis()
            val draft = MediaCreationDraft(modelId = model.id, prompt = "Color study", params = MediaCreationParams(count = 2))
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Media", Json.encodeToString(draft), now, now),
            )
            try {
                store.update { it.copy(mediaGenerationProviders = listOf(dedicated) + it.mediaGenerationProviders) }
                open().use {
                    await("dedicated image model") { visible(model.displayName) && visible(draft.prompt) }
                    click(context.getString(R.string.media_creation_page_generate))
                    await("mixed result response") {
                        repository.getRecordsOfSession(sessionId).singleOrNull()?.status?.isActive == false
                    }
                    val record = repository.getRecordsOfSession(sessionId).single()
                    assertEquals(MediaCreationStatus.SUCCEEDED, record.status)
                    assertEquals(listOf("image/png", "image/jpeg"), record.outputs.map { it.mimeType })
                    val files = record.outputs.map { repository.resolve(it.path) }
                    assertEquals(listOf("png", "jpg"), files.map { it.extension })
                    check(files[0].readBytes().contentEquals(server.first))
                    check(files[1].readBytes().contentEquals(server.second))
                    check(files[0].parentFile!!.listFiles()!!.none { it.name == ".incoming" || it.extension == "part" })
                    val second = context.getString(R.string.media_creation_page_select_output, 2, 2)
                    val first = context.getString(R.string.media_creation_page_select_output, 1, 2)
                    val original = context.getString(R.string.media_creation_page_open_image)
                    val save = context.getString(R.string.media_creation_page_save_to_gallery)
                    click(second)
                    await("actual second result") { visible("JPEG · 960×540") && !visible("PNG · 960×540") }
                    screenshot("mixed-results")
                    click(original)
                    await("selected full screen image") { visible("2 / 2") }
                    screenshot("mixed-preview")
                    val before = galleryRows(0, "jpg")
                    click(save)
                    await("publish original JPEG to gallery") {
                        (galleryRows(server.second.size.toLong(), "jpg") - before).isNotEmpty()
                    }
                    val row = (galleryRows(server.second.size.toLong(), "jpg") - before).single()
                    val resolver = context.contentResolver
                    assertEquals("image/jpeg", resolver.getType(row))
                    val bytes = checkNotNull(resolver.openInputStream(row)).use { it.readBytes() }
                    check(server.second.contentEquals(bytes))
                    assertEquals(1, resolver.delete(row, null, null))
                    // The card must follow a horizontal swipe as well as explicit thumbnail taps.
                    val screen = context.resources.displayMetrics
                    val y = screen.heightPixels / 2
                    val width = screen.widthPixels
                    instrumentation.uiAutomation.executeShellCommand("input swipe ${width / 5} $y ${width * 4 / 5} $y 300")
                        .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
                    await("swipe to first result") { visible("1 / 2") }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("card follows swiped result") { visible("PNG · 960×540") && visible(first) }
                    click(second)
                    await("second result again") { visible("JPEG · 960×540") }
                    click(context.getString(R.string.media_creation_page_use_as_reference))
                    await("add original JPEG as reference") { repository.getSession(sessionId)!!.draft.assets.size == 1 }
                    val reference = repository.resolve(repository.getSession(sessionId)!!.draft.assets.single().path)
                    check(server.second.contentEquals(reference.readBytes()))
                    assertEquals(listOf("POST /fixture/v1/images/generations HTTP/1.1",
                        "GET /fixture/v1/download?sig=1&alt=.png HTTP/1.1"), server.requests.map { it.line })
                    check(server.requests.last().headers.none { it.startsWith("Authorization:", true) })
                }
            } finally {
                store.update { settings ->
                    settings.copy(mediaGenerationProviders = settings.mediaGenerationProviders.filterNot { it.id == dedicated.id })
                }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun filteredCatalogAndParameterDraftsRespectCancel() = runBlocking<Unit> {
        ImageServer().use { server ->
            val alias = Model(modelId = "local-a", displayName = "Atelier", type = ModelType.IMAGE)
            val provider = ProviderSetting.OpenAI(
                name = "Lake Studio", baseUrl = server.baseUrl, apiKey = "synthetic-key", models = listOf(alias),
            )
            val other = ProviderSetting.OpenAI(
                name = "Cloud Lab", baseUrl = server.baseUrl,
                models = listOf(Model(modelId = "local-b", displayName = "Daylight", type = ModelType.IMAGE)),
            )
            val now = System.currentTimeMillis()
            val draft = MediaCreationDraft(params = MediaCreationParams(count = 2, resolution = "1536x1024"))
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Studio", Json.encodeToString(draft), now, now),
            )
            try {
                store.update { it.copy(providers = listOf(provider, other) + it.providers) }
                open().use {
                    await("composer model") { visible(alias.displayName) }
                    val select = context.getString(R.string.media_creation_page_select_model)
                    val options = context.getString(R.string.media_creation_page_params)
                    val reset = context.getString(R.string.media_creation_page_params_reset)
                    await("composer options") { visible(options) }
                    screenshot("composer")
                    click(select)
                    click(context.getString(R.string.media_picker_all_providers))
                    click(provider.name)
                    await("scope image models to one provider") { visible(alias.displayName) && !visible("Daylight") }
                    check(server.requests.isEmpty())
                    await("focus model search") {
                        find { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    }
                    enter("Canvas")
                    if (InstrumentationRegistry.getArguments().getString("mediaKeyboard") == "true") {
                        await("search results above keyboard") {
                            !visible(context.getString(R.string.media_model_picker_providers)) &&
                                visible(context.getString(R.string.media_model_picker_fetch))
                        }
                    }
                    await("search catalog without a local match") { visible(context.getString(R.string.media_model_picker_fetch)) }
                    screenshot("picker-search")
                    check(server.requests.isEmpty())
                    click(context.getString(R.string.media_model_picker_fetch))
                    await("carry search to remote directory") { visible("relay-x") && !visible("relay-y") }
                    screenshot("picker-directory")
                    click(context.getString(R.string.back))
                    await("return to provider with search intact") {
                        visible("Canvas") && visible(provider.name) && !visible("Daylight") && !visible("relay-x")
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("close model selector") { visible(options) && visible(alias.displayName) }
                    click(options)
                    click(reset)
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("discard parameter changes") { visible(options) && !visible(reset) }
                    delay(700)
                    assertEquals(draft.params, repository.getSession(sessionId)!!.draft.params)
                    click(options)
                    await("original resolution and count after discard") {
                        find { it.isEditable && it.text?.toString() == "1536x1024" } != null
                    }
                    screenshot("parameters")
                    click(reset)
                    click(context.getString(R.string.common_save))
                    await("commit reset explicitly") { repository.getSession(sessionId)!!.draft.params == MediaCreationParams() }
                    check(repository.getRecordsOfSession(sessionId).isEmpty())
                    assertEquals(listOf("GET /fixture/v1/models HTTP/1.1"), server.requests.map { it.line })
                    assertEquals(provider, store.awaitLoaded().providers.single { it.id == provider.id })
                }
            } finally {
                store.update { settings ->
                    settings.copy(providers = settings.providers.filterNot { it.id == provider.id || it.id == other.id })
                }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun discoverCancelSelectGenerateAndReopen() = runBlocking {
        ImageServer().use { server ->
            val provider = Json.decodeFromString<ProviderSetting.OpenAI>(
                """
                {"name":"$providerName","baseUrl":"${server.baseUrl}","apiKey":"synthetic-key",
                 "customHeaders":[{"name":"X-Fixture","value":"synthetic-header"}],
                 "models":[{"modelId":"existing-chat","displayName":"Keep me","contextLength":8192}]}
                """.trimIndent(),
            )
            val now = System.currentTimeMillis()
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), providerName, "{}", now, now),
            )
            try {
                store.update { it.copy(providers = it.providers + provider) }
                val before = store.awaitLoaded()
                val prompt = "Draw two blue squares"
                val selectionId = open().use {
                    await("media creation page") { visible(context.getString(R.string.media_creation_page_select_model)) }
                    delay(650) // Allow any automatic default selection to settle before browsing.
                    val initialDraft = repository.getSession(sessionId)!!.draft
                    browse()
                    screenshot("remote")
                    click(context.getString(R.string.media_model_picker_all))
                    await("manual aliases") { visible("a-vision-only") }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("dismiss model browser") { visible(context.getString(R.string.media_creation_page_generate)) }
                    delay(650) // Let the 500 ms draft debounce expire.
                    check(store.awaitLoaded().providers == before.providers)
                    check(store.awaitLoaded().mediaGenerationProviders == before.mediaGenerationProviders)
                    check(repository.getSession(sessionId)!!.draft == initialDraft)
                    check(repository.getRecordsOfSession(sessionId).isEmpty())
                    server.verify(null)

                    browse()
                    enter("CANvas")
                    await("filter by display name") { visible("relay-x") && !visible("relay-y") }
                    click("relay-x")
                    await("save the selected model in the session") {
                        val selected = store.awaitLoaded().providers.single { it.id == provider.id }
                            .models.singleOrNull { it.modelId == "relay-x" }
                        val id = repository.getSession(sessionId)?.draft?.modelId
                        selected != null && id != null && id != initialDraft.modelId
                    }
                    val chosen = checkNotNull(repository.getSession(sessionId)!!.draft.modelId)
                    enter(prompt)
                    await("prompt") { visible(prompt) }
                    click(context.getString(R.string.media_creation_page_generate))
                    await("generation to finish") {
                        repository.getRecordsOfSession(sessionId).singleOrNull()?.status?.isActive == false
                    }
                    assertEquals(MediaCreationStatus.SUCCEEDED, repository.getRecordsOfSession(sessionId).single().status)
                    chosen
                }

                open().use {
                    await("reopened timeline") { visible(prompt) }
                    screenshot("reopened")
                    val saved = SettingsStore(context, koin.get<AppScope>()).awaitLoaded()
                    val updated = saved.providers.single { it.id == provider.id } as ProviderSetting.OpenAI
                    val selected = updated.models.single { it.modelId == "relay-x" }
                    assertEquals("Canvas Studio", selected.displayName)
                    check(updated.models == provider.models + selected)
                    check(updated.copy(models = provider.models) == provider)
                    check(saved.providers.filterNot { it.id == provider.id } == before.providers.filterNot { it.id == provider.id })
                    check(saved.mediaGenerationProviders == before.mediaGenerationProviders)
                    check(saved.chatModelId == before.chatModelId && saved.assistantId == before.assistantId)
                    check(saved.assistants == before.assistants)
                    assertEquals(selectionId, repository.getSession(sessionId)!!.draft.modelId)
                    val record = repository.getRecordsOfSession(sessionId).single()
                    // Unified entries use a per-alias media ID, distinct from the chat provider ID.
                    assertEquals(selectionId, record.providerId)
                    assertEquals(providerName, record.providerName)
                    assertEquals("relay-x", record.modelId)
                    assertEquals(prompt, record.prompt)
                    val file = repository.resolve(record.outputs.single().path)
                    val bitmap = checkNotNull(BitmapFactory.decodeFile(file.absolutePath))
                    assertEquals(2, bitmap.width)
                    assertEquals(2, bitmap.height)
                    assertEquals(android.graphics.Color.BLUE, bitmap.getPixel(0, 0))
                    server.verify(prompt)
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun savedChatModelRetriesOnceAndItsOutputCanBeAReferenceForGoogle() = runBlocking {
        ImageServer().use { server ->
            val alias = Model(
                modelId = "relay-chat",
                displayName = "Skyline",
                outputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                customHeaders = listOf(CustomHeader("X-Fixture", "synthetic-header")),
                customBodies = listOf(CustomBody("custom_ink", JsonPrimitive(true))),
                providerOverwrite = ProviderSetting.OpenAI(
                    baseUrl = server.baseUrl,
                    apiKey = "synthetic-key",
                    useResponseApi = true,
                    chatCompletionsPath = "/paint/completions",
                    customHeaders = listOf(CustomHeader("X-Fixture", "parent")),
                ),
            )
            val owner = ProviderSetting.OpenAI(
                name = "Shared Studio", baseUrl = server.baseUrl + "unused", models = listOf(alias),
            )
            val google = ProviderSetting.Google(
                name = "Gemini Lab", apiKey = "synthetic-key", baseUrl = server.baseUrl,
                useInteractionsApi = true,
            )
            val prompt = "RikkaImageSyntheticPrompt"
            val now = System.currentTimeMillis()
            val draft = MediaCreationDraft(prompt = prompt, params = MediaCreationParams(aspectRatio = "4:3", resolution = "2K"))
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Studio", Json.encodeToString(draft), now, now),
            )
            try {
                store.update { it.copy(providers = listOf(owner, google) + it.providers) }
                open().use {
                    await("saved alias") { visible("Skyline") && visible(prompt) }
                    click(context.getString(R.string.media_creation_page_select_model))
                    await("shared provider list") { visible("Shared Studio") && visible("Gemini Lab") }
                    screenshot("shared")
                    click("Skyline")
                    check(server.requests.isEmpty())
                    click(context.getString(R.string.media_creation_page_generate))
                    await("visible failure") {
                        repository.getRecordsOfSession(sessionId).singleOrNull()?.status == MediaCreationStatus.FAILED &&
                            visible(context.getString(R.string.media_creation_page_retry))
                    }
                    val failed = repository.getRecordsOfSession(sessionId).single()
                    val message = failed.error.orEmpty()
                    check("400" in message && "bad_size" in message && "synthetic-key" !in message)
                    assertEquals(1, server.requests.size)
                    click(context.getString(R.string.media_creation_page_retry))
                    await("retry success") {
                        repository.getRecord(failed.id)?.status == MediaCreationStatus.SUCCEEDED &&
                            visible(context.getString(R.string.media_creation_page_use_as_reference))
                    }
                    val chat = server.requests.toList()
                    assertEquals(2, chat.size)
                    chat.forEach { request ->
                        assertEquals("POST /fixture/v1/paint/completions HTTP/1.1", request.line)
                        assertEquals("Bearer synthetic-key", request.header("Authorization"))
                        assertEquals("synthetic-header", request.header("X-Fixture"))
                        val body = Json.parseToJsonElement(request.body).jsonObject
                        assertEquals("relay-chat", body.getValue("model").jsonPrimitive.content)
                        assertEquals(JsonPrimitive(true), body["custom_ink"])
                        assertEquals(JsonPrimitive(false), body["stream"])
                        assertEquals(Json.parseToJsonElement("""["text","image"]"""), body["modalities"])
                        assertEquals(Json.parseToJsonElement("""{"aspect_ratio":"4:3","image_size":"2K"}"""), body["image_config"])
                    }
                    val originalOutput = repository.getRecord(failed.id)!!.outputs.single()
                    val originalFile = repository.resolve(originalOutput.path)
                    val originalBytes = originalFile.readBytes()
                    click(context.getString(R.string.media_creation_page_use_as_reference))
                    await("reference added") { repository.getSession(sessionId)!!.draft.assets.size == 1 }
                    click(context.getString(R.string.media_creation_page_select_model))
                    await("picker") { visible("Gemini Lab") }
                    enter("Gemini")
                    await("only the Google provider") { !visible("Shared Studio") && visible("Gemini Lab") }
                    click(context.getString(R.string.media_model_picker_fetch))
                    await("list error") { visible("HTTP 403") }
                    check(store.awaitLoaded().providers.single { it.id == google.id }.models.isEmpty())
                    click(context.getString(R.string.media_creation_page_retry))
                    await("Google models") { visible("Gemini Studio") }
                    check(!visible("Only Vision"))
                    click("Gemini Studio")
                    await("Google alias selected") {
                        visible("Gemini Studio") && !visible(context.getString(R.string.media_model_picker_all)) &&
                            repository.getSession(sessionId)!!.draft.assets.size == 1
                    }
                    enter("Recolor this image")
                    click(context.getString(R.string.media_creation_page_generate))
                    await("Google completion") {
                        repository.getRecordsOfSession(sessionId).singleOrNull {
                            it.modelId == "gemini-2.5-flash-image"
                        }?.status?.isActive == false
                    }
                    val records = repository.getRecordsOfSession(sessionId)
                    assertEquals(2, records.size)
                    val image = records.single { it.modelId == "gemini-2.5-flash-image" }
                    assertEquals(MediaCreationStatus.SUCCEEDED, image.status)
                    assertEquals(1, image.inputs.size)
                    assertEquals(1, image.outputs.size) // The other part is a draft marked thought.
                    check(originalBytes.contentEquals(originalFile.readBytes()))
                    check(originalBytes.contentEquals(repository.resolve(image.outputs.single().path).readBytes()))
                    check((store.awaitLoaded().providers.single { it.id == google.id } as ProviderSetting.Google).useInteractionsApi)
                    check(store.awaitLoaded().providers.single { it.id == owner.id } == owner)
                    val calls = server.requests.drop(2)
                    assertEquals(4, calls.size)
                    assertEquals(List(2) { "GET /fixture/v1/models?pageSize=100 HTTP/1.1" }, calls.take(2).map { it.line })
                    assertEquals("GET /fixture/v1/models?pageSize=100&pageToken=more%2B%2F%3D HTTP/1.1", calls[2].line)
                    assertEquals("POST /fixture/v1/models/gemini-2.5-flash-image:generateContent HTTP/1.1", calls.last().line)
                    calls.forEach { assertEquals("synthetic-key", it.header("x-goog-api-key")) }
                    val body = Json.parseToJsonElement(calls.last().body).jsonObject
                    val parts = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
                    val inline = parts.single { "inlineData" in it.jsonObject }.jsonObject.getValue("inlineData").jsonObject
                    val bytes = Base64.decode(inline.getValue("data").jsonPrimitive.content, Base64.DEFAULT)
                    assertEquals(2, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
                    val config = body.getValue("generationConfig").jsonObject
                    assertEquals(Json.parseToJsonElement("""["TEXT","IMAGE"]"""), config["responseModalities"])
                    assertEquals(Json.parseToJsonElement("""{"aspectRatio":"4:3","imageSize":"2K"}"""), config["imageConfig"])
                    screenshot("reference")
                }
            } finally {
                store.update { settings ->
                    settings.copy(providers = settings.providers.filterNot { it.id == owner.id || it.id == google.id })
                }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun explicitChatRetryAfterUnsupportedImages() = runBlocking<Unit> {
        ImageServer(rejectEdits = true).use { server ->
            val alias = Model(
                modelId = "studio-alias", displayName = "Personal brush",
                mediaImageRoute = ImageGenerationRoute.IMAGES,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                customHeaders = listOf(
                      CustomHeader("X-Fixture", "synthetic-header"),
                      CustomHeader("Authorization", "Custom fixture"),
                  ),
            )
            val provider = ProviderSetting.OpenAI(
                name = providerName, baseUrl = server.baseUrl + "images/generations", apiKey = "synthetic-key",
                models = listOf(Model(modelId = "relay-x", displayName = "Starter", type = ModelType.IMAGE), alias),
            )
            val now = System.currentTimeMillis()
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Route test", "{}", now, now),
            )
            try {
                store.update { it.copy(providers = listOf(provider) + it.providers) }
                val before = store.awaitLoaded()
                val retry = "改用 Chat 重试"
                val prompt = "Add sunlight"
                val history = "Base color"
                open().use {
                    await("starter model") { visible("Starter") }
                    val generate = context.getString(R.string.media_creation_page_generate)
                    val reference = context.getString(R.string.media_creation_page_use_as_reference)
                    enter(history)
                    click(generate)
                    click(reference)
                    await("source image selected") { repository.getSession(sessionId)!!.draft.assets.size == 1 }
                    click(context.getString(R.string.media_creation_page_select_model))
                    await("unified model picker") { visible(providerName) && visible(alias.displayName) }
                    click(alias.displayName)
                    await("selected Images alias") { visible(alias.displayName) && visible(generate) }
                    click(context.getString(R.string.media_creation_page_params))
                    click("高")
                    click(context.getString(R.string.common_save))
                    await("returned to editor") { visible(generate) }
                    enter(prompt)
                    click(generate)
                    await("unsupported endpoint with manual alternative") {
                        repository.getRecordsOfSession(sessionId).singleOrNull { it.modelId == alias.modelId }
                            ?.status == MediaCreationStatus.FAILED && visible(retry)
                    }
                    val failed = repository.getRecordsOfSession(sessionId).single { it.modelId == alias.modelId }
                    check("404" in failed.error.orEmpty())
                    check(repository.resolve(failed.inputs.single().path).isFile)
                    screenshot("unsupported-images")
                    val routes = listOf("POST /fixture/v1/images/generations HTTP/1.1", "POST /fixture/v1/images/edits HTTP/1.1")
                    assertEquals(routes, server.requests.map { it.line })
                    val edit = server.requests.last()
                    check(edit.header("Content-Type").startsWith("multipart/form-data;"))
                    check(listOf(alias.modelId, prompt, "name=\"image\"", "name=\"quality\"", "high").all { it in edit.body })
                    check(history !in edit.body)
                    click(retry)
                    await("manual Chat retry with image result") {
                        repository.getRecordsOfSession(sessionId).any {
                            it.modelId == alias.modelId && it.status == MediaCreationStatus.SUCCEEDED
                        } && !visible(retry) && visible(reference)
                    }
                    val result = repository.getRecordsOfSession(sessionId).single {
                        it.modelId == alias.modelId && it.status == MediaCreationStatus.SUCCEEDED
                    }
                    check(server.first.contentEquals(repository.resolve(result.outputs.single().path).readBytes()))
                    screenshot("manual-chat-retry")
                    assertEquals(routes + "POST /fixture/v1/chat/completions HTTP/1.1", server.requests.map { it.line })
                    val chat = server.requests.last()
                    assertEquals("synthetic-header", chat.header("X-Fixture"))
                    assertEquals("Custom fixture", chat.header("Authorization"))
                    check(history !in chat.body)
                    val json = Json.parseToJsonElement(chat.body).jsonObject
                    assertEquals(JsonPrimitive(alias.modelId), json["model"])
                    val imagesOnly = setOf("prompt", "image", "n", "size", "quality", "background", "output_format",
                        "output_compression", "response_format", "moderation", "input_fidelity")
                    check(json.keys.none { it in imagesOnly })
                    val message = json.getValue("messages").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive("user"), message["role"])
                    val parts = message.getValue("content").jsonArray.map { it.jsonObject }
                    assertEquals(2, parts.size)
                    check(parts.single { "text" in it }["text"] == JsonPrimitive(prompt))
                    val url = parts.single { "image_url" in it }.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
                    check(url.startsWith("data:image/"))
                    val bytes = Base64.decode(url.substringAfter(";base64,"), Base64.DEFAULT)
                    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    val pixel = bitmap.getPixel(0, 0)
                    check(bitmap.width == 2 && bitmap.height == 2)
                    check(Color.blue(pixel) > 245 && Color.red(pixel) < 10 && Color.green(pixel) < 10)
                    bitmap.recycle()
                    val after = store.awaitLoaded()
                    check(before.providers.single { it.id == provider.id } == after.providers.single { it.id == provider.id })
                    assertEquals(before.chatModelId, after.chatModelId)
                    android.util.Log.i("MediaRouteUi", "edits=404 autoRetry=0 manualChat=1 userMessages=1 reference=blue output=matched alias=unchanged")
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun customAliasEditsAReferenceWithoutReplacingItsChatConfiguration() = runBlocking {
        ImageServer().use { server ->
            val original = Model(
                modelId = "studio-alias", displayName = "Personal brush", contextLength = 8192,
                customHeaders = listOf(CustomHeader("X-Fixture", "synthetic-header")),
                customBodies = listOf(CustomBody("quality", JsonPrimitive("high"))),
            )
            val provider = ProviderSetting.OpenAI(
                name = providerName, baseUrl = server.baseUrl, apiKey = "synthetic-key",
                models = listOf(
                    original,
                    Model(modelId = "relay-x", displayName = "Starter", type = ModelType.IMAGE),
                    Model(modelId = "relay-x", displayName = "Alternate", type = ModelType.IMAGE),
                ),
            )
            val now = System.currentTimeMillis()
            koin.get<MediaCreationDAO>().insertSession(
                MediaCreationSessionEntity(sessionId.toString(), "Edits", "{}", now, now),
            )
            try {
                store.update { it.copy(providers = listOf(provider) + it.providers) }
                val before = store.awaitLoaded()
                open().use {
                    await("starter image model") { visible("Starter") }
                    enter("Base color")
                    click(context.getString(R.string.media_creation_page_generate))
                    await("first result") { visible(context.getString(R.string.media_creation_page_use_as_reference)) }
                    click(context.getString(R.string.media_creation_page_use_as_reference))
                    await("source selected") { repository.getSession(sessionId)!!.draft.assets.size == 1 }
                    browse()
                    check(visible("Starter") && visible("Alternate")) { "Existing aliases were collapsed in the fetched list" }
                    check(!visible(original.modelId))
                    click(context.getString(R.string.media_model_picker_all))
                    enter("studio-al")
                    await("custom alias") { visible(original.modelId) }
                    click(original.modelId)
                    await("alias selected") { visible(original.displayName) }
                    assertEquals(listOf("POST /fixture/v1/images/generations HTTP/1.1", "GET /fixture/v1/models HTTP/1.1"),
                        server.requests.map { it.line })
                    val updated = store.awaitLoaded()
                    val saved = updated.providers.single { it.id == provider.id }
                    assertEquals(listOf(original.copy(mediaImageRoute = ImageGenerationRoute.IMAGES)) + provider.models.drop(1), saved.models)
                    assertEquals(before.chatModelId, updated.chatModelId)
                    assertEquals(before.mediaGenerationProviders, updated.mediaGenerationProviders)
                    enter("Add sunlight")
                    click(context.getString(R.string.media_creation_page_generate))
                    await("edited output") {
                        repository.getRecordsOfSession(sessionId).singleOrNull { it.modelId == original.modelId }?.status?.isActive == false
                    }
                    val records = repository.getRecordsOfSession(sessionId)
                    val edit = records.single { it.modelId == original.modelId }
                    assertEquals(MediaCreationStatus.SUCCEEDED, edit.status)
                    val input = repository.resolve(edit.inputs.single().path)
                    val source = repository.resolve(records.single { it.modelId == "relay-x" }.outputs.single().path)
                    check(source.readBytes().contentEquals(input.readBytes()))
                    val request = server.requests.drop(2).single()
                    assertEquals("POST /fixture/v1/images/edits HTTP/1.1", request.line)
                    assertEquals("synthetic-header", request.header("X-Fixture"))
                    assertEquals("Bearer synthetic-key", request.header("Authorization"))
                    check(request.header("Content-Type").startsWith("multipart/form-data;"))
                    check("name=\"image\"; filename=" in request.body)
                    check(listOf("studio-alias", "Add sunlight", "quality", "high").all { it in request.body })
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    @Test
    fun rawStudioImportCancelApplyAndInspectImageEdit() = runBlocking<Unit> {
        ImageServer().use { server ->
            val alias = Model(
                modelId = "studio-alias", displayName = "Personal brush",
                mediaImageRoute = ImageGenerationRoute.IMAGES,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            )
            val starter = Model(modelId = "relay-x", displayName = "Starter", type = ModelType.IMAGE)
            val provider = ProviderSetting.OpenAI(
                name = providerName, baseUrl = server.baseUrl, apiKey = "synthetic-key", models = listOf(starter, alias),
            )
            val models = MediaModelCatalog(emptyList(), listOf(provider)).selections
            val aliasId = models.single { it.model.modelId == alias.modelId }.model.id
            val source = File(repository.draftDir(sessionId), "private-reference.png")
            val prompt = "Add soft sunlight"
            val raw = """{"model":"ignored-model","prompt":"$prompt","quality":"high","image":"file:///ignored.png"}"""
            suspend fun preview() {
                click("媒体请求 JSON")
                click("导入原始请求")
                await("raw body editor") { visible("编辑正文") && visible("预览导入") }
                enter(raw)
                click("预览导入")
                await("preview ready") { visible("应用到草稿") && visible(prompt) }
            }
            suspend fun verifyNoSubmission() {
                check(server.requests.isEmpty()) { "Preview contacted the image provider" }
                check(repository.getRecordsOfSession(sessionId).isEmpty()) { "Preview submitted a media task" }
            }
            try {
                // Seed a local reference directly, so the entire workflow has a zero-request baseline.
                source.parentFile!!.mkdirs()
                source.writeBytes(server.first)
                val initial = MediaCreationDraft(
                    modelId = models.single { it.model.modelId == starter.modelId }.model.id,
                    prompt = "Base color",
                    assets = listOf(MediaCreationAsset(repository.relativePath(source))),
                )
                val now = System.currentTimeMillis()
                koin.get<MediaCreationDAO>().insertSession(
                    MediaCreationSessionEntity(sessionId.toString(), "Raw studio", Json.encodeToString(initial), now, now),
                )
                store.update { it.copy(providers = listOf(provider) + it.providers) }
                val selected = initial.copy(modelId = aliasId)
                val applied = selected.copy(prompt = prompt, params = selected.params.copy(quality = "high"))
                open().use {
                    await("seeded studio") { visible(starter.displayName) && visible(initial.prompt) }
                    click(context.getString(R.string.media_creation_page_select_model))
                    click(alias.displayName)
                    await("selected image alias with original reference") {
                        visible(alias.displayName) && repository.getSession(sessionId)?.draft == selected
                    }
                    preview()
                    click("关闭媒体请求")
                    await("cancel back to composer") { visible(initial.prompt) && !visible("关闭媒体请求") }
                    delay(750) // Wait past the draft autosave debounce before checking cancel.
                    assertEquals(selected, repository.getSession(sessionId)?.draft)
                    verifyNoSubmission()
                    preview()
                    click("应用到草稿")
                    await("persisted prompt, quality, alias and original asset") {
                        visible(prompt) && !visible("关闭媒体请求") && repository.getSession(sessionId)?.draft == applied
                    }
                    verifyNoSubmission()
                }
                open().use {
                    await("reopen edited draft") { visible(alias.displayName) && visible(prompt) }
                    click("媒体请求 JSON")
                    await("multipart image edit preview") {
                        visible("查看请求") && visible("表单字段") &&
                            find { it.text?.contains("multipart/form-data") == true } != null &&
                            find { it.text?.startsWith("{") == true } != null
                    }
                    val summary = checkNotNull(find { it.text?.startsWith("{") == true }?.text).toString()
                    val fields = Json.parseToJsonElement(summary).jsonObject
                    assertEquals(JsonPrimitive(alias.modelId), fields["model"])
                    assertEquals(JsonPrimitive(prompt), fields["prompt"])
                    assertEquals(JsonPrimitive("high"), fields["quality"])
                    val image = fields.getValue("image").jsonObject
                    assertEquals(setOf("type", "bytes"), image.keys)
                    assertEquals(JsonPrimitive("image/png"), image["type"])
                    assertEquals(JsonPrimitive(source.length()), image["bytes"])
                    check(listOf(context.filesDir.path, source.name, repository.relativePath(source), "file://", "data:image/",
                        "iVBORw0KGgo", "synthetic-key", "ignored-model", "ignored.png").none { it in summary })
                    check(source.readBytes().contentEquals(server.first))
                    screenshot("raw-studio", "raw-studio.png")
                    click("关闭媒体请求")
                    await("back to persisted draft") { visible(prompt) && !visible("关闭媒体请求") }
                    verifyNoSubmission()
                }
            } finally {
                store.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id }) }
                repository.deleteSession(sessionId)
            }
        }
    }

    // Opt-in public GET only. The default instrumentation suite never contacts a provider.
    @Test
    fun selectFromPublicOpenRouterCatalog() = runBlocking {
        val id = InstrumentationRegistry.getArguments().getString("publicImageModelId").orEmpty()
        assumeTrue("Pass publicImageModelId to enable the public catalog check", id.isNotBlank())
        val source = ProviderSetting.OpenAI(name = "OpenRouter Public", apiKey = "", baseUrl = "https://openrouter.ai/api/v1")
        val now = System.currentTimeMillis()
        koin.get<MediaCreationDAO>().insertSession(
            MediaCreationSessionEntity(sessionId.toString(), "OpenRouter", "{}", now, now),
        )
        try {
            store.update { it.copy(providers = listOf(source) + it.providers) }
            val before = store.awaitLoaded()
            open().use {
                click(context.getString(R.string.media_creation_page_select_model))
                await("picker") { visible(source.name) }
                enter("OpenRouter Pub")
                click(context.getString(R.string.media_model_picker_fetch))
                await("remote picker") { visible(context.getString(R.string.media_model_picker_all)) }
                enter(id.substringBeforeLast('-'))
                await("public image list") {
                    check(!visible(context.getString(R.string.media_model_picker_failure))) { "Public catalog unavailable" }
                    visible(id)
                }
                screenshot("public")
                click(id)
                await("selected public entry") { repository.getSession(sessionId)!!.draft.modelId != null }
                val after = store.awaitLoaded()
                val selected = after.providers.single { it.id == source.id }.models.single()
                assertEquals(id, selected.modelId)
                if (Modality.TEXT in selected.outputModalities) {
                    assertEquals(ModelType.CHAT, selected.type)
                    assertEquals(ImageGenerationRoute.IMAGES, selected.mediaImageRoute)
                } else {
                    assertEquals(ModelType.IMAGE, selected.type)
                }
                check(Modality.IMAGE in selected.outputModalities)
                await("public selection in composer") { visible(selected.displayName) }
                screenshot("public-selected")
                assertEquals(before.chatModelId, after.chatModelId)
                assertEquals(before.mediaGenerationProviders, after.mediaGenerationProviders)
                check(repository.getRecordsOfSession(sessionId).isEmpty())
            }
        } finally {
            store.update { it.copy(providers = it.providers.filterNot { p -> p.id == source.id }) }
            repository.deleteSession(sessionId)
        }
    }

    private suspend fun screenshot(name: String, requiredFile: String? = null) {
        if (requiredFile == null && InstrumentationRegistry.getArguments().getString("mediaScreenshots") != "true") return
        delay(550)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.getExternalFilesDir(null), requiredFile ?: "media-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private suspend fun browse() {
        click(context.getString(R.string.media_creation_page_select_model))
        await("model picker search field") {
            !visible(context.getString(R.string.media_creation_page_generate)) && find { it.isEditable } != null
        }
        // The full name must come from the filtered row, not the text field.
        enter(providerName.dropLast(1))
        await("filter down to fixture provider") { visible(providerName) }
        click(context.getString(R.string.media_model_picker_fetch))
        await("metadata image candidates") { visible("relay-x") && visible("relay-y") }
        check(!visible("a-vision-only"))
    }

    private suspend fun await(label: String, timeoutMs: Long = 12_000, condition: suspend () -> Boolean) {
        withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(75)
        } ?: run {
            screenshot("timeout")
            error("Timed out waiting for $label")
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

    private fun label(text: String) = find { it.text?.toString() == text || it.contentDescription?.toString() == text }

    private fun visible(text: String) = label(text) != null

    private suspend fun click(text: String) {
        await("click '$text'") {
            var node = label(text) ?: return@await false
            while (!node.isClickable) node = node.parent ?: return@await false
            node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private suspend fun enter(value: String) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        await("editable field for '$value'") {
            find { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }
    }
}

private class ImageServer(private val wide: WidePng? = null, private val rejectEdits: Boolean = false) : Closeable {
    data class Request(val line: String, val headers: List<String>, val body: String) {
        fun header(name: String) = headers.single { it.startsWith("$name:", true) }.substringAfter(':').trim()
    }

    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val baseUrl = "http://127.0.0.1:${socket.localPort}/fixture/v1/"
    val requests = CopyOnWriteArrayList<Request>()
    private val catalog = """
        {"data":[
          {"id":"a-vision-only","input_modalities":["image","text"],"output_modalities":["text"]},
          {"id":"relay-x","name":"Canvas Studio","supported_endpoints":["/v1/images/generations"]},
          {"id":"relay-y","name":"Other Studio","model_type":"image_generation"},
          {"id":"studio-alias"}
        ]}
    """.trimIndent()
    private val png = ByteArrayOutputStream().use { bytes ->
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    // Mixed format fixture. The names, response header and remote image suffix are intentionally misleading.
    val first by lazy { gradient(Bitmap.CompressFormat.PNG, 0xff153368.toInt(), 0xff189ea1.toInt()) }
    val second by lazy { gradient(Bitmap.CompressFormat.JPEG, 0xff493978.toInt(), 0xffffac76.toInt()) }

    private fun gradient(format: Bitmap.CompressFormat, from: Int, to: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint().apply {
            shader = android.graphics.LinearGradient(
                0f, 0f, 720f, 540f, from, to, android.graphics.Shader.TileMode.CLAMP,
            )
        }
        android.graphics.Canvas(bitmap).drawPaint(paint)
        return ByteArrayOutputStream().use {
            check(bitmap.compress(format, 95, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }

    private val worker = thread(name = "media-catalog", isDaemon = true) {
        try {
            while (!socket.isClosed) socket.accept().use { client ->
                client.soTimeout = 10_000
                val input = client.source().buffer()
                val line = input.readUtf8LineStrict()
                val headers = generateSequence { input.readUtf8LineStrict() }.takeWhile { it.isNotEmpty() }.toList()
                val size = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                    ?.substringAfter(':')?.trim()?.toLong() ?: 0L
                requests.add(Request(line, headers, input.readUtf8(size)))
                if (wide != null) {
                    // Older clients can reject Content-Length and close before reading the body.
                    try {
                        wide.respond(client.getOutputStream())
                    } catch (_: SocketException) {
                        // The record status and request count are checked by the test.
                    }
                    return@use
                }
                if (line.startsWith("GET /fixture/v1/download?")) {
                    client.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${second.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(second)
                        flush()
                    }
                    return@use
                }
                val (code, reply) = when {
                    rejectEdits && line.startsWith("POST /fixture/v1/images/edits ") ->
                        404 to """{"error":{"code":"unsupported_endpoint","message":"Unsupported endpoint"}}"""
                    rejectEdits && line.startsWith("POST /fixture/v1/chat/completions ") -> {
                        val encoded = Base64.encodeToString(first, Base64.NO_WRAP)
                        200 to """{"choices":[{"message":{"role":"assistant","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,$encoded"}}]}}]}"""
                    }
                    "status-test" in requests.last().body -> when (requests.size) {
                        1, 4 -> 502 to """{"error":{"message":"回复过大"}}"""
                        2 -> 200 to """{"error":{"code":502,"message":"Relay error synthetic-key"}}"""
                        3 -> 200 to "{\"data\":[{\"b64_json\":\"AQID"
                        else -> {
                            val body = Json.parseToJsonElement(requests.last().body).jsonObject
                            if (body["response_format"]?.jsonPrimitive?.content == "url") {
                                200 to """{"data":[{"url":"${baseUrl}download?sig=1"}]}"""
                            } else 400 to """{"error":{"message":"URL was not selected"}}"""
                        }
                    }
                    "partial-chat" in requests.last().body -> {
                        val encoded = Base64.encodeToString(first, Base64.NO_WRAP)
                        200 to """{"choices":[{"message":{"role":"assistant",
                            "content":"![image](data:image/png;base64,$encoded)",
                            "images":[{"image_url":{"url":"data:image/png;base64,$encoded"}},
                                      {"image_url":{"url":"${baseUrl}expired?sig=private"}}]}}]}"""
                    }
                    "GET /fixture/v1/expired" in line -> 410 to """{"error":{"message":"Link unavailable"}}"""
                    "mixed-test" in requests.last().body -> {
                        val encoded = Base64.encodeToString(first, Base64.NO_WRAP).chunked(103).joinToString("\\n")
                        200 to """{"output_format":"jpeg","data":[
                            {"url":"data:image/jpeg;base64,$encoded"},
                            {"b64_json":"AA==","url":"${baseUrl}download?sig=1\u0026alt=.png"}]}"""
                    }
                    "/paint/completions" in line && requests.size == 1 ->
                        400 to """{"error":{"code":"bad_size","message":"Invalid size for synthetic-key"}}"""
                    "/paint/completions" in line ->
                        200 to """{"choices":[{"message":{"role":"assistant","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,$png"}}]}}]}"""
                    "pageSize" in line && requests.count { "pageSize" in it.line } == 1 ->
                        403 to """{"error":{"message":"synthetic-media-provider-secret"}}"""
                    "pageToken" in line -> 200 to """{"models":[
                        {"name":"models/gemini-2.5-flash-image","displayName":"Gemini Studio","supportedGenerationMethods":["generateContent"]}
                    ]}"""
                    "pageSize" in line -> 200 to """{"nextPageToken":"more+/=","models":[
                        {"name":"models/vision","displayName":"Only Vision","supportedGenerationMethods":["generateContent"]}
                    ]}"""
                    ":generateContent" in line -> 200 to """{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
                        {"thought":true,"inlineData":{"mimeType":"image/png","data":"AA=="}},
                        {"inlineData":{"mimeType":"image/png","data":"$png"}}
                    ]}}]}"""
                    line.startsWith("GET ") -> 200 to catalog
                    else -> 200 to """{"data":[{"b64_json":"$png"}]}"""
                }
                client.getOutputStream().apply {
                    write("HTTP/1.1 $code Fixture\r\nContent-Type: application/json\r\n".toByteArray())
                    write("Content-Length: ${reply.toByteArray().size}\r\nConnection: close\r\n\r\n$reply".toByteArray())
                    flush()
                }
            }
        } catch (e: SocketException) {
            if (!socket.isClosed) throw e
        }
    }

    fun verify(prompt: String?) {
        val get = "GET /fixture/v1/models HTTP/1.1"
        val post = "POST /fixture/v1/images/generations HTTP/1.1"
        assertEquals(if (prompt == null) listOf(get) else listOf(get, get, post), requests.map { it.line })
        requests.forEach { request ->
            assertEquals("Bearer synthetic-key", request.header("Authorization"))
            assertEquals("synthetic-header", request.header("X-Fixture"))
        }
        if (prompt != null) {
            val body = Json.parseToJsonElement(requests.last().body).jsonObject
            assertEquals("relay-x", body.getValue("model").jsonPrimitive.content)
            assertEquals(prompt, body.getValue("prompt").jsonPrimitive.content)
        }
    }

    override fun close() {
        socket.close()
        worker.join(2_000)
    }
}
