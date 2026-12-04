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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import io.github.mangi.eta.ui.components.ChatImagePreviewer
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
 * 布局按图片数量自适应：单图铺一张；多图用 [ChatLocalImageDeck] 叠压成牌堆，与搜图卡片
 * 视觉统一。点开进 [ChatImagePreviewer] 相册式左右滑。
 */
@Composable
internal fun ImageMessageCard(
    message: ToolActivityMessageUi,
    imagePreviewer: ChatImagePreviewer?,
    modifier: Modifier = Modifier,
) {
    val payload = remember(message.command) { ImageDisplayPayload.decode(message.command) }
    val items = payload?.images.orEmpty()
    if (items.isEmpty()) return

    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val paths = remember(items) { items.map { it.filePath } }
    val messageId = message.id
    // 多图 deck 当前落点页：保存/分享必须作用于用户正看的那张，而不是固定第 1 张。
    var deckPage by remember(messageId) { mutableIntStateOf(0) }

    fun save(index: Int) {
        GeneratedImageStore.saveToSystemGallery(context, items[index].filePath)
            .onSuccess {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                Toast.makeText(
                    context,
                    context.getString(R.string.ui_misc_image_saved_gallery),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .onFailure {
                Toast.makeText(
                    context,
                    context.getString(R.string.ui_misc_save_failed_retry),
                    Toast.LENGTH_SHORT,
                ).show()
            }
    }

    fun share(index: Int) {
        GeneratedImageStore.shareImage(context, items[index].filePath)
            .onFailure {
                Toast.makeText(
                    context,
                    context.getString(R.string.ui_misc_share_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
    }

    Box(
        modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer, RoundedCornerShape(20.dp)),
        ) {
            ImageCardHeader(items = items)
            Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                if (items.size == 1) {
                    ImageDisplayTile(
                        path = items[0].filePath,
                        width = items[0].width,
                        height = items[0].height,
                        onClick = {
                            imagePreviewer?.open(images = paths, initialIndex = 0, groupKey = messageId)
                        },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    )
                } else {
                    // 多图：与搜图卡片一致的牌堆叠压，点任意一张进相册式左右滑。
                    // 滑动只翻页（onSelected 仅记录落点），点卡片才进预览器。
                    ChatLocalImageDeck(
                        groupId = messageId,
                        pageCount = items.size,
                        showPager = true,
                        onSelected = { deckPage = it },
                    ) { page, _, tileModifier ->
                        ImageDisplayTile(
                            path = items[page].filePath,
                            width = items[page].width,
                            height = items[page].height,
                            onClick = {
                                imagePreviewer?.open(
                                    images = paths,
                                    initialIndex = page,
                                    groupKey = messageId,
                                )
                            },
                            fillRatio = 1f,   // deck 已按 tileFraction 控制宽度，这里填满 tile
                            modifier = tileModifier,
                        )
                    }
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
                imageVector = Icons.Rounded.Image as ImageVector,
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
            icon = Icons.Rounded.Download as ImageVector,
            label = stringResource(R.string.action_save),
            onClick = onSave,
        )
        ImageCardActionButton(
            icon = Icons.Rounded.Share as ImageVector,
            label = stringResource(R.string.ui_misc_share),
            onClick = onShare,
        )
    }
}

@Composable
private fun ImageCardActionButton(
    icon: ImageVector,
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
            imageVector = icon,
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
    width: Int,
    height: Int,
    onClick: () -> Unit,
    fillRatio: Float = 1f,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberChatImageBitmap(source = path, maxDimensionPx = 1600) ?: return
    val rawRatio = if (width > 0 && height > 0) {
        width.toFloat() / height.toFloat()
    } else {
        bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
    }
    // 与 UserMessageImageCard 一致的取景比例，避免极端长图撑破布局。
    val ratio = rawRatio.coerceIn(0.54f, 1.85f)
    val shape = RoundedCornerShape(14.dp)

    Box(
        // 完全尊重外部 modifier：deck 模式下 tile modifier 已含尺寸约束（width/height），
        // 这里不能再 fillMaxWidth 覆盖；单图模式由调用方传 fillMaxWidth。
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fillRatio)
                .aspectRatio(ratio),
        ) {
            Image(
                bitmap = bitmap,
                contentDescription = "工具返回的图片",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .clip(shape)
                    .background(MiuixTheme.colorScheme.surfaceContainerHighest, shape)
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f),
                        cornerRadius = 14.dp,
                    )
                    .clickable(onClick = onClick),
            )
        }
    }
}
