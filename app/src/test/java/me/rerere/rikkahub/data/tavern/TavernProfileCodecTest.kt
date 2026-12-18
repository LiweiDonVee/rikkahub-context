package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class TavernProfileCodecTest {
    private val codec = TavernProfileCodec
    private val portrait = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII=",
    )
    private val v2 = """
        {
          "spec": "chara_card_v2",
          "spec_version": "2.0",
          "envelope_extension": {"keep":true},
          "data": {
            "name":"Archivist 雨",
            "description":"Original",
            "first_mes":"First",
            "system_prompt":"Main",
            "post_history_instructions":"Post",
            "mes_example":"<START>\n{{char}}: Example",
            "alternate_greetings":["Alternate A", "", "Alternate B"],
            "character_book":{"entries":[{"keys":["rain"],"content":"Clouds","unknown":[1,2]}]},
            "extensions":{"vendor.extension":{"value":42}}
          }
        }
    """.trimIndent()
    private val v3 = v2.replace("chara_card_v2", "chara_card_v3").replace("\"2.0\"", "\"3.0\"")
        .replace(
            "\"description\":\"Original\"",
            "\"description\":\"V3\",\"group_only_greetings\":[\"Group-only\"],\"unknown_v3\":{\"active\":null}",
        )

    @Test
    fun `V2 JSON and PNG retain unknown fields and editable greeting candidates`() {
        val original = codec.readJson(v2)
        val imported = codec.importCard(v2.encodeToByteArray().inputStream()).profile
        assertEquals(original, imported.card)
        assertEquals(listOf("First", "Alternate A", "Alternate B"), codec.greetings(imported))
        assertEquals(original, codec.parseCard(codec.exportJson(imported)).card)

        val exportedPng = codec.exportPng(imported)
        assertEquals(original, codec.importCard(exportedPng.inputStream()).profile.card)
        assertArrayEquals(exportedPng, codec.exportPng(imported, exportedPng))

        val edited = codec.updateCard(imported, mapOf("description" to JsonPrimitive("Edited")))
        val data = codec.cardData(edited)
        assertEquals(JsonPrimitive("Edited"), data["description"])
        assertEquals(codec.cardData(imported)["character_book"], data["character_book"])
        assertEquals(codec.cardData(imported)["extensions"], data["extensions"])
        assertEquals(original["envelope_extension"], edited.card["envelope_extension"])
        assertEquals(edited.card, codec.importCard(codec.exportPng(edited, exportedPng).inputStream()).profile.card)
    }

    @Test
    fun `PNG prefers CCV3 in compressed text and updates only card metadata`() {
        val compressed = ByteArrayOutputStream().also { sink ->
            DeflaterOutputStream(sink).use { it.write(Base64.getEncoder().encode(v3.encodeToByteArray())) }
        }.toByteArray()
        val unrelated = chunk("tEXt", "Comment\u0000Unchanged".encodeToByteArray())
        val png = appendChunks(
            portrait,
            unrelated,
            chunk("tEXt", "chara\u0000".encodeToByteArray() + Base64.getEncoder().encode(v2.encodeToByteArray())),
            chunk("zTXt", "ccv3\u0000\u0000".encodeToByteArray() + compressed),
        )

        val card = codec.importCard(png.inputStream())
        assertEquals("image/png", card.imageMimeType)
        assertArrayEquals(png, card.image)
        assertEquals(codec.readJson(v3), card.profile.card)
        assertArrayEquals(png, codec.exportPng(card.profile, png))
        assertFalse(codec.greetings(card.profile).contains("Group-only"))

        val edited = codec.updateCard(card.profile, mapOf("name" to JsonPrimitive("Edited V3")))
        val result = codec.exportPng(edited, png)
        assertEquals(edited.card, codec.importCard(result.inputStream()).profile.card)
        assertEquals(listOf("ccv3"), TavernPng.text(result, listOf("ccv3", "chara")).map { it.first }.toList())
        assertEquals(listOf("Comment" to "Unchanged"), TavernPng.text(result, listOf("Comment")).toList())
    }

    @Test
    fun `standard CHARX edits retain local portrait and other assets`() {
        val iconPath = "assets/icon/images/portrait.png"
        val assetPath = "assets/other/other/notes.txt"
        val note = "Synthetic archive asset".encodeToByteArray()
        val card = v3.replace(
            "\"unknown_v3\"",
            "\"assets\":[{\"type\":\"icon\",\"name\":\"main\",\"ext\":\"png\",\"uri\":\"embeded://$iconPath\"}],\"unknown_v3\"",
        )
        val archive = zip(iconPath to portrait, assetPath to note, "card.json" to card.encodeToByteArray())
        val imported = codec.importCard(archive.inputStream())
        assertEquals(codec.readJson(card), imported.profile.card)
        assertArrayEquals(portrait, imported.image)
        assertArrayEquals(archive, imported.charxSource)
        assertArrayEquals(archive, codec.exportCharx(imported.profile, imported.charxSource))

        val edited = codec.updateCard(imported.profile, mapOf("name" to JsonPrimitive("New title")))
        val updated = codec.exportCharx(edited, imported.charxSource)
        val entries = ZipInputStream(ByteArrayInputStream(updated)).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
        assertEquals(setOf("card.json", iconPath, assetPath), entries.keys)
        assertArrayEquals(portrait, entries[iconPath])
        assertArrayEquals(note, entries[assetPath])
        assertEquals(edited.card, codec.importCard(updated.inputStream()).profile.card)

        val badArchive = zip("card.json" to card.encodeToByteArray(), "../outside.txt" to note)
        assertThrows(IllegalArgumentException::class.java) { codec.importCard(badArchive.inputStream()) }
        assertThrows(IllegalArgumentException::class.java) { codec.exportCharx(edited) }
    }

    @Test
    fun `V2 can export a V3 CHARX with its original portrait`() {
        val original = codec.parseCard(v2)
        val updated = codec.importCard(codec.exportCharx(original, cardImage = portrait).inputStream())
        assertEquals(JsonPrimitive("chara_card_v3"), updated.profile.card["spec"])
        assertEquals(JsonPrimitive("chara_card_v2"), original.card["spec"])
        assertEquals(codec.cardData(original)["character_book"], codec.cardData(updated.profile)["character_book"])
        assertNotEquals(codec.cardData(original)["assets"], codec.cardData(updated.profile)["assets"])
        assertArrayEquals(portrait, updated.image)
    }

    @Test
    fun `portable persona preset and world book documents keep data needed by native editors`() {
        val world = """
            {"spec":"lorebook_v3","data":{"name":"Harbor","entries":[{"keys":["tide"],"content":"Harbor Lore"}]}}
        """.trimIndent()
        assertEquals(codec.readJson(world), codec.parseWorldBook(world))
        val tavernWorld = """{"entries":{"0":{"key":["rain"],"content":"Harbor Lore","custom":true}}}"""
        assertEquals(codec.readJson(tavernWorld), codec.parseWorldBook(tavernWorld))

        val preset = """
            {"name":"Test","prompts":[{"identifier":"main","content":"A"}],"prompt_order":[],
             "temperature":0.4,"proxy_password":"synthetic","custom_include_headers":"synthetic","extensions":{}}
        """.trimIndent()
        val rawPreset = codec.parsePreset(preset)
        assertEquals(codec.readJson(preset), rawPreset)
        assertEquals(
            setOf("name", "prompts", "prompt_order", "temperature"),
            codec.parsePreset(codec.exportPreset(rawPreset)).keys,
        )

        val backup = """
            {"personas":{"a.png":"Pilot","b.png":"Researcher"},
             "persona_descriptions":{"b.png":{"description":"Examines archives","position":4,"depth":2}},
             "default_persona":"b.png"}
        """.trimIndent()
        val personas = codec.parsePersonas(backup)
        assertEquals(listOf(JsonPrimitive("Researcher"), JsonPrimitive("Pilot")), personas.map { it["name"] })
        val personaChunk = "persona\u0000\u0000\u0000\u0000\u0000".encodeToByteArray() +
            codec.writeJson(personas.first()).encodeToByteArray()
        val png = appendChunks(portrait, chunk("iTXt", personaChunk))
        assertEquals(listOf(personas.first()), codec.importPersonas(png.inputStream()))
    }

    private fun appendChunks(base: ByteArray, vararg chunks: ByteArray): ByteArray =
        ByteArrayOutputStream().also { output ->
            val end = base.size - 12
            output.write(base, 0, end)
            chunks.forEach(output::write)
            output.write(base, end, 12)
        }.toByteArray()

    private fun chunk(name: String, bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { output ->
            val type = name.encodeToByteArray()
            val crc = CRC32().apply {
                update(type)
                update(bytes)
            }
            DataOutputStream(output).use {
                it.writeInt(bytes.size)
                it.write(type)
                it.write(bytes)
                it.writeInt(crc.value.toInt())
            }
        }.toByteArray()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (path, bytes) ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
}
