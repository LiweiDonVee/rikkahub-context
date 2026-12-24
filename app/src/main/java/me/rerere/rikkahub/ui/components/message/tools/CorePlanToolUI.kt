package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.rikkahub.data.ai.coreassistant.CorePlan

internal object CorePlanToolUI : ToolUIRenderer {
    override val toolName = "rikka_plan"
    override fun icon(context: ToolUIContext) = HugeIcons.CheckList

    @Composable
    private fun plan(context: ToolUIContext) = remember(context.arguments) {
        runCatching { Json.decodeFromJsonElement<CorePlan>(context.arguments) }.getOrNull()
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val current = plan(context) ?: return "更新工作计划"
        return when {
            !context.tool.isExecuted -> "准备更新计划"
            context.content.getStringContent("error") != null -> "计划未更新"
            current.completed -> "已完成 " + current.steps.size + " 步"
            else -> "第 " + current.current + " 步 · " + current.steps[current.current - 1].title
        }
    }

    override fun hasSummary(context: ToolUIContext) = context.tool.isPending

    @Composable
    override fun Summary(context: ToolUIContext) {
        plan(context)?.steps?.forEachIndexed { index, step ->
            Text((index + 1).toString() + ". " + step.title, style = MaterialTheme.typography.titleSmall)
            Text(
                step.prompt,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        if (plan(context) == null || context.content.getStringContent("error") != null) {
            DefaultToolPreview(context)
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(title(context), style = MaterialTheme.typography.titleLarge)
                Summary(context)
            }
        }
    }
}
