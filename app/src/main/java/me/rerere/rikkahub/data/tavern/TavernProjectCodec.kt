package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.TavernProfile
import me.rerere.rikkahub.data.model.copyPresetMessageFiles
import me.rerere.rikkahub.utils.JsonInstant
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class TavernProjectAssetSource(
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val open: () -> InputStream,
)

@Serializable
internal data class TavernProjectAsset(
    val path: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
) {
    val reference: String get() = PROJECT_FILE_PREFIX + path
}

internal data class RestoredTavernProject(
    val archive: TavernChatArchive,
    val assistant: Assistant?,
    val requests: TavernProjectRequests?,
    val restoredUrls: Set<String>,
)

internal object TavernProjectCodec {
    @OptIn(ExperimentalSerializationApi::class)
    fun write(
        output: OutputStream,
        archive: TavernChatArchive,
        assistant: Assistant,
        requests: TavernProjectRequests? = null,
        resolveLocal: (String) -> TavernProjectAssetSource?,
    ) {
        val attachments = linkedMapOf<Pair<Boolean, String>, Pair<TavernProjectAsset, TavernProjectAssetSource>>()
        fun keep(url: String, fromAssistant: Boolean): String {
            return attachments.getOrPut(fromAssistant to url) {
                require(attachments.size < MAX_ASSETS) { "The project contains too many local files." }
                val source = requireNotNull(resolveLocal(url)) { "The project needs an unavailable local attachment." }
                require(source.sizeBytes in 0..MAX_TAVERN_FILE_BYTES.toLong()) { "A project attachment is too large." }
                val extension = source.displayName.substringAfterLast('.', "").lowercase()
                    .takeIf(SAFE_EXTENSION::matches) ?: "bin"
                val path = "assets/${attachments.size + 1}.$extension"
                val name = source.displayName.takeIf(::validDisplayName) ?: path.substringAfterLast('/')
                TavernProjectAsset(path, name, source.mimeType, source.sizeBytes) to source
            }.first.reference
        }

        val profile = assistant.tavernProfile?.let {
            TavernProfileCodec.validateCard(it.card)
            TavernProjectAssistant(
                name = assistant.name,
                profile = it.portable(),
                avatar = when (val avatar = assistant.avatar) {
                    is Avatar.Image -> if (avatar.url.startsWith("file:")) avatar else Avatar.Dummy
                    else -> avatar
                },
                background = assistant.background?.takeIf { url -> url.startsWith("file:") },
                useAssistantAvatar = assistant.useAssistantAvatar,
                systemPrompt = assistant.systemPrompt,
                presetMessages = assistant.presetMessages,
            ).mapAttachments { url -> keep(url, fromAssistant = true) }
        }
        val portableArchive = archive.mapAttachments { url -> keep(url, fromAssistant = false) }
        val portableRequests = requests?.takeUnless { it.isEmpty }?.mapAttachments { url ->
            keep(url, fromAssistant = false)
        }?.also { it.validate(portableArchive) }
        val manifest = TavernProjectManifest(
            format = PROJECT_FORMAT,
            version = 1,
            assistant = profile,
            assets = attachments.values.map { it.first },
        )
        val budget = ProjectBudget()
        ZipOutputStream(output).use { zip ->
            zip.writeEntry(MANIFEST, MAX_MANIFEST, budget) { manifestOutput ->
                JsonInstant.encodeToStream(manifest, manifestOutput)
            }
            zip.writeEntry(BRANCHES, MAX_HISTORY, budget, portableArchive::write)
            zip.writeEntry(ACTIVE_CHAT, MAX_HISTORY, budget) { jsonl ->
                val active = portableArchive.activeConversation()
                val compatible = active.copy(messageNodes = active.messageNodes.map { node ->
                    node.copy(messages = copyPresetMessageFiles(node.messages) {
                        it.removePrefix(PROJECT_FILE_PREFIX)
                    })
                })
                val writer = jsonl.bufferedWriter()
                TavernChatJsonl.write(compatible, assistant.name, writer)
                writer.flush()
            }
            if (portableRequests != null) {
                zip.writeEntry(REQUESTS, MAX_HISTORY, budget) {
                    JsonInstant.encodeToStream(portableRequests, it)
                }
            }
            for ((asset, source) in attachments.values) {
                zip.writeEntry(asset.path, asset.sizeBytes, budget) { assetOutput ->
                    val bytesCopied = source.open().use { input ->
                        input.copyTavernBytes(assetOutput, asset.sizeBytes.toInt())
                    }
                    require(bytesCopied.toLong() == asset.sizeBytes) { "A project attachment changed during export." }
                }
            }
        }
    }

    /** The caller owns cleanup of files written by [save] if anything later fails. */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun read(
        input: InputStream,
        save: suspend (TavernProjectAsset, ByteArray) -> String,
    ): RestoredTavernProject {
        val budget = ProjectBudget()
        ZipInputStream(input).use { zip ->
            val manifest = zip.readEntry(MANIFEST, MAX_MANIFEST, budget) {
                JsonInstant.decodeFromStream<TavernProjectManifest>(it)
            }
            require(manifest.format == PROJECT_FORMAT && manifest.version == 1) { "Unsupported Tavern project format." }
            val archive = zip.readEntry(BRANCHES, MAX_HISTORY, budget, TavernChatArchive::read)
            zip.readEntry(ACTIVE_CHAT, MAX_HISTORY, budget) { }
            var next = zip.nextEntry
            val requests = if (next != null && next.name == REQUESTS && !next.isDirectory) {
                val stored = zip.readBody(MAX_HISTORY, budget) {
                    JsonInstant.decodeFromStream<TavernProjectRequests>(it)
                }
                stored.validate(archive)
                next = zip.nextEntry
                stored
            } else {
                null
            }

            val assetsByPath = manifest.assets.associateBy { it.path }
            require(
                manifest.assets.size <= MAX_ASSETS && assetsByPath.size == manifest.assets.size &&
                    manifest.assets.all {
                        SAFE_ASSET_PATH.matches(it.path) && validDisplayName(it.displayName) &&
                            it.mimeType.length in 1..255 && it.mimeType.none(Char::isISOControl) &&
                            it.sizeBytes in 0..MAX_TAVERN_FILE_BYTES.toLong()
                    }
            ) { "Invalid Tavern project attachment manifest." }
            val profile = manifest.assistant
            profile?.let { TavernProfileCodec.validateCard(it.profile.card) }
            val assistantReferences = mutableSetOf<String>()
            profile?.mapAttachments { it.also(assistantReferences::add) }
            val chatReferences = mutableSetOf<String>()
            archive.mapAttachments { it.also(chatReferences::add) }
            requests?.mapAttachments { it.also(chatReferences::add) }
            require(
                assistantReferences.intersect(chatReferences).isEmpty() &&
                    (assistantReferences + chatReferences) == manifest.assets.mapTo(mutableSetOf()) { it.reference }
            ) { "Tavern project attachment references do not match the manifest." }

            val urls = mutableMapOf<String, String>()
            while (true) {
                val entry = next ?: break
                val asset = assetsByPath[entry.name]
                require(asset != null && !entry.isDirectory && asset.reference !in urls) {
                    "Unexpected Tavern project attachment."
                }
                val bytes = ProjectEntryInput(zip, asset.sizeBytes, budget).readTavernBytes(asset.sizeBytes.toInt())
                require(bytes.size.toLong() == asset.sizeBytes) { "Incomplete Tavern project attachment." }
                zip.closeEntry()
                val url = save(asset, bytes)
                require(url.startsWith("file:")) { "Project attachments require a managed local URL." }
                urls[asset.reference] = url
                next = zip.nextEntry
            }
            require(urls.size == manifest.assets.size) { "The Tavern project is missing attachments." }

            return RestoredTavernProject(
                archive = archive.mapAttachments(urls::getValue),
                assistant = profile?.mapAttachments(urls::getValue)?.restore(),
                requests = requests?.mapAttachments(urls::getValue),
                restoredUrls = urls.values.toSet(),
            )
        }
    }

    private fun validDisplayName(name: String): Boolean =
        name.length in 1..255 && name.none { it == '/' || it == '\\' || it.isISOControl() }
}

@Serializable
private data class TavernProjectManifest(
    val format: String,
    val version: Int,
    val assistant: TavernProjectAssistant? = null,
    val assets: List<TavernProjectAsset> = emptyList(),
)

@Serializable
private data class TavernProjectAssistant(
    val name: String,
    val profile: TavernProfile,
    val avatar: Avatar,
    val background: String? = null,
    val useAssistantAvatar: Boolean = false,
    val systemPrompt: String = "",
    val presetMessages: List<UIMessage> = emptyList(),
) {
    fun mapAttachments(transform: (String) -> String): TavernProjectAssistant = copy(
        profile = profile.copy(
            cardImageUri = profile.cardImageUri?.let(transform),
            charxSourceUri = profile.charxSourceUri?.let(transform),
        ),
        avatar = (avatar as? Avatar.Image)?.let { Avatar.Image(transform(it.url)) } ?: avatar,
        background = background?.let(transform),
        presetMessages = copyPresetMessageFiles(presetMessages, transform),
    )

    fun restore(): Assistant = Assistant(
        name = name,
        tavernProfile = profile.portable(),
        avatar = avatar,
        background = background,
        useAssistantAvatar = useAssistantAvatar,
        systemPrompt = systemPrompt,
        presetMessages = presetMessages,
    )
}

private fun TavernProfile.portable(): TavernProfile = copy(
    preset = preset?.let(TavernProfileCodec::portablePreset),
)

private fun TavernChatArchive.activeConversation(): Conversation {
    val active = branches.singleOrNull { it.active } ?: return conversation
    val byPath = links.associateBy { it.id }
    val byNode = conversation.messageNodes.associateBy { it.id }
    val messages = generateSequence(active.tipId?.let(byPath::getValue)) { link ->
        link.parentId?.let(byPath::getValue)
    }.map { link ->
        val node = byNode.getValue(link.nodeId)
        node.copy(selectIndex = node.messages.indexOfFirst { it.id == link.messageId })
    }.toList().asReversed()
    return conversation.copy(messageNodes = messages)
}

private fun ZipOutputStream.writeEntry(
    name: String,
    limit: Long,
    budget: ProjectBudget,
    body: (OutputStream) -> Unit,
) {
    putNextEntry(ZipEntry(name))
    body(ProjectEntryOutput(this, limit, budget))
    closeEntry()
}

private fun <T> ZipInputStream.readEntry(
    name: String,
    limit: Long,
    budget: ProjectBudget,
    body: (InputStream) -> T,
): T {
    val entry = nextEntry
    require(entry != null && !entry.isDirectory && entry.name == name) { "Incomplete Tavern project archive." }
    return readBody(limit, budget, body)
}

private fun <T> ZipInputStream.readBody(
    limit: Long,
    budget: ProjectBudget,
    body: (InputStream) -> T,
): T {
    val input = ProjectEntryInput(this, limit, budget)
    val value = body(input)
    input.copyTavernBytes(null, limit.toInt())
    closeEntry()
    return value
}

private class ProjectBudget {
    private var bytes = 0L

    fun add(count: Int) {
        bytes += count
        require(bytes <= MAX_PROJECT) { "Tavern project is too large." }
    }
}

private class ProjectEntryInput(
    input: InputStream,
    private val limit: Long,
    private val budget: ProjectBudget,
) : FilterInputStream(input) {
    private var bytes = 0L

    override fun read(): Int = super.read().also { if (it >= 0) consume(1) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) consume(it) }

    override fun close() = Unit

    private fun consume(count: Int) {
        bytes += count
        require(bytes <= limit) { "Tavern project entry is too large." }
        budget.add(count)
    }
}

private class ProjectEntryOutput(
    private val output: OutputStream,
    private val limit: Long,
    private val budget: ProjectBudget,
) : OutputStream() {
    private var bytes = 0L

    override fun write(value: Int) {
        consume(1)
        output.write(value)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        consume(length)
        output.write(buffer, offset, length)
    }

    private fun consume(count: Int) {
        bytes += count
        require(bytes <= limit) { "Tavern project entry is too large." }
        budget.add(count)
    }
}

private const val PROJECT_FORMAT = "rikkahub.tavern-project"
private const val MANIFEST = "project.json"
private const val BRANCHES = "branches.rikka.json"
private const val ACTIVE_CHAT = "chat.jsonl"
private const val REQUESTS = "requests.rikka.json"
private const val PROJECT_FILE_PREFIX = "file:///rikka-tavern-project/"
private const val MAX_ASSETS = 4096
private const val MAX_MANIFEST = 32L * 1024 * 1024
private const val MAX_HISTORY = 128L * 1024 * 1024
private const val MAX_PROJECT = 512L * 1024 * 1024
private val SAFE_EXTENSION = Regex("[a-z0-9]{1,12}")
private val SAFE_ASSET_PATH = Regex("""assets/[1-9]\d{0,3}\.[a-z0-9]{1,12}""")
