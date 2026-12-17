package com.nuvio.app.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.nuvioSafeBottomPadding
import kotlinx.coroutines.flow.first

private class SearchLanding(
    val title: String,
    val headerPadding: Float,
    val bottomPadding: Float,
) {
    var placed by mutableStateOf(false)
    var landed by mutableStateOf(false)
}

private val LocalSearchLanding = staticCompositionLocalOf<SearchLanding?> { null }

/** The row title a settings search result is landing on, if any. */
internal val currentSearchLandingTitle: String?
    @Composable get() = LocalSearchLanding.current?.title

@Composable
internal fun SettingsSearchLanding(
    title: String?,
    listState: LazyListState,
    headerPadding: Dp,
    content: @Composable () -> Unit,
) {
    val safeBottomPadding = nuvioSafeBottomPadding(20.dp)
    val density = LocalDensity.current
    val top = with(density) { headerPadding.toPx() }
    val bottom = with(density) { safeBottomPadding.toPx() }
    val landing = remember(title, listState, top, bottom) { title?.let { SearchLanding(it, top, bottom) } }
    if (landing != null) {
        LaunchedEffect(landing) {
            if (landing.landed) return@LaunchedEffect
            val count = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            val originalIndex = listState.firstVisibleItemIndex
            val originalOffset = listState.firstVisibleItemScrollOffset
            if (originalIndex != 0 && !landing.placed) listState.scrollToItem(0)
            // Most pages put multiple controls in one list item. Visit only the remaining
            // viewport-sized groups of items until the destination row is laid out.
            var next = 0
            while (!landing.placed && next < count) {
                withFrameNanos { }
                if (landing.placed) break
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: next
                next = maxOf(next, last) + 1
                if (next < count) listState.scrollToItem(next)
            }
            if (!landing.placed) listState.scrollToItem(originalIndex, originalOffset)
        }
    }
    CompositionLocalProvider(LocalSearchLanding provides landing, content = content)
}

@Composable
internal fun Modifier.settingsSearchRow(title: String): Modifier {
    val landing = LocalSearchLanding.current
    if (landing == null || landing.title != title) return this

    val requester = remember { BringIntoViewRequester() }
    var bounds by remember(landing) { mutableStateOf<Rect?>(null) }
    val target = bounds
    LaunchedEffect(landing, target) {
        if (target != null && !landing.landed) {
            requester.bringIntoView(target)
            landing.landed = true
        }
    }
    return this
        .bringIntoViewRequester(requester)
        .onGloballyPositioned { coordinates ->
            landing.placed = true
            bounds = Rect(
                left = 0f,
                top = -landing.headerPadding,
                right = coordinates.size.width.toFloat(),
                bottom = coordinates.size.height + landing.bottomPadding,
            )
        }
        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
}
