package com.app.newspaperss.ui.sources

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.dp

/**
 * Everything left out of the paper, each opening its page to bring it back: the phone's feeds
 * and curated lists, then the tt-rss account's feeds.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeftOutScreen(viewModel: SourcesViewModel, onBack: () -> Unit, onOpenSource: (Long) -> Unit, onOpenFeed: (sourceId: Long, key: String) -> Unit) {
    val shown = viewModel.screen.collectAsStateWithLifecycle().value
    val phone = shown?.leftOutRows.orEmpty()
    val account = shown?.server?.account
    val leftOut = shown?.server?.leftOutFeeds.orEmpty().takeIf { account != null }.orEmpty()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Left out of your paper") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            val both = phone.isNotEmpty() && leftOut.isNotEmpty()
            if (shown != null) item {
                Text(
                    when {
                        phone.isEmpty() && leftOut.isEmpty() -> "Nothing is left out of your paper."
                        both -> "Open one to bring it back."
                        phone.isEmpty() -> "These stay in your tt-rss. Open one to bring it back."
                        else -> "These aren't fetched. Open one to bring it back."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            // Told apart only when both are there: a feed can be on the phone and in the account under one title.
            if (both) item { GroupHeading("On this phone") }
            items(phone, key = { "source/${it.source.id}" }) { row ->
                val s = row.source
                ListItem(
                    headlineContent = { Text(s.title) },
                    supportingContent = { Text(if (s.kind == SourceKind.FEED) SourceRepository.hostOf(s.siteUrl ?: s.url) else "Curated list") },
                    modifier = Modifier.clickable(onClickLabel = "Open ${s.title}") { onOpenSource(s.id) },
                )
                HorizontalDivider()
            }
            if (both) item { GroupHeading("In your tt-rss") }
            items(leftOut, key = { "feed/${it.originId}" }) { feed ->
                ListItem(
                    headlineContent = { Text(feed.title) },
                    supportingContent = feed.publication?.category?.let { { Text(it) } },
                    modifier = Modifier.clickable(onClickLabel = "Open ${feed.title}") { account?.let { a -> onOpenFeed(a.id, feed.originId) } },
                )
                HorizontalDivider()
            }
        }
    }
}

/**
 * A tt-rss account's feeds in categories its paper doesn't take articles from, by category. They
 * come back by choosing all categories, or theirs, in Settings, so there's nothing to open here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotInPaperScreen(viewModel: SourceDetailViewModel, onBack: () -> Unit, onOpenAccount: () -> Unit) {
    val outside by viewModel.outside.collectAsStateWithLifecycle()
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    LaunchedEffect(detail) { if (detail != null && detail?.source == null) onBack() }
    val chosen = detail?.source?.ttrssCategoryTitle
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Not in your paper") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item(key = "hint") {
                Text(
                    when {
                        chosen == null -> "Your paper takes articles from all your tt-rss feeds."
                        detail?.source?.feedsListedAt == null -> "Your paper takes articles from $chosen only. Your other feeds are listed here after the next check."
                        outside.isEmpty() -> "Your paper takes articles from $chosen, which has all your tt-rss feeds."
                        else -> "Your paper takes articles from $chosen only. These stay in your tt-rss."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
                )
                TextButton(onClick = onOpenAccount, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Change Articles from in Settings") }
                HorizontalDivider()
            }
            items(outside, key = { it.name?.let { n -> "category/$n" } ?: "uncategorized" }) { category ->
                ListItem(
                    headlineContent = { Text(category.name ?: UNCATEGORIZED) },
                    // A left-out feed says so: choosing its category again won't bring it into the paper.
                    supportingContent = {
                        Text("${plural(category.feeds.size, "feed")}: ${category.feeds.joinToString(", ") { if (it.publication?.leftOut == true) "${it.title} (left out)" else it.title }}")
                    },
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun GroupHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
    )
}
