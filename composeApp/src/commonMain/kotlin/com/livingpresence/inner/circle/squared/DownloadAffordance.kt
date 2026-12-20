package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * A tile's download button, reflecting state: not downloaded (download arrow),
 * queued (…), waiting on the network (signal glyph), in progress (percentage),
 * completed (check), failed (amber arrow).
 *
 * In every state that would delete something (a finished download, or one that
 * has started or is lined up), a tap asks first. The check in particular reads
 * as a status, not a button, and one tap on it used to throw away a download
 * that took minutes over a phone's connection, with no undo: the platform
 * download managers delete the cached media at once, so an Undo would have to
 * download it all again.
 *
 * The glyphs say nothing to a screen reader, so the button carries a label
 * that says what the state is and what a tap does ([downloadButtonLabel]).
 */
@Composable
internal fun DownloadAffordance(
    state: EventDownloadState?,
    title: String,
    onDownload: () -> Unit,
    onRemove: () -> Unit,
) {
    val status = state?.state ?: DownloadStatus.NOT_DOWNLOADED
    val percent = state?.percent ?: 0f
    val prompt = removalPromptFor(status)
    var pendingPrompt by remember { mutableStateOf<RemovalPrompt?>(null) }

    // Close the question once it no longer fits what it would delete. A download
    // that finishes while "Stop downloading?" is open must not be deleted by the
    // answer to that question.
    LaunchedEffect(prompt) {
        if (pendingPrompt != null && pendingPrompt != prompt) pendingPrompt = null
    }

    val label = downloadButtonLabel(status, percent, title)
    val onClick: () -> Unit = if (prompt != null) {
        { pendingPrompt = prompt }
    } else {
        onDownload
    }

    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        when (status) {
            DownloadStatus.COMPLETED -> CheckIcon(color = Color(0xFFB9F6CA))
            DownloadStatus.DOWNLOADING -> ButtonText("${percent.toInt()}%")
            // Accepted but not transferring yet. Distinguishing these from 0% matters:
            // a queued download is about to start, a waiting one will not move until
            // the device is back on an acceptable network.
            DownloadStatus.QUEUED -> ButtonText("…")
            DownloadStatus.WAITING -> NetworkWaitIcon(color = Color(0xFFFFD180))
            DownloadStatus.FAILED -> DownloadIcon(color = Color(0xFFFF8A80))
            DownloadStatus.NOT_DOWNLOADED, DownloadStatus.REMOVING -> DownloadIcon(color = Color.White)
        }
    }

    val shown = pendingPrompt
    if (shown != null && shown == prompt) {
        RemovalDialog(
            prompt = shown,
            title = title,
            onConfirm = {
                pendingPrompt = null
                onRemove()
            },
            onDismiss = { pendingPrompt = null },
        )
    }
}

/** Which question a tap asks before it deletes anything, if it deletes anything. */
internal enum class RemovalPrompt { REMOVE_DOWNLOAD, STOP_DOWNLOAD }

internal fun removalPromptFor(status: DownloadStatus): RemovalPrompt? = when (status) {
    DownloadStatus.COMPLETED -> RemovalPrompt.REMOVE_DOWNLOAD
    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.WAITING -> RemovalPrompt.STOP_DOWNLOAD
    DownloadStatus.FAILED, DownloadStatus.NOT_DOWNLOADED, DownloadStatus.REMOVING -> null
}

/**
 * What TalkBack and VoiceOver read for the download button: the state first,
 * then what a tap does. The title is in it because a grid of tiles has one such
 * button each, and a screen reader user moving between them hears the button
 * without its tile.
 */
internal fun downloadButtonLabel(status: DownloadStatus, percent: Float, title: String): String =
    when (status) {
        DownloadStatus.COMPLETED -> "$title downloaded. Remove download"
        DownloadStatus.DOWNLOADING -> "Downloading $title, ${percent.toInt()} percent. Cancel"
        DownloadStatus.QUEUED -> "$title queued for download. Cancel"
        DownloadStatus.WAITING -> "$title waiting for a network to download. Cancel"
        DownloadStatus.FAILED -> "Download of $title failed. Try again"
        DownloadStatus.NOT_DOWNLOADED, DownloadStatus.REMOVING -> "Download $title"
    }

@Composable
private fun RemovalDialog(
    prompt: RemovalPrompt,
    title: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (heading, body, confirm, dismiss) = when (prompt) {
        RemovalPrompt.REMOVE_DOWNLOAD -> listOf(
            "Remove download?",
            "$title will be deleted from this device. To watch it offline again, " +
                "you will need to download it again.",
            "Remove",
            "Keep",
        )
        RemovalPrompt.STOP_DOWNLOAD -> listOf(
            "Stop downloading?",
            "The download of $title stops, and what has downloaded so far is deleted.",
            "Stop",
            "Keep downloading",
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(heading) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismiss) } },
    )
}

/** Text inside the button. Its own semantics are cleared: the button's label already says it. */
@Composable
private fun ButtonText(text: String) {
    Text(
        text,
        modifier = Modifier.clearAndSetSemantics {},
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
    )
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
                topLeft = Offset(left, size.height * 0.85f - barHeight),
                size = Size(barWidth, barHeight),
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
        drawLine(color = color, start = Offset(size.width * 0.2f, size.height * 0.9f), end = Offset(size.width * 0.8f, size.height * 0.9f), strokeWidth = size.width * 0.1f, cap = StrokeCap.Round)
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
