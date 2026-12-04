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

    /** 判断一个路径是否落在本 Store 管理目录内，避免误删外部文件。 */
    fun isManagedFile(context: Context, path: String): Boolean = runCatching {
        val canonical = File(path).canonicalFile
        canonical.isFile && canonical.path.startsWith(storageDir(context).canonicalPath)
    }.getOrDefault(false)

    fun delete(context: Context, path: String): Boolean = runCatching {
        if (!isManagedFile(context, path)) return false
        File(path).delete()
    }.getOrDefault(false)

    private fun extensionFor(mimeType: String): String = when (mimeType) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/bmp" -> "bmp"
        else -> "png"
    }
}
