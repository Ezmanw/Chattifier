package com.ethan.localagent.ui.components

import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ethan.localagent.data.Attachment
import com.ethan.localagent.data.AttachmentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AttachmentThumb(a: Attachment, size: Int = 120, onRemove: (() -> Unit)? = null) {
    Box {
        when (a.kind) {
            AttachmentKind.IMAGE, AttachmentKind.VIDEO -> {
                val bmp by produceState<ImageBitmap?>(null, a.path) {
                    value = withContext(Dispatchers.IO) { loadThumb(a) }
                }
                Box(
                    Modifier.size(size.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    bmp?.let { Image(it, a.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        ?: Icon(Icons.Rounded.Image, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (a.kind == AttachmentKind.VIDEO) {
                        Icon(Icons.Rounded.PlayCircle, "Video", Modifier.size(36.dp), tint = MaterialTheme.colorScheme.surface)
                    }
                }
            }
            AttachmentKind.AUDIO -> AudioChip(a, size)
        }
        if (onRemove != null) {
            FilledTonalIconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(28.dp)) {
                Icon(Icons.Rounded.Close, "Remove ${a.name}", Modifier.size(16.dp))
            }
        }
    }
}

private fun loadThumb(a: Attachment): ImageBitmap? = runCatching {
    if (a.kind == AttachmentKind.VIDEO) {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(a.path)
            r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 360, 360)?.asImageBitmap()
        }
    } else {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(a.path, o)
        val sample = (maxOf(o.outWidth, o.outHeight) / 360).coerceAtLeast(1)
        BitmapFactory.decodeFile(a.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
}.getOrNull()

@Composable
private fun AudioChip(a: Attachment, size: Int) {
    var playing by remember { mutableStateOf(false) }
    val player = remember(a.path) { MediaPlayer() }
    DisposableEffect(a.path) { onDispose { player.release() } }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.size(width = size.dp, height = size.dp),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.SpaceBetween) {
            IconButton(onClick = {
                runCatching {
                    if (playing) { player.pause(); playing = false } else {
                        if (!player.isPlaying && player.currentPosition == 0) {
                            player.reset(); player.setDataSource(a.path); player.prepare()
                            player.setOnCompletionListener { playing = false; it.seekTo(0) }
                        }
                        player.start(); playing = true
                    }
                }
            }, modifier = Modifier.size(36.dp)) {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom, modifier = Modifier.height(22.dp)) {
                val bars = remember(a.path) { List(10) { (6 + (a.path.hashCode() shr it and 15)).coerceAtMost(22) } }
                bars.forEach { h -> Box(Modifier.width(3.dp).height(h.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.tertiary)) }
            }
            Text("${a.name.take(14)} · ${formatDuration(a.durationMs)}", style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/**
 * Just enough Markdown for chat: fenced code blocks, inline code, bold and headings. With
 * [foldCode], long code starts folded so it can't push the conversation off the screen.
 */
@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier, foldCode: Boolean = false) {
    val parts = remember(text) { splitFences(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (part in parts) {
            if (part.code) CodeBlock(part.body.trimEnd(), part.language, foldCode)
            else if (part.body.isNotBlank()) SelectionContainer { Text(inline(part.body.trim('\n')), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

@Composable
private fun CodeBlock(code: String, language: String, fold: Boolean) {
    val lines = remember(code) { code.lines() }
    val long = lines.size > FOLD_AT
    var open by rememberSaveable { mutableStateOf(!fold) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_500); copied = false } }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec())) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    language.ifBlank { "Code" }.replaceFirstChar { it.uppercase() } + if (long) " · ${lines.size} lines" else "",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                if (long) TextButton(onClick = { open = !open }) { Text(if (open) "Show less" else "Show all") }
                IconButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("code", code))); copied = true } }) {
                    AnimatedContent(copied, label = "copy") { done ->
                        Icon(if (done) Icons.Rounded.Check else Icons.Rounded.ContentCopy, if (done) "Copied" else "Copy code", Modifier.size(20.dp), tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            SelectionContainer {
                Text(
                    if (open || !long) code else lines.take(4).joinToString("\n") + "\n…",
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, softWrap = false,
                    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                )
            }
        }
    }
}

private const val FOLD_AT = 14

private class MdPart(val code: Boolean, val language: String, val body: String)

private fun splitFences(text: String): List<MdPart> = text.split("```").mapIndexed { i, s ->
    if (i % 2 == 0) MdPart(false, "", s)
    else {
        val first = s.substringBefore('\n').trim()
        val tagged = '\n' in s && first.length < 20 && ' ' !in first
        MdPart(true, if (tagged) first else "", if (tagged) s.substringAfter('\n') else s)
    }
}

/**
 * Keeps a growing list pinned to its end, but only while the reader is already there. Scrolling
 * up to read something stops it; [JumpToLatest] or scrolling back down starts it again.
 */
@Composable
fun FollowEnd(list: LazyListState, vararg keys: Any?, enabled: Boolean = true) {
    var following by remember { mutableStateOf(true) }
    val dragging by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(list) {
        snapshotFlow { Triple(dragging, list.isScrollInProgress, list.canScrollForward) }.collect { (drag, moving, more) ->
            if (!more) following = true else if (drag && moving) following = false
        }
    }
    LaunchedEffect(*keys) {
        // The new content isn't laid out yet on the frame that announced it.
        repeat(2) { withFrameNanos {} }
        if (enabled && following && list.layoutInfo.totalItemsCount > 0) list.scrollToItem(list.layoutInfo.totalItemsCount - 1, Int.MAX_VALUE / 2)
    }
}

@Composable
fun BoxScope.JumpToLatest(list: LazyListState) {
    val scope = rememberCoroutineScope()
    val away by remember(list) { derivedStateOf { val last = list.layoutInfo.visibleItemsInfo.lastOrNull(); list.canScrollForward && last != null && (last.index < list.layoutInfo.totalItemsCount - 1 || last.offset + last.size > list.layoutInfo.viewportEndOffset + 400) } }
    AnimatedVisibility(
        away, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
        enter = scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(), exit = scaleOut() + fadeOut(),
    ) {
        SmallFloatingActionButton(
            onClick = { scope.launch { list.animateScrollToItem(list.layoutInfo.totalItemsCount - 1, Int.MAX_VALUE / 2) } },
            shape = CircleShape, containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ) { Icon(Icons.Rounded.ArrowDownward, "Jump to latest") }
    }
}

/** New rows rise into place once, when they first appear. */
@Composable
fun RiseIn(content: @Composable () -> Unit) {
    val shown = rememberSaveable { mutableStateOf(false) }
    val t by animateFloatAsState(if (shown.value) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "rise")
    LaunchedEffect(Unit) { shown.value = true }
    Box(Modifier.graphicsLayer { alpha = t.coerceIn(0f, 1f); translationY = (1f - t) * 28.dp.toPx() }) { content() }
}

/** The message box shared by Chat and Code. */
@Composable
fun MessageField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(32.dp), modifier = modifier.heightIn(min = 64.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 6.dp)) {
            leading?.invoke()
            Box(Modifier.weight(1f).padding(start = if (leading == null) 18.dp else 2.dp, end = if (trailing == null) 18.dp else 2.dp, top = 18.dp, bottom = 18.dp)) {
                if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicTextField(
                    value, onChange,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    maxLines = 6, modifier = Modifier.fillMaxWidth(),
                )
            }
            trailing?.invoke()
        }
    }
}

/** The big round-cornered button beside the message box. It squeezes into a circle when pressed. */
@Composable
fun ActionButton(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true, danger: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    FilledIconButton(
        onClick = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onClick() },
        enabled = enabled, modifier = Modifier.size(64.dp),
        shapes = IconButtonDefaults.shapes(shape = RoundedCornerShape(22.dp), pressedShape = CircleShape),
        colors = if (danger) IconButtonDefaults.filledIconButtonColors(containerColor = c.errorContainer, contentColor = c.onErrorContainer)
        else IconButtonDefaults.filledIconButtonColors(),
    ) { Icon(icon, label, Modifier.size(28.dp)) }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) =
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = modifier.padding(start = 8.dp, top = 20.dp, bottom = 8.dp))

/** Settings rows that belong together. */
@Composable
fun GroupCard(content: @Composable ColumnScope.() -> Unit) =
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(vertical = 6.dp), content = content) }

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RowText(title, subtitle, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, thumbContent = if (checked) { { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) } } else null)
    }
}

/** A row that leads somewhere. Without [onClick] it only reports a state. */
@Composable
fun LinkRow(icon: ImageVector, title: String, subtitle: String?, onClick: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        RowText(title, subtitle, Modifier.weight(1f))
        if (onClick != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RowText(title: String, subtitle: String?, modifier: Modifier) = Column(modifier) {
    Text(title, style = MaterialTheme.typography.bodyLarge)
    if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A tappable idea on an empty screen. */
@Composable
fun SuggestionRow(icon: ImageVector, text: String, onClick: () -> Unit) =
    Surface(onClick = onClick, color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        }
    }

@Composable
private fun inline(s: String): AnnotatedString {
    val code = MaterialTheme.colorScheme.surfaceContainerHigh
    return buildAnnotatedString {
        for (line in s.lines().let { it }) {
            var l = line
            val heading = l.startsWith("#")
            if (heading) l = l.trimStart('#').trim()
            if (l.startsWith("* ") || l.startsWith("- ")) l = "•  " + l.drop(2)
            val start = length
            var i = 0
            while (i < l.length) {
                when {
                    l.startsWith("**", i) -> {
                        val end = l.indexOf("**", i + 2)
                        if (end > 0) { withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(l.substring(i + 2, end)) }; i = end + 2 } else { append(l[i]); i++ }
                    }
                    l[i] == '`' -> {
                        val end = l.indexOf('`', i + 1)
                        if (end > 0) { withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = code)) { append(l.substring(i + 1, end)) }; i = end + 1 } else { append(l[i]); i++ }
                    }
                    else -> { append(l[i]); i++ }
                }
            }
            if (heading) addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
            append('\n')
        }
        if (length > 0) { /* drop trailing newline */ }
    }.let { if (it.text.endsWith('\n')) it.subSequence(0, it.length - 1) else it }
}
