package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.pages.extensions.studioScreenshot
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.ui.toast.rememberToasterState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class SkillEditorUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = GlobalContext.get().get<SkillManager>()
    private val settings = GlobalContext.get().get<SettingsStore>()
    private val name = "fixture-" + Uuid.random().toString()
    private val directory = manager.getSkillsDir().resolve(name)
    private val entry = directory.resolve("SKILL.md")
    private lateinit var strings: android.content.res.Resources
    private val save get() = strings.getString(R.string.skills_page_save)
    private val newFile get() = strings.getString(R.string.skill_detail_page_new_file)

    private fun open(start: Screen = Screen.Skills): ActivityScenario<ComponentActivity> {
        val intent = Intent(context, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityScenario.launch<ComponentActivity>(intent).onActivity { activity ->
            // Resolve labels in the displayed activity's locale even after a scenario is recreated.
            strings = activity.resources
            activity.setContent {
                val state by settings.settingsFlow.collectAsState()
                val stack = remember { mutableStateListOf<NavKey>(start) }
                CompositionLocalProvider(
                    LocalSettings provides state,
                    LocalToaster provides rememberToasterState(),
                    LocalNavController provides Navigator(stack),
                ) {
                    RikkahubTheme(ColorMode.LIGHT) {
                        when (val page = stack.last()) {
                            Screen.Skills -> SkillsPage()
                            is Screen.SkillDetail -> SkillDetailPage(page.skillName)
                            else -> error("Unexpected destination")
                        }
                    }
                }
            }
        }
    }

    @After
    fun cleanup() {
        if (directory.exists()) assertTrue(directory.deleteRecursively())
    }

    @Test
    fun createAddNestedReferenceInsertLinkEditAndReopen() {
        val path = "references/api/guide.md"
        val reference = directory.resolve(path)
        open().use {
            click(strings.getString(R.string.skills_page_add_title))
            click(strings.getString(R.string.skills_page_add_manually))
            set("name", name)
            set("description", "Only for synthetic fixtures")
            set("content", "# Fixture instructions")
            click("粘贴或编辑 SKILL.md 源码")
            await("serialized form") { field("content")?.text?.contains(name) == true }
            click("切换到表单")
            click("预览")
            await("rendered preview") { text("继续编辑") != null && text(name) != null }
            click(save)
            await("created") { entry.isFile && manager.findSkill(name)?.description == "Only for synthetic fixtures" }

            click(newFile)
            click("参考资料")
            await("prefix") { field("path")?.text?.contains("references/") == true }
            set("path", path)
            set("content", "Initial guide")
            studioScreenshot("skill-reference")
            click(strings.getString(R.string.skill_detail_page_create))
            await("saved reference") { reference.isFile && reference.readText() == "Initial guide" }

            click(newFile)
            set("path", path)
            set("content", "Do not overwrite")
            click(strings.getString(R.string.skill_detail_page_create))
            await("duplicate was rejected") { text("文件已存在，请更换路径。") != null }
            assertEquals("Initial guide", reference.readText())
            click(strings.getString(R.string.cancel))
            click("放弃修改")
            click("SKILL.md")
            click("切换到表单")
            set("description", "A revised usage note")
            studioScreenshot("skill-editor")
            click("插入文件链接")
            click(path)
            click(save)
            await("link") { entry.readText().contains("[guide.md](references/api/guide.md)") }
            assertTrue(entry.readText().contains("# Fixture instructions"))
            assertEquals("A revised usage note", manager.findSkill(name)?.description)

            click("references")
            click("api")
            click("guide.md")
            await("opened reference") { field("content")?.text?.contains("Initial guide") == true }
            set("content", "Updated guide")
            click(save)
            await("updated guide") { reference.readText() == "Updated guide" }
        }
        open(Screen.SkillDetail(name)).use {
            click("references")
            click("api")
            click("guide.md")
            await("reopened updated file") { field("content")?.text?.contains("Updated guide") == true }
            assertTrue(entry.readText().contains("[guide.md](references/api/guide.md)"))
            set("content", "Unsaved local draft")
            reference.writeText("External revision")
            click(save)
            await("stale edit rejected") { text("文件已在其他位置更改。请复制草稿后重新打开。") != null }
            assertTrue(field("content")?.text?.contains("Unsaved local draft") == true)
            assertEquals("External revision", reference.readText())
        }
    }

    @Test
    fun builtinCopyIsWritableAndOriginalRemainsUnchanged() {
        val source = manager.listSkills().first { it.builtin && it.name == "skill-creator" }
        val original = source.skillDir.resolve("SKILL.md").readText()
        open(Screen.SkillDetail(source.name)).use {
            click("复制为个人技能")
            await("copy name") {
                find { it.isEditable && it.text?.contains("skill-creator-copy") == true }?.replaceWith(name) == true
            }
            await("edited copy name") { find { it.isEditable && it.text?.contains(name) == true } != null }
            click("复制并编辑")
            await("saved personal skill") { entry.isFile }
            await("opened personal skill") { text(name) != null && text("SKILL.md") != null }
            await("writable file controls") { text(newFile) != null }
            studioScreenshot("skill-personal-copy")
            source.skillDir.walkTopDown().filter { it.isFile && it.name != "SKILL.md" }.forEach {
                assertTrue(it.readBytes().contentEquals(directory.resolve(it.relativeTo(source.skillDir)).readBytes()))
            }
            click("SKILL.md")
            val updated = entry.readText() + "\nSynthetic personal edit"
            set("content", updated)
            click(save)
            await("personal edit") { entry.readText() == updated }
            assertEquals(original, source.skillDir.resolve("SKILL.md").readText())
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

    private fun text(label: String) = find {
        val value = it.text?.toString().orEmpty()
        value == label || value.startsWith("$label, ") || value.startsWith("$label\n") ||
            it.contentDescription?.toString() == label
    }

    private fun field(tag: String) = find { it.isEditable && it.viewIdResourceName == "skill_$tag" }

    private fun AccessibilityNodeInfo.replaceWith(value: String) =
        performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })

    private fun set(tag: String, value: String) {
        await("set $tag") { field(tag)?.replaceWith(value) == true }
        await("read $tag") { field(tag)?.text?.contains(value.take(30)) == true }
    }

    private fun click(label: String) {
        await("click $label") {
            var node = text(label) ?: return@await false
            while (!node.isClickable && node.parent != null) node = node.parent
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun await(step: String, condition: () -> Boolean) {
        val limit = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            if (SystemClock.uptimeMillis() >= limit) {
                studioScreenshot("skill-editor-failure")
                error("Timed out at $step (language ${strings.configuration.locales[0]}, file button $newFile)")
            }
            SystemClock.sleep(60)
        }
        instrumentation.waitForIdleSync()
    }
}
