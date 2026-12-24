package me.rerere.rikkahub.data.skills

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.LinkOption

/** Shared by use_skill and the local context editor. The caller selects an enabled skill. */
internal fun SkillMetadata.contextSkillResult(path: String?): UIMessagePart.Text {
    val main = path.isNullOrBlank()
    val relative = path?.takeIf { it.isNotBlank() } ?: "SKILL.md"
    require(!relative.startsWith("//") && !relative.startsWith("\\\\")) {
        "Path '$relative' is outside the skill directory"
    }
    val target = SkillPaths.resolveSkillFile(skillDir, relative)
        ?: error("Path '$relative' is outside the skill directory")
    require(target.isFile) {
        if (main) "Skill '$name' not found" else "File '$relative' not found in skill '$name'"
    }
    require(target.toPath().toRealPath().startsWith(skillDir.toPath().toRealPath())) {
        "Path '$relative' is outside the skill directory"
    }
    val raw = target.readText()
    return UIMessagePart.Text(
        if (main) SkillFrontmatterParser.extractBody(raw) else raw,
        metadata = buildJsonObject {
            put("context_skill_name", name)
            put("context_skill_path", path ?: "SKILL.md")
        }
    )
}

// Inline destinations (including angle brackets and optional titles) and reference definitions.
private val markdownDestination = Regex(
    """(?:\]\(\s*(<[^>\r\n]+>|(?:[^()\r\n]++|\([^()\r\n]*\))++)\)|^\s*\[[^\]\r\n]+]:\s*(.+))""",
    RegexOption.MULTILINE
)
private val linkTitle = Regex("""\s+(?:"[^"]*"|'[^']*'|\([^()]*\))$""")

internal fun SkillMetadata.contextReferencePaths(): List<String> {
    val root = skillDir.canonicalFile.toPath()
    val paths = sortedSetOf<String>()

    fun addTextFile(path: String) {
        if (path.isBlank() || path.startsWith('/') || ':' in path || '\\' in path || '\u0000' in path) return
        val file = runCatching { root.resolve(path).normalize() }.getOrNull() ?: return
        if (!file.startsWith(root) || file == root.resolve("SKILL.md")) return
        var current = root
        for (component in root.relativize(file)) {
            current = current.resolve(component)
            if (Files.isSymbolicLink(current)) return
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return
        val relative = root.relativize(file).toFile().invariantSeparatorsPath
        if (relative !in paths && file.toFile().looksLikeText()) paths.add(relative)
    }

    val references = root.resolve("references")
    if (Files.isDirectory(references, LinkOption.NOFOLLOW_LINKS)) {
        // Files.walk does not follow symbolic links.
        Files.walk(references).use { files ->
            files.forEach { addTextFile(root.relativize(it).toFile().invariantSeparatorsPath) }
        }
    }
    for (match in markdownDestination.findAll(contextSkillResult(null).text)) {
        val destination = match.groupValues[1].ifEmpty { match.groupValues[2] }
            .trim().replace(linkTitle, "").removeSurrounding("<", ">")
            .substringBefore('#').substringBefore('?')
        // URLDecoder treats '+' as a space in form data, which is wrong for file names.
        val decoded = runCatching { URLDecoder.decode(destination.replace("+", "%2B"), "UTF-8") }.getOrNull()
        if (decoded != null) addTextFile(decoded)
    }
    return paths.toList()
}

private fun File.looksLikeText(): Boolean = runCatching {
    bufferedReader().use { reader ->
        val prefix = CharArray(4096)
        val count = reader.read(prefix)
        (0 until count).none { prefix[it] == '\u0000' || prefix[it] == '\uFFFD' }
    }
}.getOrDefault(false)
