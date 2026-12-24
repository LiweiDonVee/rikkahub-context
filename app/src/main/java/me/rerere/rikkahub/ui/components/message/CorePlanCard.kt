package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.data.ai.coreassistant.CorePlan
import me.rerere.rikkahub.ui.context.LocalSettings

// One summary per reply, independent of the collapsible reasoning and tool history.
@Composable
internal fun CorePlanCard(messageId: Uuid, plan: CorePlan) {
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }
    val count = plan.steps.size
    val colors = MaterialTheme.colorScheme
    val display = LocalSettings.current.displaySetting
    val opacity = display.bubbleOpacity
    val body = LocalTextStyle.current
    val label = with(MaterialTheme.typography.labelLargeEmphasized) {
        copy(
            fontFamily = body.fontFamily,
            fontSize = fontSize * display.fontSizeRatio,
            lineHeight = lineHeight * display.fontSizeRatio,
        )
    }
    val title = body.copy(fontWeight = MaterialTheme.typography.titleSmallEmphasized.fontWeight)
    val shape = MaterialTheme.shapes.extraLarge
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .background(colors.surfaceContainerHigh.copy(alpha = opacity), shape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (expanded) "收起工作提示" else "展开各步工作提示",
                ) { expanded = !expanded }
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (plan.completed) {
                    Icon(HugeIcons.Tick01, null, Modifier.size(20.dp), tint = colors.primary)
                }
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("工作计划", style = label, color = colors.primary)
                    Text(
                        text = if (plan.completed) "全部完成 · $count/$count" else "第 ${plan.current}/$count 步",
                        style = label,
                        color = colors.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
            if (!expanded && !plan.completed) {
                Text(
                    text = plan.steps[plan.current - 1].title,
                    style = title,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                plan.steps.getOrNull(plan.current)?.let { next ->
                    Text(
                        text = "下一步 · ${next.title}",
                        style = label,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (expanded) {
            SelectionContainer {
                Column(Modifier.padding(horizontal = 6.dp)) {
                    plan.steps.forEachIndexed { index, step ->
                        val number = index + 1
                        val active = number == plan.current
                        val done = plan.completed || number < plan.current
                        val highlight = if (active) {
                            Modifier.background(colors.primaryContainer.copy(alpha = opacity), MaterialTheme.shapes.large)
                        } else Modifier
                        Row(
                            modifier = Modifier.fillMaxWidth().then(highlight).padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(Modifier.defaultMinSize(minWidth = 20.dp), contentAlignment = Alignment.Center) {
                                if (done) {
                                    Icon(HugeIcons.Tick01, "已完成", Modifier.size(20.dp), tint = colors.primary)
                                } else {
                                    Text(
                                        text = "$number",
                                        style = label,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                    )
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = if (active) "当前 · ${step.title}" else step.title,
                                    style = title,
                                    color = if (active) colors.onPrimaryContainer else colors.onSurface,
                                )
                                Text(
                                    text = step.prompt,
                                    style = body,
                                    color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            TextButton(onClick = { expanded = false }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("收起工作提示")
            }
        }
    }
}
