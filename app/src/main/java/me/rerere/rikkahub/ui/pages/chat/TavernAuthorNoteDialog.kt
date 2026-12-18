package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.tavern.TavernAuthorNote

@Composable
internal fun TavernAuthorNoteDialog(
    current: TavernAuthorNote,
    onDismiss: () -> Unit,
    onSave: (TavernAuthorNote) -> Unit,
) {
    var prompt by rememberSaveable { mutableStateOf(current.prompt) }
    var interval by rememberSaveable { mutableStateOf(current.interval.toString()) }
    var position by rememberSaveable { mutableIntStateOf(current.position) }
    var depth by rememberSaveable { mutableStateOf(current.depth.toString()) }
    var role by rememberSaveable { mutableIntStateOf(current.role) }
    val intervalNumber = interval.toIntOrNull()?.takeIf { it >= 0 }
    val depthNumber = depth.toIntOrNull()?.takeIf { it >= 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_tavern_author_note)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.chat_tavern_note_text)) },
                    minLines = 3,
                )
                Text(stringResource(R.string.chat_tavern_note_position))
                NoteChoices(
                    choices = listOf(
                        stringResource(R.string.chat_tavern_note_after_scenario),
                        stringResource(R.string.chat_tavern_note_in_chat),
                        stringResource(R.string.chat_tavern_note_before_scenario),
                    ),
                    selected = position,
                    onSelect = { position = it },
                )
                Text(stringResource(R.string.chat_tavern_note_role))
                NoteChoices(
                    choices = listOf(
                        stringResource(R.string.chat_tavern_note_system),
                        stringResource(R.string.chat_tavern_note_user),
                        stringResource(R.string.chat_tavern_note_assistant),
                    ),
                    selected = role,
                    onSelect = { role = it },
                )
                if (position == 1) {
                    NoteNumberField(depth, { depth = it }, stringResource(R.string.chat_tavern_note_depth))
                }
                NoteNumberField(interval, { interval = it }, stringResource(R.string.chat_tavern_note_interval))
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (intervalNumber != null && (position != 1 || depthNumber != null)) {
                        onSave(TavernAuthorNote(prompt, intervalNumber, position, depthNumber ?: current.depth, role))
                    }
                },
                enabled = intervalNumber != null && (position != 1 || depthNumber != null),
            ) { Text(stringResource(R.string.chat_page_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_page_cancel)) } },
    )
}

@Composable
private fun NoteChoices(choices: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEachIndexed { index, label ->
            FilterChip(selected = selected == index, onClick = { onSelect(index) }, label = { Text(label) })
        }
    }
}

@Composable
private fun NoteNumberField(value: String, onChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter(Char::isDigit)) },
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}
