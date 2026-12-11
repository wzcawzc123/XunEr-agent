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
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ExpandLess
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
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
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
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
import io.github.mangi.eta.agent.web.ImageSearchSource
import io.github.mangi.eta.agent.web.ImageSearchWork
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import android.icu.text.CompactDecimalFormat
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val WorksPerBatch = 8

/** 打开大图时并发落盘的上限：24 张全量落盘，但不需要同时开 24 个下载。 */
private const val PREVIEW_STAGE_PARALLEL = 4
// 与图片卡共用同一组尺寸常量（ChatImageDeck.kt），避免两套牌堆再次分叉。
private const val PixivDeckTileFraction = ChatDeckTileFraction
private val PixivArtworkMaxHeight = ChatDeckArtworkMaxHeight
private val PixivCardMaxWidth = ChatCardMaxWidth

internal fun imageGalleryResults(searches: List<ToolActivityMessageUi>): List<ImageSearchResult> =
    searches.filter { it.status == ToolActivityStatusUi.Success }.mapNotNull { ImageSearchResult.decode(it.command) }

internal fun List<ImageSearchResult>.distinctWorks(): List<ImageSearchWork> =
    flatMap(ImageSearchResult::works).distinctBy(ImageSearchWork::artworkUrl)

/**
 * 空结果时该显示哪条状态文案。
 *
 * 抽成纯函数是有教训的：卡片里那段 `when` 以前没有任何测试覆盖，`invalid` / `web_failed`
 * / `page_*` 缺分支就这么漏了半年——一路落到 else 被显示成「搜图失败」，把「参数不合法」
 * 和「图源连不上」混成一句话。项目没有 Compose UI 测试基础设施（无 androidTest、无
 * ui-test-junit4），所以判定逻辑必须移出 Composable 才能用 JVM 单测锁住。
 *
 * @param notice 工具返回的 notice / code；null 表示这次调用没有产生搜索负载
 * @param toolFailed 工具整体失败。schema 层的参数校验在工具执行前就返回了，
 *   那时 command 为空、notice 也无从产生，只能靠这个标志识别
 * @param hasResults 是否已有其他成功的搜索结果（决定兜底用「没有匹配的图片」还是「搜图失败」）
 */
internal fun imageSearchStatusResId(notice: String?, toolFailed: Boolean, hasResults: Boolean): Int = when {
    notice == null && toolFailed -> R.string.image_search_invalid
    else -> when (notice) {
        "pixiv_disabled" -> R.string.image_search_pixiv_disabled
        "pixiv_failed" -> R.string.pixiv_search_failed
        "pixiv_empty" -> R.string.pixiv_search_empty
        // 「翻页到底」不是失败：这个词的结果已经全给过了。
        "pixiv_exhausted" -> R.string.pixiv_search_exhausted
        "links" -> R.string.image_search_source_links
        // 图源自身挂了 / 没内容：必须与「搜图整体失败」分开说清楚，
        // 否则网络故障会被当成「这个词没图」。
        "danbooru_failed" -> R.string.image_search_danbooru_failed
        "danbooru_unavailable" -> R.string.image_search_danbooru_unavailable
        "danbooru_empty" -> R.string.image_search_danbooru_empty
        "booru_failed" -> R.string.image_search_booru_failed
        "booru_empty" -> R.string.image_search_booru_empty
        "konachan_failed" -> R.string.image_search_konachan_failed
        "konachan_unavailable" -> R.string.image_search_konachan_unavailable
        "konachan_empty" -> R.string.image_search_konachan_empty
        "e621_failed" -> R.string.image_search_e621_failed
        "e621_unavailable" -> R.string.image_search_e621_unavailable
        "e621_empty" -> R.string.image_search_e621_empty
        "rating_unsupported_for_source" -> R.string.image_search_rating_unsupported
        "web_empty" -> R.string.image_search_empty
        "invalid" -> R.string.image_search_invalid
        "web_failed" -> R.string.image_search_web_failed
        "page_requires_source" -> R.string.image_search_page_requires_source
        "page_unsupported_for_source" -> R.string.image_search_page_unsupported
        "page_out_of_range" -> R.string.image_search_page_out_of_range
        else -> if (hasResults) R.string.image_search_empty else R.string.image_search_failed
    }
}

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
                Icon(
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Search),
                    contentDescription = null,
                    modifier = Modifier.size(19.dp), tint = colors.primary,
                )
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
                val status = imageSearchStatusResId(
                    notice = latestResult?.notice,
                    toolFailed = latest.status == ToolActivityStatusUi.Failed,
                    hasResults = results.isNotEmpty(),
                )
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
    /**
     * 打开大图：把**全部搜索结果**落盘后一起交给预览器，从而在大图里连续滑完所有作品。
     *
     * 早先只落盘当前批（8 张），大图滑到头就得回列表再点；24 张上限下这样太绕。
     * 落盘并发有界（[PREVIEW_STAGE_PARALLEL]），避免一次性开几十个下载。
     * 被点的那张落盘失败时仍回落打开原页。
     */
    val openPreview: (ImageSearchWork) -> Unit = { work ->
        val previewer = imagePreviewer
        if (previewer == null) {
            openWork(work)
        } else {
            previewScope.launch {
                val allWorks = works
                val settledIndex = allWorks.indexOfFirst { it.id == work.id }.coerceAtLeast(0)
                val localPaths = coroutineScope {
                    val gate = Semaphore(PREVIEW_STAGE_PARALLEL)
                    allWorks.map { item ->
                        async { gate.withPermit { RemoteImageStore.ensureLocalFile(item.thumbnail) } }
                    }.awaitAll()
                }
                if (localPaths.getOrNull(settledIndex) == null) {
                    runCatching { uriHandler.openUri(work.artworkUrl) }
                    return@launch
                }
                val kept = allWorks.indices.filter { localPaths[it] != null }
                previewer.open(
                    images = kept.map { localPaths[it]!! },
                    initialIndex = kept.indexOf(settledIndex).coerceAtLeast(0),
                    groupKey = "$messageId:${work.id}",
                    pageLinks = kept.map { allWorks[it].artworkUrl },
                    // Commons 结果带原图直链；Pixiv 留空，保存时再由查看器按 artwork 链接现查。
                    pageOriginals = kept.map { allWorks[it].originalUrl },
                )
            }
        }
    }

    /**
     * 保存单张：优先下载原图，失败或超限回退缩略图（`ChatRemoteImageLoader.originalBytes`
     * 内部已做 20 MB 上限与降级）。此前保存的是 250/500px 缩略图，放大即糊。
     */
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
        Icon(
            painter = rememberSymbolPainter(if (expanded) MiuixIcons.Symbol.ExpandLess else MiuixIcons.Symbol.ExpandMore1),
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = color,
        )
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
        image?.let { bitmap ->
            // 方案 B：底层同图铺满 + 模糊压暗，填掉「比例被钳制后 Fit 留白」的空白区域；
            // 上层仍按原取景规则（激活页 Fit 完整、堆叠页 Crop 填满），画面不裁切也不露空框。
            Image(bitmap, null, Modifier.fillMaxSize().blur(24.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f)))
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = contentScale)
        }
        if (failed && onClick != null) {
            Box(Modifier.align(Alignment.Center).size(48.dp)
                .clickable(role = Role.Button) { retry++ }, contentAlignment = Alignment.Center) {
                Icon(
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Refresh),
                    contentDescription = stringResource(R.string.pixiv_retry_image),
                    modifier = Modifier.size(24.dp))
            }
        }
        if (front) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().graphicsLayer { alpha = captionAlpha() }
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))                )
                .padding(start = 10.dp, end = 10.dp, top = 29.dp, bottom = 9.dp)) {
                // 标题/「↗」= 直跳原页入口（点图开大图后此入口保留不动）。
                Row(Modifier.fillMaxWidth()
                    .then(if (onSourceClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onSourceClick)),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(work.title, Modifier.weight(1f), color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // 热度：优先用作品自带的数据（Danbooru 的 fav_count，随 command 同步到达），
                // 没有才回落到 Pixiv 的异步点赞数。
                //
                // 两者互斥：Danbooru 走 hasPopularity，Pixiv 走 likes（fetchLikes 只在 isPixiv 时触发）。
                // 以前这里只认 likes，于是 Danbooru 明明响应里就有 fav_count，卡片却一直不显示。
                val count = remember(likes, work.favCount, work.score) {
                    val value = when {
                        work.hasPopularity -> work.favCount.takeIf { it > 0 } ?: work.score
                        else -> likes
                    }
                    value?.let {
                        val formatter = CompactDecimalFormat.getInstance(Locale.getDefault(), CompactDecimalFormat.CompactStyle.SHORT)
                        "\u2665\uFE0E ${formatter.format(it)}"
                    }
                }
                // 图源名必须按 id 前缀取。以前这里是 `if (work.isPixiv) "Pixiv" else "Commons"`，
                // 结果 Danbooru / Safebooru 的图全被标成「维基共享资源」——给模型的 content 字段
                // 早就修对了，界面这条独立路径一直没跟上。
                val source = when (work.sourceName) {
                    ImageSearchSource.Pixiv -> "Pixiv"
                    ImageSearchSource.Danbooru -> "Danbooru"
                    ImageSearchSource.Safebooru -> "Safebooru"
                    ImageSearchSource.Konachan -> "Konachan"
                    ImageSearchSource.E621 -> "e621"
                    ImageSearchSource.Commons -> stringResource(R.string.image_search_commons)
                }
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
