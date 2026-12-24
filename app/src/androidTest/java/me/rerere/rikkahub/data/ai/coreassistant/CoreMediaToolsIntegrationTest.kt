package me.rerere.rikkahub.data.ai.coreassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.MediaCreationAsset
import me.rerere.rikkahub.data.model.MediaCreationDraft
import me.rerere.rikkahub.data.model.MediaCreationOutput
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.model.MediaCreationRecord
import me.rerere.rikkahub.data.model.MediaCreationStatus
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreMediaToolsIntegrationTest {
    @Test
    fun localDraftChangesRespectManualEditsAndKeepPrivateFieldsOutOfResults() = runBlocking {
        val koin = GlobalContext.get()
        val store = koin.get<SettingsStore>()
        val repo = koin.get<MediaCreationRepository>()
        val tool = coreMediaTool(repo, store)
        val tag = "fixture-${Uuid.random()}"
        val first = MediaGenerationModel("gpt-image-1", MediaKind.IMAGE, "$tag A")
        val second = MediaGenerationModel("gpt-image-2", MediaKind.IMAGE, "$tag B")
        val provider = MediaGenerationProviderSetting.OpenAI(
            name = "Fixture",
            apiKey = "PRIVATE-key",
            baseUrl = "http://127.0.0.1:1/PRIVATE-endpoint",
            models = listOf(first, second),
        )
        val owned = mutableSetOf<Uuid>()
        suspend fun call(action: String, body: JsonObjectBuilder.() -> Unit): JsonObject {
            val args = buildJsonObject {
                put("action", action)
                body()
            }
            assertEquals(action in setOf("create", "update", "rename"), tool.needsApproval(args))
            val result = (tool.execute(args).single() as UIMessagePart.Text).text
            assertFalse(result.contains("PRIVATE"))
            return Json.parseToJsonElement(result).jsonObject
        }
        fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
        store.update { it.copy(mediaGenerationProviders = it.mediaGenerationProviders + provider) }
        try {
            val existing = repo.createIndependentSession("$tag existing", MediaCreationDraft(prompt = "Handwritten"))
            owned.add(existing.id)
            val models = call("models") { put("query", tag) }.getValue("models").jsonArray
            assertEquals(setOf(first.id, second.id), models.map { Uuid.parse(it.jsonObject.value("model_id")) }.toSet())
            val added = call("create") {
                put("title", "$tag new")
                put("model_id", first.id.toString())
                put("prompt", "New draft")
                put("params", buildJsonObject {
                    put("count", 2)
                    put("quality", "high")
                })
            }
            val id = Uuid.parse(added.value("session_id"))
            owned.add(id)
            assertNotEquals(existing.id, id)
            assertEquals(existing.draft, repo.getSession(existing.id)?.draft)
            assertTrue(repo.getRecordsOfSession(id).isEmpty())
            val list = call("list") {
                put("query", tag)
                put("limit", 1)
            }
            val more = call("list") {
                put("query", tag)
                put("offset", list.getValue("next_offset"))
            }
            assertEquals(setOf(existing.id, id), (list.getValue("sessions").jsonArray +
                more.getValue("sessions").jsonArray)
                .map { Uuid.parse(it.jsonObject.value("session_id")) }.toSet())

            val record = MediaCreationRecord(
                sessionId = id, providerId = provider.id, providerName = "PRIVATE-provider", modelId = first.modelId,
                kind = first.kind, prompt = "$tag history", params = MediaCreationParams(count = 3),
                inputs = listOf(MediaCreationAsset("PRIVATE-input.png")),
                outputs = listOf(MediaCreationOutput("PRIVATE-output.png", "image/png")),
                taskId = "PRIVATE-task", error = "PRIVATE-error", status = MediaCreationStatus.FAILED,
            )
            repo.insertRecord(record)
            repo.insertRecord(record.copy(id = Uuid.random(), prompt = "Other version"))
            val history = repo.getRecordsOfSession(id)
            val manual = MediaCreationDraft(
                prompt = "Manual edits",
                modelId = first.id,
                assets = record.inputs,
                editingNodeId = record.nodeId,
                params = MediaCreationParams(
                    count = 2,
                    quality = "high",
                    outputFormat = "webp",
                    outputCompression = 84
                ),
            )
            repo.saveDraft(id, manual)
            fun JsonObjectBuilder.revise(from: JsonObject) {
                put("session_id", id.toString())
                put("revision", from.getValue("revision"))
            }
            val stale = runCatching {
                call("update") {
                    revise(added)
                    put("prompt", "Overwritten")
                }
            }
            assertTrue(stale.exceptionOrNull() is IllegalArgumentException)
            assertEquals(manual, repo.getSession(id)?.draft)
            val read = call("read") {
                put("session_id", id.toString())
                put("limit", 1)
            }
            assertEquals(manual.prompt, read.getValue("draft").jsonObject.value("prompt"))
            val page = call("read") {
                put("session_id", id.toString())
                put("offset", read.getValue("next_offset"))
            }
            val previous = page.getValue("history").jsonArray.single().jsonObject
            assertEquals(record.prompt, previous.value("prompt"))
            assertEquals("3", previous.getValue("params").jsonObject.value("count"))
            val edited = call("update") {
                revise(read)
                put("model_id", second.id.toString())
                put("prompt", "Final draft")
                put("params", buildJsonObject { put("resolution", "1536x1024") })
            }
            call("rename") {
                revise(edited)
                put("title", "$tag renamed")
            }
            val saved = requireNotNull(repo.getSession(id))
            assertEquals("$tag renamed", saved.title)
            assertEquals(manual.copy(
                modelId = second.id,
                prompt = "Final draft",
                params = manual.params.copy(resolution = "1536x1024"),
            ), saved.draft)
            assertEquals(history, repo.getRecordsOfSession(id))
        } finally {
            owned.forEach { repo.deleteSession(it) }
            store.update { current ->
                current.copy(mediaGenerationProviders = current.mediaGenerationProviders.filterNot {
                    it.id ==
                        provider.id
                })
            }
        }
    }
}
