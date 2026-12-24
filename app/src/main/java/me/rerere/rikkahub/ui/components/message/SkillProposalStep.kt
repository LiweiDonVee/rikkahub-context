package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MagicWand01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.skillProposal
import me.rerere.rikkahub.ui.components.context.ContextSheet
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.stepLabelTextStyle

@Composable
internal fun ChainOfThoughtScope.PendingSkillStep(
    tool: UIMessagePart.Tool,
    onApproval: ((String, Boolean, String) -> Unit)?,
) {
    val draft = remember(tool.input) {
        runCatching { skillProposal(tool.inputAsJson()).let { it to it.documents() } }
    }
    val (proposal, files) = draft.getOrNull() ?: (null to emptyMap<String, String>())
    var preview by remember(tool.toolCallId, tool.input) { mutableStateOf(false) }
    var deny by remember(tool.toolCallId) { mutableStateOf(false) }
    var sent by remember(tool.toolCallId) { mutableStateOf(false) }
    fun respond(approved: Boolean, reason: String) {
        if (!sent && onApproval != null) {
            sent = true
            onApproval(tool.toolCallId, approved, reason)
        }
    }
    ControlledChainOfThoughtStep(
        expanded = true,
        onExpandedChange = {},
        icon = { Icon(HugeIcons.MagicWand01, contentDescription = null, modifier = Modifier.size(16.dp)) },
        label = {
            Text(
                proposal?.let { "新技能 · ${it.name}" } ?: "请让助手修改技能草稿",
                style = stepLabelTextStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        onClick = if (proposal != null) ({ preview = true }) else null,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    proposal?.description ?: draft.exceptionOrNull()?.message.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (proposal != null) {
                        FilledTonalButton(onClick = { preview = true }) { Text("查看技能草稿") }
                    }
                    if (onApproval != null) {
                        TextButton(enabled = !sent, onClick = { deny = true }) {
                            Text(stringResource(R.string.chat_message_tool_deny))
                        }
                    }
                }
            }
        },
    )
    if (deny) {
        ToolDenyReasonDialog(onDismiss = { deny = false }, onConfirm = {
            deny = false
            respond(false, it)
        })
    }
    if (preview && proposal != null) {
        ContextSheet(onDismiss = { preview = false }) {
            var path by remember(files) { mutableStateOf("SKILL.md") }
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(proposal.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { preview = false }) { Text("关闭") }
            }
            Text(
                "共 ${files.size} 个文件。批准后将注册到本机技能库，不会自动启用。",
                Modifier.padding(horizontal = 20.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(16.dp, 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                files.keys.forEach { file ->
                    FilterChip(selected = file == path, onClick = { path = file }, label = { Text(file) })
                }
            }
            // Show exactly the text to install, without fetching images or evaluating Markdown.
            Surface(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                key(path) {
                    SelectionContainer {
                        Text(files.getValue(path), Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (onApproval != null) {
                Button(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    enabled = !sent,
                    onClick = {
                        preview = false
                        respond(true, "")
                    },
                ) { Text("批准并注册") }
            }
        }
    }
}
