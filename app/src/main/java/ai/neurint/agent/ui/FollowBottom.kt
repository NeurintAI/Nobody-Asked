package ai.neurint.agent.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.delay

/** Whether the chat keeps the newest text in view. Scrolling up stops it, returning to the end starts it again. */
class Follow {
  internal var on by mutableStateOf(true)
  internal var settling by mutableStateOf(false)

  /** Must be told about scrolling, as the list's nested scroll connection or by one. */
  val connection =
    object : NestedScrollConnection {
      override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y > 0 && source == NestedScrollSource.UserInput) on = false
        return Offset.Zero
      }
    }
}

/** [messages] is the number of messages: a new one, or another chat, always brings the end into view. */
@Composable
fun rememberFollow(listState: LazyListState, messages: Int, writing: Boolean): Follow {
  val follow = remember { Follow() }
  val isWriting by rememberUpdatedState(writing)
  LaunchedEffect(messages) {
    follow.on = true
    follow.settling = true
    delay(1500) // long messages get their height a little later
    follow.settling = false
  }
  LaunchedEffect(listState) {
    snapshotFlow {
        val end = listState.layoutInfo.visibleItemsInfo.lastOrNull()
        listOf(listState.layoutInfo.totalItemsCount, end?.index, end?.let { it.offset + it.size }, listState.layoutInfo.viewportEndOffset, listState.canScrollForward, follow.on, follow.settling, isWriting)
      }
      .collect {
        if (!listState.canScrollForward) follow.on = true
        else if (follow.on && (isWriting || follow.settling)) {
          val last = listState.layoutInfo.totalItemsCount - 1
          if (last >= 0) listState.scrollToItem(last, scrollOffset = 1_000_000)
        }
      }
  }
  return follow
}
