/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val ReplyImageLinkAnnotation = "reply-image"
internal data class ReplyImageLink(val url: String, val label: String)
internal val ChatArtworkShape = RoundedCornerShape(16.dp)

@Composable
internal fun ReplyImageDeck(images: List<ReplyImageLink>) {
    val groupId = images.joinToString("\n", transform = ReplyImageLink::url)
    var loaded by rememberSaveable(groupId) { mutableStateOf(false) }
    if (!loaded) {
        TextButton(text = stringResource(R.string.chat_load_linked_images), onClick = { loaded = true },
            modifier = Modifier.padding(top = 6.dp))
    } else if (images.size == 1) {
        ReplyImageTile(images.single(), active = true, single = true,
            modifier = Modifier.padding(top = 8.dp).widthIn(max = 324.dp).fillMaxWidth())
    } else {
        ChatLocalImageDeck(groupId, images.size,
            modifier = Modifier.padding(top = 8.dp).widthIn(max = 324.dp).fillMaxWidth()) { page, active, tile ->
            ReplyImageTile(images[page], active = active, single = false, modifier = tile)
        }
    }
}

@Composable
private fun ReplyImageTile(link: ReplyImageLink, active: Boolean, single: Boolean, modifier: Modifier) {
    var bitmap by remember(link.url) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(link.url) { mutableStateOf(false) }
    var retry by remember(link.url) { mutableIntStateOf(0) }
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(link.url, retry) {
        failed = false
        bitmap = ChatRemoteImageLoader.publicThumbnail(link.url)
        failed = bitmap == null
    }
    val image = bitmap
    val tile = if (single) {
        val ratio = image?.let { (it.width.toFloat() / it.height).coerceIn(0.62f, 1.85f) } ?: ChatDeckArtworkRatio
        modifier.aspectRatio(ratio)
    } else modifier
    Box(tile.clip(ChatArtworkShape).background(MiuixTheme.colorScheme.surfaceContainerHighest)
        .then(if (active && image != null) Modifier.clickable(role = Role.Button) {
            runCatching { uriHandler.openUri(link.url) }
        } else Modifier), contentAlignment = Alignment.Center) {
        if (image != null) {
            val description = if (link.label.isBlank()) stringResource(R.string.chat_image_attachment) else link.label
            Image(image, description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (failed && active) {
            Box(Modifier.size(48.dp).clickable(role = Role.Button) { retry++ }, contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Refresh, stringResource(R.string.pixiv_retry_image), Modifier.size(24.dp))
            }
        }
    }
}
