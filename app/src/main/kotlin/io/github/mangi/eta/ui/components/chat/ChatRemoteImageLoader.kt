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
import io.github.mangi.eta.agent.web.PixivSearch
import io.github.mangi.eta.agent.web.ImageSearch
import io.github.mangi.eta.agent.web.ImageSearchWork
import java.io.IOException
import java.net.InetAddress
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
    private val previewCache = object : LruCache<String, ImageBitmap>(10 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }
    private val likesCache = LruCache<String, Int>(100)
    private val previewSlots = Semaphore(2)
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

    fun publicUrl(rawUrl: String): HttpUrl? = rawUrl.takeIf { it.length <= 4_096 }?.toHttpUrlOrNull()?.takeIf {
        val host = it.host.trimEnd('.')
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            host.contains('.') && !host.endsWith(".localhost") && !host.endsWith(".local") &&
            host.any(Char::isLetter) && !host.contains(':')
    }

    suspend fun publicThumbnail(rawUrl: String): ImageBitmap? {
        val url = publicUrl(rawUrl) ?: return null
        return preview(url.toString()) {
            var target = url
            repeat(4) {
                // The proxy resolves destinations itself, outside our public-address DNS filter.
                if (client.proxySelector.select(target.toUri()).any { it.type() != Proxy.Type.DIRECT }) {
                    return@preview null
                }
                val result = fetchResult(target, 2 * 1024 * 1024, directPublicClient, imageOnly = true)
                result?.bytes?.let { return@preview it }
                val redirected = result?.redirect?.let(target::resolve)?.let { publicUrl(it.toString()) }
                    ?: return@preview null
                if (redirected == target) return@preview null
                target = redirected
            }
            null
        }
    }

    fun cachedSearchThumbnail(work: ImageSearchWork): ImageBitmap? =
        previewCache.get(if (work.isPixiv) "pixiv:${work.thumbnail}" else work.thumbnail)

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

    suspend fun likes(id: String): Int? {
        val url = PixivSearch.artworkApi(id) ?: return null
        likesCache.get(id)?.let { return it }
        val bytes = fetch(url, 512 * 1024) ?: return null
        return runCatching {
            JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("body").getInt("likeCount")
        }.getOrNull()?.takeIf { it >= 0 }?.also { likesCache.put(id, it) }
    }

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
        if (httpClient === client) builder.header("Referer", PixivSearch.SITE)
        if (url.host == "upload.wikimedia.org" || url.host == "thumb.wikimedia.org") {
            builder.header("User-Agent", ImageSearch.USER_AGENT)
        }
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
