package me.rerere.rikkahub.data.ai.coreassistant

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkahub.data.repository.TranslationHistoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreTranslationToolsIntegrationTest {
    @Test
    fun searchReadAndCorrectOnlyTheApprovedVersion() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .build()
        try {
            val dao = db.translationHistoryDao()
            val repo = TranslationHistoryRepository(dao)
            val tool = coreTranslationTool(repo)
            assertEquals("rikka_translation", tool.name)
            val first = TranslationHistoryEntity(
                id = "00000000-0000-4000-8000-000000000001",
                sourceText = "a".repeat(2999) + "🐢needle",
                translatedText = "乌龟 50%_",
                targetLanguage = "zh-Hans",
                modelId = Uuid.random().toString(),
                createAt = 12345L,
            )
            val second = first.copy(
                id = "00000000-0000-4000-8000-000000000002",
                sourceText = "另一条",
                translatedText = "NEEDLE",
                targetLanguage = "en",
            )
            dao.insert(second)
            dao.insert(first)
            suspend fun call(
                action: String,
                query: String? = null,
                offset: Int = 0,
                revision: String? = null,
                replacement: String? = null,
            ): JsonObject {
                val args = buildJsonObject {
                    put("action", action)
                    if (action == "list") {
                        put("limit", 1)
                        put("offset", offset)
                        query?.let { put("query", it) }
                    } else {
                        put("translation_id", first.id)
                    }
                    if (action == "read") put("char_offset", offset)
                    revision?.let { put("revision", it) }
                    replacement?.let { put("translated_text", it) }
                }
                assertEquals(action == "correct", tool.needsApproval(args))
                val result = tool.execute(args).single() as UIMessagePart.Text
                return Json.parseToJsonElement(result.text).jsonObject
            }
            fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
            fun JsonObject.onlyId() = getValue("items").jsonArray.single().jsonObject.value("translation_id")
            val page = call("list", "needle")
            assertEquals(first.id, page.onlyId())
            val next = call("list", "needle", offset = page.value("next_offset").toInt())
            assertEquals(second.id, next.onlyId())
            assertFalse(next.containsKey("next_offset"))
            assertEquals(first.id, call("list", "%_").onlyId())
            assertEquals(first.id, call("list", "zh-Hans").onlyId())
            val read = call("read")
            val tail = call("read", offset = read.value("next_char_offset").toInt())
            assertEquals(first.sourceText, read.value("source_text") + tail.value("source_text"))
            assertEquals(first.translatedText, read.value("translated_text") + tail.value("translated_text"))
            assertEquals(first.targetLanguage, read.value("target_language"))
            assertEquals(read.value("revision"), tail.value("revision"))
            val revision = read.value("revision")
            val replacement = "校正后的译文 🐢"
            val updated = call("correct", revision = revision, replacement = replacement)
            assertEquals(JsonPrimitive(true), updated["changed"])
            assertNotEquals(revision, updated.value("revision"))
            assertEquals(updated.value("revision"), call("read").value("revision"))
            assertEquals(first.id, call("list", "校正").onlyId())
            assertTrue(runCatching {
                call("correct", revision = revision, replacement = "stale")
            }.exceptionOrNull() is IllegalArgumentException)
            assertFalse(repo.correctIfUnchanged(first, "racing write"))
            assertEquals(first.copy(translatedText = replacement), dao.byId(first.id))
            assertEquals(second, dao.byId(second.id))
            assertEquals(2, dao.page("", 0, 10).size)
        } finally {
            db.close()
        }
    }
}
