package app.tavernbridge.launcher.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// One focus target per choice. The label, control and space between them all
// change the same value; the passive indicator never fires a second click.
@Composable
internal fun RestoreCheckRow(checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit,
    label: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, modifier = Modifier.padding(horizontal = 12.dp), enabled = enabled)
        label()
    }
}

@Composable
internal fun RestoreRadioRow(selected: Boolean, select: () -> Unit, label: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = select),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, modifier = Modifier.padding(horizontal = 12.dp))
        label()
    }
}
