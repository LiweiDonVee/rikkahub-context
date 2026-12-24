package me.rerere.rikkahub.data.ai.coreassistant

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/**
 * Two invocations with -e coreUpgrade true on a disposable emulator. Run seed on .24 or
 * seedPublic on .11, install .25 with -r, then run verify or verifyPublic without clearing data.
 */
@RunWith(AndroidJUnit4::class)
class CoreUpgradeIntegrationTest {
    private val id = Uuid.parse("43b6e1ab-a2e2-429d-8917-9aa45083b419")
    private val koin get() = GlobalContext.get()
    private val repo get() = koin.get<ConversationRepository>()
    private val service get() = koin.get<ChatService>()
    private val store get() = koin.get<SettingsStore>()
    private val drafts get() = koin.get<ChatDraftStore>()

    private fun fixture(version: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coreUpgrade") == "true")
        assumeTrue(Build.MODEL.startsWith("sdk"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(version, context.packageManager.getPackageInfo(context.packageName, 0).versionName)
    }

    @Test
    fun seedPublic() = runBlocking {
        fixture("3.4.0-context.11")
        seedChat()
        // Drive the installed Settings serializer. The constructor and copy signature changed since .11.
        store.update { settings ->
            val codec = Settings.serializer()
            val body = Json.encodeToJsonElement(codec, settings).jsonObject
            val old = body["modeInjections"]?.jsonArray.orEmpty()
            val mode = Json.parseToJsonElement("""{"name":"Legacy plain mode","content":"Original mode text"}""")
            val backup = Json.parseToJsonElement("""{"bucket":"upgrade-fixture"}""")
            Json.decodeFromJsonElement(codec, JsonObject(body + mapOf(
                "modeInjections" to JsonArray(old + mode),
                "s3Config" to backup,
            )))
        }
        assertEquals("Original mode text", store.awaitLoaded().modeInjections.single { it.name == "Legacy plain mode" }.content)
        checkChat()
    }

    private suspend fun seedChat() {
        require(repo.getConversationById(id) == null)
        val start = UIMessage.user("Legacy question")
        val original = UIMessage.assistant("Legacy first answer")
        val chat = Conversation.ofId(id, assistantId = store.awaitLoaded().assistantId,
            messages = listOf(MessageNode.of(start), MessageNode.of(original))).copy(title = "Upgrade fixture")
        repo.insertConversation(chat)
        service.createConversationBranch(id, start.id)
        service.insertContextMessages(id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Legacy second answer")))
        // Use the previous app's serializer and on-disk writer.
        drafts.save(id, Json.decodeFromString(ChatDraft.serializer(), """{"text":"Unsent legacy draft"}"""))
    }

    @Test
    fun seed() = runBlocking {
        fixture("3.4.0-context.24")
        seedChat()
        // Decode with the installed version, so the pre-upgrade writer owns all defaults.
        val legacyMode = Json.decodeFromString<PromptInjection.ModeInjection>(
            """{"name":"Legacy parallel mode","sequence":[{"parts":[{"kind":"reasoning","text":"plan"},
                {"kind":"tool","toolName":"left","result":"one"},
                {"kind":"tool","toolName":"right","parallel":true,"result":"two"}]}]}"""
        )
        store.update { it.copy(modeInjections = it.modeInjections + legacyMode) }
        checkStoredData()
    }

    @Test
    fun verifyPublic() = runBlocking {
        fixture("3.4.1-context.25")
        checkChat()
        val mode = store.awaitLoaded().modeInjections.single { it.name == "Legacy plain mode" }
        assertEquals("Original mode text", mode.content)
        assertTrue(mode.sequence.isEmpty())
        val backup = store.awaitLoaded().s3Config
        assertEquals("upgrade-fixture", backup.bucket)
        assertEquals("rikkahub_backups/", backup.backupPrefix())
        assertEquals("tablet/archive/", backup.copy(path = " /tablet/archive/ ").backupPrefix())
        assertEquals("", backup.copy(path = "/").backupPrefix())
        checkNewDefaults()
    }

    @Test
    fun verify() = runBlocking {
        fixture("3.4.1-context.25")
        checkStoredData()
        checkNewDefaults()
    }

    private suspend fun checkNewDefaults() {
        val settings = store.awaitLoaded()
        assertFalse(settings.coreAssistant.enabled)
        assertTrue(settings.assistants.none { it.id == CORE_ASSISTANT_ID })
        assertNull(requireNotNull(drafts.load(id)).coreTarget)
        assertFalse(settings.isCoreConversation(requireNotNull(repo.getConversationById(id))))
        // A clean prior installation has no selected model. Request assembly needs one even for a local preview.
        val model = Model(modelId = "upgrade-fixture", abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(name = "Preview", baseUrl = "http://127.0.0.1:1/v1", models = listOf(model))
        try {
            store.update { it.copy(providers = it.providers + provider, chatModelId = model.id) }
            assertFalse(settings.assistants.any { it.enableSkillAuthoring })
            assertFalse(repo.getConversationById(id)?.config?.enableSkillAuthoring == true)
            assertFalse(service.authorizedContextTools(id).any {
                it.name.startsWith("rikka_") || it.name == "propose_skill" || it.name == "read_skill_source"
            })
        } finally {
            store.update { settings }
        }
        service.deleteConversation(id)
    }

    private suspend fun checkStoredData() {
        val mode = store.awaitLoaded().modeInjections.single { it.name == "Legacy parallel mode" }
        val parts = mode.sequence.single().parts
        assertEquals("plan", parts.first().text)
        assertEquals(listOf("left", "right"), parts.drop(1).map { it.toolName })
        assertEquals(listOf("one", "two"), parts.drop(1).map { it.result })
        assertEquals(listOf(false, true), parts.drop(1).map { it.parallel })
        checkChat()
    }

    private suspend fun checkChat() {
        val chat = requireNotNull(repo.getConversationById(id))
        assertEquals("Upgrade fixture", chat.title)
        assertEquals(store.awaitLoaded().assistantId, chat.assistantId)
        assertEquals(listOf("Legacy question", "Legacy second answer"), chat.currentMessages.map { it.toText() })
        val old = repo.getConversationTree(id).branches.single { !it.active }
        assertEquals("Legacy first answer", repo.getBranchConversation(id, old.id)?.currentMessages?.last()?.toText())
        assertEquals("Unsent legacy draft", drafts.load(id)?.text)
    }
}
