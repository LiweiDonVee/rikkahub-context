package me.rerere.rikkahub.ui.components.ai

import android.Manifest.permission
import android.content.ContentResolver
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import me.rerere.rikkahub.ui.hooks.rememberAppLifecycleState
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Composable
internal fun rememberAlbumPicker(
    video: Boolean = false,
    maxItems: Int = Int.MAX_VALUE,
    onPicked: (List<Uri>) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    var choices by rememberSaveable { mutableStateOf(false) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }

    val permissions = remember(video) {
        buildList<String> {
            if (Build.VERSION.SDK_INT < 33) add(permission.READ_EXTERNAL_STORAGE)
            else add(if (video) permission.READ_MEDIA_VIDEO else permission.READ_MEDIA_IMAGES)
            if (Build.VERSION.SDK_INT >= 34) add(permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }.toTypedArray()
    }
    fun allowed(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun checkAccess() {
        browsing = permissions.any { allowed(it) }
        denied = !browsing
        choices = denied
        revision++
    }
    val access = rememberLauncherForActivityResult(RequestMultiplePermissions()) { checkAccess() }

    fun deliver(uris: List<Uri>) {
        if (uris.isNotEmpty()) onPicked(uris.distinct().take(maxItems))
    }
    val systemPicker: (PickVisualMediaRequest) -> Unit = if (maxItems == 1) {
        val single = rememberLauncherForActivityResult(PickVisualMedia()) { deliver(listOfNotNull(it)) }
        single::launch
    } else {
        val contract = remember(maxItems) {
            if (maxItems == Int.MAX_VALUE) PickMultipleVisualMedia() else PickMultipleVisualMedia(maxItems)
        }
        val multiple = rememberLauncherForActivityResult(contract) { deliver(it) }
        multiple::launch
    }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { deliver(it) }
    val file = rememberLauncherForActivityResult(OpenDocument()) { deliver(listOfNotNull(it)) }
    if (choices) {
        AlertDialog(
            onDismissRequest = { choices = false },
            title = { Text(if (video) "选择视频" else "选择图片") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (denied) "没有相册访问权限。仍可通过系统选择器或文件添加。"
                        else "本机相册可按文件夹、名称和日期查找。也可直接用系统选择器，无需授权相册。",
                    )
                    Button(
                        onClick = {
                            if (permissions.any { allowed(it) }) checkAccess() else access.launch(permissions)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("本机相册") }
                    FilledTonalButton(
                        onClick = {
                            choices = false
                            systemPicker(PickVisualMediaRequest(if (video) PickVisualMedia.VideoOnly else PickVisualMedia.ImageOnly))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("系统选择器") }
                    OutlinedButton(
                        onClick = {
                            choices = false
                            val mime = arrayOf(if (video) "video/*" else "image/*")
                            if (maxItems == 1) file.launch(mime) else files.launch(mime)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("从文件选择") }
                }
            },
            confirmButton = { TextButton(onClick = { choices = false }) { Text("取消") } },
        )
    }
    if (browsing) {
        val lifecycle by rememberAppLifecycleState()
        var paused by remember { mutableStateOf(false) }
        LaunchedEffect(lifecycle) {
            if (lifecycle != Lifecycle.State.RESUMED) paused = true
            else if (paused) {
                paused = false
                checkAccess()
            }
        }
        AlbumDialog(
            video = video,
            maxItems = maxItems,
            revision = revision,
            partial = permissions.size > 1 && !allowed(permissions.first()),
            onReselect = { access.launch(permissions) },
            onDismiss = { browsing = false },
            onDone = {
                browsing = false
                deliver(it)
            },
        )
    }
    return { choices = true }
}

private data class AlbumEntry(val uri: Uri, val name: String, val bucket: String, val date: String, val time: Long)
private data class AlbumFolder(val id: String, val name: String, val path: String, val count: Int)
private data class AlbumIndex(val entries: List<AlbumEntry>, val folders: Map<String, AlbumFolder>)

// Cancel a slow provider query as soon as the user closes the dialog.
private suspend fun <T> providerRead(read: (CancellationSignal) -> T): T = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            continuation.resume(read(signal))
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }
}

private suspend fun ContentResolver.albumIndex(video: Boolean): AlbumIndex = providerRead { signal ->
    val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val columns = buildList {
        addAll(listOf("_id", "_display_name", "bucket_display_name", "datetaken", "date_added", "bucket_id"))
        if (Build.VERSION.SDK_INT >= 29) add("relative_path")
    }.toTypedArray()
    val entries = ArrayList<AlbumEntry>()
    val folders = mutableMapOf<String, AlbumFolder>()
    val counts = mutableMapOf<String, Int>()
    val zone = ZoneId.systemDefault()
    val dates = mutableMapOf<Long, String>()
    checkNotNull(query(collection, columns, null, null, null, signal)).use { cursor ->
        while (cursor.moveToNext()) {
            signal.throwIfCanceled()
            val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
            val id = cursor.getString(5) ?: cursor.getString(2).orEmpty()
            val folder = folders.getOrPut(id) {
                val path = if (Build.VERSION.SDK_INT >= 29) cursor.getString(6).orEmpty().trimEnd('/') else ""
                AlbumFolder(id, cursor.getString(2) ?: "其他", path, 0)
            }
            counts[id] = (counts[id] ?: 0) + 1
            val time = cursor.getLong(3).takeIf { it > 0 } ?: (cursor.getLong(4) * 1000L)
            val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            val date = dates.getOrPut(day.toEpochDay()) { day.toString() }
            entries.add(AlbumEntry(uri, cursor.getString(1).orEmpty(), folder.id, date, time))
        }
    }
    entries.sortByDescending { it.time }
    val names = folders.values.groupingBy { it.name }.eachCount()
    val labels = folders.values.sortedBy { it.name }.associate { folder ->
        val duplicate = names.getValue(folder.name) > 1
        val label = when {
            !duplicate -> folder.name
            folder.path.isNotEmpty() -> folder.path
            else -> "${folder.name} · ${folder.id.takeLast(5)}"
        }
        folder.id to folder.copy(name = label, count = counts.getValue(folder.id))
    }
    AlbumIndex(entries, labels)
}

@Composable
private fun AlbumDialog(
    video: Boolean,
    maxItems: Int,
    revision: Int,
    partial: Boolean,
    onReselect: () -> Unit,
    onDismiss: () -> Unit,
    onDone: (List<Uri>) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    var index by remember(revision) { mutableStateOf<AlbumIndex?>(null) }
    var failed by remember(revision) { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var newest by rememberSaveable { mutableStateOf(true) }
    var showFolders by remember { mutableStateOf(false) }
    var preview by remember(revision) { mutableStateOf<AlbumEntry?>(null) }
    var selected by remember { mutableStateOf(listOf<Uri>()) }
    val grid = rememberLazyGridState()
    LaunchedEffect(revision) {
        try {
            val data = resolver.albumIndex(video)
            if (folder?.let { it in data.folders } != true) folder = null
            if (selected.isNotEmpty()) {
                val ids = selected.toSet()
                val valid = withContext(Dispatchers.Default) {
                    data.entries.mapNotNullTo(mutableSetOf()) { it.uri.takeIf(ids::contains) }
                }
                selected = selected.filter { it in valid }
            }
            index = data
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val visible by produceState<List<AlbumEntry>>(emptyList(), index, query, folder, newest) {
        val data = index ?: run {
            value = emptyList()
            return@produceState
        }
        val term = query.trim()
        val album = folder
        val descending = newest
        if (term.isNotEmpty()) delay(140)
        value = withContext(Dispatchers.Default) {
            val rows = if (descending) data.entries else data.entries.asReversed()
            val dateTerm = term.replace('/', '-').replace('.', '-')
            val matching = if (term.isBlank()) emptySet() else data.folders.values
                .filter { it.name.contains(term, true) || it.path.contains(term, true) }
                .mapTo(hashSetOf()) { it.id }
            if (album == null && term.isEmpty()) rows else rows.filter {
                ensureActive()
                (album == null || album == it.bucket) &&
                    (term.isBlank() || it.bucket in matching || it.name.contains(term, true) || it.date.contains(dateTerm))
            }
        }
        grid.scrollToItem(0)
    }
    fun toggle(entry: AlbumEntry) {
        selected = when {
            entry.uri in selected -> selected - entry.uri
            maxItems == 1 -> listOf(entry.uri)
            selected.size < maxItems -> selected + entry.uri
            else -> selected
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().imePadding().padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本机相册", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (partial) TextButton(onClick = onReselect) { Text("重新选择") }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("文件名、相册或日期") },
                    shape = CircleShape,
                    trailingIcon = if (query.isEmpty()) null else {
                        { TextButton(onClick = { query = "" }) { Text("清空") } }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { showFolders = true }, modifier = Modifier.weight(1f)) {
                        Text(index?.folders?.get(folder)?.name ?: "全部相册", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = { newest = !newest }) {
                        Text(if (newest) "最新优先" else "最早优先")
                    }
                }
                val topDate by remember(visible) {
                    derivedStateOf { visible.getOrNull(grid.firstVisibleItemIndex)?.date }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (partial) "仅显示已授权的项目" else "长按预览",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        listOfNotNull(topDate, "共 ${visible.size} 项").joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when {
                        failed -> Text("无法读取相册，请取消后使用系统选择器。")
                        index == null -> CircularProgressIndicator()
                        visible.isEmpty() -> Text("没有匹配的项目")
                        else -> LazyVerticalGrid(
                            columns = GridCells.Adaptive(96.dp),
                            state = grid,
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            items(visible, key = { it.uri }) { entry ->
                                val number = selected.indexOf(entry.uri) + 1
                                Box(
                                    Modifier.aspectRatio(1f).clip(MaterialTheme.shapes.large)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .semantics { contentDescription = entry.name }
                                        .combinedClickable(onClick = { toggle(entry) }, onLongClick = { preview = entry }),
                                ) {
                                    if (video) VideoTile(entry.uri) else AsyncImage(
                                        model = entry.uri,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    if (number > 0) {
                                        Surface(
                                            modifier = Modifier.align(Alignment.TopEnd).padding(5.dp),
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primary,
                                        ) { Text(number.toString(), Modifier.padding(horizontal = 6.dp)) }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                    Text("已选 ${selected.size}", Modifier.weight(1f))
                    if (maxItems != Int.MAX_VALUE) Text("上限 $maxItems  ", style = MaterialTheme.typography.bodySmall)
                    Button(enabled = index != null && selected.isNotEmpty(), onClick = { onDone(selected) }) {
                        Text("完成")
                    }
                }
            }
        }
    }

    if (showFolders) {
        AlertDialog(
            onDismissRequest = { showFolders = false },
            title = { Text("选择相册") },
            text = {
                LazyColumn {
                    item {
                        TextButton(onClick = { folder = null; showFolders = false }, modifier = Modifier.fillMaxWidth()) {
                            Text("全部相册")
                        }
                    }
                    items(index?.folders?.values?.toList().orEmpty(), key = { it.id }) { item ->
                        TextButton(onClick = { folder = item.id; showFolders = false }, modifier = Modifier.fillMaxWidth()) {
                            Text(item.name, Modifier.weight(1f))
                            Text(item.count.toString())
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showFolders = false }) { Text("取消") } },
        )
    }

    preview?.let { entry ->
        val checked = entry.uri in selected
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text("${index?.folders?.get(entry.bucket)?.name.orEmpty()} · ${entry.date}")
                    val frame = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                    if (video) {
                        AndroidView(
                            factory = { context ->
                                VideoView(context).apply {
                                    setMediaController(MediaController(context))
                                    setVideoURI(entry.uri)
                                    setOnPreparedListener { seekTo(1) }
                                }
                            },
                            modifier = frame,
                            onReset = null,
                            onRelease = { it.stopPlayback() },
                        )
                    } else AsyncImage(model = entry.uri, contentDescription = entry.name, modifier = frame)
                }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("关闭预览") } },
            confirmButton = {
                Button(
                    enabled = checked || maxItems == 1 || selected.size < maxItems,
                    onClick = { toggle(entry); preview = null },
                ) { Text(if (checked) "取消选择" else "选择") }
            },
        )
    }
}

@Suppress("DEPRECATION")
@Composable
private fun VideoTile(uri: Uri) {
    val resolver = LocalContext.current.contentResolver
    val bitmap by produceState<android.graphics.Bitmap?>(null, uri) {
        try {
            value = providerRead { signal ->
                if (Build.VERSION.SDK_INT >= 29) resolver.loadThumbnail(uri, Size(320, 320), signal)
                else MediaStore.Video.Thumbnails.getThumbnail(
                    resolver, ContentUris.parseId(uri), MediaStore.Video.Thumbnails.MINI_KIND, null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Some providers cannot generate a thumbnail. Keep the preview available.
        }
    }
    AsyncImage(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    Text("▶", Modifier.padding(8.dp))
}
