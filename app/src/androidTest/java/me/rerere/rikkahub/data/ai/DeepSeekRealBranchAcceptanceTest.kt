package me.rerere.rikkahub.data.ai

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.importer.DeepSeekMigrator
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class DeepSeekRealBranchAcceptanceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun importedPathsCanBeCopiedDeletedReopenedAndSavedWithoutDispatch() = runBlocking {
        val name = InstrumentationRegistry.getArguments().getString("realBranchSlice")
        assumeTrue("Stage the JVM-produced slice under the app cache and pass realBranchSlice", name != null)
        requireNotNull(name)
        val archive = File(context.cacheDir, name).canonicalFile
        check(archive.parentFile == context.cacheDir.canonicalFile)
        val koin = GlobalContext.get()
        val repository = koin.get<ConversationRepository>()
        val service = koin.get<ChatService>()
        val migrator = koin.get<DeepSeekMigrator>()
        val settings = koin.get<SettingsStore>()
        val originalSettings = settings.awaitLoaded()
        val assistantId = DeepSeekMigrator.DEEPSEEK_ASSISTANT_ID
        val owned = linkedSetOf<Uuid>()
        var phase = "read fixture topology"
        try {
            val samples = readSamples(archive)
            val response = """{"id":"acceptance","model":"acceptance","choices":[{"index":0,"message":{"role":"assistant","content":"Control reply"},"finish_reason":"stop"}]}"""
            LoopbackProvider(response).use { loopback ->
                val model = Model(modelId = "acceptance")
                val provider = ProviderSetting.OpenAI(name = "Acceptance loopback", baseUrl = loopback.baseUrl, models = listOf(model))
                val assistant = Assistant(id = assistantId, name = "Real branch acceptance", chatModelId = model.id, streamOutput = false)
                settings.update { current ->
                    current.copy(providers = listOf(provider), assistants = current.assistants.filterNot { it.id == assistantId } + assistant)
                }
                phase = "positive transport control"
                val control = Conversation.ofId(
                    Uuid.random(), assistantId = assistantId, messages = listOf(MessageNode.of(UIMessage.user("Local control request"))),
                ).copy(title = "Local acceptance control")
                repository.insertConversation(control)
                owned += control.id
                val gate = service.previewContextRequest(control.id, control.currentMessages.single().id, continueAfter = true)
                val review = withTimeout(12_000) { gate.preview.filterNotNull().first() }
                gate.confirm(review.body)
                check(withContext(Dispatchers.IO) { loopback.bodies.poll(12, TimeUnit.SECONDS) }?.contains("Local control request") == true)
                withTimeout(12_000) { service.getGenerationJobStateFlow(control.id).first { it == null } }
                check(service.contextRequestStore.observe(control.id).first().single().attempts == 1)
                check(loopback.bodies.isEmpty())

                phase = "migrate and replay slice"
                check(samples.all { repository.getConversationById(it.id) == null })
                owned += samples.map { it.id }
                val first = migrator.import(archive.toUri())
                val repeat = migrator.import(archive.toUri())
                check(first.importedConversations == samples.size && first.addedMessages == samples.sumOf { it.links.size })
                check(repeat.importedConversations == 0 && repeat.addedMessages == 0 &&
                    repeat.skippedExistingConversations == samples.size)
                val casesByName = samples.associateBy { it.name }
                for (sample in samples) {
                    phase = "${sample.name} topology and path"
                    val tree = repository.getConversationTree(sample.id)
                    val active = tree.branches.single { it.active }
                    check(tree.links.associate { it.id to Link(it.parentId, it.messageId) } == sample.links)
                    check(tree.branches.mapNotNull { it.tipId }.toSet() == sample.ends)
                    check(tree.branches.size == sample.ends.size)
                    if (sample.selected != null) check(active.tipId == sample.selected)
                    val source = checkNotNull(repository.getConversationById(sample.id))
                    check(source.assistantId == assistantId && settings.awaitLoaded().getChatModelOf(source)?.id == model.id)
                    check(source.messageIds() == sample.path(active.tipId))

                    val alternative = tree.branches.filterNot { it.active }.maxByOrNull { sample.path(it.tipId).size }
                    val chosen = alternative ?: active
                    val chosenPath = sample.path(chosen.tipId)
                    val selected = checkNotNull(repository.getBranchConversation(sample.id, chosen.id))
                    check(selected.messageIds() == chosenPath)

                    phase = "${sample.name} inactive copy"
                    val target = Conversation.ofId(Uuid.random(), assistantId = assistantId).copy(title = "Local copy destination")
                    repository.insertConversation(target)
                    owned += target.id
                    val origin = selected.currentMessages.last()
                    val placed = service.copyContextMessages(
                        sample.id, setOf(origin.id), target.id, ContextInsertionPosition.End, "original", chosen.id,
                    )
                    val copied = checkNotNull(repository.getConversationById(target.id)).messageNodes.single()
                    check(placed.single() == copied.id && copied.id != selected.messageNodes.last().id)
                    check(copied.currentMessage.id != origin.id && copied.currentMessage.toText() == origin.toText())
                    check(copied.currentMessage.contextState.sources.single().messageId == origin.id.toString())
                    check(repository.getConversationTree(sample.id).branches.single { it.active }.id == active.id)

                    phase = "${sample.name} switch and delete"
                    val switched = service.switchConversationBranch(sample.id, chosen.id)
                    check(switched.messageIds() == chosenPath)
                    val victim = chosenPath.firstOrNull { it in sample.path(active.tipId) } ?: chosenPath.first()
                    service.deleteMessage(sample.id, Uuid.parse(victim))
                    val after = chosenPath.filterNot { it == victim }
                    check(checkNotNull(repository.getConversationById(sample.id)).messageIds() == after)
                    if (alternative != null) {
                        val originalPath = sample.path(active.tipId)
                        check(checkNotNull(repository.getBranchConversation(sample.id, active.id)).messageIds() == originalPath)
                        check(service.switchConversationBranch(sample.id, active.id).messageIds() == originalPath)
                        check(service.switchConversationBranch(sample.id, chosen.id).messageIds() == after)
                    }

                    phase = "${sample.name} stored edit"
                    val edited = checkNotNull(repository.getConversationById(sample.id)).currentMessages.lastOrNull()
                    if (edited != null) {
                        service.saveContextMessage(sample.id, edited.id, edited.parts + UIMessagePart.Text("Locally saved"))
                        val saved = checkNotNull(repository.getConversationById(sample.id)).currentMessages.last()
                        check(saved.id == edited.id && saved.parts.last() == UIMessagePart.Text("Locally saved"))
                    }

                    if (sample.name == "nested") {
                        phase = "standalone copy of an imported path"
                        val prefix = checkNotNull(repository.getConversationById(sample.id)).currentMessages
                        val fork = service.forkConversationAtMessage(sample.id, prefix.first().id)
                        owned += fork.id
                        check(checkNotNull(repository.getConversationById(fork.id)).messageIds() == listOf(prefix.first().id.toString()))
                    }
                    android.util.Log.i("DeepSeekBranchAcceptance", "case=${sample.name} links=${sample.links.size} " +
                        "endpoints=${sample.ends.size} loadedPath=${chosenPath.size} room=pass")
                }

                phase = "prepare UI target on an imported path"
                val uiSample = casesByName.getValue("minimal-branch")
                val beforeUi = repository.getConversationTree(uiSample.id)
                val selectedUi = beforeUi.branches.first { !it.active }
                val destination = checkNotNull(repository.getBranchConversation(uiSample.id, selectedUi.id))
                val branchNumber = beforeUi.branches.indexOf(selectedUi) + 1
                val marker = UIMessagePart.Text("Local acceptance edit anchor")
                val localMessage = destination.currentMessages.last()
                service.switchConversationBranch(uiSample.id, selectedUi.id)
                service.saveContextMessage(uiSample.id, localMessage.id, listOf(marker))
                service.switchConversationBranch(uiSample.id, beforeUi.branches.single { it.active }.id)
                val expectedTitle = checkNotNull(repository.getConversationById(uiSample.id)).title
                phase = "open imported chat before using toolbar"
                openChat(uiSample.id).use {
                    waitFor { findLabel(expectedTitle) != null }
                    phase = "activate the conversation toolbar menu"
                    openToolbarMenu(expectedTitle)
                    phase = "open real branch tree from toolbar menu"
                    val treeTitle = context.getString(R.string.chat_branch_tree_title)
                    clickLabel(treeTitle)
                    phase = "select inactive branch endpoint and return to chat"
                    val branchLabel = context.getString(R.string.chat_branch_tree_path, branchNumber)
                    clickLabel(branchLabel)
                    waitFor { findLabel(treeTitle) == null && findLabel(expectedTitle) != null && findLabel(marker.text) != null }
                    check(repository.getConversationTree(uiSample.id).branches.single { it.active }.id == selectedUi.id)
                    if (localMessage.role == MessageRole.USER) {
                        phase = "open editor from user message"
                        clickLabel(marker.text)
                    } else {
                        phase = "open imported message menu"
                        openMessageActions(marker.text)
                        phase = "open editor from message menu"
                        clickLabel(context.getString(R.string.edit))
                    }
                    val replacement = "Saved from the real branch editor"
                    phase = "change editor text and Save"
                    setField(marker.text, replacement)
                    clickLabel("保存")
                    waitFor { findLabel(replacement) != null && findLabel("编辑消息") == null }
                    phase = "read UI save from Room"
                    val fromRoom = checkNotNull(repository.getConversationById(uiSample.id)).currentMessages.last()
                    check(fromRoom.id == localMessage.id && fromRoom.toText() == replacement)
                }
                phase = "reopen imported conversation"
                openChat(uiSample.id).use {
                    waitFor { findLabel("Saved from the real branch editor") != null }
                }

                phase = "request-count readback"
                check(withContext(Dispatchers.IO) { loopback.bodies.poll(1_500, TimeUnit.MILLISECONDS) } == null)
                for (id in owned - control.id) {
                    check(service.getGenerationJobStateFlow(id).first() == null)
                    check(service.contextRequestStore.observe(id).first().isEmpty())
                }
                android.util.Log.i("DeepSeekBranchAcceptance", "ui=branch_picker_save_reopen controlRequests=1 mutationRequests=0")
            }
        } catch (error: Exception) {
            throw AssertionError("Real branch device acceptance failed at $phase (${error.javaClass.simpleName})")
        } finally {
            withContext(NonCancellable) {
                for (id in owned.toList().asReversed()) {
                    service.stopGeneration(id)
                    service.deleteConversation(id)
                }
                settings.update { it.copy(providers = originalSettings.providers, assistants = originalSettings.assistants) }
                archive.delete()
            }
        }
        Unit
    }

    private fun readSamples(archive: File): List<Sample> = ZipFile(archive).use { zip ->
        val raw = zip.getInputStream(zip.getEntry("acceptance/topology.json")).bufferedReader().use { it.readText() }
        JsonInstant.parseToJsonElement(raw).jsonArray.map { record ->
            val obj = record.jsonObject
            val links = obj.getValue("links").jsonArray.associate { data ->
                val link = data.jsonObject
                checkNotNull(link.text("id")) to Link(link.text("parent"), checkNotNull(link.text("message")))
            }
            Sample(checkNotNull(obj.text("name")), Uuid.parse(checkNotNull(obj.text("id"))), obj.text("selected"), links)
        }
    }

    private fun Conversation.messageIds(): List<String> = currentMessages.map { it.id.toString() }

    private fun JsonObject.text(name: String): String? = get(name)?.jsonPrimitive?.contentOrNull

    private fun openChat(id: Uuid): ActivityScenario<ComponentActivity> =
        ActivityScenario.launch(conversationIntent(context, id.toString()))

    private fun findNode(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isVisibleToUser && predicate(node)) return node
        repeat(node.childCount) { i -> findNode(node.getChild(i), predicate)?.let { return it } }
        return null
    }

    private fun findLabel(label: String): AccessibilityNodeInfo? = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
        (it.text ?: it.contentDescription)?.toString() == label
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 12_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < until) { "UI deadline reached" }
            SystemClock.sleep(50)
        }
        instrumentation.waitForIdleSync()
    }

    private fun clickLabel(label: String) {
        waitFor { findLabel(label) != null }
        click(checkNotNull(findLabel(label)))
    }

    private fun click(target: AccessibilityNodeInfo) {
        var button = target
        while (!button.isClickable && button.parent != null) button = button.parent
        check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }

    private fun openToolbarMenu(title: String) {
        val description = context.getString(R.string.more_options)
        val toolbar = Rect()
        checkNotNull(findLabel(title)).getBoundsInScreen(toolbar)
        fun action() = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
            if (it.contentDescription?.toString() != description) false else {
                val candidate = Rect()
                it.getBoundsInScreen(candidate)
                candidate.top < toolbar.bottom && candidate.bottom > toolbar.top
            }
        }
        waitFor { action() != null }
        click(checkNotNull(action()))
    }

    private fun openMessageActions(marker: String) {
        val bounds = Rect()
        checkNotNull(findLabel(marker)).getBoundsInScreen(bounds)
        val label = context.getString(R.string.more_options)
        fun action() = findNode(instrumentation.uiAutomation.rootInActiveWindow) {
            if (it.contentDescription?.toString() != label) false else {
                val candidate = Rect()
                it.getBoundsInScreen(candidate)
                candidate.centerY() >= bounds.centerY()
            }
        }
        waitFor { action() != null }
        click(checkNotNull(action()))
    }

    private fun setField(previous: String, text: String) {
        fun editable() = findNode(instrumentation.uiAutomation.rootInActiveWindow) { it.isEditable && it.text?.toString() == previous }
        waitFor { editable() != null }
        val node = checkNotNull(editable())
        check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    private data class Link(val parent: String?, val message: String)

    private data class Sample(val name: String, val id: Uuid, val selected: String?, val links: Map<String, Link>) {
        val ends: Set<String> = links.keys - links.values.mapNotNull { it.parent }.toSet() + listOfNotNull(selected)
        fun path(tip: String?): List<String> =
            generateSequence(tip) { links.getValue(it).parent }.map { links.getValue(it).message }.toList().asReversed()
    }
}
