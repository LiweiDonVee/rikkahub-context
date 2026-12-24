package me.rerere.rikkahub.ui.pages.extensions.skills

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.bettertext.markdown.MarkdownComponents
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillValidationException
import me.rerere.rikkahub.data.skills.SkillValidator
import me.rerere.rikkahub.data.skills.validSkillFilePath
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdownDefaults
import me.rerere.rikkahub.ui.components.ui.CardGroup

// Imported documents may contain remote images. Preview text and formatting locally.
private val previewComponents = MarkdownComponents(
    codeBlock = { MaterialMarkdownDefaults.CodeBlock(it) },
    image = { image, _ -> Text(image.alt ?: image.url) },
    table = { MaterialMarkdownDefaults.Table(it) },
    details = { block, summary, content -> MaterialMarkdownDefaults.Details(block, summary, content) },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SkillEditorDialog(
    draft: SkillDraft,
    files: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val context = LocalContext.current
    var discard by remember { mutableStateOf(false) }
    fun close() {
        if (draft.saving) return
        if (!draft.readOnly && draft.dirty) discard = true else onDismiss()
    }

    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().imePadding().padding(8.dp).semantics { testTagsAsResourceId = true },
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            draft.newSkill -> "新建技能"
                            draft.newFile -> stringResource(R.string.skill_detail_page_new_file)
                            else -> draft.path
                        },
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = { draft.preview = !draft.preview },
                        enabled = !draft.saving,
                    ) {
                        Text(
                            when {
                                !draft.preview -> "预览"
                                draft.readOnly -> "查看源码"
                                else -> "继续编辑"
                            },
                        )
                    }
                }
                key(draft.preview, draft.form) {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (draft.preview) {
                            SkillPreview(draft)
                        } else {
                            SkillFields(draft, files)
                        }
                    }
                }
                draft.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::close, enabled = !draft.saving) {
                        Text(stringResource(if (draft.readOnly) R.string.skill_detail_page_close else R.string.cancel))
                    }
                    if (!draft.readOnly) {
                        Button(
                            enabled = !draft.saving,
                            onClick = {
                                val validation = if (draft.path == "SKILL.md") {
                                    (SkillValidator.validate(draft.document()).exceptionOrNull() as? SkillValidationException)?.error
                                } else null
                                draft.error = when {
                                    draft.newFile && !validSkillFilePath(draft.path) -> "请用 / 分隔目录，不可包含冒号、反斜杠、. 或 .. 路径段。"
                                    draft.newFile && draft.path in files -> "文件已存在，请更换路径。"
                                    validation != null -> context.getString(validation.messageRes, *validation.formatArgs)
                                    else -> null
                                }
                                if (draft.error == null) onSave()
                            },
                        ) {
                            Text(stringResource(if (draft.newFile) R.string.skill_detail_page_create else R.string.skills_page_save))
                        }
                    }
                }
            }
        }
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("放弃未保存的修改？") },
            confirmButton = { TextButton(onClick = onDismiss) { Text("放弃修改") } },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } },
        )
    }
}

@Composable
private fun SkillFields(draft: SkillDraft, files: List<String>) {
    if (draft.initialPath == "SKILL.md" && !draft.readOnly) {
        TextButton(onClick = draft::switchMode, enabled = !draft.saving) {
            Text(if (draft.form) "粘贴或编辑 SKILL.md 源码" else "切换到表单")
        }
    }
    if (draft.newFile) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, folder) in listOf("参考资料" to "references", "模板" to "templates", "示例" to "examples", "资源" to "assets", "脚本" to "scripts")) {
                AssistChip(
                    onClick = {
                        draft.path = folder + "/" + draft.path.substringAfterLast('/')
                        draft.error = null
                    },
                    enabled = !draft.saving,
                    label = { Text(label) },
                )
            }
        }
    }
    CardGroup {
        if (draft.form) {
            formItem {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { draft.name = it; draft.error = null },
                    label = { Text("技能名称") },
                    singleLine = true,
                    readOnly = !draft.newSkill,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("skill_name"),
                )
                OutlinedTextField(
                    value = draft.description,
                    onValueChange = { draft.description = it; draft.error = null },
                    label = { Text("描述与使用时机") },
                    maxLines = 4,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("skill_description"),
                )
            }
        } else if (draft.newFile) {
            formItem {
                OutlinedTextField(
                    value = draft.path,
                    onValueChange = { draft.path = it; draft.error = null },
                    label = { Text("相对路径") },
                    supportingText = { Text("自动创建目录，例如 references/api/guide.md") },
                    singleLine = true,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("skill_path"),
                )
            }
        }
        formItem {
            val targets = files.filter { it != draft.path }
            if (!draft.readOnly && targets.isNotEmpty()) {
                var expanded by remember { mutableStateOf(false) }
                Row {
                    TextButton(
                        onClick = { expanded = true },
                        enabled = !draft.saving && validSkillFilePath(draft.path),
                    ) { Text("插入文件链接") }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        targets.forEach { target ->
                            DropdownMenuItem(
                                text = { Text(target) },
                                onClick = {
                                    draft.insert(skillLink(draft.path, target))
                                    draft.error = null
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = draft.content,
                onValueChange = { draft.content = it; draft.error = null },
                label = { Text(if (draft.form) "正文 · Markdown" else "文件内容") },
                placeholder = {
                    if (draft.newSkill && !draft.form) {
                        Text("---\nname: my-skill\ndescription: ...\n---\n\n# 使用步骤")
                    }
                },
                readOnly = draft.readOnly,
                enabled = !draft.saving,
                minLines = if (draft.form || draft.newFile) 6 else 14,
                maxLines = 24,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth().testTag("skill_content"),
            )
        }
    }
}

@Composable
private fun SkillPreview(draft: SkillDraft) {
    val raw = remember(draft) { draft.document() }
    val isEntry = draft.path == "SKILL.md"
    val body = if (isEntry) SkillFrontmatterParser.extractBody(raw) else raw
    CardGroup {
        if (isEntry) {
            val metadata = SkillFrontmatterParser.parse(raw)
            item(
                headlineContent = { Text(metadata["name"].orEmpty(), style = MaterialTheme.typography.titleSmallEmphasized) },
                supportingContent = { Text(metadata["description"].orEmpty()) },
            )
        }
        formItem {
            if (body.isBlank()) {
                Text("暂无正文")
            } else if (draft.path.endsWith(".md", ignoreCase = true)) {
                MaterialMarkdown(content = body, components = previewComponents, onLinkClick = {})
            } else {
                Text(body, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
