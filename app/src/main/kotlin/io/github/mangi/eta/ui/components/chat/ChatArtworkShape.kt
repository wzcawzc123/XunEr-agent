/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * 图片类卡片的统一圆角形状（搜图 / 影片 / 工具读图三处共用）。
 *
 * 原本与「回复里的链接图片」牌堆（ReplyImageDeck）放在同一个文件里。那个牌堆**零调用点**，
 * 而且其中 `uriHandler.openUri(link.url)` 对外部 URL 没有任何校验（`intent://`、`javascript:`
 * 等都可注入），同仓另外两处都做了白名单（`ImageSearch.publicHttps` / `HavenSearch.isOpenableUrl`），
 * 只有它是漏网的。已整体删除，只保留这个仍被三处引用的形状常量。
 */
internal val ChatArtworkShape = RoundedCornerShape(16.dp)
