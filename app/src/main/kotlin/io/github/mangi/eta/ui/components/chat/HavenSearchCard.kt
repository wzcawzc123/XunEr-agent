/*
 * HentaiHaven 检索结果卡片。
 *
 * 视觉与交互**逐参数对齐 ImageSearchCard**：共用 ChatImageDeck 牌堆、相同的 tileFraction /
 * 最大高度 / 卡片宽度 / 圆角 / 模糊底 / 渐变信息条 / 翻页 / 展开 / 批次导航 / 失败重试。
 *
 * 与搜图**有意不同**的两处（需求决定，不是遗漏）：
 *  1. 点击图片 → 交给系统浏览器（用户明确要求，不做内联播放或应用内大图）；
 *  2. 没有 ♥ 点赞与作品页数角标（HavenItem 没有这两个字段）。
 *
 * 图片必须走 ChatRemoteImageLoader.havenThumbnail：该图床直连不可达，要走系统代理。
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ExpandLess
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.Movie
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.web.HavenItem
import io.github.mangi.eta.agent.web.HavenSearch
import io.github.mangi.eta.agent.web.HavenSearchResult
import io.github.mangi.eta.agent.web.HentaiHavenSource
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 与搜图 WorksPerBatch 同值：一批 8 张，牌堆翻页与批次按钮共用这个粒度。 */
private const val HavenBatchSize = 8

/** 封面比例兜底值（竖版海报）。真实比例在图片解码后回填，与搜图同一套机制。 */
private const val HavenPosterRatio = 0.72f

// 与图片卡共用同一组尺寸常量（ChatImageDeck.kt），避免两套牌堆再次分叉。
private const val HavenDeckTileFraction = ChatDeckTileFraction
private val HavenArtworkMaxHeight = ChatDeckArtworkMaxHeight
private val HavenCardMaxWidth = ChatCardMaxWidth

/**
 * 空结果 / 失败时的文案选择。
 *
 * 抽成纯函数的原因与 `imageSearchStatusResId` 相同：项目没有 Compose UI 测试基础设施，
 * 判定逻辑留在 Composable 里就等于没测试。这里特别区分四件事，不能混成一句「检索失败」：
 *  - invalid：参数不合法（schema 层或本地校验挡下来的）；
 *  - failed / cancelled：服务连不上或请求被取消（网络或服务端问题）；
 *  - unavailable：连上了但响应结构不对（服务端改版）；
 *  - empty：真的没有匹配结果（工具层回 ok=true，不计入失败数）。
 */
internal fun havenSearchStatusResId(notice: String?, toolFailed: Boolean, hasResults: Boolean): Int = when {
    notice == null && toolFailed -> R.string.haven_search_invalid
    else -> when (notice) {
        "invalid" -> R.string.haven_search_invalid
        "unavailable" -> R.string.haven_search_unavailable
        "failed", "cancelled" -> R.string.haven_search_failed
        "empty" -> R.string.haven_search_empty
        else -> if (hasResults) R.string.haven_search_empty else R.string.haven_search_failed
    }
}

/**
 * 各源状态的简短说明；全部未查询时返回 null（不显示这一行）。
 *
 * 抽成纯函数是为了可测：卡片里「失败」与「空」必须能分开，而这个判定
 * 在 Composable 内部没有任何测试覆盖（项目无 Compose UI 测试设施）。
 */
internal fun HavenSearchResult.sourceStatusLine(): String? {
    val parts = buildList {
        adultembedStatus?.let { add("AdultEmbed " + statusLabel(it)) }
        perverzijaStatus?.let { add("Perverzija " + statusLabel(it)) }
        havenStatus?.let { add("Haven " + statusLabel(it)) }
        epornerStatus?.let { add("Eporner " + statusLabel(it)) }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * 状态短标签。走资源而不是硬编码中文；单测环境拿不到 Context 时回落到 fallback，
 * 所以断言仍然是原来的中文。
 */
internal fun statusLabel(status: String): String = when (status) {
    "ok" -> AppStrings.get(R.string.haven_search_status_ok, "有结果")
    "empty" -> AppStrings.get(R.string.haven_search_status_empty, "无结果")
    "failed" -> AppStrings.get(R.string.haven_search_status_failed, "连不上")
    "unavailable" -> AppStrings.get(R.string.haven_search_status_unavailable, "不可用")
    else -> status
}

@Composable
internal fun HavenSearchCard(id: String, searches: List<ToolActivityMessageUi>, modifier: Modifier = Modifier) {
    val latest = searches.lastOrNull() ?: return
    val result = remember(latest.command) { HavenSearchResult.decode(latest.command) }
    val running = latest.status == ToolActivityStatusUi.Running
    val items = result?.items.orEmpty()

    if (items.isEmpty() && running) {
        HavenSearchProgress(modifier)
        return
    }

    val colors = MiuixTheme.colorScheme
    val query = result?.query.orEmpty()

    Box(
        modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = HavenCardMaxWidth)
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceContainer, RoundedCornerShape(20.dp)),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Movie),
                    contentDescription = null,
                    modifier = Modifier.size(19.dp), tint = colors.primary,
                )
                Text(
                    stringResource(R.string.haven_search_title),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier.alignByBaseline(),
                )
                // 与搜图同一写法：右侧「「关键词」」，没有关键词时留白。
                val trailing = query.takeIf(String::isNotBlank)?.let { stringResource(R.string.pixiv_search_query, it) }
                Text(
                    trailing.orEmpty(),
                    modifier = Modifier.weight(1f).alignByBaseline(),
                    textAlign = TextAlign.End,
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (items.isEmpty()) {
                val status = havenSearchStatusResId(
                    notice = result?.notice,
                    toolFailed = latest.status == ToolActivityStatusUi.Failed,
                    hasResults = items.isNotEmpty(),
                )
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                    Text(
                        stringResource(status),
                        color = colors.onSurfaceVariantSummary,
                        fontSize = 13.sp,
                    )
                    // 多源时补一行各源状态：让用户分清「源连不上」和「真的没结果」。
                    result?.sourceStatusLine()?.let { line ->
                        Text(
                            line,
                            modifier = Modifier.padding(top = 4.dp),
                            color = colors.onSurfaceVariantSummary.copy(alpha = 0.75f),
                            fontSize = 11.sp,
                        )
                    }
                }
            } else {
                HavenWorks(id, items)
            }
        }
    }
}

/** 牌堆 / 展开网格 / 批次导航：结构与 ImageSearchCard.SearchWorks 一一对应。 */
@Composable
private fun HavenWorks(messageId: String, items: List<HavenItem>) {
    var selected by rememberSaveable(messageId) { mutableIntStateOf(0) }
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }
    val batch = selected.coerceIn(items.indices) / HavenBatchSize
    val start = batch * HavenBatchSize
    val end = minOf(start + HavenBatchSize, items.size)
    val dragState = remember(messageId, items.size) {
        ChatDeckMotionState(selected.coerceIn(items.indices), items.lastIndex, loop = true)
    }
    LaunchedEffect(dragState) {
        snapshotFlow { dragState.settledPage }.collect { selected = it }
    }
    val colors = MiuixTheme.colorScheme
    // 与搜图同机制：先给兜底比例，图片解码后回填真实比例，牌堆与网格都跟着重排。
    val decodedRatios = remember(messageId) { mutableStateMapOf<String, Float>() }
    val artworkRatios by remember(items, decodedRatios) {
        derivedStateOf {
            items.map { item -> decodedRatios[item.posterUrl] ?: HavenPosterRatio }
        }
    }
    fun rememberRatio(item: HavenItem, image: ImageBitmap) {
        if (image.width > 0 && image.height > 0) {
            decodedRatios[item.posterUrl] = image.width.toFloat() / image.height
        }
    }
    val uriHandler = LocalUriHandler.current

    /** 主入口：跳这个源的作品/播放页。渲染期再过一次白名单，见 [HavenSearch.isOpenableUrl]。 */
    fun mainAction(item: HavenItem): (() -> Unit)? {
        // 旧会话存下的 url 是当时写进去的，域名易主/规则收紧后不会自动失效，必须重验。
        if (!HavenSearch.isOpenableUrl(item.url)) return null
        val url = item.url
        return { runCatching { uriHandler.openUri(url) } }
    }

    /**
     * 中文站入口：只对 Haven 老源有意义（.xxx 与 .com 共用 slug）。
     * AdultEmbed / Perverzija 没有中文站，必须返回 null，否则会拼出无效地址。
     * 按 sourceId 判定而不是 url 里是否含 "hentaihaven"——后者会被 query 参数伪造。
     */
    fun cnAction(item: HavenItem): (() -> Unit)? {
        if (item.sourceId != HentaiHavenSource.id) return null
        val url = HavenSearch.chinesePageUrl(item.slug) ?: return null
        return { runCatching { uriHandler.openUri(url) } }
    }

    if (expanded) {
        Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items.subList(start, end).chunked(2).forEachIndexed { rowIndex, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEachIndexed { index, item ->
                        HavenArtwork(
                            item,
                            Modifier.weight(1f).heightIn(max = HavenArtworkMaxHeight)
                                .aspectRatio(artworkRatios[start + rowIndex * 2 + index]),
                            front = true,
                            onImageLoaded = { rememberRatio(item, it) },
                            onClick = mainAction(item),
                            onEnClick = cnAction(item),
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp), contentAlignment = Alignment.CenterEnd) {
            HavenExpandButton(expanded = true) { expanded = false }
        }
    } else {
        ChatImageDeck(
            items.size,
            dragState,
            modifier = Modifier.padding(horizontal = 6.dp),
            tileFraction = HavenDeckTileFraction,
            pagerPlacement = ChatDeckPagerPlacement.Below,
            artworkRatios = artworkRatios,
            maxArtworkHeight = HavenArtworkMaxHeight,
            belowPagerEnd = { HavenExpandButton(expanded = false) { expanded = true } },
        ) { page, active, captionAlpha, tile ->
            val item = items[page]
            HavenArtwork(
                item,
                tile,
                front = true,
                captionAlpha = captionAlpha,
                contentScale = if (active) ContentScale.Fit else ContentScale.Crop,
                onImageLoaded = { rememberRatio(item, it) },
                onClick = if (active) mainAction(item) else null,
                onEnClick = if (active) cnAction(item) else null,
            )
        }
    }

    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        HavenBatchButton(stringResource(R.string.pixiv_previous_batch), start > 0) {
            dragState.jumpTo(start - HavenBatchSize)
        }
        Text(
            stringResource(R.string.pixiv_batch_counter, batch + 1, items.size),
            fontSize = 12.sp,
            color = colors.onSurface,
            fontWeight = FontWeight.SemiBold,
        )
        HavenBatchButton(stringResource(R.string.pixiv_next_batch), end < items.size) {
            dragState.jumpTo(end)
        }
    }
}

/** 秒数转 mm:ss / h:mm:ss；0 或负数由调用方过滤，不进这里。 */
internal fun durationText(seconds: Int): String {
    if (seconds <= 0) return ""
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, secs)
    } else {
        "%d:%02d".format(minutes, secs)
    }
}

@Composable
private fun HavenArtwork(
    item: HavenItem,
    modifier: Modifier,
    front: Boolean = false,
    captionAlpha: () -> Float = { 1f },
    contentScale: ContentScale = ContentScale.Fit,
    onImageLoaded: (ImageBitmap) -> Unit,
    onClick: (() -> Unit)? = null,
    /** 切回英文站的入口；为 null（没有可用 .com 链接）时不渲染按钮。 */
    onEnClick: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    var poster by remember(item.posterUrl) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(item.posterUrl) { mutableStateOf(false) }
    var retry by remember(item.posterUrl) { mutableIntStateOf(0) }

    // 走 pornThumbnail：三个图床直连都不可达，必须走系统代理；host 白名单在 loader 里二次校验。
    LaunchedEffect(item.posterUrl, retry) {
        if (item.posterUrl.isBlank()) {
            failed = true
            return@LaunchedEffect
        }
        failed = false
        val loaded = ChatRemoteImageLoader.pornThumbnail(item.posterUrl)
        poster = loaded
        failed = loaded == null
        if (loaded != null) onImageLoaded(loaded)
    }

    Box(
        modifier.clip(ChatArtworkShape)
            .background(colors.surfaceContainerHighest)
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)),
        contentAlignment = Alignment.Center,
    ) {
        poster?.let { bitmap ->
            // 与搜图一致：底层同图铺满 + 模糊压暗填掉 Fit 留白，上层按取景规则显示。
            Image(
                bitmap,
                null,
                Modifier.fillMaxSize().blur(24.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded),
                contentScale = ContentScale.Crop,
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f)))
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = contentScale)
        }
        if (poster == null && !failed) {
            CircularProgressIndicator(size = 18.dp, strokeWidth = 2.dp)
        }
        if (failed && onClick != null) {
            Box(
                Modifier.size(48.dp).clickable(role = Role.Button) { retry++ },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Refresh),
                    contentDescription = stringResource(R.string.pixiv_retry_image),
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        if (front) {
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .graphicsLayer { alpha = captionAlpha() }
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                    .padding(start = 10.dp, end = 10.dp, top = 29.dp, bottom = 9.dp),
            ) {
                // 标题 /「↗」= 跳作品页入口。
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        item.title,
                        Modifier.weight(1f),
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 主点击（图片/标题）已经跳中文站，这里只留一个切回英文站的入口；
                    // Haven 老源才有中文站；按钮标签就是目标站点，避免标签与动作错位。
                    if (onEnClick != null) {
                        Box(
                            Modifier.padding(start = 5.dp).size(18.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.White.copy(alpha = 0.24f))
                                .clickable(role = Role.Button, onClick = onEnClick),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(R.string.haven_search_cn),
                                fontSize = 10.sp,
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                // 与搜图同一结构：来源 · 时长 · 演员 · ♥数。
                val details = buildList {
                    add(item.sourceName.ifBlank { "影片" })
                    item.durationSeconds.takeIf { it > 0 }?.let { add(durationText(it)) }
                    addAll(item.performers)
                    item.likeCount.takeIf { it > 0 }?.let { add("♥ $it") }
                    // 资料源点进去不一定能播：content 早就告诉了模型，卡片此前却不说，
                    // 用户点进 Perverzija 的资料页时没有任何提示。
                    if (!item.playable) add(stringResource(R.string.haven_search_meta_only))
                }.joinToString(" · ")
                if (details.isNotEmpty()) {
                    Text(
                        details,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HavenExpandButton(expanded: Boolean, onClick: () -> Unit) {
    val color = MiuixTheme.colorScheme.onSurface
    val label = stringResource(if (expanded) R.string.pixiv_collapse else R.string.pixiv_expand)
    // 按下即振（VirtualKey），与 deck 翻页箭头同款手感。
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier.heightIn(min = 40.dp).clickable(role = Role.Button) {
            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
            onClick()
        }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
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
private fun HavenBatchButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    // 按下即振（VirtualKey），与 deck 翻页箭头同款手感。
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.heightIn(min = 40.dp).clickable(enabled = enabled, role = Role.Button) {
            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
            onClick()
        },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 12.sp, color = colors.onSurface, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HavenSearchProgress(modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    Box(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        Row(
            modifier = Modifier.widthIn(max = HavenCardMaxWidth)
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceContainerHigh)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularProgressIndicator(size = 16.dp, strokeWidth = 1.8.dp)
            Text(stringResource(R.string.haven_search_loading), fontSize = 14.sp)
        }
    }
}