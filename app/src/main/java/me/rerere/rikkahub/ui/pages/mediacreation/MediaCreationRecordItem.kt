package me.rerere.rikkahub.ui.pages.mediacreation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.ImageToVideo
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.mediagen.model.ImageRole
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.MediaCreationFiles
import me.rerere.rikkahub.data.model.MediaCreationAsset
import me.rerere.rikkahub.data.model.MediaCreationAssetType
import me.rerere.rikkahub.data.model.MediaCreationNode
import me.rerere.rikkahub.data.model.MediaCreationOutput
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.rikkahub.data.model.alternateImageRoute
import me.rerere.rikkahub.data.model.isImageRouteRejection
import me.rerere.rikkahub.data.model.canRequestImageUrl
import me.rerere.rikkahub.data.model.MediaCreationRecord
import me.rerere.rikkahub.data.model.MediaCreationStatus
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.VideoPlayerDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.toMessageTimeString
import me.rerere.rikkahub.utils.writeClipboardText
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.components.Tooltip
import me.rerere.ui.toast.ToastType
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** 正在全屏查看的文件。 */
private data class MediaPreview(val file: File, val isVideo: Boolean)

/**
 * 时间线上的一项，显示它当前选中的版本：上面是这次生成的输入，下面是进度或产出，
 * 最后一行是可以对它做的操作，有多个版本时在输入区下方切换。
 *
 * [editing] 表示输入区正在修改这一项。[selected] 非空时处在多选状态，点按整张卡片切换选中，里面的操作不响应；
 * 不在多选状态时长按卡片进入多选。
 */
@Composable
internal fun MediaCreationRecordItem(
    node: MediaCreationNode,
    editing: Boolean,
    selected: Boolean?,
    vm: MediaCreationVM,
    modifier: Modifier = Modifier,
) {
    val record = node.record
    val outputs = record.outputs.takeIf { record.status == MediaCreationStatus.SUCCEEDED }.orEmpty()
    var index by rememberSaveable(record.id, outputs.size) { mutableIntStateOf(0) }
    var preview by remember(record.id) { mutableStateOf<MediaPreview?>(null) }
    val haptic = LocalHapticFeedback.current

    Card(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (selected == null) {
                    // 里面的按钮、预览自己处理点按，只有点在空白处的长按会落到这里
                    Modifier.pointerInput(node.id) {
                        detectTapGestures(
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                vm.startSelection(node.id)
                            },
                        )
                    }
                } else {
                    Modifier
                }
            ),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CustomColors.cardColors,
        border = if (selected ?: editing) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Box {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                key(record.id) {
                    val output = outputs.getOrNull(index)
                    RecordInput(
                        record = record,
                        output = output,
                        resolve = vm::resolve,
                        onPreview = { preview = it },
                    )
                    if (node.versionCount > 1) {
                        VersionSwitcher(node = node, onSwitch = { vm.switchVersion(node, it) })
                    }
                    val file = output?.let { vm.resolve(it.path) }
                    val available by key(file) {
                        produceState<Boolean?>(null, file) {
                            value = file?.let { withContext(Dispatchers.IO) { it.isFile } }
                        }
                    }
                    when {
                        record.status.isActive -> RecordProgress(record)
                        output != null && file != null -> {
                            key(file) {
                                OutputTile(output, file, available, vm) { preview = it }
                            }
                            if (outputs.size > 1) {
                                OutputPicker(outputs, index, vm) { index = it }
                            }
                            record.error?.let { warning ->
                                Text(
                                    warning,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }
                        }

                        record.status == MediaCreationStatus.SUCCEEDED -> {
                            Text(stringResource(R.string.media_creation_page_file_missing))
                        }

                        else -> RecordFailure(record, vm)
                    }
                    RecordActions(node, vm, output, file, available)
                }
            }
            if (selected != null) {
                // 盖在内容上面，接住所有点按
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .toggleable(value = selected, onValueChange = { vm.toggleSelection(node.id) }),
                ) {
                    SelectionMark(
                        selected = selected,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                    )
                }
            }
        }
    }

    preview?.let { target ->
        if (target.isVideo) {
            VideoPlayerDialog(file = target.file, onDismissRequest = { preview = null })
        } else {
            val context = LocalContext.current
            val images = outputs.filterNot { it.isVideo }
            val initial = images.indexOfFirst { vm.resolve(it.path) == target.file }
            if (initial < 0) {
                ImagePreviewDialog(
                    images = listOf(target.file.absolutePath),
                    saveOriginal = {
                        val mime = withContext(Dispatchers.IO) { MediaCreationFiles.imageInfo(target.file)?.mimeType }
                        saveMediaToGallery(context, target.file, mime ?: "image/png")
                    },
                    onDismissRequest = { preview = null },
                )
            } else {
                ImagePreviewDialog(
                    images = images.map { vm.resolve(it.path).absolutePath },
                    initialPage = initial,
                    actions = { page ->
                        val image = images[page]
                        val size by produceState("", image.path) {
                            val bytes = withContext(Dispatchers.IO) { vm.resolve(image.path).length() }
                            value = android.text.format.Formatter.formatShortFileSize(context, bytes)
                        }
                        Text(size, color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    },
                    saveOriginal = { page ->
                        val output = images[page]
                        saveMediaToGallery(context, vm.resolve(output.path), output.mimeType)
                    },
                    onPageChanged = { page -> index = outputs.indexOf(images[page]) },
                    onDismissRequest = { preview = null },
                )
            }
        }
    }
}

/** 多选时卡片角上的勾选标记。 */
@Composable
private fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(CircleShape)
            .then(
                if (selected) {
                    Modifier.background(MaterialTheme.colorScheme.primary)
                } else {
                    Modifier
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape)
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = HugeIcons.Tick02,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun RecordInput(
    record: MediaCreationRecord,
    output: MediaCreationOutput?,
    resolve: (String) -> File,
    onPreview: (MediaPreview) -> Unit,
) {
    Column(Modifier.padding(horizontal = 4.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (record.inputs.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 只有区分角色的输入才标注，纯参考图不需要说明
                val showRoles = record.inputs.any { it.type == MediaCreationAssetType.IMAGE && it.role != ImageRole.REFERENCE }
                record.inputs.forEach { asset ->
                    InputThumbnail(
                        asset = asset,
                        file = resolve(asset.path),
                        showRole = showRoles,
                        onPreview = onPreview,
                    )
                }
            }
        }
        if (record.prompt.isNotBlank()) {
            var expanded by remember { mutableStateOf(false) }
            Text(
                text = record.prompt,
                style = MaterialTheme.typography.titleSmallEmphasized,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { expanded = !expanded },
            )
        }
        val time = remember(record.createAt) {
            record.createAt.atZone(ZoneId.systemDefault()).toLocalDateTime().toMessageTimeString()
        }
        val image = output?.takeUnless { it.isVideo }
        val dimensions = image?.let { if (it.width != null && it.height != null) "${it.width}×${it.height}" else null }
        val requested = record.params.summary(record.kind).filterNot { it.replace('x', '×') == dimensions }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = (listOf(record.modelId) + requested + time).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (image != null) {
                Text(
                    text = listOfNotNull(image.mimeType.substringAfter('/').substringBefore('+').uppercase(), dimensions)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun InputThumbnail(
    asset: MediaCreationAsset,
    file: File,
    showRole: Boolean,
    onPreview: (MediaPreview) -> Unit,
) {
    val isVideo = asset.type == MediaCreationAssetType.VIDEO
    val description = if (isVideo) stringResource(R.string.media_creation_page_open_video) else asset.role.label
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .semantics { contentDescription = description }
            .clickable { onPreview(MediaPreview(file, isVideo)) },
    ) {
        MediaThumbnail(
            file = file,
            isVideo = isVideo,
            modifier = Modifier.fillMaxSize(),
            playIconSize = 8.dp,
        )
        if (showRole && !isVideo) {
            Text(
                text = asset.role.label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(vertical = 1.dp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun RecordProgress(record: MediaCreationRecord) {
    // 当前阶段已经持续的时间
    val elapsed by produceState(initialValue = elapsedSeconds(record.updateAt), record.updateAt) {
        while (true) {
            value = elapsedSeconds(record.updateAt)
            delay(1000)
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
            Text(
                text = "${record.status.label}  %d:%02d".format(elapsed / 60, elapsed % 60),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun elapsedSeconds(since: Instant): Long = Duration.between(since, Instant.now()).seconds.coerceAtLeast(0)

private fun mayRetryByUrl(error: String): Boolean =
    error.startsWith("HTTP 502") || error.startsWith("HTTP 200 / provider 502") ||
        error.contains("too large", ignoreCase = true) || error.contains("过大")

@Composable
private fun RecordFailure(record: MediaCreationRecord, vm: MediaCreationVM) {
    val cancelled = record.status == MediaCreationStatus.CANCELLED
    Surface(
        color = if (cancelled) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
        contentColor = if (cancelled) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            SelectionContainer {
                Text(
                    text = when {
                        !cancelled -> record.error ?: record.status.label
                        record.taskId != null -> stringResource(R.string.media_creation_page_cancelled_task_running)
                        else -> record.status.label
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!cancelled && record.taskId == null && isImageRouteRejection(record.error)) {
                val catalog by vm.catalog.collectAsStateWithLifecycle()
                catalog?.resolve(record)?.alternateImageRoute?.let { route ->
                    Text(
                        stringResource(R.string.media_retry_route_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    TextButton(onClick = { vm.rerun(record, route) }) {
                        Text(
                            stringResource(
                                if (route == ImageGenerationRoute.CHAT) R.string.media_retry_chat
                                else R.string.media_retry_images
                            )
                        )
                    }
                }
            }
            if (!cancelled && record.taskId == null && record.error?.let(::mayRetryByUrl) == true) {
                val catalog by vm.catalog.collectAsStateWithLifecycle()
                if (catalog?.resolve(record)?.canRequestImageUrl == true) {
                    Text(
                        stringResource(R.string.media_image_retry_url_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    TextButton(onClick = { vm.retry(record, requestUrl = true) }) {
                        Text(stringResource(R.string.media_image_retry_url))
                    }
                }
            }
        }
    }
}

/** 单次生成的多张成片共用一个大预览和操作栏。 */
@Composable
private fun OutputPicker(
    outputs: List<MediaCreationOutput>,
    index: Int,
    vm: MediaCreationVM,
    onSelect: (Int) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        itemsIndexed(outputs) { position, output ->
            val shape = MaterialTheme.shapes.medium
            val label = stringResource(R.string.media_creation_page_select_output, position + 1, outputs.size)
            Box(
                Modifier
                    .size(56.dp)
                    .clip(shape)
                    .selectable(selected = position == index, role = Role.Tab) { onSelect(position) }
                    .semantics { contentDescription = label }
                    .then(
                        if (position == index) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
                        else Modifier
                    )
                    .padding(4.dp),
            ) {
                MediaThumbnail(
                    file = vm.resolve(output.path),
                    isVideo = output.isVideo,
                    poster = output.posterPath?.let(vm::resolve),
                    modifier = Modifier.fillMaxSize().clip(MaterialTheme.shapes.small),
                    playIconSize = 12.dp,
                )
            }
        }
    }
}

@Composable
private fun OutputTile(
    output: MediaCreationOutput,
    file: File,
    available: Boolean?,
    vm: MediaCreationVM,
    onPreview: (MediaPreview) -> Unit,
) {
    val label = stringResource(
        if (output.isVideo) R.string.media_creation_page_open_video else R.string.media_creation_page_open_image
    )
    val width = output.width ?: 0
    val height = output.height ?: 0
    val ratio = if (width > 0 && height > 0) width.toFloat() / height else 1f
    val previewLimit = (LocalConfiguration.current.screenHeightDp.dp * 0.56f).coerceIn(180.dp, 600.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 只限制卡片的预览高度，长图和全景图按原比例完整放入。打开和保存始终读原文件。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height((maxWidth / ratio).coerceIn(108.dp, previewLimit))
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(enabled = available == true) { onPreview(MediaPreview(file, output.isVideo)) }
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            when {
                available == null -> ContainedLoadingIndicator()
                !available -> Text(stringResource(R.string.media_creation_page_file_missing))
                output.isVideo -> {
                    MediaThumbnail(
                        file = file,
                        isVideo = true,
                        poster = output.posterPath?.let(vm::resolve),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                    output.durationSeconds?.let { duration ->
                        Text(
                            text = "%d:%02d".format(duration.toInt() / 60, duration.toInt() % 60),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(8.dp)
                                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }

                else -> {
                    var loaded by remember { mutableStateOf<Boolean?>(null) }
                    AsyncImage(
                        model = file,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                        onError = { loaded = false },
                        onSuccess = { loaded = true },
                    )
                    if (loaded == null) ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
                    if (loaded == false) {
                        Text(
                            stringResource(R.string.media_creation_page_preview_failed),
                            modifier = Modifier.padding(12.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordActions(
    node: MediaCreationNode,
    vm: MediaCreationVM,
    output: MediaCreationOutput?,
    file: File?,
    available: Boolean?,
) {
    val record = node.record
    val hasVersions = node.versionCount > 1
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = LocalLifecycleOwner.current.lifecycleScope
    var confirmCancel by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val showRerunInMenu = !record.status.isActive &&
        (record.status == MediaCreationStatus.SUCCEEDED || record.taskId != null)
    val editAsPrimary = record.status == MediaCreationStatus.SUCCEEDED && (output == null || available == false)

    @Composable
    fun MenuItem(text: String, icon: ImageVector, onClick: () -> Unit) {
        DropdownMenuItem(
            text = { Text(text) },
            leadingIcon = { Icon(icon, contentDescription = null) },
            onClick = {
                expanded = false
                onClick()
            },
        )
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            when {
                record.status.isActive -> ActionChip(stringResource(R.string.cancel), HugeIcons.Cancel01) {
                    if (record.taskId != null) confirmCancel = true else vm.cancel(record)
                }

                record.status != MediaCreationStatus.SUCCEEDED -> {
                    val retry = if (record.taskId != null) {
                        R.string.media_creation_page_resume
                    } else {
                        R.string.media_creation_page_retry
                    }
                    ActionChip(stringResource(retry), HugeIcons.Refresh) { vm.retry(record) }
                }

                output == null || editAsPrimary -> {
                    ActionChip(stringResource(R.string.media_creation_page_edit), HugeIcons.PencilEdit01) { vm.editFrom(record) }
                }

                output.isVideo -> ActionChip(
                    stringResource(R.string.media_creation_page_continue_video),
                    HugeIcons.Video01,
                    enabled = available == true,
                ) { vm.continueVideo(output) }

                else -> ActionChip(
                    stringResource(R.string.media_creation_page_use_as_reference),
                    HugeIcons.ImageAdd01,
                    enabled = available == true,
                ) { vm.useImage(output, ImageRole.REFERENCE) }
            }
        }
        if (output != null && file != null && available == true) {
            var saving by remember(file) { mutableStateOf(false) }
            ActionIcon(stringResource(R.string.media_creation_page_save_to_gallery), HugeIcons.Download01, saving) {
                if (saving) return@ActionIcon
                saving = true
                scope.launch {
                    val result = try {
                        runCatching { saveMediaToGallery(context, file, output.mimeType) }
                    } finally {
                        saving = false
                    }
                    result
                        .onSuccess {
                            toaster.show(
                                context.getString(R.string.media_creation_page_saved_to_gallery),
                                type = ToastType.Success,
                            )
                        }
                        .onFailure {
                            toaster.show(
                                it.message ?: context.getString(R.string.media_creation_page_save_failed),
                                type = ToastType.Error,
                            )
                        }
                }
            }
        }
        if (!editAsPrimary) {
            ActionIcon(stringResource(R.string.media_creation_page_edit), HugeIcons.PencilEdit01) {
                vm.editFrom(record)
            }
        }
        Box {
            ActionIcon(stringResource(R.string.more_options), HugeIcons.MoreVertical) { expanded = true }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (showRerunInMenu) {
                    MenuItem(stringResource(R.string.media_creation_page_rerun), HugeIcons.Refresh) { vm.rerun(record) }
                }
                if (output != null && file != null && available == true) {
                    if (output.isVideo) {
                        MenuItem(stringResource(R.string.media_creation_page_use_as_reference_video), HugeIcons.ImageAdd01) {
                            vm.useVideo(output)
                        }
                    } else {
                        MenuItem(stringResource(R.string.media_creation_page_use_as_first_frame), HugeIcons.ImageToVideo) {
                            vm.useImage(output, ImageRole.FIRST_FRAME)
                        }
                        MenuItem(stringResource(R.string.media_creation_page_use_as_last_frame), HugeIcons.ImageToVideo) {
                            vm.useImage(output, ImageRole.LAST_FRAME)
                        }
                    }
                    MenuItem(stringResource(R.string.share), HugeIcons.Share01) {
                        runCatching { shareMedia(context, file, output.mimeType) }
                            .onFailure {
                                toaster.show(
                                    it.message ?: context.getString(R.string.media_creation_page_share_failed),
                                    type = ToastType.Error,
                                )
                            }
                    }
                }
                if (record.prompt.isNotBlank()) {
                    MenuItem(stringResource(R.string.media_creation_page_copy_prompt), HugeIcons.Copy01) {
                        context.writeClipboardText(record.prompt)
                        toaster.show(context.getString(R.string.media_creation_page_prompt_copied), type = ToastType.Success)
                    }
                }
                val delete = if (hasVersions) R.string.media_creation_page_delete_version else R.string.delete
                MenuItem(stringResource(delete), HugeIcons.Delete01) { confirmDelete = true }
            }
        }
    }

    RikkaConfirmDialog(
        show = confirmCancel,
        title = stringResource(R.string.media_creation_page_stop_waiting_title),
        confirmText = stringResource(R.string.media_creation_page_stop_waiting),
        dismissText = stringResource(R.string.media_creation_page_keep_waiting),
        onConfirm = {
            confirmCancel = false
            vm.cancel(record)
        },
        onDismiss = { confirmCancel = false },
    ) {
        Text(stringResource(R.string.media_creation_page_stop_waiting_text))
    }

    RikkaConfirmDialog(
        show = confirmDelete,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmDelete = false
            vm.delete(record)
        },
        onDismiss = { confirmDelete = false },
    ) {
        val active = record.status.isActive
        Text(
            when {
                hasVersions && active -> stringResource(
                    R.string.media_creation_page_delete_version_active_text,
                    node.versionCount - 1,
                )

                hasVersions -> stringResource(
                    R.string.media_creation_page_delete_version_text,
                    node.versionCount - 1,
                )

                active -> stringResource(R.string.media_creation_page_delete_record_active_text)
                else -> stringResource(R.string.media_creation_page_delete_record_text)
            }
        )
    }
}

/** 在一项的各个版本之间切换。 */
@Composable
private fun VersionSwitcher(
    node: MediaCreationNode,
    onSwitch: (offset: Int) -> Unit,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun Arrow(icon: ImageVector, description: String, offset: Int) {
        val enabled = node.versionIndex + offset in 0 until node.versionCount
        IconButton(enabled = enabled, onClick = { onSwitch(offset) }) {
            Icon(icon, contentDescription = description, modifier = Modifier.size(20.dp))
        }
    }

    Row(
        modifier = Modifier.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Arrow(HugeIcons.ArrowLeft01, stringResource(R.string.media_creation_page_previous_version), offset = -1)
        Text(
            text = "${node.versionIndex + 1}/${node.versionCount}",
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
        Arrow(HugeIcons.ArrowRight01, stringResource(R.string.media_creation_page_next_version), offset = 1)
    }
}

@Composable
private fun ActionChip(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    val height = ButtonDefaults.MinHeight
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        // 按下时圆角收紧
        shapes = ButtonDefaults.shapesFor(height),
        modifier = Modifier.heightIn(min = height),
        contentPadding = ButtonDefaults.contentPaddingFor(height, hasStartIcon = true),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
        Text(text = text, style = ButtonDefaults.textStyleFor(height))
    }
}

/** 只有图标的操作，长按显示名称。 */
@Composable
private fun ActionIcon(
    text: String,
    icon: ImageVector,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    Tooltip(tooltip = { Text(text) }) {
        IconButton(onClick = onClick, enabled = !busy) {
            if (busy) ContainedLoadingIndicator(modifier = Modifier.size(22.dp))
            else Icon(imageVector = icon, contentDescription = text, modifier = Modifier.size(22.dp))
        }
    }
}
