package org.museswitcher.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay

/**
 * When the soft keyboard opens, the root imePadding (MainActivity)
 * shrinks the message list viewport. If the user was already reading
 * the latest messages, keep the last message visible above the
 * composer instead of letting the shrink push it below the fold.
 * If the user had scrolled up into history, leave the position alone.
 *
 * [imeVisible] is read at the activity root because imePadding
 * consumes the IME inset for everything below it. The short delay
 * lets the keyboard animation settle so the scroll target is computed
 * against the final viewport height; closing the keyboard first
 * cancels the effect via the LaunchedEffect key change.
 */
@Composable
internal fun ScrollToLatestOnIme(
    listState: LazyListState,
    itemCount: Int,
    imeVisible: Boolean,
) {
    val nearBottom by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index
                ?: return@derivedStateOf true
            lastVisible >= info.totalItemsCount - 2
        }
    }
    LaunchedEffect(imeVisible, itemCount) {
        if (imeVisible && itemCount > 0 && nearBottom) {
            delay(280)
            listState.animateScrollToItem(itemCount - 1)
        }
    }
}
