package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Scale
import me.rerere.ui.toast.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    // 底部操作栏里额外的按钮，参数是当前页
    actions: @Composable RowScope.(page: Int) -> Unit = {},
    saveOriginal: (suspend (page: Int) -> Unit)? = null,
    onPageChanged: ((page: Int) -> Unit)? = null,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val filesManager: FilesManager = koinInject()
    val state = rememberZoomablePagerState(initialPage = initialPage) { images.size }
    val toaster = LocalToaster.current
    val lifecycleOwner = LocalLifecycleOwner.current
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        val loaded = remember(images) { mutableStateMapOf<Int, Boolean>() }
        var isSaving by remember { mutableStateOf(false) }
        LaunchedEffect(state.currentPage) { onPageChanged?.invoke(state.currentPage) }
        Box(if (saveOriginal != null) Modifier.background(Color.Black) else Modifier) {
            ImagePager(
                modifier = Modifier.fillMaxSize(),
                pagerState = state,
                imageLoader = { index ->
                    val image = images[index]
                    // Only the preview is sampled. The file passed to saveOriginal is untouched.
                    val model = remember(image, context, saveOriginal != null) {
                        if (saveOriginal == null) image else {
                            val screen = resources.displayMetrics
                            val edge = (maxOf(screen.widthPixels, screen.heightPixels) * 1.5f).toInt().coerceAtMost(3072)
                            ImageRequest.Builder(context).data(image).size(edge, edge).scale(Scale.FIT).build()
                        }
                    }
                    val painter = rememberAsyncImagePainter(model)
                    if (saveOriginal != null) {
                        LaunchedEffect(painter, index) {
                            painter.state.collect { progress ->
                                when (progress) {
                                    is AsyncImagePainter.State.Success -> loaded[index] = true
                                    is AsyncImagePainter.State.Error -> loaded[index] = false
                                    else -> loaded.remove(index)
                                }
                            }
                        }
                    }
                    return@ImagePager Pair(painter, painter.intrinsicSize)
                },
            )

            if (saveOriginal != null) {
                when (loaded[state.currentPage]) {
                    null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                    false -> Text(
                        text = resources.getString(R.string.media_creation_page_preview_failed),
                        color = Color.White,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    )
                    true -> Unit
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(1f)
                    .padding(12.dp)
                    .then(if (saveOriginal == null) Modifier else Modifier.background(Color.Black.copy(alpha = 0.64f), CircleShape)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    enabled = !isSaving,
                    onClick = {
                        if (isSaving) return@IconButton
                        isSaving = true
                        val page = state.currentPage
                        lifecycleOwner.lifecycleScope.launch {
                            // 保存完成前一直显示，结束后收起，避免和结果提示叠在一起
                            val saving = toaster.showProgress(resources.getString(R.string.image_preview_saving))
                            val result = try {
                                runCatching {
                                    if (saveOriginal != null) saveOriginal(page)
                                    else filesManager.saveMessageImage(context, images[page])
                                }
                            } finally {
                                isSaving = false
                                saving.dismiss()
                            }
                            result.onSuccess {
                                toaster.show(message = resources.getString(R.string.image_preview_saved), type = ToastType.Success)
                            }.onFailure {
                                toaster.show(
                                    message = it.message ?: resources.getString(R.string.media_creation_page_save_failed),
                                    type = ToastType.Error,
                                )
                            }
                        }
                    }
                ) {
                    Icon(HugeIcons.Download01, resources.getString(R.string.media_creation_page_save_to_gallery), tint = Color.White)
                }
                actions(state.currentPage)
                if (saveOriginal != null) {
                    if (images.size > 1) Text("${state.currentPage + 1} / ${images.size}", color = Color.White)
                    IconButton(onClick = onDismissRequest) {
                        Icon(HugeIcons.Cancel01, resources.getString(R.string.update_card_close), tint = Color.White)
                    }
                }
            }
        }
    }
}
