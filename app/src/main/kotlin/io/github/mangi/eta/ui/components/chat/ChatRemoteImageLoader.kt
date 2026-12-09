/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.web.EpornerSource
import io.github.mangi.eta.agent.web.PixivSearch
import io.github.mangi.eta.agent.web.ImageSearch
import io.github.mangi.eta.agent.web.ImageSearchWork
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import kotlin.coroutines.resume

internal object ChatRemoteImageLoader {
    private val client by lazy {
        AgentHttpClient.client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false).followSslRedirects(false).callTimeout(12, TimeUnit.SECONDS).build()
    }
    /** 预览缓存上限：24 MB 可容纳约 24 张 1080px 缩略图，配合单次搜索上限 24 条，翻过的图不会被立刻淘汰。 */
    private val previewCache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }
    private val likesCache = LruCache<String, Int>(100)
    private val previewSlots = Semaphore(2)

    /** 原图保存上限。超出则放弃原图、回退缩略图：Commons 全景原图可达数十 MB。 */
    private const val MAX_ORIGINAL_BYTES = 20 * 1024 * 1024
    private val directPublicClient by lazy {
        client.newBuilder().proxy(Proxy.NO_PROXY).dns { host ->
            Dns.SYSTEM.lookup(host).filter(::isPublicPreviewAddress)
                .ifEmpty { throw UnknownHostException(host) }
        }.build()
    }

    internal fun isPublicPreviewAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        val first = bytes[0].toInt() and 0xff
        return if (bytes.size == 16) {
            first and 0xfe != 0xfc
        } else {
            val second = bytes[1].toInt() and 0xff
            first in 1..223 && !(first == 100 && second in 64..127) &&
                !(first == 198 && second in 18..19)
        }
    }

    /**
     * 预览取图的代理准入：DIRECT 与本地回环代理放行，远程代理拒绝。
     * 远程代理会把目标域名解析挪到代理侧，绕过 [isPublicPreviewAddress] 的本地 DNS 过滤
     * （SSRF 面）；本地回环代理不改变解析路径，且取图走 Proxy.NO_PROXY 直连，安全不变。
     */
    internal fun isAcceptablePreviewProxy(proxy: Proxy): Boolean {
        if (proxy.type() == Proxy.Type.DIRECT) return true
        val address = proxy.address() as? InetSocketAddress ?: return false
        val inet = address.address
        if (inet != null) return inet.isLoopbackAddress
        // 系统 / per-network 代理（Clash 经 LinkProperties.HttpProxy 下发的 127.0.0.1:7890 等）
        // 常以 unresolved InetSocketAddress 形式到达：address=null、hostString 是字面 IP
        // 而非 "localhost"。只认主机名会把这类本地回环代理误判成远程代理一票否决，
        // 导致非 Pixiv 缩略图静默空白（5.10.2）。回环判定要同时覆盖字面 IP 与 localhost。
        return isLoopbackLiteral(address.hostString)
    }

    /** 字面量回环地址判定：127.0.0.0/8、::1（含压缩写法）。不做 DNS 解析，避免额外网络面。 */
    internal fun isLoopbackLiteral(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        if (host.startsWith("127.") && host.count { it == '.' } == 3) {
            return host.removePrefix("127.").split('.').all { it.toIntOrNull() in 0..255 }
        }
        val lower = host.lowercase()
        return lower == "::1" || lower == "0:0:0:0:0:0:0:1" || lower == "[::1]"
    }

    fun publicUrl(rawUrl: String): HttpUrl? = rawUrl.takeIf { it.length <= 4_096 }?.toHttpUrlOrNull()?.takeIf {
        val host = it.host.trimEnd('.')
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            host.contains('.') && !host.endsWith(".localhost") && !host.endsWith(".local") &&
            host.any(Char::isLetter) && !host.contains(':')
    }

    suspend fun publicThumbnail(rawUrl: String): ImageBitmap? {
        val url = publicUrl(rawUrl) ?: return null
        return preview(url.toString()) { fetchPreviewBytes(rawUrl, 2 * 1024 * 1024) }
    }

    /**
     * 预览/落盘共用的取字节链路：publicUrl 准入 → 代理准入 → directPublicClient（Proxy.NO_PROXY
     * + 公网 DNS 过滤）→ UA 无条件 / Referer 按 host → 最多 4 次重定向跟随。返回 null = 放弃。
     * [RemoteImageStore] 落盘复用此入口，不另写网络层。
     */
    /**
     * 落盘专用取字节：把「预览取图」与「保存取图」的代理策略分开。
     *
     * Pixiv 图托管在 pximg.net，部分网络下直连不可达；缩略图之所以能显示，是因为走的是
     * `pixivThumbnail → fetch(client)` 这条**带系统代理**的链路。此前 `ensureLocalFile`
     * 统一走 [fetchPreviewBytes]（强制 `Proxy.NO_PROXY` 直连），于是「能看见缩略图、
     * 点开却失败回落网页」（真机复现）。这里让 Pixiv host 走带代理的 [fetch]，
     * 其余仍走带公网 DNS 过滤的 [fetchPreviewBytes]，SSRF 面不变。
     */
    internal suspend fun fetchBytesForStore(rawUrl: String, maxBytes: Int): ByteArray? {
        val url = publicUrl(rawUrl) ?: return null
        return if (isPixivHost(url.host)) {
            fetch(url, maxBytes, imageOnly = true)
        } else {
            fetchPreviewBytes(rawUrl, maxBytes)
        }
    }

    internal suspend fun fetchPreviewBytes(rawUrl: String, maxBytes: Int): ByteArray? {
        val url = publicUrl(rawUrl) ?: return null
        var target = url
        repeat(4) {
            // 只拒绝远程代理：远程代理把目标解析挪到代理侧、绕过本地公网 DNS 过滤。
            // 本地回环代理（Clash 等 127.0.0.1 模式）放行——取图始终走 directPublicClient
            // （Proxy.NO_PROXY + 公网地址过滤），代理不参与请求，SSRF 防护不变；
            // 否则 Clash 下发系统代理时所有非 Pixiv 缩略图会被本检查一票否决（5.10.1）。
            // 每一跳（含重定向目标）都做准入，避免重定向绕开检查。
            if (client.proxySelector.select(target.toUri()).any { !isAcceptablePreviewProxy(it) }) {
                return null
            }
            val result = fetchResult(target, maxBytes, directPublicClient, imageOnly = true)
            result?.bytes?.let { return it }
            val redirected = result?.redirect?.let(target::resolve)?.let { publicUrl(it.toString()) }
                ?: return null
            if (redirected == target) return null
            target = redirected
        }
        return null
    }

    fun cachedSearchThumbnail(work: ImageSearchWork): ImageBitmap? =
        previewCache.get(if (work.isPixiv) "pixiv:${work.thumbnail}" else work.thumbnail)

    /**
     * HentaiHaven 图床缩略图。
     *
     * 与其它图源不同：`img.hentaihaven.xxx` 在部分网络下直连不可达（实测 shell/直连 TLS reset，
     * 浏览器能通是因为走了系统代理），所以这条走带代理的 [fetch]，而不是 [fetchPreviewBytes]
     * 的 `Proxy.NO_PROXY` 直连——否则卡片上永远是破图图标。
     *
     * SSRF 面不变：host 已在 [io.github.mangi.eta.agent.web.HavenSearch] 侧白名单，
     * 这里再挡一次，只接受该图床主机名。
     */
    /**
     * 成人影片源的缩略图（haven / AdultEmbed / Perverzija）。
     *
     * 三个图床的共同点：直连不可达（haven 与 Perverzija 实测 TLS reset / 超时），
     * 必须走带系统代理的 [fetch]，不能用 [fetchPreviewBytes] 的 `Proxy.NO_PROXY` 直连，
     * 否则卡片上永远只有破图图标。
     *
     * SSRF 面不变：三处主机名都已在 HavenSearch 侧白名单，这里再校验一次，
     * 白名单之外的 URL 直接返回 null，不会经代理访问任意地址。
     */
    suspend fun pornThumbnail(rawUrl: String): ImageBitmap? {
        val url = publicUrl(rawUrl) ?: return null
        val host = url.host.lowercase()
        // img.hentaihaven.xxx 已随主站易主（见 HentaiHavenSource.SITE_ALIVE），不再放行。
        val allowed = host == "adultembed.com" ||
            host == "tube.perverzija.com" ||
            host == EpornerSource.THUMB_HOST
        if (!allowed) return null
        return preview("porn:$rawUrl") { fetch(url, 2 * 1024 * 1024, imageOnly = true) }
    }

    suspend fun pixivThumbnail(rawUrl: String): ImageBitmap? {
        val url = PixivSearch.imageUrl(rawUrl) ?: return null
        val square = if ("/540x540_70/" in rawUrl) {
            PixivSearch.imageUrl(rawUrl.replace("/540x540_70/", "/250x250_80_a2/")
                .replace("_master1200.", "_square1200."))
        } else null
        return preview("pixiv:$rawUrl") {
            fetch(url, 2 * 1024 * 1024, imageOnly = true)
                ?: square?.let { fetch(it, 2 * 1024 * 1024, imageOnly = true) }
        }
    }

    private suspend fun preview(rawUrl: String, load: suspend () -> ByteArray?): ImageBitmap? {
        previewCache.get(rawUrl)?.let { return it }
        return previewSlots.withPermit {
            previewCache.get(rawUrl) ?: load()?.let { bytes ->
                withContext(Dispatchers.Default) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    val dimension = maxOf(options.outWidth, options.outHeight)
                    if (dimension !in 1..8192) return@withContext null
                    options.inSampleSize = 1
                    while (dimension / options.inSampleSize > 1080) options.inSampleSize *= 2
                    options.inJustDecodeBounds = false
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
                        ?.also { previewCache.put(rawUrl, it) }
                }
            }
        }
    }

    /**
     * 保存到相册时优先取原图：直接给原图直链则用直链，否则从原页链接解析 Pixiv artwork id
     * 现查 `urls.original`。返回 null 表示拿不到原图，调用方回退保存本地缩略图。
     */
    internal suspend fun originalBytesForSave(pageOriginalUrl: String?, pageLink: String?): ByteArray? {
        pageOriginalUrl?.takeIf(String::isNotBlank)?.let { url ->
            fetchPreviewBytesOrProxy(url, MAX_ORIGINAL_BYTES)?.let { return it }
        }
        val id = pageLink
            ?.substringAfterLast("/artworks/", "")
            ?.substringBefore('?')?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        if (id != null) {
            pixivOriginalUrl(id)?.let { url ->
                fetchPreviewBytesOrProxy(url, MAX_ORIGINAL_BYTES)?.let { return it }
            }
        }
        return null
    }

    /** Pixiv 原图直链：作品信息接口的 `body.urls.original`。非 Pixiv 或查询失败返回 null。 */
    private suspend fun pixivOriginalUrl(id: String): String? {
        val url = PixivSearch.artworkApi(id) ?: return null
        val bytes = fetch(url, 512 * 1024) ?: return null
        return runCatching {
            JSONObject(bytes.toString(Charsets.UTF_8))
                .getJSONObject("body").getJSONObject("urls").optString("original")
        }.getOrNull()?.takeIf { it.startsWith("https://") }
    }

    /**
     * 原图取字节：Pixiv 走带代理的 [fetch]，其他走 [fetchPreviewBytes]（公网 DNS 过滤保 SSRF 面）。
     * 与 [fetchBytesForStore] 同策略，单独抽出便于原图上限与预览上限分开控制。
     */
    private suspend fun fetchPreviewBytesOrProxy(rawUrl: String, maxBytes: Int): ByteArray? {
        val url = publicUrl(rawUrl) ?: return null
        return if (isPixivHost(url.host)) fetch(url, maxBytes, imageOnly = true)
        else fetchPreviewBytes(rawUrl, maxBytes)
    }

    suspend fun likes(id: String): Int? {
        val url = PixivSearch.artworkApi(id) ?: return null
        likesCache.get(id)?.let { return it }
        val bytes = fetch(url, 512 * 1024) ?: return null
        return runCatching {
            JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("body").getInt("likeCount")
        }.getOrNull()?.takeIf { it >= 0 }?.also { likesCache.put(id, it) }
    }

    private fun isPixivHost(host: String): Boolean =
        host == "pixiv.net" || host.endsWith(".pixiv.net") || host == "pximg.net" || host.endsWith(".pximg.net")

    private suspend fun fetch(
        url: HttpUrl,
        maxBytes: Int,
        imageOnly: Boolean = false,
    ): ByteArray? = fetchResult(url, maxBytes, client, imageOnly)?.bytes

    private data class ImageResponse(val bytes: ByteArray? = null, val redirect: String? = null)

    private suspend fun fetchResult(
        url: HttpUrl,
        maxBytes: Int,
        httpClient: OkHttpClient,
        imageOnly: Boolean,
    ): ImageResponse? = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(url)
        // Referer 按 host 判定（Pixiv 防盗链），UA 无条件携带——Wikimedia 等图源对
        // okhttp 默认 UA 返回 403，通用图源也可能按 UA 封禁（5.10.1）。
        if (isPixivHost(url.host)) builder.header("Referer", PixivSearch.SITE)
        builder.header("User-Agent", ImageSearch.USER_AGENT)
        val call = httpClient.newCall(builder.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        when {
                            it.isRedirect -> ImageResponse(redirect = it.header("Location"))
                            !it.isSuccessful || (imageOnly && it.body.contentType()?.type != "image") -> null
                            else -> it.body.source().let { source ->
                                if (source.request(maxBytes.toLong() + 1)) null
                                else ImageResponse(bytes = source.readByteArray())
                            }
                        }
                    }
                } catch (_: IOException) {
                    null
                }
                continuation.resume(result)
            }
        })
    }
}
