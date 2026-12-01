package me.rerere.ai.ui

/** Members of the original model step, or adjacent legacy calls when no step was recorded. */
fun List<UIMessagePart>.toolStepIndices(index: Int): List<Int> {
    val anchor = getOrNull(index) as? UIMessagePart.Tool ?: return emptyList()
    fun scan(indices: IntProgression): List<Int> = buildList {
        for (i in indices) {
            when (val part = this@toolStepIndices[i]) {
                is UIMessagePart.Tool -> {
                    if (part.toolBatchId != anchor.toolBatchId) break
                    add(i)
                }
                else -> if (anchor.toolBatchId == null) break
            }
        }
    }
    return scan(index - 1 downTo 0).asReversed() + index + scan(index + 1 until size)
}
