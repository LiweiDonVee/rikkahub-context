package me.rerere.rikkahub.data.ai

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import kotlin.io.encoding.Base64

/** Materialize inline images only after the user has chosen which messages to keep. */
internal suspend fun <T> FilesManager.withImportedImages(
    messages: List<UIMessage>,
    apply: suspend (List<UIMessage>, List<Uri>) -> T,
): T {
    val owned = mutableMapOf<String, Uri>()
    fun convert(part: UIMessagePart): UIMessagePart = when {
        part is UIMessagePart.Tool -> part.copy(output = part.output.map(::convert))
        part is UIMessagePart.Image && part.url.startsWith("data:") -> {
            val uri = owned.getOrPut(part.url) {
                val url = rawMediaUrl(part.url, allowInlineImage = true)
                val mime = url.substring(5, url.indexOf(';')).lowercase()
                val bytes = Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(url, url.indexOf(',') + 1)
                createChatFilesByByteArrays(listOf(bytes), "image." + mime.substringAfter('/'), mime).single()
            }
            part.copy(url = uri.toString())
        }
        else -> part
    }
    try {
        val processed = withContext(Dispatchers.IO) {
            messages.map { message -> message.copy(parts = message.parts.map(::convert)) }
        }
        return withContext(NonCancellable) {
            val result = apply(processed, owned.values.toList())
            owned.clear()
            result
        }
    } finally {
        if (owned.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                deleteChatFiles(owned.values.toList())
            }
        }
    }
}
