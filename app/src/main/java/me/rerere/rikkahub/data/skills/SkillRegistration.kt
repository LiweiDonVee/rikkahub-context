package me.rerere.rikkahub.data.skills

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal fun skillDocument(name: String, description: String, body: String): String =
    SkillFrontmatterParser.compose(linkedMapOf("name" to name, "description" to description), body)

internal fun validSkillFilePath(path: String): Boolean =
    path.isNotBlank() && '\\' !in path && ':' !in path && path.none { it.isISOControl() } &&
        path.split('/').all { it.isNotBlank() && it != "." && it != ".." }

/** Creation has stricter semantics than an explicit import/update. Never replace a skill,
 * a built-in, or an unrecognized directory that may contain the user's unfinished work. */
internal fun SkillManager.registerNewSkill(files: Map<String, ByteArray>): SkillMetadata = synchronized(this) {
    val document = requireNotNull(files["SKILL.md"]) { "缺少 SKILL.md" }.decodeToString()
    val name = SkillValidator.validate(document).getOrElse { error("请检查技能名称与描述") }
    require(files.keys.all(::validSkillFilePath)) { "请使用技能目录里的相对文件名" }
    val dir = getSkillsDir().resolve(name)
    require(!Files.exists(dir.toPath(), NOFOLLOW_LINKS) && findSkill(name) == null) {
        "「$name」已存在，请换一个名称。"
    }
    check(saveSkillFileBytesAtomically(name, files, replaceExisting = false)) { "新建技能失败，请检查文件路径或名称冲突" }
    checkNotNull(findSkill(name)) { "技能已写入，无法读取 SKILL.md" }
}
