package me.rerere.rikkahub.ui.pages.extensions.skills

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillPaths
import me.rerere.rikkahub.data.skills.SkillValidator
import me.rerere.rikkahub.data.skills.registerNewSkill
import me.rerere.rikkahub.data.skills.validSkillFilePath

data class SkillFile(
    val relativePath: String,
    val size: Long,
) {
    val name: String get() = relativePath.substringAfterLast('/')
}

sealed class SkillFileNode {
    data class FileNode(val skillFile: SkillFile) : SkillFileNode()
    data class DirNode(
        val name: String,
        val relativePath: String,
        val children: List<SkillFileNode>,
    ) : SkillFileNode()
}

class SkillDetailVM(
    private val context: Application,
    private val skillManager: SkillManager,
) : ViewModel() {

    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()

    private val _readOnly = MutableStateFlow(true)
    val readOnly = _readOnly.asStateFlow()

    private var skillName = ""
    internal var draft by mutableStateOf<SkillDraft?>(null)
    internal var files by mutableStateOf<List<String>>(emptyList())
        private set
    internal var busy by mutableStateOf(false)
        private set

    fun init(name: String) {
        if (skillName == name) return
        skillName = name
        loadFiles()
    }

    fun loadFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            val skill = skillManager.findSkill(skillName) ?: return@launch
            _readOnly.value = skill.builtin
            val files = skill.skillDir.walkTopDown()
                .filter { it.isFile }
                .map { SkillFile(it.relativeTo(skill.skillDir).invariantSeparatorsPath, it.length()) }
                .toList()
            val paths = files.map { it.relativePath }.sorted()
            val nodes = buildTree(files, prefix = "")
            withContext(Dispatchers.Main) {
                this@SkillDetailVM.files = paths
                _tree.value = nodes
            }
        }
    }

    private fun buildTree(files: List<SkillFile>, prefix: String): List<SkillFileNode> {
        val (direct, nested) = files.partition { !it.relativePath.removePrefix(prefix).contains('/') }
        val dirs = nested
            .groupBy { it.relativePath.removePrefix(prefix).substringBefore('/') }
            .toSortedMap()
            .map { (dirName, children) ->
                val dirPath = prefix + dirName
                SkillFileNode.DirNode(dirName, dirPath, buildTree(children, "$dirPath/"))
            }
        val fileNodes = direct
            .sortedWith(compareBy({ it.relativePath != "SKILL.md" }, { it.name }))
            .map { SkillFileNode.FileNode(it) }
        return fileNodes + dirs
    }

    internal fun openFile(file: SkillFile, onError: (String) -> Unit) {
        if (busy || draft != null) return
        busy = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val skill = requireNotNull(skillManager.findSkill(skillName))
                    val target = requireNotNull(SkillPaths.resolveSkillFile(skill.skillDir, file.relativePath))
                    val text = target.readBytes().decodeToString(throwOnInvalidSequence = true)
                    require('\u0000' !in text) { "仅支持 UTF-8 文本文件。" }
                    SkillDraft(file.relativePath, text, skill.builtin)
                }
            }
            busy = false
            result.onSuccess { draft = it }.onFailure { onError(it.message ?: "无法打开文件") }
        }
    }

    internal fun saveFile() {
        val editor = draft ?: return
        if (editor.saving || editor.readOnly) return
        val path = editor.path
        val content = editor.document()
        editor.saving = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(skillManager) {
                        val skill = writableSkill()
                        require(validSkillFilePath(path)) { "请输入有效的相对路径。" }
                        val target = requireNotNull(SkillPaths.resolveSkillFile(skill.skillDir, path))
                        require(target == skill.skillDir.canonicalFile.resolve(path)) { "路径指向其他文件。" }
                        if (editor.newFile) {
                            require(!target.exists()) { "同名文件或目录已存在，请更换路径。" }
                        } else {
                            require(target.isFile && target.readText() == editor.original) {
                                "文件已在其他位置更改。请复制草稿后重新打开。"
                            }
                        }
                        if (path == "SKILL.md") {
                            require(SkillValidator.validate(content).getOrThrow() == skillName) {
                                context.getString(R.string.skill_detail_page_name_change_error, skillName)
                            }
                        }
                        require(!target.resolveSibling(".${target.name}.tmp").exists()) { "临时文件已存在，未覆盖。" }
                        check(skillManager.saveSkillFile(skillName, path, content)) {
                            context.getString(R.string.skill_detail_page_save_failed)
                        }
                    }
                }
            }
            editor.saving = false
            result.onSuccess {
                draft = null
                loadFiles()
            }.onFailure { editor.error = it.message ?: context.getString(R.string.skill_detail_page_save_failed) }
        }
    }

    private fun writableSkill(): SkillMetadata {
        val skill = requireNotNull(skillManager.findSkill(skillName))
        require(!skill.builtin && skill.skillDir.name == skillName) {
            context.getString(R.string.skill_detail_page_builtin_readonly)
        }
        return skill
    }

    internal fun copyBuiltin(name: String, onResult: (Result<String>) -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val source = requireNotNull(skillManager.findSkill(skillName))
                    require(source.builtin)
                    val files = source.skillDir.walkTopDown().filter { it.isFile }.associate {
                        it.relativeTo(source.skillDir).invariantSeparatorsPath to it.readBytes()
                    }.toMutableMap()
                    val raw = files.getValue("SKILL.md").decodeToString()
                    val fields = SkillFrontmatterParser.parse(raw).toMap() + ("name" to name)
                    files["SKILL.md"] = SkillFrontmatterParser.compose(
                        fields,
                        SkillFrontmatterParser.extractBody(raw),
                    ).toByteArray()
                    skillManager.registerNewSkill(files).name
                }
            }
            busy = false
            onResult(result)
        }
    }

    fun deleteFile(skillFile: SkillFile, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val path = skillFile.relativePath
            val success = runCatching {
                synchronized(skillManager) {
                    val dir = writableSkill().skillDir
                    path != "SKILL.md" && validSkillFilePath(path) &&
                        SkillPaths.resolveSkillFile(dir, path) == dir.canonicalFile.resolve(path) &&
                        dir.resolve(path).isFile && skillManager.deleteSkillFile(skillName, path)
                }
            }.getOrDefault(false)
            if (success) loadFiles()
            withContext(Dispatchers.Main) { onResult(success) }
        }
    }
}
