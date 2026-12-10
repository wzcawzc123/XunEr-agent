package io.github.mangi.eta.agent.media

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.File
import java.util.UUID

/**
 * 工具图片的持久化存储。与 `GeneratedImageStore` 同一思路：落盘到应用私有目录、返回稳定路径，
 * 供 `ImageDisplayPayload` 引用。
 *
 * 为什么不存原路径、不存 base64：
 *  - 原路径可能随时失效（用户删了、临时目录清理了），必须复制；
 *  - base64 塞进 `ToolActivityMessageUi.command` → DB content 列会膨胀，一次图几 MB。
 *
 * 一期只做「落盘 + 取路径」，会话删除时的联动清理留到三期。
 */
internal object ImageDisplayStore {
    private const val DIR_NAME = "image_display"

    fun storageDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    /**
     * 把已解码的工具图片写入持久目录，返回绝对路径。写入失败返回 null（调用方应降级为不展示）。
     *
     * 图片数据在 `reference`（data URL）里，`bytes` 只是字节数。
     */
    fun save(context: Context, image: AgentModelClient.ModelImage): String? = runCatching {
        val dataUrl = image.reference
        val bytes = decodeDataUrl(dataUrl) ?: return null
        if (bytes.isEmpty()) return null
        val dir = storageDir(context)
        val id = UUID.randomUUID().toString()
        val ext = extensionFor(image.mimeType)
        val target = File(dir, "$id.$ext")
        target.writeBytes(bytes)
        // 落盘后顺手清理孤儿（只 stat 不读内容，成本可控；read_image 不频繁）。
        cleanup(context)
        target.absolutePath
    }.getOrNull()

    private fun decodeDataUrl(dataUrl: String): ByteArray? {
        val trimmed = dataUrl.trim()
        if (!trimmed.startsWith("data:")) return null
        val comma = trimmed.indexOf(',')
        if (comma < 0) return null
        val meta = trimmed.substring(5, comma)
        val payload = trimmed.substring(comma + 1)
        return runCatching {
            if (meta.endsWith(";base64")) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                payload.toByteArray(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /**
     * 规范化路径是否落在 [dirCanonicalPath] 之内（**纯函数，便于测试**）。
     *
     * 比较时补上分隔符：只写 `startsWith(dir)` 会把 `image_display_evil/` 这类
     * 同前缀的兄弟目录误判成"在管理目录内"。
     */
    internal fun isPathInside(canonicalPath: String, dirCanonicalPath: String): Boolean {
        val dir = dirCanonicalPath.trimEnd(File.separatorChar)
        if (dir.isEmpty()) return false
        return canonicalPath == dir || canonicalPath.startsWith(dir + File.separator)
    }

    /**
     * 路径是否落在本 Store 管理目录内。**不要求文件存在**——被清理掉的过期图片
     * 仍要由卡片显示「已过期」占位，所以这里只判归属、不判存在。
     *
     * 卡片渲染前的闸门用它：只有本应用自己落盘的路径才允许被渲染、保存、分享。
     * 用 [File.canonicalFile] 归一，符号链接指向外部的会被判为外部路径。
     */
    fun isManagedPath(context: Context, path: String): Boolean = runCatching {
        isPathInside(File(path).canonicalFile.path, storageDir(context).canonicalPath)
    }.getOrDefault(false)

    /** 判断一个路径是否落在本 Store 管理目录内且确实存在，避免误删外部文件。 */
    fun isManagedFile(context: Context, path: String): Boolean = runCatching {
        val canonical = File(path).canonicalFile
        canonical.isFile && isPathInside(canonical.path, storageDir(context).canonicalPath)
    }.getOrDefault(false)

    fun delete(context: Context, path: String): Boolean = runCatching {
        if (!isManagedFile(context, path)) return false
        File(path).delete()
    }.getOrDefault(false)

    /**
     * 孤儿图片清理。**不依赖会话删除钩子**——会话删除、消息删除、异常中断都可能留下
     * 没人引用的图片，钩子只能覆盖正常删除路径。这里按「年龄 + 总量」兜底：
     *  1. 超过 [maxAgeDays] 天的文件一律删除（用户不会翻一个月前的工具图片）；
     *  2. 总量超 [maxTotalBytes] 时，从最旧开始删到降到 [targetRatio] 目标。
     *
     * 只 stat 不读内容，成本低，可在每次落盘后调用。
     */
    fun cleanup(
        context: Context,
        maxAgeDays: Int = 30,
        maxTotalBytes: Long = 200L * 1024 * 1024,
        targetRatio: Double = 0.8,
    ): Int = runCatching {
        val dir = storageDir(context)
        val files = dir.listFiles()?.filter { it.isFile } ?: return@runCatching 0
        val doomed = selectForCleanup(
            files = files,
            now = System.currentTimeMillis(),
            maxAgeDays = maxAgeDays,
            maxTotalBytes = maxTotalBytes,
            targetRatio = targetRatio,
        )
        doomed.count { it.delete() }
    }.getOrDefault(0)

    /**
     * 选出应清理的文件（**纯函数，便于测试**）。返回「先过期、后超量」的删除候选。
     * 调用方负责实际删除；这里只做决策，不碰文件系统。
     */
    internal fun selectForCleanup(
        files: List<File>,
        now: Long,
        maxAgeDays: Int,
        maxTotalBytes: Long,
        targetRatio: Double,
    ): List<File> {
        val maxAgeMs = maxAgeDays.toLong() * 24 * 60 * 60 * 1000
        // 1) 过期：按年龄
        val expired = files.filter { now - it.lastModified() > maxAgeMs }
        val expiredSet = expired.toSet()
        val survivors = files.filterNot { it in expiredSet }.sortedBy { it.lastModified() }

        // 2) 超量：从最旧开始删，降到 targetRatio 目标
        val overLimit = mutableListOf<File>()
        var total = survivors.sumOf { it.length() }
        if (total > maxTotalBytes) {
            val target = (maxTotalBytes * targetRatio).toLong()
            for (file in survivors) {
                if (total <= target) break
                total -= file.length()
                overLimit.add(file)
            }
        }
        return expired + overLimit
    }

    private fun extensionFor(mimeType: String): String = when (mimeType) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/bmp" -> "bmp"
        else -> "png"
    }
}
