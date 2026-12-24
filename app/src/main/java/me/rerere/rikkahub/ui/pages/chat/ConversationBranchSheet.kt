package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.data.repository.branchLabel
import me.rerere.rikkahub.ui.components.context.ContextSheet
import kotlin.uuid.Uuid

@Composable
internal fun ConversationBranchSheet(
    conversation: Conversation,
    onDismiss: () -> Unit,
    loadTree: suspend () -> ConversationTree,
    findMessages: suspend (String) -> List<MessageSearchResult>,
    onSelect: (branchId: String?, nodeId: Uuid?) -> Unit,
    onSelectVersion: ((Uuid, Int) -> Unit)? = null,
    onQuestions: (() -> Unit)? = null,
    onCompare: ((ConversationTree) -> Unit)? = null,
    title: String = stringResource(R.string.chat_branch_tree_title),
) {
    var tree by remember(conversation.id) { mutableStateOf<ConversationTree?>(null) }
    var map by remember(conversation.id) { mutableStateOf<ConversationBranchMap?>(null) }
    var error by remember(conversation.id) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(conversation.id) { mutableStateOf("") }
    var showMessages by rememberSaveable(conversation.id) { mutableStateOf(false) }
    LaunchedEffect(conversation.id) {
        try {
            val loaded = loadTree()
            map = withContext(Dispatchers.Default) { ConversationBranchMap(loaded, conversation) }
            tree = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        }
    }
    val currentMap = map
    val nodes = remember(conversation.messageNodes) { conversation.messageNodes.associateBy { it.id.toString() } }
    var rows by remember(currentMap, showMessages) { mutableStateOf<List<BranchMapRow>?>(null) }
    LaunchedEffect(currentMap, showMessages) {
        if (currentMap != null) rows = withContext(Dispatchers.Default) { currentMap.rows(showMessages) }
    }
    val hasBranches = (tree?.branches?.size ?: 0) > 1
    val term = query.trim()
    val versions = onSelectVersion != null
    var matches by remember(term, currentMap, versions) {
        mutableStateOf<List<BranchMapMatch>>(emptyList(), referentialEqualityPolicy())
    }
    var searching by remember(term, currentMap, versions) { mutableStateOf(true) }
    var searchError by remember(term, currentMap) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val branchNames = remember(context, currentMap) {
        lazy {
            currentMap?.endpoints.orEmpty().map { branch ->
                context.getString(R.string.chat_branch_tree_path, branch.number).filterNot(Char::isWhitespace)
            }
        }
    }
    var namedBranches by remember(term, currentMap) { mutableStateOf<List<BranchMapEndpoint>>(emptyList()) }
    LaunchedEffect(currentMap, term, branchNames) {
        if (currentMap == null || term.isBlank()) return@LaunchedEffect
        val number = term.toIntOrNull()
        if (number != null) namedBranches = listOfNotNull(currentMap.endpoints.getOrNull(number - 1))
        else namedBranches = withContext(Dispatchers.Default) {
            val queryWithoutSpaces = term.filterNot(Char::isWhitespace)
            val exact = queryWithoutSpaces.last().isDigit()
            val names = branchNames.value
            currentMap.endpoints.filterIndexed { index, _ ->
                if (exact) names[index].equals(queryWithoutSpaces, ignoreCase = true)
                else names[index].contains(queryWithoutSpaces, ignoreCase = true)
            }
        }
    }
    LaunchedEffect(currentMap, term, versions) {
        if (currentMap == null || term.isBlank()) return@LaunchedEffect
        // The map is already in memory. Only debounce the database lookup; a slow
        // full-text query should not hold back a usable label or branch-number hit.
        matches = withContext(Dispatchers.Default) { currentMap.matches(term, emptyList()) }
        delay(200)
        val hits = try {
            findMessages(term)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            searchError = e.message.orEmpty()
            emptyList()
        }
        if (hits.isNotEmpty()) matches = withContext(Dispatchers.Default) {
            val combined = currentMap.matches(term, hits)
            if (versions) combined else combined.filter { it.versionIndex == null }
        }
        searching = false
    }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, stringResource(R.string.cancel)) }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        }
        TextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            shape = MaterialTheme.shapes.extraLarge,
            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
            singleLine = true,
            placeholder = { Text(stringResource(R.string.chat_branch_tree_search), maxLines = 1) },
            leadingIcon = { Icon(HugeIcons.Search01, null) },
            trailingIcon = if (query.isBlank()) null else {
                { IconButton(onClick = { query = "" }) { Icon(HugeIcons.Cancel01, stringResource(R.string.chat_branch_tree_clear_search)) } }
            },
        )
        if (hasBranches || onQuestions != null) {
            FlowRow(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (hasBranches && term.isEmpty()) {
                    FilterChip(
                        selected = showMessages,
                        onClick = { showMessages = !showMessages },
                        label = { Text(stringResource(R.string.chat_branch_tree_all_messages)) },
                        shape = MaterialTheme.shapes.extraLarge,
                    )
                }
                onQuestions?.let { open -> TextButton(onClick = open) { Text(stringResource(R.string.chat_questions_title)) } }
                if (hasBranches && onCompare != null) {
                    TextButton(onClick = { tree?.let(onCompare) }) { Text(stringResource(R.string.chat_branch_compare)) }
                }
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().imePadding(),
            contentPadding = PaddingValues(16.dp),
        ) {
            if (currentMap == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            (error ?: searchError)?.let { message ->
                item {
                    Text(message.ifBlank { stringResource(R.string.chat_branch_tree_error) }, color = MaterialTheme.colorScheme.error)
                }
            }
            if (currentMap == null) return@LazyColumn
            if (term.isNotEmpty()) {
                val visible = matches
                items(namedBranches, key = { "branch-result:${it.branch.id}" }) { branch ->
                    BranchCard(
                        label = branch.label(),
                        detail = branch.tip?.let { it.label.ifBlank { messageRoleLabel(it.role) } }.orEmpty(),
                        activeEndpoint = branch.branch.active,
                        onClick = { onSelect(branch.branch.id, branch.tip?.nodeId?.let(Uuid::parse)) },
                    )
                }
                if (visible.isEmpty() && namedBranches.isEmpty()) item {
                    if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (searchError == null) Text(stringResource(R.string.search_page_no_results))
                }
                items(visible, key = { "match:${it.nodeId}:${it.messageId}" }) { match ->
                    val version = match.versionIndex
                    BranchPathChoice(
                        candidates = { match.branches },
                        onChosen = { onSelect(it?.branch?.id, Uuid.parse(match.nodeId)) },
                    ) { choosePath ->
                        BranchCard(
                            label = match.snippet.ifBlank { messageRoleLabel(match.role) },
                            detail = when {
                                version != null -> stringResource(R.string.chat_branch_tree_version, version + 1)
                                match.branches.size > 1 -> stringResource(R.string.chat_branch_tree_shared, match.branches.size)
                                else -> match.branches.singleOrNull()?.label() ?: messageRoleLabel(match.role)
                            },
                            detailAbove = true,
                            onClick = if (version != null && onSelectVersion != null) {
                                { onSelectVersion(Uuid.parse(match.nodeId), version) }
                            } else choosePath,
                        )
                    }
                }
            } else {
                if (rows == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (rows?.isEmpty() == true) item { Text(stringResource(R.string.chat_branch_tree_empty)) }
                items(rows.orEmpty(), key = { it.key }) { row ->
                    val endpoint = row.endpoint
                    val link = row.link
                    val versionNode = link?.nodeId?.let(nodes::get)?.takeIf { row.active && onSelectVersion != null }
                    val nodeId = link?.nodeId?.let(Uuid::parse)
                    Box(Modifier.fillMaxWidth().branchConnectors(row)
                        .padding(start = (20 + row.depth.coerceAtMost(MAX_VISIBLE_BRANCH_DEPTH) * 15).dp)) {
                        BranchPathChoice(
                            candidates = { link?.let(currentMap::branchesAt).orEmpty() },
                            onChosen = { onSelect(it?.branch?.id, nodeId) },
                        ) { choosePath ->
                            BranchCard(
                                label = endpoint?.label()
                                    ?: link?.label?.ifBlank { messageRoleLabel(link.role) }
                                    ?: stringResource(R.string.chat_branch_tree_start),
                                detail = when {
                                    endpoint != null -> link?.let { it.label.ifBlank { messageRoleLabel(it.role) } }
                                        ?: stringResource(R.string.chat_branch_tree_empty)
                                    row.fork && link != null -> stringResource(R.string.chat_branch_tree_junction)
                                    else -> ""
                                },
                                detailAbove = row.fork && endpoint == null,
                                skipped = row.skipped,
                                activeEndpoint = endpoint?.branch?.active == true,
                                onClick = when {
                                    endpoint != null -> { { onSelect(endpoint.branch.id, nodeId) } }
                                    link != null -> choosePath
                                    else -> null
                                },
                                versionPicker = if (versionNode != null && versionNode.messages.size > 1) {
                                    { BranchVersions(versionNode) { index -> onSelectVersion?.invoke(versionNode.id, index) } }
                                } else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BranchMapEndpoint.label(): String {
    val name = stringResource(R.string.chat_branch_tree_path, number)
    return if (branch.active) stringResource(R.string.chat_branch_tree_current_path, name) else name
}

@Composable
private fun messageRoleLabel(role: String) = stringResource(
    if (role == "ASSISTANT") R.string.chat_branch_tree_reply else R.string.chat_branch_tree_message
)

@Composable
private fun BranchPathChoice(
    candidates: () -> List<BranchMapEndpoint>,
    onChosen: (BranchMapEndpoint?) -> Unit,
    content: @Composable (() -> Unit) -> Unit,
) {
    var choices by remember { mutableStateOf(emptyList<BranchMapEndpoint>()) }
    Box {
        content {
            val paths = candidates()
            if (paths.size > 1) choices = paths else onChosen(paths.singleOrNull())
        }
        DropdownMenu(
            expanded = choices.isNotEmpty(),
            onDismissRequest = { choices = emptyList() },
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Text(
                stringResource(R.string.chat_branch_tree_choose_path),
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            for (option in choices) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(option.label())
                            val preview = option.firstPreview.ifBlank { option.tip?.label.orEmpty() }
                            if (preview.isNotBlank()) {
                                Text(preview, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    onClick = { choices = emptyList(); onChosen(option) },
                )
            }
        }
    }
}

@Composable
private fun BranchCard(
    label: String,
    detail: String,
    onClick: (() -> Unit)?,
    detailAbove: Boolean = false,
    skipped: Int = 0,
    activeEndpoint: Boolean = false,
    versionPicker: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = { onClick?.invoke() },
        enabled = onClick != null,
        color = if (activeEndpoint) colors.primaryContainer else colors.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Row(
            Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (skipped > 0) {
                    Text(stringResource(R.string.chat_branch_tree_skipped, skipped), style = MaterialTheme.typography.labelSmall)
                }
                if (detailAbove && detail.isNotBlank()) {
                    Text(detail, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                }
                Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (!detailAbove && detail.isNotBlank()) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (versionPicker != null) versionPicker()
            else if (onClick != null) Icon(
                if (activeEndpoint) HugeIcons.Tick01 else HugeIcons.ArrowRight01, null, Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun BranchVersions(node: MessageNode, onSelectVersion: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(stringResource(R.string.chat_branch_tree_versions, node.messages.size))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            node.messages.forEachIndexed { index, message ->
                DropdownMenuItem(
                    text = {
                        Text(message.branchLabel().ifBlank { stringResource(R.string.chat_branch_tree_version, index + 1) },
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    leadingIcon = { Icon(if (node.selectIndex == index) HugeIcons.Tick01 else HugeIcons.Message01, null) },
                    onClick = { expanded = false; onSelectVersion(index) },
                )
            }
        }
    }
}

@Composable
private fun Modifier.branchConnectors(row: BranchMapRow): Modifier {
    val colors = MaterialTheme.colorScheme
    val rail = colors.outline
    val active = colors.primary
    val background = colors.surfaceContainerLow
    return drawBehind {
        fun lane(index: Int): Float {
            val offset = (7 + index.coerceAtMost(MAX_VISIBLE_BRANCH_DEPTH) * 15).dp.toPx()
            return if (layoutDirection == LayoutDirection.Ltr) offset else size.width - offset
        }
        val x = lane(row.depth)
        val y = size.height / 2
        val width = 1.5.dp.toPx()
        val color = if (row.active) active else rail
        for (level in row.continuingLanes) {
            val line = lane(level)
            drawLine(rail, Offset(line, 0f), Offset(line, size.height), width)
        }
        row.parentDepth?.let { parent ->
            val start = lane(parent)
            drawLine(color, Offset(start, 0f), Offset(start, y), width)
            drawLine(color, Offset(start, y), Offset(x, y), width, StrokeCap.Round)
        }
        if (row.hasChildren) drawLine(color, Offset(x, y), Offset(x, size.height), width)
        val center = Offset(x, y)
        if (row.fork) {
            drawCircle(background, 6.dp.toPx(), center)
            drawCircle(color, 5.dp.toPx(), center, style = Stroke(width))
            drawCircle(color, 2.dp.toPx(), center)
        } else {
            drawCircle(color, (if (row.endpoint == null) 3 else 4).dp.toPx(), center)
        }
    }
}
