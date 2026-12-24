package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid

internal data class PartOrderRow(
    val key: String,
    val label: String,
    val preview: String,
    val batchId: Uuid? = null,
)

// Freeze the original batch boundaries while moving groups. Each tool already owns its result.
private fun List<PartOrderRow>.orderGroups(): List<List<PartOrderRow>> = buildList {
    var start = 0
    while (start < this@orderGroups.size) {
        val batch = this@orderGroups[start].batchId
        var end = start + 1
        while (batch != null && end < this@orderGroups.size && this@orderGroups[end].batchId == batch) end++
        add(this@orderGroups.subList(start, end).toList())
        start = end
    }
}

@Composable
internal fun ContextPartOrderSheet(
    rows: List<PartOrderRow>,
    insideBatch: Boolean = false,
    onDismiss: () -> Unit,
    onApply: (List<String>) -> Unit,
) {
    var groups by remember(rows) { mutableStateOf(rows.orderGroups()) }
    var batchIndex by remember(rows) { mutableStateOf<Int?>(null) }
    var moving by remember(rows) { mutableStateOf<Int?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    fun move(from: Int, to: Int, reveal: Boolean = true) {
        if (from == to || from !in groups.indices || to !in groups.indices) return
        groups = groups.toMutableList().apply { add(to, removeAt(from)) }
        if (reveal) scope.launch {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.none { it.index == to && it.offset >= listState.layoutInfo.viewportStartOffset &&
                    it.offset + it.size <= listState.layoutInfo.viewportEndOffset }) {
                listState.scrollToItem(to)
            }
        }
    }

    val reorder = rememberReorderableLazyListState(listState) { from, to ->
        move(groups.indexOfFirst { it.first().key == from.key },
            groups.indexOfFirst { it.first().key == to.key }, reveal = false)
    }

    ContextSheet(onDismiss) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) { Text("取消") }
            Text(if (insideBatch) "批次内排序" else "调整顺序", style = MaterialTheme.typography.titleMedium)
            Button(onClick = { onApply(groups.flatten().map { it.key }) }) { Text("应用排序") }
        }
        Text(
            if (groups.size < rows.size) "同批工具一起移动。点批次名称可调整组内顺序。"
            else "拖动手柄调整顺序，或点排序图标指定序号。",
            Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(groups, key = { _, group -> group.first().key }) { index, group ->
                val number = index + 1
                ReorderableItem(reorder, key = group.first().key) { dragging ->
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = if (dragging) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainer,
                        shadowElevation = if (dragging) 4.dp else 0.dp,
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                HugeIcons.DragDropHorizontal, "拖动第 ${number} 项",
                                Modifier.size(48.dp).draggableHandle().padding(12.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Column(
                                Modifier.weight(1f).then(
                                    if (group.size > 1) Modifier.clickable { batchIndex = index } else Modifier
                                ).padding(vertical = 10.dp)
                            ) {
                                val title = if (group.size == 1) group.first().label else "工具批次 · ${group.size} 个"
                                Text("$number  $title", style = MaterialTheme.typography.titleSmall)
                                group.take(3).forEach { row ->
                                    val summary = if (group.size == 1) row.preview else "${row.label}  ${row.preview}"
                                    if (summary.isNotBlank()) Text(
                                        summary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (group.size > 1) Text("批次内排序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = { move(index, index - 1) }, enabled = index > 0) {
                                Icon(HugeIcons.ArrowUp01, "上移第 ${number} 项")
                            }
                            IconButton(onClick = { move(index, index + 1) }, enabled = index < groups.lastIndex) {
                                Icon(HugeIcons.ArrowDown01, "下移第 ${number} 项")
                            }
                            IconButton(onClick = { moving = index }, enabled = groups.size > 1) {
                                Icon(HugeIcons.Sorting01, "移动第 ${number} 项")
                            }
                        }
                    }
                }
            }
        }
        batchIndex?.let { index ->
            val group = groups[index]
            ContextPartOrderSheet(
                rows = group.map { it.copy(batchId = null) },
                insideBatch = true,
                onDismiss = { batchIndex = null },
                onApply = { keys ->
                    val byKey = group.associateBy { it.key }
                    groups = groups.toMutableList().apply { set(index, keys.map(byKey::getValue)) }
                    batchIndex = null
                },
            )
        }
        moving?.let { index ->
            var input by remember(index) { mutableStateOf("") }
            val target = input.toIntOrNull()?.takeIf { it in 1..groups.size }
            AlertDialog(
                onDismissRequest = { moving = null },
                title = { Text("移动第 ${index + 1} 项") },
                text = {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        label = { Text("目标序号") },
                        supportingText = { Text("移动后的位置，范围 1 至 ${groups.size}") },
                        isError = input.isNotEmpty() && target == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                },
                confirmButton = {
                    TextButton(enabled = target != null, onClick = {
                        target?.let { move(index, it - 1) }
                        moving = null
                    }) { Text("移动") }
                },
                dismissButton = { TextButton(onClick = { moving = null }) { Text("取消") } },
            )
        }
    }
}
