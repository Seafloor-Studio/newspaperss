package com.app.newspaperss.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * A radio choice: the whole row is the touch target, at least a finger tall, and TalkBack reads it
 * as one radio button. [content] goes after the button; [padding] is inside the touch target.
 */
@Composable
fun RadioRow(
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    padding: PaddingValues = PaddingValues(0.dp),
    alignment: Alignment.Vertical = Alignment.CenterVertically,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).padding(padding),
        verticalAlignment = alignment,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        content()
    }
}

/**
 * A switch with its label: the whole row is the touch target, at least a finger tall, and TalkBack
 * reads it as one switch. [content] goes before the switch; [padding] is inside the touch target.
 */
@Composable
fun SwitchRow(
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    padding: PaddingValues = PaddingValues(0.dp),
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.heightIn(min = 48.dp).toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(padding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
