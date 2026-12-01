package me.rerere.rikkahub.data.sync.importer

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.context.saveContextEdit
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class DeepSeekRealArchiveAcceptanceTest {
    @Test
    fun actualArchiveProjectsEverySelectedPathAndCreatesADeviceFixture() = runBlocking {
        val archivePath = System.getenv("RIKKA_REAL_DEEPSEEK_ARCHIVE")
        assumeTrue("Set RIKKA_REAL_DEEPSEEK_ARCHIVE for this local acceptance test", !archivePath.isNullOrBlank())
        val archive = File(checkNotNull(archivePath))
        var phase = "read archive statistics"
        try {
            ZipFile(archive).use { zip ->
                val sourceEntries = zip.entries().asSequence().filter {
                    !it.isDirectory && it.name.startsWith("chat_sessions/") && it.name.count { c -> c == '/' } == 1 &&
                        it.name.endsWith(".json")
                }
                val summaries = sourceEntries.mapNotNull { entry ->
                    val source = read(zip, entry)
                    topology(source)?.let { (parents, _, leaves, depth, forks) ->
                        Summary(entry, parents.size, leaves.size, depth, forks)
                    }
                }.toList()
                val bySize = compareBy<Summary> { it.nodes }.thenBy { it.entry.name }
                val selected = linkedMapOf(
                    "minimal" to summaries.minWith(bySize),
                    "minimal-branch" to summaries.filter { it.leaves >= 2 }.minWith(bySize),
                    "nested" to summaries.filter { it.forks >= 2 }.minWith(bySize),
                    "deep" to summaries.maxWith(compareBy<Summary> { it.depth }.thenBy { it.leaves }),
                    "wide" to summaries.maxWith(compareBy<Summary> { it.leaves }.thenBy { it.depth }),
                ).map { (name, summary) -> Case(name, read(zip, summary.entry)) }
                val byId = selected.groupBy { stableId("deepseek:session:${it.source.text("id")}") }
                val checked = mutableSetOf<String>()
                var parsedAttachments = 0
                phase = "run production importer"
                val imported = DeepSeekImporter.importStreaming(
                    archive,
                    Uuid.parse("de455ee5-b8c4-4737-bfa1-1f43dbf6d625"),
                    saveAttachment = {
                        "file:///local-acceptance/${++parsedAttachments}"
                    },
                ) { history ->
                    byId[history.conversation.id.toString()].orEmpty().forEach { case ->
                        phase = case.name
                        verify(history, case)
                        checked += case.name
                    }
                    phase = "run production importer"
                    true
                }
                check(imported.importedConversations == summaries.size)
                check(imported.addedMessages == summaries.sumOf { it.nodes })
                check(imported.skippedEmptyConversations + imported.importedConversations ==
                    zip.entries().asSequence().count { it.name.startsWith("chat_sessions/") && it.name.endsWith(".json") && it.name.count { c -> c == '/' } == 1 })
                check(checked == selected.map { it.name }.toSet())
                println("DEEPSEEK_REAL sessions=${imported.importedConversations} nodes=${imported.addedMessages}" +
                    " empty=${imported.skippedEmptyConversations} missingAttachments=${imported.missingAttachments}" +
                    " resolvedAttachments=$parsedAttachments")
                phase = "write optional device fixture"
                System.getenv("RIKKA_REAL_DEEPSEEK_SLICE")?.takeIf { it.isNotBlank() }?.let { path ->
                    val output = File(path)
                    check(output.canonicalFile != archive.canonicalFile)
                    writeDeviceSlice(zip, output, selected)
                }
            }
        } catch (error: Exception) {
            // JSON decoding errors can contain a source excerpt. Keep only the failing stage and type.
            throw AssertionError("Real DeepSeek acceptance failed at $phase (${error.javaClass.simpleName})")
        }
        Unit
    }

    private fun verify(history: DeepSeekHistory, case: Case) {
        val source = checkNotNull(topology(case.source))
        val session = "deepseek:session:${case.source.text("id")}"
        val expectedNode = source.parents.keys.associateWith { stableId("$session:node:$it") }
        val links = history.links.associateBy { it.id }
        val messages = history.conversation.messageNodes.associateBy { it.id.toString() }
        check(links.keys == expectedNode.values.toSet() && messages.keys == links.keys)
        for ((id, parent) in source.parents) {
            val link = links.getValue(expectedNode.getValue(id))
            check(link.nodeId == expectedNode.getValue(id))
            check(link.parentId == parent?.let(expectedNode::getValue))
            check(link.messageId == stableId("$session:message:$id"))
            check(messages.getValue(link.nodeId).currentMessage.id.toString() == link.messageId)
        }
        check(history.selectedTip == source.selected?.let(expectedNode::getValue))
        val tips = (listOfNotNull(source.selected) + source.leaves).distinct()
        val tree = ConversationTree(history.links, tips.mapIndexed { index, id ->
            ConversationBranchEntity("fixture-$index", history.conversation.id.toString(), expectedNode.getValue(id), index == 0)
        })
        check(tree.reachableLinks() == links.keys)
        for (tip in tips) {
            val rawPath = generateSequence(tip) { source.parents.getValue(it) }.toList().asReversed()
            val path = tree.path(expectedNode.getValue(tip))
            check(path.map { it.messageId } == rawPath.map { stableId("$session:message:$it") })
        }

        val mainPath = history.conversation.copy(messageNodes = tree.path(tree.branches.first().tipId)
            .map { messages.getValue(it.nodeId) })
        val restored = JsonInstant.decodeFromString<List<UIMessage>>(JsonInstant.encodeToString(mainPath.currentMessages))
        check(restored == mainPath.currentMessages)
        val anchor = mainPath.currentMessages.first()
        val fork = checkNotNull(mainPath.fork(anchor.id, emptySet()) { it + ".copy" })
        check(fork.currentMessages.single().id == anchor.id && fork.messageNodes.single().id != mainPath.messageNodes.first().id)
        val deleted = checkNotNull(mainPath.deleteMessage(anchor.id))
        check(deleted.currentMessages.map { it.id } == mainPath.currentMessages.drop(1).map { it.id })
        val saved = anchor.saveContextEdit(anchor.parts + UIMessagePart.Text("Acceptance edit"))
        check(saved.contextState.originalParts == anchor.parts && saved.id == anchor.id)
        println("DEEPSEEK_CASE ${case.name} nodes=${source.parents.size} leaves=${source.leaves.size}" +
            " depth=${source.depth} nestedForks=${source.forks} verifiedEndpoints=${tips.size}")
    }

    private fun writeDeviceSlice(source: ZipFile, output: File, cases: List<Case>) {
        // Use fresh session IDs to exercise the actual importer without colliding with previous emulator runs.
        val run = Uuid.random()
        val attachments = linkedSetOf<String>()
        val records = mutableListOf<JsonObject>()
        ZipOutputStream(output.outputStream().buffered()).use { target ->
            fun write(name: String, body: ByteArray) {
                target.putNextEntry(ZipEntry(name))
                target.write(body)
                target.closeEntry()
            }
            write("manifest.json", source.getInputStream(source.getEntry("manifest.json")).use { it.readBytes() })
            for (case in cases) {
                val identity = "acceptance:$run:${case.name}"
                val transformed = JsonObject(case.source + ("id" to JsonPrimitive(identity)))
                write("chat_sessions/${case.name}.json", transformed.toString().encodeToByteArray())
                case.source.getValue("messages").jsonArray.forEach { message ->
                    (message.jsonObject["fragments"] as? JsonArray).orEmpty().forEach { fragment ->
                        (fragment.jsonObject["files"] as? JsonArray).orEmpty().mapNotNullTo(attachments) {
                            it.jsonObject.text("export_path")
                        }
                    }
                }
                val topology = checkNotNull(topology(case.source))
                val prefix = "deepseek:session:$identity"
                records += buildJsonObject {
                    put("name", case.name)
                    put("id", stableId(prefix))
                    put("selected", topology.selected?.let { JsonPrimitive(stableId("$prefix:node:$it")) } ?: JsonNull)
                    put("links", JsonArray(topology.parents.map { (node, parent) ->
                        buildJsonObject {
                            put("id", stableId("$prefix:node:$node"))
                            put("parent", parent?.let { JsonPrimitive(stableId("$prefix:node:$it")) } ?: JsonNull)
                            put("message", stableId("$prefix:message:$node"))
                        }
                    }))
                }
            }
            for (path in attachments) {
                val entry = source.getEntry(path) ?: continue
                target.putNextEntry(ZipEntry(path))
                source.getInputStream(entry).use { it.copyTo(target) }
                target.closeEntry()
            }
            write("acceptance/topology.json", JsonArray(records).toString().encodeToByteArray())
        }
    }

    private fun topology(source: JsonObject): Topology? {
        val rows = source.getValue("messages").jsonArray
        if (rows.isEmpty()) return null
        val parents = rows.associate { row -> checkNotNull(row.jsonObject.text("id")) to row.jsonObject.text("parent_id") }
        check(parents.size == rows.size)
        val children = parents.keys.groupBy { parents.getValue(it) }
        val pending = ArrayDeque(children[null].orEmpty().map { Triple(it, 1, 0) })
        var visited = 0
        var depth = 0
        var forks = 0
        while (pending.isNotEmpty()) {
            val (id, level, ancestors) = pending.removeFirst()
            val successors = children[id].orEmpty()
            visited++
            depth = maxOf(depth, level)
            forks = maxOf(forks, ancestors)
            successors.forEach { pending.add(Triple(it, level + 1, ancestors + if (successors.size > 1) 1 else 0)) }
        }
        check(visited == parents.size)
        return Topology(parents, source.text("current_message_id"), parents.keys.filter { it !in children }, depth, forks)
    }

    private fun read(zip: ZipFile, entry: ZipEntry): JsonObject =
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { JsonInstant.parseToJsonElement(it.readText()).jsonObject }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    private fun stableId(value: String): String = UUID.nameUUIDFromBytes(value.encodeToByteArray()).toString()

    private data class Topology(
        val parents: Map<String, String?>,
        val selected: String?,
        val leaves: List<String>,
        val depth: Int,
        val forks: Int,
    )

    private data class Summary(val entry: ZipEntry, val nodes: Int, val leaves: Int, val depth: Int, val forks: Int)
    private data class Case(val name: String, val source: JsonObject)
}
