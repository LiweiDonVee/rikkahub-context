package me.rerere.rikkahub.data.ai.transformers

import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.Loader
import io.pebbletemplates.pebble.template.PebbleTemplate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.toLocalDate
import me.rerere.rikkahub.utils.toLocalTime
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import kotlin.time.toJavaInstant

class TemplateTransformer(
    private val engine: PebbleEngine,
    private val settingsStore: SettingsStore
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        // Match AssistantTemplateLoader's live source, including when a chat holds an older
        // assistant snapshot. The default template is literal passthrough (autoEscaping=false).
        val live = settingsStore.settingsFlow.value.assistants.firstOrNull { it.id == ctx.assistant.id }
        if (live?.messageTemplate == "{{ message }}") return messages
        return render(messages, engine.getTemplate(ctx.assistant.id.toString()))
    }

    // A draft may not exist in SettingsStore yet. Never put its literal template into the live ID cache.
    private val draftEngine by lazy {
        PebbleEngine.Builder().loader(engine.loader).defaultLocale(engine.defaultLocale)
            .autoEscaping(false).cacheActive(false).build()
    }

    internal val forDraft = object : InputMessageTransformer {
        override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
            val text = ctx.assistant.messageTemplate
            if (text == "{{ message }}") return messages
            return render(messages, draftEngine.getLiteralTemplate(text))
        }
    }

    private fun render(messages: List<UIMessage>, template: PebbleTemplate): List<UIMessage> {
        val timeZone = TimeZone.currentSystemDefault()
        return messages.map { message ->
            if (message.isSynthetic || message.parts.none { it is UIMessagePart.Text }) return@map message

            // 使用消息本身的发送时间而不是当前时间, 保证多次请求时渲染结果稳定, 不破坏 prompt 缓存
            val createdAt = message.createdAt.toInstant(timeZone).toJavaInstant()
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            val result = StringWriter()
                            template.evaluate(
                                result,
                                mapOf(
                                    "message" to part.text,
                                    "role" to message.role.name.lowercase(),
                                    "time" to createdAt.toLocalTime(),
                                    "date" to createdAt.toLocalDate(),
                                )
                            )
                            part.copy(
                                text = result.toString()
                            )
                        }

                        else -> part
                    }
                }
            )
        }
    }
}

class AssistantTemplateLoader(private val settingsStore: SettingsStore) : Loader<String> {
    override fun getReader(cacheKey: String?): Reader? {
        val content = settingsStore.settingsFlow.value.assistants
            .find { it.id.toString() == cacheKey }?.messageTemplate
            ?: return null
        return StringReader(content)
    }

    override fun setCharset(charset: String?) {}

    override fun setPrefix(prefix: String?) {}

    override fun setSuffix(suffix: String?) {}

    override fun resolveRelativePath(
        relativePath: String?,
        anchorPath: String?
    ): String? {
        return relativePath
    }

    override fun createCacheKey(templateName: String?): String? {
        return templateName
    }

    override fun resourceExists(templateName: String?): Boolean {
        return settingsStore.settingsFlow.value.assistants.any { it.id.toString() == templateName }
    }
}
