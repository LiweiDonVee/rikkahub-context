package me.rerere.rikkahub.ui.pages.mediacreation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.ImageOptionProfile
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.ui.components.FormItem

internal enum class ImagePage(val title: Int) {
    BASIC(R.string.image_params_basic),
    OUTPUT(R.string.image_params_output),
    ADVANCED(R.string.image_params_advanced),
}

internal fun imageValueLabel(value: String): String = when (value) {
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "超高"
    "max" -> "最高"
    "auto" -> "自动"
    "standard" -> "标准"
    "hd" -> "高清"
    "opaque" -> "不透明"
    "transparent" -> "透明"
    "png" -> "PNG"
    "jpeg" -> "JPEG"
    "webp" -> "WebP"
    else -> value
}

@Composable
internal fun ImagePageSelector(
    profile: ImageOptionProfile,
    page: ImagePage,
    minimal: Boolean,
    onSelect: (ImagePage) -> Unit,
) {
    val pages = ImagePage.entries.filter { it != ImagePage.OUTPUT || profile.supportsOutput }
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        pages.forEachIndexed { index, option ->
            ToggleButton(
                checked = option == page,
                onCheckedChange = { onSelect(option) },
                enabled = !minimal || option == ImagePage.ADVANCED,
                modifier = Modifier.weight(1f).testTag("image_params_${option.name.lowercase()}")
                    .semantics { role = Role.Tab },
                buttonSize = ToggleButtonSize.ExtraSmall,
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    pages.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                colors = ToggleButtonDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
            ) { Text(stringResource(option.title)) }
        }
    }
}

@Composable
internal fun ImageQuality(qualities: List<String>, value: String?, onChange: (String?) -> Unit) {
    ImageChoice(
        R.string.image_params_quality, "image_quality", qualities, value,
        R.string.image_params_quality_hint, onChange,
    )
}

@Composable
private fun ImageChoice(
    title: Int,
    tag: String,
    choices: List<String>,
    selected: String?,
    hint: Int? = null,
    onChange: (String?) -> Unit,
) {
    FormItem(
        label = { Text(stringResource(title)) },
        description = hint?.let { { Text(stringResource(it)) } },
    ) {
        PresetChips(
            value = selected,
            presets = choices,
            default = null,
            onValueChange = onChange,
            label = { imageValueLabel(it) },
            spacing = 4.dp,
            tag = tag,
        )
    }
}

@Composable
internal fun ImageOptionsPage(
    profile: ImageOptionProfile,
    page: ImagePage,
    current: MediaCreationParams,
    update: (MediaCreationParams) -> Unit,
) {
    if (page == ImagePage.OUTPUT) {
        CardGroup {
            formItem {
                ImageChoice(
                    R.string.image_params_format, "image_output_format", listOf("png", "jpeg", "webp"),
                    current.outputFormat,
                ) { format ->
                    update(
                        current.copy(
                            outputFormat = format,
                            outputCompression = current.outputCompression.takeIf { format == "jpeg" || format == "webp" },
                            background = current.background.takeUnless {
                                it == "transparent" && (format == "jpeg" || format == null)
                            },
                        )
                    )
                }
            }
            if (current.outputFormat == "jpeg" || current.outputFormat == "webp") {
                formItem {
                    FormItem(label = { Text(stringResource(R.string.image_params_compression)) }) {
                        OutlinedTextField(
                            value = current.outputCompression?.toString().orEmpty(),
                            onValueChange = { text ->
                                val number = text.toIntOrNull()
                                if (text.isEmpty() || (number != null && number in 0..100)) {
                                    update(current.copy(outputCompression = number))
                                }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("image_output_compression"),
                            placeholder = { Text(stringResource(R.string.image_params_compression_hint)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = MaterialTheme.shapes.large,
                        )
                    }
                }
            }
            formItem {
                ImageChoice(
                    R.string.image_params_background, "image_background",
                    if (profile.supportsTransparency) listOf("opaque", "transparent") else listOf("opaque"),
                    current.background, R.string.image_params_transparency_hint.takeIf { profile.supportsTransparency },
                ) { background ->
                    val needsPng = background == "transparent" && current.outputFormat != "webp"
                    update(
                        current.copy(
                            background = background,
                            outputFormat = if (needsPng) "png" else current.outputFormat,
                            outputCompression = current.outputCompression.takeUnless { needsPng },
                        )
                    )
                }
            }
        }
    } else {
        CardGroup {
            switchItem(
                checked = current.minimalRequest,
                onCheckedChange = { update(current.copy(minimalRequest = it)) },
                modifier = Modifier.testTag("image_minimal_request"),
                supportingContent = { Text(stringResource(R.string.image_params_minimal_hint)) },
            ) { Text(stringResource(R.string.image_params_minimal)) }
            formItem {
                ImageChoice(
                    R.string.image_params_image_field, "image_edit_image_field", listOf("image", "image[]"),
                    current.editImageField, R.string.image_params_image_field_hint,
                ) { update(current.copy(editImageField = it)) }
            }
            if (profile.supportsInputFidelity && !current.minimalRequest) {
                formItem {
                    ImageChoice(
                        R.string.image_params_fidelity, "image_input_fidelity", listOf("low", "high"),
                        current.inputFidelity, R.string.image_params_reference_hint,
                    ) { update(current.copy(inputFidelity = it)) }
                }
            }
            if (profile.supportsComplexity && !current.minimalRequest) {
                formItem {
                    ImageChoice(
                        R.string.image_params_complexity, "image_complexity", listOf("low", "medium", "high"),
                        current.complexity,
                    ) { update(current.copy(complexity = it)) }
                }
            }
        }
    }
}
