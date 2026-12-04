package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.ui.components.ChatImagePreviewer
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 工具读取并要呈现给用户的图片卡片（`read_image` 等）。
 *
 * 与 [GeneratedImageMessageCard] 同一条数据通道（`ToolActivityMessageUi.command` 里的
 * [ImageDisplayPayload]），但语义不同：那是「AI 生图」，这是「工具读到的图」，所以不展示
 * 提示词、不提供重新编辑，只做**查看 + 保存**。
 *
 * 布局按图片数量自适应：单图铺一张（宽度取 0.86，与搜图卡片 tileFraction 对齐）；
 * 多图用 [ChatLocalImageDeck] 叠压成牌堆，与搜图卡片视觉统一。点开进 [ChatImagePreviewer]
 * 相册式左右滑。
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
    val paths = remember(items) { items.map { it.filePath } }
    val messageId = message.id

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
    ) {
        if (items.size == 1) {
            ImageDisplayTile(
                path = items[0].filePath,
                width = items[0].width,
                height = items[0].height,
                onClick = {
                    imagePreviewer?.open(images = paths, initialIndex = 0, groupKey = messageId)
                },
                onSave = {
                    GeneratedImageStore.saveToSystemGallery(context, items[0].filePath)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
            )
        } else {
            // 多图：与搜图卡片一致的牌堆叠压，点任意一张进相册式左右滑。
            ChatLocalImageDeck(
                groupId = messageId,
                pageCount = items.size,
                showPager = true,
                onSelected = { index ->
                    imagePreviewer?.open(images = paths, initialIndex = index, groupKey = messageId)
                },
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
                    onSave = {
                        GeneratedImageStore.saveToSystemGallery(context, items[page].filePath)
                    },
                    fillRatio = 1f,   // deck 已按 tileFraction 控制宽度，这里填满 tile
                    modifier = tileModifier,
                )
            }
        }
    }
}

@Composable
private fun ImageDisplayTile(
    path: String,
    width: Int,
    height: Int,
    onClick: () -> Unit,
    onSave: () -> Unit,
    fillRatio: Float = 0.86f,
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
    val shape = RoundedCornerShape(16.dp)

    Box(
        // 完全尊重外部 modifier：deck 模式下 tile modifier 已含尺寸约束（width/height），
        // 这里不能再 fillMaxWidth 覆盖；单图模式由调用方传 fillMaxWidth。
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                // 单图 0.86 留呼吸空间；deck 模式由 tileFraction 控制，这里填满 tile。
                .fillMaxWidth(fillRatio)
                .aspectRatio(ratio),
        ) {
            Image(
                bitmap = bitmap,
                contentDescription = "工具返回的图片",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 294.dp)
                    .clip(shape)
                    .background(MiuixTheme.colorScheme.surfaceContainer, shape)
                    .clickable(onClick = onClick),
            )
            SaveButton(
                onClick = onSave,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
            )
        }
    }
}

@Composable
private fun SaveButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Download as ImageVector,
            contentDescription = "保存到相册",
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
    }
}
