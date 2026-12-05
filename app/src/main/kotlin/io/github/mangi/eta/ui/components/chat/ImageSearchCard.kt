/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.web.ImageSearch
import io.github.mangi.eta.agent.web.PixivSearch
import io.github.mangi.eta.agent.web.ImageSearchResult
import io.github.mangi.eta.agent.web.ImageSearchWork
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import android.icu.text.CompactDecimalFormat
import java.util.Locale
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val WorksPerBatch = 8
private const val PixivDeckTileFraction = 0.86f
private val PixivCardMaxWidth = 300.dp
private val PixivArtworkMaxHeight = 294.dp

internal fun imageGalleryResults(searches: List<ToolActivityMessageUi>): List<ImageSearchResult> =
    searches.filter { it.status == ToolActivityStatusUi.Success }.mapNotNull { ImageSearchResult.decode(it.command) }

internal fun List<ImageSearchResult>.distinctWorks(): List<ImageSearchWork> =
    flatMap(ImageSearchResult::works).distinctBy(ImageSearchWork::artworkUrl)

@Composable
internal fun ImageSearchCard(id: String, searches: List<ToolActivityMessageUi>, modifier: Modifier = Modifier) {
    val results = remember(searches) { imageGalleryResults(searches) }
    val works = remember(results) { results.distinctWorks() }
    val running = searches.any { it.status == ToolActivityStatusUi.Running }
    val latest = searches.last()
    val latestResult = remember(latest.command) { ImageSearchResult.decode(latest.command) }
    val query = remember(results, latestResult) {
        if (works.isEmpty()) latestResult?.query
        else results.filter { it.works.isNotEmpty() }.map(ImageSearchResult::query).distinct().singleOrNull()
    }
    if (works.isEmpty() && running) {
        ImageSearchProgress(query, modifier)
        return
    }
    val colors = MiuixTheme.colorScheme
    Box(modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = PixivCardMaxWidth)
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.surfaceContainer, RoundedCornerShape(20.dp))) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.Search, null, Modifier.size(19.dp), tint = colors.primary)
                Text(stringResource(R.string.image_search_title), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, modifier = Modifier.alignByBaseline())
                val badge = when {
                    running -> R.string.pixiv_search_loading
                    query.isNullOrBlank() && works.isNotEmpty() &&
                        results.all { it.works.isEmpty() || it.popular } -> R.string.pixiv_search_popular
                    else -> null
                }
                val trailing = query?.takeIf(String::isNotBlank)?.let { stringResource(R.string.pixiv_search_query, it) }
                val status = badge?.let { stringResource(it) }
                Text(listOfNotNull(status, trailing).joinToString(" · "),
                    modifier = Modifier.weight(1f).alignByBaseline(), textAlign = TextAlign.End,
                    fontSize = 12.sp, color = colors.onSurfaceVariantSummary, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            if (works.isNotEmpty()) {
                SearchWorks(id, works)
            } else {
                val status = when (latestResult?.notice) {
                    "pixiv_disabled" -> R.string.image_search_pixiv_disabled
                    "pixiv_failed" -> R.string.pixiv_search_failed
                    "pixiv_empty" -> R.string.pixiv_search_empty
                    "links" -> R.string.image_search_source_links
                    "web_empty" -> R.string.image_search_empty
                    else -> if (results.isNotEmpty()) R.string.image_search_empty else R.string.image_search_failed
                }
                val uriHandler = LocalUriHandler.current
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                    Text(stringResource(status), color = colors.onSurfaceVariantSummary, fontSize = 13.sp)
                    latestResult?.links?.forEach { link ->
                        ImageSearch.publicHttps(link.url)?.let { url ->
                            Text(link.title, Modifier.clickable(role = Role.Button) {
                                runCatching { uriHandler.openUri(url.toString()) }
                            }.padding(vertical = 6.dp), color = colors.primary, fontSize = 13.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    latestResult?.otherSourcesUrl?.let(ImageSearch::publicHttps)?.let { url ->
                        Text(stringResource(R.string.image_search_other_sources), Modifier.clickable(role = Role.Button) {
                            runCatching { uriHandler.openUri(url.toString()) }
                        }.padding(vertical = 7.dp), color = colors.primary, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageSearchProgress(query: String?, modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    Box(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        Row(
            modifier = Modifier.widthIn(max = PixivCardMaxWidth)
                .background(colors.surfaceContainerHigh, CircleShape)
                .border(0.5.dp, colors.onSurface.copy(alpha = 0.08f), CircleShape)
                .semantics(mergeDescendants = true) {}
                .padding(start = 9.dp, end = 17.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier.size(30.dp).background(colors.primary.copy(alpha = 0.12f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(size = 16.dp, strokeWidth = 1.8.dp)
            }
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    stringResource(R.string.image_search_loading),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 18.sp,
                )
                if (!query.isNullOrBlank()) {
                    Text(
                        query,
                        color = colors.onSurfaceVariantSummary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchWorks(messageId: String, works: List<ImageSearchWork>) {
    var selected by rememberSaveable(messageId) { mutableIntStateOf(0) }
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }
    val batch = selected.coerceIn(works.indices) / WorksPerBatch
    val start = batch * WorksPerBatch
    val end = minOf(start + WorksPerBatch, works.size)
    val dragState = remember(messageId, works.size) {
        ChatDeckMotionState(selected.coerceIn(works.indices), works.lastIndex, loop = true)
    }
    LaunchedEffect(dragState) {
        snapshotFlow { dragState.settledPage }.collect { selected = it }
    }
    val colors = MiuixTheme.colorScheme
    val decodedRatios = remember(messageId) { mutableStateMapOf<String, Float>() }
    val artworkRatios by remember(works, decodedRatios) {
        derivedStateOf {
            works.map { work ->
                work.aspectRatio ?: decodedRatios[work.thumbnail]
                    ?: ChatRemoteImageLoader.cachedSearchThumbnail(work)?.let { it.width.toFloat() / it.height }
                    ?: 1f
            }
        }
    }
    fun rememberRatio(work: ImageSearchWork, image: ImageBitmap) {
        if (work.aspectRatio == null) decodedRatios[work.thumbnail] = image.width.toFloat() / image.height
    }
    val uriHandler = LocalUriHandler.current
    val openWork: (ImageSearchWork) -> Unit = { work ->
        if (ImageSearch.publicHttps(work.artworkUrl) != null && (!work.isPixiv || PixivSearch.artworkApi(work.id) != null)) {
            runCatching { uriHandler.openUri(work.artworkUrl) }
        }
    }
    // 双入口：点图 → 应用内大图（远程图落本地后进查看器，失败退回跳原页，保证不点空）；
    // 标题/「↗」→ 直跳原页（openWork 原逻辑保留不动）。
    val imagePreviewer = LocalChatImagePreviewer.current
    val previewScope = rememberCoroutineScope()
    val openPreview: (ImageSearchWork) -> Unit = { work ->
        val previewer = imagePreviewer
        if (previewer == null) {
            openWork(work)
        } else {
            previewScope.launch {
                val local = RemoteImageStore.ensureLocalFile(work.thumbnail)
                if (local != null) {
                    previewer.open(
                        images = listOf(local),
                        initialIndex = 0,
                        groupKey = "$messageId:${work.id}",
                        pageLinks = listOf(work.artworkUrl),
                    )
                } else {
                    runCatching { uriHandler.openUri(work.artworkUrl) }
                }
            }
        }
    }
    if (expanded) {
        Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            works.subList(start, end).chunked(2).forEachIndexed { rowIndex, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEachIndexed { index, work ->
                        PixivArtwork(
                            work,
                            Modifier.weight(1f).heightIn(max = PixivArtworkMaxHeight)
                                .aspectRatio(artworkRatios[start + rowIndex * 2 + index]),
                            front = true,
                            onImageLoaded = { rememberRatio(work, it) },
                            onClick = { openPreview(work) },
                            onSourceClick = { openWork(work) },
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp), contentAlignment = Alignment.CenterEnd) {
            PixivExpandButton(expanded = true) { expanded = false }
        }
    } else {
        ChatImageDeck(
            works.size,
            dragState,
            modifier = Modifier.padding(horizontal = 6.dp),
            tileFraction = PixivDeckTileFraction,
            pagerPlacement = ChatDeckPagerPlacement.Below,
            artworkRatios = artworkRatios,
            maxArtworkHeight = PixivArtworkMaxHeight,
            belowPagerEnd = { PixivExpandButton(expanded = false) { expanded = true } },
        ) { page, active, captionAlpha, tile ->
            val work = works[page]
            PixivArtwork(
                work, tile, front = true, showLikes = page == dragState.settledPage, captionAlpha = captionAlpha,
                contentScale = if (active) ContentScale.Fit else ContentScale.Crop,
                onImageLoaded = { rememberRatio(work, it) },
                onClick = if (active) ({ openPreview(work) }) else null,
                onSourceClick = if (active) ({ openWork(work) }) else null,
            )
        }
    }

    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        PixivBatchButton(stringResource(R.string.pixiv_previous_batch), start > 0) {
            dragState.jumpTo(start - WorksPerBatch)
        }
        Text(stringResource(R.string.pixiv_batch_counter, batch + 1, works.size), fontSize = 12.sp,
            color = colors.onSurface, fontWeight = FontWeight.SemiBold)
        PixivBatchButton(stringResource(R.string.pixiv_next_batch), end < works.size) { dragState.jumpTo(end) }
    }
}

@Composable
private fun PixivExpandButton(expanded: Boolean, onClick: () -> Unit) {
    val color = MiuixTheme.colorScheme.onSurface
    val label = stringResource(if (expanded) R.string.pixiv_collapse else R.string.pixiv_expand)
    // 按下即振（VirtualKey），与 deck 翻页箭头同款手感。
    val haptics = LocalHapticFeedback.current
    Row(Modifier.heightIn(min = 40.dp).clickable(role = Role.Button) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        onClick()
    }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(15.dp), tint = color)
        Text(label, fontSize = 12.sp, color = color, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PixivArtwork(
    work: ImageSearchWork,
    modifier: Modifier,
    front: Boolean = false,
    showLikes: Boolean = false,
    captionAlpha: () -> Float = { 1f },
    contentScale: ContentScale = ContentScale.Fit,
    onImageLoaded: (ImageBitmap) -> Unit,
    onClick: (() -> Unit)? = null,
    onSourceClick: (() -> Unit)? = null,
) {
    var image by remember(work.thumbnail) { mutableStateOf(ChatRemoteImageLoader.cachedSearchThumbnail(work)) }
    var likes by remember(work.id) { mutableStateOf<Int?>(null) }
    var retry by remember(work.thumbnail) { mutableIntStateOf(0) }
    var failed by remember(work.thumbnail) { mutableStateOf(false) }
    LaunchedEffect(work.thumbnail, retry) {
        failed = false
        val loaded = if (work.isPixiv) ChatRemoteImageLoader.pixivThumbnail(work.thumbnail)
            else ChatRemoteImageLoader.publicThumbnail(work.thumbnail)
        image = loaded
        failed = loaded == null
        if (loaded != null) onImageLoaded(loaded)
    }
    LaunchedEffect(work.id, showLikes) { if (work.isPixiv && showLikes) likes = ChatRemoteImageLoader.likes(work.id) }
    Box(modifier.clip(ChatArtworkShape).background(MiuixTheme.colorScheme.surfaceContainerHighest)
        .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))) {
        image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = contentScale) }
        if (failed && onClick != null) {
            Box(Modifier.align(Alignment.Center).size(48.dp)
                .clickable(role = Role.Button) { retry++ }, contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Refresh, stringResource(R.string.pixiv_retry_image), Modifier.size(24.dp))
            }
        }
        if (front) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().graphicsLayer { alpha = captionAlpha() }
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                .padding(start = 10.dp, end = 10.dp, top = 29.dp, bottom = 9.dp)) {
                // 标题/「↗」= 直跳原页入口（点图开大图后此入口保留不动）。
                Row(Modifier.fillMaxWidth()
                    .then(if (onSourceClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onSourceClick)),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(work.title, Modifier.weight(1f), color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (onSourceClick != null) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null,
                            Modifier.padding(start = 3.dp).size(11.dp), tint = Color.White.copy(alpha = 0.85f))
                    }
                }
                val count = remember(likes) {
                    likes?.let {
                        val formatter = CompactDecimalFormat.getInstance(Locale.getDefault(), CompactDecimalFormat.CompactStyle.SHORT)
                        "\u2665\uFE0E ${formatter.format(it)}"
                    }
                }
                val source = if (work.isPixiv) "Pixiv" else stringResource(R.string.image_search_commons)
                val details = listOfNotNull(source, work.artist.takeIf(String::isNotBlank), work.license, count)
                    .joinToString(" · ")
                if (details.isNotEmpty()) {
                    Text(details, color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (work.pages > 1) {
                Text(stringResource(R.string.pixiv_artwork_pages, work.pages),
                    Modifier.align(Alignment.TopEnd).graphicsLayer { alpha = captionAlpha() }
                        .padding(7.dp).clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.65f)).padding(horizontal = 5.dp, vertical = 2.dp),
                    fontSize = 10.sp, color = Color.White)
            }
        }
    }
}

@Composable
private fun PixivBatchButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    // 按下即振（VirtualKey），与 deck 翻页箭头同款手感。
    val haptics = LocalHapticFeedback.current
    Box(Modifier.heightIn(min = 40.dp).clickable(enabled = enabled, role = Role.Button) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        onClick()
    }, contentAlignment = Alignment.Center) {
        Text(label, fontSize = 12.sp, color = colors.onSurface, fontWeight = FontWeight.SemiBold)
    }
}
