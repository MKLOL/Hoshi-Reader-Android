package moe.antimony.hoshi.features.bookshelf

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.podcasts.PodcastConnection

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtraTab(
    modifier: Modifier,
    layoutSpec: MainShellLayoutSpec,
    podcasts: PodcastConnection,
    onSelectedTabChange: (MainTab) -> Unit,
    onPodcastSetup: () -> Unit = {},
    onPodcastRetry: () -> Unit = {},
) {
    val columns = if (layoutSpec.navigationLayout == MainShellNavigationLayout.NavigationRail) 2 else 1
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        CenterAlignedTopAppBar(
            title = {
                Text(
                    text = stringResource(R.string.main_tab_extra),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        Column(
            modifier = Modifier
                .widthIn(max = layoutSpec.contentMaxWidthDp.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = layoutSpec.pageHorizontalPaddingDp.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            extraTabs().chunked(columns).forEach { tabs ->
                Row(
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    tabs.forEach { tab ->
                        val connection = if (tab == MainTab.Podcasts) podcasts else PodcastConnection.Available
                        ExtraDestination(
                            tab = tab,
                            connection = connection,
                            onClick = {
                                when (connection) {
                                    PodcastConnection.Available -> onSelectedTabChange(tab)
                                    PodcastConnection.Unreachable -> onPodcastRetry()
                                    PodcastConnection.NotSetUp, PodcastConnection.Refused -> onPodcastSetup()
                                    PodcastConnection.Checking -> Unit
                                }
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtraDestination(tab: MainTab, connection: PodcastConnection, onClick: () -> Unit, modifier: Modifier) {
    val description = when (tab) {
        MainTab.News -> R.string.extra_news
        MainTab.Podcasts -> when (connection) {
            PodcastConnection.Available -> R.string.extra_podcasts
            PodcastConnection.NotSetUp -> R.string.extra_podcasts_setup
            PodcastConnection.Checking -> R.string.extra_podcasts_checking
            PodcastConnection.Unreachable -> R.string.extra_podcasts_unreachable
            PodcastConnection.Refused -> R.string.extra_podcasts_refused
        }
        MainTab.Dictionary -> R.string.extra_dictionary
        MainTab.Web -> R.string.extra_web
        else -> error("Unexpected Extra destination: $tab")
    }
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 92.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = colors.primaryContainer,
                contentColor = colors.onPrimaryContainer,
                shape = RoundedCornerShape(14.dp),
            ) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    MainTabGlyph(tab, Modifier.size(24.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(tab.labelRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Icon(
                if (connection == PodcastConnection.Unreachable) Icons.Rounded.Refresh else Icons.Rounded.ChevronRight,
                contentDescription = null, tint = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ExtraBackButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
    }
}
