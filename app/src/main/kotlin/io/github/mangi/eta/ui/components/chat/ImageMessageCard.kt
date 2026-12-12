package io.github.mangi.eta.ui.components.chat

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.agent.media.ImageDisplayStore
import io.github.mangi.eta.ui.components.ChatImagePreviewer
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.style.TextAlign

/**
 * 工具读取并要呈现给用户的图片卡片（`read_image` 等）。
 *
 * 与 [GeneratedImageMessageCard] 同一条数据通道（`ToolActivityMessageUi.command` 里的
 * [ImageDisplayPayload]），但语义不同：那是「AI 生图」，这是「工具读到的图」，所以不展示
 * 提示词、不提供重新编辑，只做**查看 + 保存 + 分享**。
 *
 * 视觉骨架与搜图卡片统一：20dp 圆角卡片容器（surfaceContainer 底）→ 标题栏（图标 +
 * 标题 + 右侧尺寸元信息）→ 内容区（图片内缩留白 + squircle 细描边收边）→ 底部操作行
 * （保存 / 分享按钮下移，不压图）。
 *
 * 布局统一走 [ChatLocalImageDeck] 牌堆框：单图与多图的取景框/比例/描边/标题栏/操作行完全一致，
 * pageCount=1 时 deck 自动隐藏翻页器（与搜图卡片单结果同款行为），翻页交互只在 N>1 出现。
 */
@Composable
internal fun ImageMessageCard(
    message: ToolActivityMessageUi,
    imagePreviewer: ChatImagePreviewer?,
    modifier: Modifier = Modifier,
) {
    // 走与分发同一套闸门（工具名 + 负载来源），不在卡片里另起一套解码逻辑。
    val payload = remember(message.command, message.toolName) { message.imageDisplayPayload() }
    val items = payload?.images.orEmpty()
    if (items.isEmpty()) return

    val context = LocalContext.current
    // 纵深防御：即使将来新增调用点绕过了分发闸门，也不渲染管理目录之外的路径。
    if (!items.all { ImageDisplayStore.isManagedPath(context, it.filePath) }) return
    val haptics = LocalHapticFeedback.current
    val paths = remember(items) { items.map { it.filePath } }
    val messageId = message.id
    // deck 当前落点页（单图恒为第 0 页）：保存/分享必须作用于用户正看的那张，而不是固定第 1 张。
    var deckPage by remember(messageId) { mutableIntStateOf(0) }
    // 组合期取资源串（lint：LocalContext.getString 不感知配置变更）。
    val savedText = stringResource(R.string.ui_misc_image_saved_gallery)
    val saveFailedText = stringResource(R.string.ui_misc_save_failed_retry)
    val shareFailedText = stringResource(R.string.ui_misc_share_failed)

    fun save(index: Int) {
        GeneratedImageStore.saveToSystemGallery(context, items[index].filePath)
            .onSuccess {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                Toast.makeText(context, savedText, Toast.LENGTH_SHORT).show()
            }
            .onFailure {
                Toast.makeText(context, saveFailedText, Toast.LENGTH_SHORT).show()
            }
    }

    fun share(index: Int) {
        GeneratedImageStore.shareImage(context, items[index].filePath)
            .onFailure {
                Toast.makeText(context, shareFailedText, Toast.LENGTH_SHORT).show()
            }
    }

    Box(
        modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = ChatCardMaxWidth)
                .clip(RoundedCornerShape(20.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer, RoundedCornerShape(20.dp)),
        ) {
            ImageCardHeader(items = items)
            Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                // 单图与多图统一走牌堆框（5.11.0 视觉统一）：pageCount=1 时 deck 自动隐藏翻页器，
                // 滑动只翻页（onSelected 仅记录落点），点卡片才进预览器。
                // 注意：deck 的 tile modifier 已含尺寸约束（width/height），
                // ImageDisplayTile 不能再 fillMaxWidth 覆盖，fillRatio=1f 由 deck 控宽。
                ChatLocalImageDeck(
                    groupId = messageId,
                    pageCount = items.size,
                    showPager = true,
                    // 与搜图卡对齐（5.11.0 视觉统一）：翻页器走下方独立行、按真实宽高比自适应、
                    // 高度共用 ChatDeckArtworkMaxHeight。此前用固定 0.742 比例 + Overlay 翻页器，
                    // 与搜图卡放在一起明显是两套尺寸语言。
                    pagerPlacement = ChatDeckPagerPlacement.Below,
                    artworkRatios = remember(items) {
                        items.map { it.width to it.height }
                            .takeIf { sizes -> sizes.all { it.first > 0 && it.second > 0 } }
                            ?.map { (width, height) -> width.toFloat() / height }
                    },
                    onSelected = { deckPage = it },
                ) { page, active, tileModifier ->
                    ImageDisplayTile(
                        path = items[page].filePath,
                        active = active,
                        onClick = {
                            imagePreviewer?.open(
                                images = paths,
                                initialIndex = page,
                                groupKey = messageId,
                            )
                        },
                        modifier = tileModifier,
                    )
                }
            }
            ImageCardActions(
                onSave = { save(deckPage) },
                onShare = { share(deckPage) },
            )
        }
    }
}

/** 标题栏：图标 + 「查看图片」+ 右侧尺寸元信息，与搜图卡片头部同构。 */
@Composable
private fun ImageCardHeader(items: List<ImageDisplayPayload.Item>) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(30.dp)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(15.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = rememberSymbolPainter(MiuixIcons.Symbol.Image),
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier.size(17.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.chat_view_image),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = imageMetaText(items),
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 元信息：单图显示宽高与格式，多图显示张数。 */
@Composable
private fun imageMetaText(items: List<ImageDisplayPayload.Item>): String {
    if (items.size > 1) {
        return stringResource(R.string.image_card_meta_count, items.size)
    }
    val item = items.first()
    val ext = when (item.mimeType.substringAfterLast('/').lowercase()) {
        "jpeg", "jpg" -> "JPG"
        "png" -> "PNG"
        "webp" -> "WEBP"
        "gif" -> "GIF"
        else -> item.mimeType.substringAfterLast('/').uppercase()
    }
    return if (item.width > 0 && item.height > 0) {
        "${item.width} × ${item.height} · $ext"
    } else {
        ext
    }
}

/** 底部操作行：保存 / 分享，靠右放置，按钮下移不压图。 */
@Composable
private fun ImageCardActions(
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        ImageCardActionButton(
            icon = MiuixIcons.Symbol.Download,
            label = stringResource(R.string.action_save),
            onClick = onSave,
        )
        ImageCardActionButton(
            icon = MiuixIcons.Symbol.Share,
            label = stringResource(R.string.ui_misc_share),
            onClick = onShare,
        )
    }
}

@Composable
private fun ImageCardActionButton(
    icon: VariableSymbol,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = rememberSymbolPainter(icon),
            contentDescription = null,
            tint = MiuixTheme.colorScheme.primary,
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            fontSize = 13.5.sp,
            color = MiuixTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun ImageDisplayTile(
    path: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 两个 remember 无条件调用，保证 Composable 的 slot 表稳定；
    // isFile 只是一次 stat，代价可忽略，比"解码失败后再猜原因"更简单可靠。
    val missing = remember(path) { !File(path).isFile }
    val bitmap = rememberChatImageBitmap(source = path, maxDimensionPx = 1600)
    // 与搜图卡 PixivArtwork 完全同款：同一形状常量、同一取景规则、同样**不加额外描边**。
    // 尺寸交给 deck 的 tile modifier（已按真实宽高比 + maxArtworkHeight 算好）。
    Box(
        modifier = modifier
            .clip(ChatArtworkShape)
            .background(MiuixTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when {
            bitmap != null -> {
                // 方案 B：底层同图铺满 + 模糊压暗，填掉「比例钳制后 Fit 留白」的空白区域。
                // 不做 active 判断——堆叠页上层用 Crop 铺满会盖住底层，多余绘制无副作用；
                // 反之若按 active 判断，滚动/落点期间 active 与当前页可能不同步，会出现漏画空框。
                Image(
                    bitmap,
                    null,
                    Modifier.fillMaxSize().blur(24.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded),
                    contentScale = ContentScale.Crop,
                )
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f)))
                Image(
                    bitmap = bitmap,
                    contentDescription = "工具返回的图片",
                    contentScale = if (active) ContentScale.Fit else ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 缓存文件已被 30 天 / 200 MB 滚动清理删掉：以前这里直接空白，
            // 看起来像渲染坏了。现在给一句明确说明，用户知道是过期而不是出错。
            missing -> ExpiredImagePlaceholder()
            // 还在异步解码：保留底色占位，避免闪一下"已过期"。
            else -> Unit
        }
    }
}

/** 图片文件已被缓存清理时的占位：图标 + 「图片已过期」+ 一句怎么恢复。 */
@Composable
private fun ExpiredImagePlaceholder() {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = rememberSymbolPainter(MiuixIcons.Symbol.Image),
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.5f),
            modifier = Modifier.size(28.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.chat_image_expired),
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.8f),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.chat_image_expired_hint),
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.55f),
        )
    }
}
