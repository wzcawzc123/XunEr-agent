package io.github.mangi.eta.agent.tool.chat

import android.content.Context
import android.net.Uri
import io.github.mangi.eta.agent.device.BoundedFileCopy
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.agent.media.ImageDisplayStore
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import org.json.JSONArray
import org.json.JSONObject

/** 读取用户已明确指定的单张图片，流式采样并按当前渠道预算编码后作为临时视觉附件交给模型。 */
internal class AgentImageTools(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val imageBudgetProvider: () -> ModelImageBudget = { ModelImageBudget.DEFAULT },
) {
    fun readImage(args: JSONObject, requestText: String = ""): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        // 是否在对话中展示给用户：调试/中间工作图不生成展示卡片（默认 false），
        // 只有最终结果图或用户要看的图才置 true（5.10.1 按用户需求收敛发图频率）。
        // 意图兜底：模型忘了传时，用户明确说「给我看」仍然发出去。
        val showToUser = args.optBoolean("show_to_user", false) || wantsImage(requestText)
        return when (val outcome = readOne(source, imageBudgetProvider())) {
            is ReadOutcome.Success -> successResult(outcome.source, outcome.image, showToUser)
            is ReadOutcome.Failure -> sensitive(error(outcome.code, outcome.message))
        }
    }

    /**
     * 一次读取多张图片（read_image 的批量版）：成功的全部作为视觉附件交给模型，
     * show_to_user=true 时在对话里合成**一个**可翻页的牌堆卡片，payload.images 顺序与 paths 一致。
     *
     * 预算闸门：累计编码字节超过单请求图片预算（budget.maxEncodedBytes）即截断，
     * 被截断的图片在 content 里明示「已省略 N 张」并逐张列出路径，不静默丢；
     * 部分失败时成功的照常返回，失败逐张注明路径与原因。
     */
    fun readImages(args: JSONObject, requestText: String = ""): AgentModelClient.ToolResult {
        val paths = args.optJSONArray("paths")
        if (paths == null || paths.length() == 0) {
            return sensitive(error("INVALID_ARGUMENT", "paths 必须是 1~$MAX_BATCH_IMAGES 项的字符串数组"))
        }
        if (paths.length() > MAX_BATCH_IMAGES) {
            return sensitive(error("INVALID_ARGUMENT", "paths 一次最多 $MAX_BATCH_IMAGES 项"))
        }
        val showToUser = args.optBoolean("show_to_user", false) || wantsImage(requestText)
        val budget = imageBudgetProvider()
        val images = mutableListOf<AgentModelClient.ModelImage>()
        val failures = JSONArray()
        val omitted = JSONArray()
        var cumulativeBytes = 0L
        var budgetExhausted = false
        for (index in 0 until paths.length()) {
            val source = paths.optString(index).removePrefix("file://")
            if (budgetExhausted) {
                omitted.put(source)
                continue
            }
            when (val outcome = readOne(source, budget)) {
                is ReadOutcome.Failure -> failures.put(
                    JSONObject()
                        .put("path", outcome.source)
                        .put("code", outcome.code)
                        .put("message", outcome.message),
                )
                is ReadOutcome.Success -> {
                    if (cumulativeBytes + outcome.image.bytes > budget.maxEncodedBytes) {
                        // 本张起截断（含本张）：连同未读的剩余路径一起计入省略并逐张列出，不静默丢。
                        budgetExhausted = true
                        omitted.put(outcome.source)
                        continue
                    }
                    cumulativeBytes += outcome.image.bytes
                    images += outcome.image
                }
            }
        }

        val content = JSONObject()
            .put("ok", images.isNotEmpty())
            .put("tool", "read_images")
            .put("count", images.size)
            .put("requested", paths.length())
            .put("show_to_user", showToUser)
            .put("image_attached", images.isNotEmpty())
        if (failures.length() > 0) content.put("failures", failures)
        if (omitted.length() > 0) {
            content.put("omitted", omitted)
            content.put("note", "已省略 ${omitted.length()} 张（超出单请求图片预算）")
        }
        if (images.isEmpty() && failures.length() > 0) {
            content.put("code", "IMAGE_ALL_FAILED")
            content.put("message", "全部 ${failures.length()} 张图片读取失败，原因见 failures")
        }
        return sensitive(
            content = content.toString(),
            images = images,
            // 与 read_image 同一语义：只有用户要看的图才发卡片，多张合成一个牌堆（5.11.0）。
            command = if (showToUser) imageDisplayPayload(images) else null,
        )
    }

    private fun successResult(
        source: String,
        image: AgentModelClient.ModelImage,
        showToUser: Boolean,
    ): AgentModelClient.ToolResult = sensitive(
        content = JSONObject()
            .put("ok", true)
            .put("tool", "read_image")
            .put("path", source)
            .put("image_attached", true)
            .put("show_to_user", showToUser)
            .toString(),
        images = listOf(image),
        // 展示负载只在用户可见时生成：command 驱动聊天里的图片卡片，
        // 工作图（show_to_user=false）不发卡片，避免每张中间图都刷屏（5.10.1）。
        command = if (showToUser) imageDisplayPayload(image) else null,
    )

    /** 单张读取/解码链的结果：read_image 与 read_images 共用 [readOne]，行为保持一致。 */
    private sealed interface ReadOutcome {
        data class Success(
            val source: String,
            val image: AgentModelClient.ModelImage,
        ) : ReadOutcome

        data class Failure(
            val source: String,
            val code: String,
            val message: String,
        ) : ReadOutcome
    }

    /** 单张读取链（路径校验 → 直读/暂存 → 解码），原 read_image 的完整链路，批量读取逐张复用。 */
    private fun readOne(rawSource: String, budget: ModelImageBudget): ReadOutcome {
        val source = rawSource.removePrefix("file://")
        val sourceKind = when {
            source.startsWith("content://") -> ImageSourceKind.ContentUri
            source.startsWith("/") && !source.contains('\u0000') -> ImageSourceKind.File
            else -> return ReadOutcome.Failure(
                source,
                "IMAGE_PATH_DENIED",
                "图片路径必须是绝对路径、file URI 或已授权的 content URI",
            )
        }

        // 应用可直接读取的本地图片零拷贝流式解码，不落地额外副本、不设原图体积上限。
        if (sourceKind == ImageSourceKind.File) {
            val directFile = File(source)
            if (directFile.isFile && directFile.canRead()) {
                val image = AgentImageCodec.fromToolFile(
                    file = directFile,
                    source = "tool_read_image",
                    budget = budget,
                ) ?: return ReadOutcome.Failure(source, "IMAGE_UNSUPPORTED", "文件不是可识别的图片")
                return ReadOutcome.Success(source, image)
            }
        }

        val cacheDir = imageCacheDirectory()
        val temporaryFile = runCatching {
            File.createTempFile("eta-read-image-", ".img", cacheDir)
        }.getOrElse {
            return ReadOutcome.Failure(source, "IMAGE_TEMPORARY_FILE_FAILED", "无法创建图片临时文件")
        }
        return try {
            val staged = copyAsApp(source, sourceKind, temporaryFile, cacheDir)
            if (!staged) {
                if (!rootAvailable()) {
                    return ReadOutcome.Failure(
                        source,
                        "IMAGE_ACCESS_DENIED",
                        "Eta 无法读取此图片；请先通过文件选择器导入或授予读取权限",
                    )
                }
                val copyAllowance = BoundedFileCopy.availableWriteAllowance(cacheDir)
                if (copyAllowance != null && copyAllowance <= 0L) {
                    return ReadOutcome.Failure(source, "IMAGE_INSUFFICIENT_STORAGE", "设备可用存储空间不足，无法暂存图片")
                }
                val copyResult = root.execute(
                    imageCopyCommand(source, sourceKind, temporaryFile, shellComparableAllowance(copyAllowance)),
                    timeoutMillis = READ_TIMEOUT_MS,
                    maxOutputBytes = 8 * 1024,
                )
                if (!copyResult.ok) {
                    val (code, message) = copyFailure(copyResult, cacheDir)
                    return ReadOutcome.Failure(source, code, message)
                }
            }
            val image = AgentImageCodec.fromToolFile(
                file = temporaryFile,
                source = "tool_read_image",
                budget = budget,
            ) ?: return ReadOutcome.Failure(source, "IMAGE_UNSUPPORTED", "文件不是可识别的图片")
            ReadOutcome.Success(source, image)
        } catch (_: BoundedFileCopy.InsufficientStorageException) {
            ReadOutcome.Failure(source, "IMAGE_INSUFFICIENT_STORAGE", "设备可用存储空间不足，无法暂存图片")
        } finally {
            temporaryFile.delete()
        }
    }

    /**
     * 把读到的图片落盘并生成展示负载（单图重载）。
     * 落盘失败时**不阻断模型读图**（image 仍作为视觉附件交给模型），只是聊天里少一张展示卡片。
     */
    private fun imageDisplayPayload(image: AgentModelClient.ModelImage): String? =
        imageDisplayPayload(source = "read_image", images = listOf(image))

    /** 多图重载（read_images）：payload.images 顺序与读取顺序（paths）一致。 */
    private fun imageDisplayPayload(images: List<AgentModelClient.ModelImage>): String? =
        imageDisplayPayload(source = "read_images", images = images)

    private fun imageDisplayPayload(
        source: String,
        images: List<AgentModelClient.ModelImage>,
    ): String? {
        val items = images.mapNotNull { image ->
            val persistedPath = ImageDisplayStore.save(context, image) ?: return@mapNotNull null
            ImageDisplayPayload.Item(
                // 文件名由 save() 用 UUID 生成，唯一且可读；比 hashCode 抗碰撞。
                id = File(persistedPath).name,
                filePath = persistedPath,
                mimeType = image.mimeType,
                width = image.width ?: 0,
                height = image.height ?: 0,
            )
        }
        if (items.isEmpty()) return null
        return ImageDisplayPayload(source = source, images = items).encode()
    }

    private fun copyAsApp(
        source: String,
        sourceKind: ImageSourceKind,
        destination: File,
        cacheDir: File,
    ): Boolean = try {
        val input = when (sourceKind) {
            ImageSourceKind.File -> File(source).takeIf { it.isFile && it.canRead() }?.inputStream()
            ImageSourceKind.ContentUri -> context.contentResolver.openInputStream(Uri.parse(source))
        }
        if (input == null) {
            false
        } else {
            val declaredBytes = if (sourceKind == ImageSourceKind.File) File(source).length() else -1L
            input.use { sourceStream ->
                destination.outputStream().use { target ->
                    BoundedFileCopy.copyWithStorageReserve(
                        input = sourceStream,
                        output = target,
                        targetDirectory = cacheDir,
                        declaredBytes = declaredBytes,
                    )
                }
            }
            true
        }
    } catch (storage: BoundedFileCopy.InsufficientStorageException) {
        throw storage
    } catch (interrupted: InterruptedIOException) {
        throw interrupted
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun imageCopyCommand(
        source: String,
        sourceKind: ImageSourceKind,
        destination: File,
        maxCopyBytes: Long?,
    ): String = when (sourceKind) {
        ImageSourceKind.File -> buildString {
            append("[ -f ").append(shellQuote(source)).append(" ] || exit 21; ")
            if (maxCopyBytes != null) {
                // stat 查询失败必须与「文件超限」区分：以前 `[ "$(stat ...)" -le N ]` 在
                // stat 输出为空时同样落到 exit 22，把查询失败误报成「存储空间不足」（5.10.1）。
                append("sz=$(stat -c %s ").append(shellQuote(source)).append(" 2>/dev/null); ")
                append("[ -n \"\$sz\" ] || exit 23; ")
                append("[ \"\$sz\" -le ").append(maxCopyBytes).append(" ] || exit 22; ")
            }
            append("cp ").append(shellQuote(source)).append(' ')
                .append(shellQuote(destination.absolutePath)).append(" || exit 23")
        }
        ImageSourceKind.ContentUri -> if (maxCopyBytes != null) {
            "content read --uri ${shellQuote(source)} 2>/dev/null | " +
                "head -c ${maxCopyBytes + 1L} > ${shellQuote(destination.absolutePath)} && " +
                "sz=$(stat -c %s ${shellQuote(destination.absolutePath)} 2>/dev/null); " +
                "([ -n \"\$sz\" ] && [ \"\$sz\" -le $maxCopyBytes ]) || exit 22)"
        } else {
            "content read --uri ${shellQuote(source)} 2>/dev/null > ${shellQuote(destination.absolutePath)} || exit 23"
        }
    }

    private fun imageCacheDirectory(): File =
        context.externalCacheDir
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?: context.cacheDir

    private fun copyFailure(result: BoundedRootCommandExecutor.Result, cacheDir: File): Pair<String, String> = when (result.exitCode) {
        21 -> "IMAGE_SOURCE_UNAVAILABLE" to "图片源文件不存在或当前不可读"
        22 -> {
            // 不再说「存储空间不足」——本分支真实语义是「暂存预检未通过」，
            // 可能是文件超出暂存额度，也可能是额度读数异常；落数值日志供秒定位（5.10.1）。
            val allowance = BoundedFileCopy.availableWriteAllowance(cacheDir)
            AndroidAgentLogger.warn(
                "read_image stage pre-check rejected: allowance=${allowance ?: -1} dir=${cacheDir.absolutePath} exit=${result.exitCode}",
            )
            "IMAGE_STAGE_REJECTED" to "图片暂存预检未通过（超出暂存额度或额度读数异常），已记录数值；可先把图片移到 Eta 可写目录再读"
        }
        23 -> "IMAGE_STAGE_FAILED" to "Root 无法将图片复制到 Eta 临时缓存"
        else -> "IMAGE_UNAVAILABLE" to "图片读取失败"
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(
        content: String,
        images: List<AgentModelClient.ModelImage> = emptyList(),
        command: String? = null,
    ) = AgentModelClient.ToolResult(content = content, images = images, sensitive = true, command = command)

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private enum class ImageSourceKind {
        File,
        ContentUri,
    }

    /**
     * 意图兜底：用户明确说「给我看／发我」时，即使模型漏传 show_to_user=true 也发出去。
     * 只做加法不做减法——模型显式传 true 不受影响；传 false 但用户要图时以用户为准。
     */
    private fun wantsImage(text: String): Boolean =
        text.isNotBlank() && IMAGE_REQUEST.containsMatchIn(text)

    private companion object {
        /** 用户明确要图的措辞（意图兜底用，宁可窄一点也不要误判）。 */
        val IMAGE_REQUEST = Regex("给我看|发给我|发我|展示给|让我看看|把图发|给我发|看下这张|看看这张")

        const val READ_TIMEOUT_MS = 15_000L
        const val MAX_BATCH_IMAGES = 6
    }
}

/**
 * 把暂存额度钳到 shell 可安全比较的范围。
 *
 * `/system/bin/sh`（mksh）内建 `[` 的整数比较按 32 位截断：空闲 84 GB 时
 * `84862992384` 被算成 `-1036353536`，`[ "$sz" -le 84862992384 ]` 恒假，
 * 于是 `|| exit 22` 把「额度充足」误报成「暂存预检未通过」（真机实证，5.11.0）。
 *
 * 暂存上限本就远小于 2 GB（单图预算 2 MB / 渠道上限 3.67 MB），钳到 int32 上限
 * 不改变任何实际保护强度；只在额度异常巨大时消除溢出假阴性。
 */
internal fun shellComparableAllowance(allowance: Long?): Long? =
    allowance?.coerceAtMost(Int.MAX_VALUE.toLong())
