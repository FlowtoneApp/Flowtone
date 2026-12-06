package ink.tenqui.flowtone.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val PaginationFooterMinHeight = 52.dp

/**
 * 基于真实实体索引计算是否接近列表末尾，排除头部非实体项与尾部 Footer 项，
 * 避免 Footer 显隐或头部存在时偏移总条目数并引发重复触发。
 */
internal fun shouldTriggerEntityPaginationLoadMore(
    visibleItemIndices: List<Int>,
    headerItemCount: Int,
    entityCount: Int,
    prefetchRemainingCount: Int
): Boolean {
    if (entityCount <= 0 || visibleItemIndices.isEmpty()) return false
    val lastVisibleEntityIndex = visibleItemIndices.maxOfOrNull { lazyIndex ->
        val entityIndex = lazyIndex - headerItemCount
        when {
            entityIndex < 0 -> -1
            entityIndex >= entityCount -> entityCount - 1
            else -> entityIndex
        }
    } ?: -1
    if (lastVisibleEntityIndex < 0) return false
    val remainingCount = (entityCount - 1) - lastVisibleEntityIndex
    return remainingCount <= prefetchRemainingCount.coerceAtLeast(0)
}

@Composable
internal fun PaginationLoadingMoreRow(
    horizontalPadding: Dp = 16.dp,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PaginationFooterMinHeight)
            .padding(horizontal = horizontalPadding, vertical = 14.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp
        )
    }
}

@Composable
internal fun PaginationActionRow(
    text: String,
    onClick: () -> Unit,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    horizontalPadding: Dp = 16.dp,
    centerText: Boolean = false,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = if (centerText) Alignment.Center else Alignment.CenterStart,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PaginationFooterMinHeight)
            .clickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 14.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            textAlign = if (centerText) TextAlign.Center else TextAlign.Start
        )
    }
}

@Composable
internal fun PaginationNoticeRow(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    horizontalPadding: Dp = 16.dp,
    centerText: Boolean = false,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = if (centerText) Alignment.Center else Alignment.CenterStart,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PaginationFooterMinHeight)
            .padding(horizontal = horizontalPadding, vertical = 14.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            textAlign = if (centerText) TextAlign.Center else TextAlign.Start
        )
    }
}
