/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.media.ImageDisplayStore
import io.github.mangi.eta.agent.runtime.AgentAppContext
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 远程搜图缩略图的本地落盘缓存：把远程 URL 下载为本地文件，供只认本地路径的
 * [io.github.mangi.eta.ui.components.ChatImagePreviewer] 解码使用。
 * 取数复用 [ChatRemoteImageLoader.fetchPreviewBytes]（代理准入 / Referer 按 host /
 * UA 无条件 / directPublicClient + 公网 DNS 过滤，同一条 SSRF 防护链），不重写网络层。
 */
internal object RemoteImageStore {
    /** 单文件上限与预览一致（2MB），超限放弃。 */
    internal const val MAX_BYTES: Int = 2 * 1024 * 1024

    private const val DIR_NAME = "remote-images"

    /** 清理节流窗口：一次大图打开会连落 24 张，没必要每张都扫一遍目录。 */
    private const val CLEANUP_INTERVAL_MS = 5L * 60 * 1000

    @Volatile
    private var lastCleanupAt = 0L

    /** URL → 缓存文件名：hashCode 十六进制 + `.img`（内容判定按字节嗅探，不依赖扩展名）。 */
    internal fun fileNameFor(rawUrl: String): String =
        "${Integer.toHexString(rawUrl.hashCode())}.img"

    /** 命中判定：文件存在且非空才算命中（半截写入不命中，允许重下）；返回绝对路径。 */
    internal fun cachedPathOrNull(dir: File, rawUrl: String): String? {
        val target = File(dir, fileNameFor(rawUrl))
        return target.absolutePath.takeIf { target.isFile && target.length() > 0L }
    }

    /** 落盘（幂等）：空字节/超限拒绝；已命中不覆盖；临时文件 + rename 原子写，失败返回 null。 */
    internal fun writeIfAbsent(dir: File, rawUrl: String, bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        cachedPathOrNull(dir, rawUrl)?.let { return it }
        val target = File(dir, fileNameFor(rawUrl))
        val tmp = File(dir, "${target.name}.tmp")
        val wrote = runCatching {
            tmp.writeBytes(bytes)
            tmp.renameTo(target) || (target.isFile && target.length() > 0L)
        }.getOrDefault(false)
        runCatching { tmp.delete() }
        return if (wrote) target.absolutePath.takeIf { target.isFile && target.length() > 0L } else null
    }

    /**
     * 确保 [rawUrl] 的图已落成本地文件并返回绝对路径；下载失败、超限或拿不到
     * Application Context 时返回 null，调用方据此退回跳原页。
     */
    /**
     * 缓存清理：与 `ImageDisplayStore` 同一套策略（30 天过期 + 总量上限，超限删到 80%）。
     *
     * 此前只写不删，点开大图越多、`remote-images/` 越大且永不回收。清理只删本地副本，
     * 原图 URL 仍在搜索结果里，下次查看会按未命中重新下载（[cachedPathOrNull] 的判定）。
     */
    fun cleanup(
        context: android.content.Context,
        maxAgeDays: Int = 30,
        maxTotalBytes: Long = 200L * 1024 * 1024,
        targetRatio: Double = 0.8,
    ): Int = runCatching {
        val dir = File(context.filesDir, DIR_NAME)
        val files = dir.listFiles()?.filter { it.isFile } ?: return@runCatching 0
        val doomed = ImageDisplayStore.selectForCleanup(
            files = files,
            now = System.currentTimeMillis(),
            maxAgeDays = maxAgeDays,
            maxTotalBytes = maxTotalBytes,
            targetRatio = targetRatio,
        )
        doomed.count { it.delete() }
    }.getOrDefault(0)

    suspend fun ensureLocalFile(rawUrl: String): String? {
        if (rawUrl.isBlank()) return null
        return withContext(Dispatchers.IO) {
            val context = AgentAppContext.resolve() ?: return@withContext null
            val dir = File(context.filesDir, DIR_NAME)
            cachedPathOrNull(dir, rawUrl)?.let { return@withContext it }
            val bytes = ChatRemoteImageLoader.fetchBytesForStore(rawUrl, MAX_BYTES)
                ?: return@withContext null
            val written = writeIfAbsent(dir, rawUrl, bytes)
            // 落盘后顺手清理，但**节流**：一次打开大图会连落 24 张，若每张都扫一遍目录
            // （listFiles + 逐文件 stat）等于白跑 24 次。5 分钟内只做一次足够。
            if (written != null) {
                val now = System.currentTimeMillis()
                if (now - lastCleanupAt > CLEANUP_INTERVAL_MS) {
                    lastCleanupAt = now
                    runCatching { cleanup(context) }
                }
            }
            written
        }
    }
}
