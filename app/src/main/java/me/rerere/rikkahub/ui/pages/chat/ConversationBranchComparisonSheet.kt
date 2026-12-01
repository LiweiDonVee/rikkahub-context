package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.provider.RequestDifference
import me.rerere.ai.provider.diffRequests
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ContextRequestStore
import me.rerere.rikkahub.data.db.entity.ContextRequestSummary
import me.rerere.rikkahub.data.repository.BranchComparison
import me.rerere.rikkahub.data.repository.BranchDecision
import me.rerere.rikkahub.data.repository.ComparedBranch
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.ui.components.context.ContextSheet
import me.rerere.rikkahub.ui.components.ui.JsonTree
import me.rerere.rikkahub.utils.JsonInstant

@Composable
internal fun ConversationBranchComparisonSheet(
    tree: ConversationTree,
    store: ContextRequestStore,
    onDismiss: () -> Unit,
    loadComparison: suspend (String, String) -> BranchComparison,
) {
    val branches = tree.branches
    var selected by remember(tree) {
        val first = branches.firstOrNull { it.active } ?: branches.first()
        mutableStateOf(first.id to branches.first { it.id != first.id }.id)
    }
    val (first, second) = selected
    var detail by remember { mutableStateOf<ComparisonDetail?>(null) }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, stringResource(R.string.cancel)) }
            Text(stringResource(R.string.chat_branch_compare), style = MaterialTheme.typography.titleLarge)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((index, branchId) in listOf(first, second).withIndex()) {
                val branch = branches.indexOfFirst { it.id == branchId }
                val label = stringResource(R.string.chat_branch_tree_path, branch + 1)
                ComparisonPicker(
                    modifier = Modifier.weight(1f),
                    label = "${if (index == 0) "A" else "B"} · $label",
                    options = branches.indices.map { stringResource(R.string.chat_branch_tree_path, it + 1) },
                    onSelect = {
                        val id = branches[it].id
                        selected = when {
                            (index == 0 && id == second) || (index == 1 && id == first) -> second to first
                            index == 0 -> id to second
                            else -> first to id
                        }
                    },
                )
            }
        }
        key(first, second) {
            BranchComparisonContent(store, { loadComparison(first, second) }, onDetail = { detail = it })
        }
    }
    detail?.let { value ->
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(value.title) },
            text = {
                Box(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    if (value.json != null) JsonTree(value.json)
                    else SelectionContainer { Text(value.text.orEmpty()) }
                }
            },
            confirmButton = { TextButton(onClick = { detail = null }) { Text(stringResource(R.string.confirm)) } },
        )
    }
}

private data class ComparisonDetail(val title: String, val text: String? = null, val json: JsonElement? = null)

private data class ComparedCapture(val request: JsonElement?, val reply: UIMessage?)

private data class ComparedCaptures(
    val first: ComparedCapture?,
    val second: ComparedCapture?,
    val differences: List<RequestDifference>?,
)

@Composable
private fun BranchComparisonContent(
    store: ContextRequestStore,
    loadComparison: suspend () -> BranchComparison,
    onDetail: (ComparisonDetail) -> Unit,
) {
    var comparison by remember { mutableStateOf<BranchComparison?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var firstChoice by remember { mutableStateOf(0) }
    var secondChoice by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        try {
            comparison = loadComparison()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        }
    }
    val result = comparison
    if (result == null) {
        error?.let { CompareError(it) } ?: LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
        return
    }
    val firstRequest = result.first.requests.getOrNull(firstChoice)
    val secondRequest = result.second.requests.getOrNull(secondChoice)
    var captures by remember(firstRequest, secondRequest) { mutableStateOf<ComparedCaptures?>(null) }
    var captureError by remember(firstRequest, secondRequest) { mutableStateOf<String?>(null) }
    LaunchedEffect(firstRequest, secondRequest) {
        try {
            captures = withContext(Dispatchers.IO) {
                val firstBody = firstRequest?.let { store.body(it.id) }.orEmpty()
                val secondBody = secondRequest?.let { store.body(it.id) }.orEmpty()
                suspend fun read(record: ContextRequestSummary?, body: String): ComparedCapture? = record?.let {
                    val archived = store.response(it.runId)
                    ComparedCapture(
                        request = body.takeIf { value -> value.isNotBlank() }?.let(JsonInstant::parseToJsonElement),
                        reply = archived.takeIf { value -> value.isNotBlank() }?.let { value ->
                            JsonInstant.decodeFromString<UIMessage>(value)
                        },
                    )
                }
                ComparedCaptures(
                    first = read(firstRequest, firstBody),
                    second = read(secondRequest, secondBody),
                    differences = if (firstBody.isNotBlank() && secondBody.isNotBlank()) diffRequests(firstBody, secondBody) else null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            captureError = e.message.orEmpty()
        }
    }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BranchComparisonCard(result.first, firstChoice, captures?.first, { firstChoice = it }, onDetail, Modifier.weight(1f))
                BranchComparisonCard(result.second, secondChoice, captures?.second, { secondChoice = it }, onDetail, Modifier.weight(1f))
            }
        }
        val count = maxOf(result.first.decisions.size, result.second.decisions.size)
        if (count > 0) {
            item { Text(stringResource(R.string.chat_branch_compare_choices), style = MaterialTheme.typography.titleMedium) }
            items(count) { index ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DecisionCard(result.first.decisions.getOrNull(index), Modifier.weight(1f))
                    DecisionCard(result.second.decisions.getOrNull(index), Modifier.weight(1f))
                }
            }
        }
        item { Text(stringResource(R.string.chat_branch_compare_diff), style = MaterialTheme.typography.titleMedium) }
        val differences = captures?.differences
        when {
            captureError != null -> item { CompareError(captureError.orEmpty()) }
            captures == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            differences == null -> item { Text(stringResource(R.string.chat_branch_compare_diff_missing)) }
            differences.isEmpty() -> item { Text(stringResource(R.string.chat_branch_compare_equal)) }
            else -> items(differences, key = { it.path }) { difference ->
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(difference.path, style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DiffValue("A", difference.before, onDetail, Modifier.weight(1f))
                            DiffValue("B", difference.after, onDetail, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BranchComparisonCard(
    branch: ComparedBranch,
    choice: Int,
    capture: ComparedCapture?,
    onChoose: (Int) -> Unit,
    onDetail: (ComparisonDetail) -> Unit,
    modifier: Modifier,
) {
    val request = branch.requests.getOrNull(choice)
    val reply = if (request == null) branch.replies.values.lastOrNull() else capture?.reply
    val replyText = remember(reply) { reply?.toText().orEmpty().trim() }
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (request == null) {
                Text(stringResource(R.string.chat_branch_compare_no_request), style = MaterialTheme.typography.bodySmall)
            } else {
                val label = stringResource(R.string.chat_branch_compare_request, branch.requests.size - choice)
                if (branch.requests.size > 1) {
                    ComparisonPicker(
                        label = label,
                        options = branch.requests.mapIndexed { index, item ->
                            stringResource(R.string.chat_branch_compare_request, branch.requests.size - index) + " · ${item.model}"
                        },
                        onSelect = onChoose,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(request.model, style = MaterialTheme.typography.labelLarge)
                Text(
                    listOfNotNull(
                        request.protocol,
                        request.responseCode?.let { "HTTP $it" } ?: request.transportStatus,
                        request.generationStatus,
                        request.failureType,
                        request.attempts.takeIf { it > 1 }?.let { stringResource(R.string.chat_branch_compare_attempts, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                capture?.request?.let { body ->
                    val title = stringResource(R.string.chat_branch_compare_view_request)
                    TextButton(onClick = { onDetail(ComparisonDetail(label, json = body)) }) { Text(title) }
                }
            }
            val usage = reply?.usage
            Text(
                if (usage == null) stringResource(R.string.chat_branch_compare_no_usage)
                else stringResource(R.string.chat_branch_compare_usage, usage.promptTokens, usage.completionTokens, usage.cachedTokens),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            val title = stringResource(R.string.chat_branch_compare_reply)
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(
                replyText.take(400).ifBlank { stringResource(R.string.chat_branch_compare_no_reply) },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
            if (replyText.isNotEmpty()) {
                TextButton(onClick = { onDetail(ComparisonDetail(title, text = replyText)) }) {
                    Text(stringResource(R.string.chat_branch_compare_view_reply))
                }
            }
        }
    }
}

@Composable
private fun ComparisonPicker(
    label: String,
    options: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        FilledTonalButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(HugeIcons.ArrowDown01, null, Modifier.size(16.dp))
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEachIndexed { index, option ->
                DropdownMenuItem(
                    text = { Text(option, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    onClick = { expanded = false; onSelect(index) },
                )
            }
        }
    }
}

@Composable
private fun DecisionCard(decision: BranchDecision?, modifier: Modifier) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(decision?.question ?: "—", style = MaterialTheme.typography.labelLarge)
            if (decision != null) Text(decision.answer ?: stringResource(R.string.chat_questions_no_answer))
        }
    }
}

@Composable
private fun DiffValue(
    side: String,
    value: JsonElement?,
    onDetail: (ComparisonDetail) -> Unit,
    modifier: Modifier,
) {
    Surface(
        modifier = modifier,
        enabled = value != null,
        onClick = { onDetail(ComparisonDetail(side, json = value)) },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(side, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            val preview = remember(value) { value?.toString()?.take(260) }
            Text(preview ?: "—", style = MaterialTheme.typography.bodySmall, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun CompareError(message: String) {
    Text(message.ifBlank { stringResource(R.string.chat_branch_tree_error) }, color = MaterialTheme.colorScheme.error)
}
