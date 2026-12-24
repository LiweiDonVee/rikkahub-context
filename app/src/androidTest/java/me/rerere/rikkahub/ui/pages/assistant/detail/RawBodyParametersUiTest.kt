package me.rerere.rikkahub.ui.pages.assistant.detail

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.setting.ModelSettingsForm
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RawBodyParametersUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun assistantImportsOnlyCheckedFieldsAndShowsMergedJsonAndTree() {
        val initial = Assistant(
            customHeaders = listOf(CustomHeader("X-Fixture", "unchanged")),
            customBodies = listOf(CustomBody("temperature", JsonPrimitive(0.1)), CustomBody("seed", JsonPrimitive(7))),
        )
        val request = """
            {"model":"fixture","messages":[{"role":"user","content":"LOCAL_ONLY"}],"stream":true,
             "api_key":"SYNTHETIC_KEY","options":{"Authorization":"Bearer SYNTHETIC_TOKEN"},
             "temperature":0.65,"stop":["HALT_24"],"seed":88,"top_p":0.9}
        """.trimIndent()
        val expected = initial.copy(
            customBodies = listOf(
                CustomBody("temperature", JsonPrimitive(0.65)),
                initial.customBodies.last(),
                CustomBody("stop", Json.parseToJsonElement("""["HALT_24"]""")),
            ),
        )
        var assistant by mutableStateOf(initial)
        val updates = mutableListOf<Assistant>()
        val intent = Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<ComponentActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val settings = Settings.dummy()
                activity.setContent {
                    CompositionLocalProvider(LocalSettings provides settings) {
                        RikkahubTheme(ColorMode.LIGHT) {
                            AssistantRequestContent(PaddingValues(), assistant) {
                                updates.add(it)
                                assistant = it
                            }
                        }
                    }
                }
            }

            fun preview() {
                click("从 JSON 导入")
                await("request editor") { label("编辑正文") != null }
                await("set synthetic JSON") {
                    find { it.isEditable }?.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                request
                            )
                        },
                    ) == true
                }
                click("选择字段")
                await("preview") { label("temperature") != null && label("stop") != null }
                for (key in listOf("model", "messages", "stream", "api_key", "options")) assertNull(key, label(key))
                click("temperature")
            }

            preview()
            click("取消")
            await("cancelled") { label("从 JSON 导入") != null }
            scenario.onActivity { assertEquals(emptyList<Assistant>(), updates) }

            preview()
            click("stop")
            click("导入所选")
            await("imported") { label("查看 JSON") != null }
            scenario.onActivity { assertEquals(listOf(expected), updates) }

            click("查看 JSON")
            val json = """{"temperature":0.65,"seed":7,"stop":["HALT_24"]}"""
            await("merged raw JSON") { label("原始正文") != null && label(json) != null }
            click("结构视图")
            click("Request")
            click("stop")
            await("expanded array value") { find { it.text?.contains("HALT_24") == true } != null }
            click("关闭")
            await("closed") { label("查看 JSON") != null }
            scenario.onActivity { assertEquals(listOf(expected), updates) }
        }
    }

    @Test
    fun modelPreviewUsesUnsavedFieldsAndItsOverrideWithoutSwitchingTheActiveModel() {
        val context = instrumentation.targetContext
        val selected = Model(modelId = "keep-selected")
        val draft = Model(
            modelId = "inspect-this",
            providerOverwrite = ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:1/v1", useResponseApi = true),
        )
        val parent = ProviderSetting.OpenAI(
            baseUrl = "http://127.0.0.1:1/v1",
            useResponseApi = false,
            models = listOf(selected, draft),
        )
        val assistant = Assistant(
            name = "Local preview",
            systemPrompt = "Only in this example",
            messageTemplate = "Sample {{ role }} · {{ message }}",
            chatModelId = selected.id,
            streamOutput = false,
            presetMessages = listOf(UIMessage.user("Test with a saved example.")),
            customBodies = listOf(CustomBody("assistant_value", JsonPrimitive(42))),
        )
        val settings = Settings.dummy().copy(
            providers = listOf(parent),
            assistants = listOf(assistant),
            assistantId = assistant.id,
            chatModelId = selected.id,
        )
        var model by mutableStateOf(draft)
        val intent = Intent(context, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<ComponentActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalSettings provides settings) {
                        RikkahubTheme(ColorMode.LIGHT) {
                            ModelSettingsForm(model, { model = it }, isEdit = true, parentProvider = parent)
                        }
                    }
                }
            }
            click(context.getString(R.string.setting_provider_page_advanced_settings))
            await("model request controls") { label("查看对话请求") != null && label("从 JSON 导入") != null }
            click("从 JSON 导入")
            await("model parameters") { label("编辑正文") != null }
            await("set model body") {
                find { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        """{"model":"do-not-switch","model_value":{"flag":true}}""",
                    )
                }) == true
            }
            click("选择字段")
            click("model_value")
            click("导入所选")
            click("查看对话请求")
            await("Responses with the draft model") { find { it.text?.contains("inspect-this") == true } != null }
            val raw = find { it.text?.contains("inspect-this") == true }!!.text.toString()
            val body = Json.parseToJsonElement(raw).jsonObject
            assertEquals(JsonPrimitive("inspect-this"), body["model"])
            assertEquals(JsonPrimitive(42), body["assistant_value"])
            assertEquals(JsonPrimitive(true), body["model_value"]?.jsonObject?.get("flag"))
            assertEquals(JsonPrimitive(false), body["stream"])
            assertNull(body["messages"])
            check(body["input"].toString().contains("Sample user · Test with a saved example."))
            check(body["instructions"].toString().contains("Only in this example"))
            click("结构视图")
            click("Request")
            fun expose(key: String) {
                await("show $key") {
                    if (label(key)?.isVisibleToUser == true) return@await true
                    find { it.isScrollable && it.isVisibleToUser }?.performAction(
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    )
                    false
                }
            }
            expose("model_value")
            click("model_value")
            expose("flag")
            val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            java.io.File(context.getExternalFilesDir(null), "raw-model-tree.png").outputStream().use {
                screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            screen.recycle()
            assertEquals(selected.id, settings.chatModelId)
            assertEquals(selected.id, settings.assistants.single().chatModelId)
            check(parent.models.last().customBodies.isEmpty())
        }
    }

    private fun find(
        node: AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        node ?: return null
        if (predicate(node)) return node
        repeat(node.childCount) { index -> find(node.getChild(index), predicate)?.let { return it } }
        return null
    }

    private fun label(text: String) = find {
        val value = it.text?.toString().orEmpty()
        value == text || value.startsWith("$text, ") || value.startsWith("$text\n")
    }

    private fun click(text: String) {
        await("click $text") {
            var node = label(text) ?: return@await false
            while (!node.isClickable && node.parent != null) node = node.parent
            node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun await(step: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out at $step" }
            SystemClock.sleep(60)
        }
        instrumentation.waitForIdleSync()
    }
}
