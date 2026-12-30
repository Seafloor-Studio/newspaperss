package com.app.newspaperss.ui.sources

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.app.newspaperss.core.ttrss.TtrssCategory
import com.app.newspaperss.ui.components.RadioRow

// tt-rss's API can't make a category.
internal const val MAKE_CATEGORY_IN_TTRSS = "To add a category, make it in tt-rss first."

/**
 * The tt-rss category a feed goes into, for a dialog that adds to tt-rss: the [chosen] one on a
 * button that opens [CategoryChoices], or that the list is loading, and why it couldn't be.
 */
@Composable
internal fun CategoryField(categories: List<TtrssCategory>?, chosen: Int, error: String?, onPick: () -> Unit) {
    if (categories == null) {
        Text("Loading your categories…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } else {
        val name = categories.firstOrNull { it.id == chosen }?.title ?: UNCATEGORIZED
        OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Category, $name" }) {
            Text(name, modifier = Modifier.weight(1f))
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
    }
    error?.let { Text("Couldn't load your categories. $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

/** The list [CategoryField] opens, in place of the dialog's other content. */
@Composable
internal fun CategoryChoices(categories: List<TtrssCategory>?, chosen: Int, onChoose: (Int) -> Unit) {
    Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
        categories.orEmpty().forEach { category ->
            RadioRow(category.id == chosen, onSelect = { onChoose(category.id) }, padding = PaddingValues(vertical = 12.dp)) {
                Text(category.title, modifier = Modifier.padding(start = 12.dp))
            }
        }
        Muted(MAKE_CATEGORY_IN_TTRSS)
    }
}
