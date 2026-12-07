package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.IconButton
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import com.livingpresence.mediakit.EventInfo
import kotlin.math.ceil

/**
 * The feed of available live/recorded events, replacing the old VideosDialog.
 *
 * Shows loading / error+retry / empty / populated states. When populated, entries
 * render as a horizontal feed of 16:9 tiles (a 2-row grid when more than will
 * fit on one row), each with a poster thumbnail, title, and a LIVE badge (when
 * [EventInfo.isLive]) or a duration label. Tapping a tile plays it.
 *
 * Numbered events and the manifest extras appended after them are the same kind
 * of tile — [EventInfo.title] and [EventInfo.streamUrl] carry whatever differs.
 */
@Composable
internal fun LiveEventsGallery(
    events: List<EventInfo>,
    isLoading: Boolean,
    error: String?,
    onPlayEvent: (EventInfo) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    /** Per-event download state; when non-null the tile shows a download affordance. */
    downloadStates: Map<Int, EventDownloadState>? = null,
    onDownload: ((EventInfo) -> Unit)? = null,
    onRemoveDownload: ((Int) -> Unit)? = null,
    /** The error state's button, for an error a retry would not clear. */
    errorActionLabel: String = "Retry",
    onErrorAction: () -> Unit = onRetry,
) {
    @OptIn(ExperimentalMaterial3Api::class)
    PullToRefreshBox(
        isRefreshing = isLoading,
        onRefresh = onRetry,
        modifier = modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
        when {
            isLoading && events.isEmpty() -> {
                CircularProgressIndicator()
            }

            error != null && events.isEmpty() -> {
                GalleryErrorState(
                    error = error,
                    actionLabel = errorActionLabel,
                    onAction = onErrorAction,
                )
            }

            events.isNotEmpty() -> {
                EventFeed(
                    events = events,
                    onPlayEvent = onPlayEvent,
                    downloadStates = downloadStates,
                    onDownload = onDownload,
                    onRemoveDownload = onRemoveDownload,
                )
            }

            else -> {
                Text(
                    text = "No events available",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
    }
    }
}

@Composable
private fun EventFeed(
    events: List<EventInfo>,
    onPlayEvent: (EventInfo) -> Unit,
    downloadStates: Map<Int, EventDownloadState>?,
    onDownload: ((EventInfo) -> Unit)?,
    onRemoveDownload: ((Int) -> Unit)?,
) {
    // Inset as *content* padding rather than as a modifier: the grid then fills
    // the window and its tiles scroll under the status bar, instead of the
    // viewport shrinking to a letterboxed strip. A flat 16.dp put the first row
    // under the clock on any device that draws edge to edge.
    val safeArea = WindowInsets.safeDrawing.asPaddingValues()
    val layoutDirection = LocalLayoutDirection.current
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 220.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = GRID_GUTTER + safeArea.calculateStartPadding(layoutDirection),
            top = GRID_GUTTER + safeArea.calculateTopPadding(),
            end = GRID_GUTTER + safeArea.calculateEndPadding(layoutDirection),
            bottom = GRID_GUTTER + safeArea.calculateBottomPadding(),
        ),
        horizontalArrangement = Arrangement.spacedBy(GRID_GUTTER),
        verticalArrangement = Arrangement.spacedBy(GRID_GUTTER),
    ) {
        items(events, key = { it.eventNumber }) { event ->
            LiveEventTile(
                event = event,
                onPlayEvent = onPlayEvent,
                downloadState = downloadStates?.get(event.eventNumber),
                onDownload = onDownload,
                onRemoveDownload = onRemoveDownload,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * One event tile: thumbnail (platform-provided), title, LIVE badge or duration,
 * and a download affordance for bounded (non-live) events when a download
 * controller is available.
 */
@Composable
private fun LiveEventTile(
    event: EventInfo,
    onPlayEvent: (EventInfo) -> Unit,
    modifier: Modifier = Modifier,
    downloadState: EventDownloadState? = null,
    onDownload: ((EventInfo) -> Unit)? = null,
    onRemoveDownload: ((Int) -> Unit)? = null,
) {
    val tileShape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier
            .clip(tileShape)
            .clickable { onPlayEvent(event) },
        color = Color.Black.copy(alpha = 0.7f),
        shape = tileShape,
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
                contentAlignment = Alignment.Center,
            ) {
                LiveEventThumbnail(
                    eventNumber = event.eventNumber,
                    streamUrl = event.streamUrl,
                    contentDescription = "${event.title} thumbnail",
                    modifier = Modifier.fillMaxSize(),
                )
                if (event.isLive) {
                    LiveBadge(modifier = Modifier.align(Alignment.TopStart).padding(6.dp))
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // weight(1f): a long extra's title ellipsizes rather than
                // squeezing the download button off the tile.
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = event.title,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (event.isLive) "Live now" else formatDuration(event.durationMs),
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!event.isLive && onDownload != null) {
                    DownloadAffordance(
                        state = downloadState,
                        onDownload = { onDownload(event) },
                        onRemove = { onRemoveDownload?.invoke(event.eventNumber) },
                    )
                }
            }
        }
    }
}

/**
 * Download button reflecting state: not-downloaded (download), queued (…),
 * waiting on the network (signal glyph), in-progress (percentage), completed
 * (check / remove), failed (amber retry).
 */
@Composable
private fun DownloadAffordance(
    state: EventDownloadState?,
    onDownload: () -> Unit,
    onRemove: () -> Unit,
) {
    val status = state?.state ?: DownloadStatus.NOT_DOWNLOADED
    when (status) {
        DownloadStatus.COMPLETED -> {
            IconButton(onClick = onRemove) {
                CheckIcon(color = Color(0xFFB9F6CA))
            }
        }
        DownloadStatus.DOWNLOADING -> {
            val percent = state?.percent ?: 0f
            IconButton(onClick = onRemove) {
                Text(
                    "${percent.toInt()}%",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        // Accepted but not transferring yet. Distinguishing these from 0% matters:
        // a queued download is about to start, a waiting one will not move until
        // the device is back on an acceptable network.
        DownloadStatus.QUEUED -> {
            IconButton(onClick = onRemove) {
                Text(
                    "…",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        DownloadStatus.WAITING -> {
            IconButton(onClick = onRemove) {
                NetworkWaitIcon(color = Color(0xFFFFD180))
            }
        }
        DownloadStatus.FAILED -> {
            IconButton(onClick = onDownload) {
                DownloadIcon(color = Color(0xFFFF8A80))
            }
        }
        DownloadStatus.NOT_DOWNLOADED, DownloadStatus.REMOVING -> {
            IconButton(onClick = onDownload) {
                DownloadIcon(color = Color.White)
            }
        }
    }
}

/**
 * Signal bars with the strongest bar dimmed — "queued, waiting for a network
 * this download is allowed to use".
 */
@Composable
private fun NetworkWaitIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(24.dp)) {
        val barWidth = size.width * 0.16f
        val gap = size.width * 0.1f
        repeat(3) { index ->
            val barHeight = size.height * (0.3f + 0.22f * index)
            val left = size.width * 0.16f + index * (barWidth + gap)
            drawRect(
                color = if (index == 2) color.copy(alpha = 0.3f) else color,
                topLeft = androidx.compose.ui.geometry.Offset(left, size.height * 0.85f - barHeight),
                size = androidx.compose.ui.geometry.Size(barWidth, barHeight),
            )
        }
    }
}

@Composable
private fun DownloadIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(24.dp)) {
        val path = Path().apply {
            moveTo(size.width * 0.5f, size.height * 0.8f)
            lineTo(size.width * 0.2f, size.height * 0.5f)
            lineTo(size.width * 0.4f, size.height * 0.5f)
            lineTo(size.width * 0.4f, size.height * 0.2f)
            lineTo(size.width * 0.6f, size.height * 0.2f)
            lineTo(size.width * 0.6f, size.height * 0.5f)
            lineTo(size.width * 0.8f, size.height * 0.5f)
            close()
        }
        drawPath(path = path, color = color)
        drawLine(color = color, start = androidx.compose.ui.geometry.Offset(size.width * 0.2f, size.height * 0.9f), end = androidx.compose.ui.geometry.Offset(size.width * 0.8f, size.height * 0.9f), strokeWidth = size.width * 0.1f, cap = StrokeCap.Round)
    }
}

@Composable
private fun CheckIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(24.dp)) {
        val path = Path().apply {
            moveTo(size.width * 0.2f, size.height * 0.5f)
            lineTo(size.width * 0.4f, size.height * 0.7f)
            lineTo(size.width * 0.8f, size.height * 0.3f)
        }
        drawPath(path = path, color = color, style = Stroke(width = size.width * 0.1f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun LiveBadge(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = Color(0xFFEF5350),
        shape = RoundedCornerShape(4.dp),
    ) {
        Text(
            text = "LIVE",
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun GalleryErrorState(error: String, actionLabel: String, onAction: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Error: $error",
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onAction) {
            Text(actionLabel)
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "Recorded"
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "$hours:${pad2(minutes)}:${pad2(seconds)}"
    } else {
        "$minutes:${pad2(seconds)}"
    }
}

private fun pad2(value: Long): String =
    if (value < 10L) "0$value" else value.toString()

/** Gutter between tiles, and the minimum margin around the grid. */
private val GRID_GUTTER = 16.dp
