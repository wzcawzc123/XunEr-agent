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
    fun readImage(args: JSONObject): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        // 展示位置由模型显式声明（result = 给用户看的结果图，debug = 自己检查的工作图）。
        // 这里**不做**基于用户措辞的意图兜底：5.12.1 的关键词兜底在真实对话里被证明会误触发
        // （用户话里恰好出现「给我看」就把调试帧当成结果图发出去）。漏传一律按 debug 保守处理，
        // 并在回执里明确告知模型，由模型自己补一次调用。
        val request = requestedVisibility(args)
        return when (val outcome = readOne(source, imageBudgetProvider())) {
            is ReadOutcome.Success -> successResult(outcome.source, outcome.image, request)
            is ReadOutcome.Failure -> sensitive(error(outcome.code, outcome.message))
        }
    }

    /**
     * 一次读取多张图片（read_image 的批量版）：成功的全部作为视觉附件交给模型，
     * visibility=result 时在对话里合成**一个**可翻页的牌堆卡片，payload.images 顺序与 paths 一致。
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
        val request = requestedVisibility(args)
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
            .put("visibility", request.visibilityCode)
            .put("image_attached", images.isNotEmpty())
        // 不能复用 note 键：省略提示（omitted）也用 note，会互相覆盖。
        if (request.defaulted) {
            content.put("visibility_defaulted", true)
            content.put("visibility_hint", VISIBILITY_DEFAULTED_HINT)
        }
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
            // 结果图与调试图**都**生成展示负载（5.13.0）：位置由 payload.visibility 决定，
            // 结果的 UI 投影决定外露成卡片还是折叠进工作过程。这样调试图展开后仍是真图，
            // 且两者共用同一份缓存（files/image_display），不重复落盘、不重复下载。
            command = imageDisplayPayload(images, request.visibilityCode),
        )
    }

    private fun successResult(
        source: String,
        image: AgentModelClient.ModelImage,
        request: VisibilityRequest,
    ): AgentModelClient.ToolResult {
        val content = JSONObject()
            .put("ok", true)
            .put("tool", "read_image")
            .put("path", source)
            .put("image_attached", true)
            .put("visibility", request.visibilityCode)
        if (request.defaulted) {
            content.put("visibility_defaulted", true)
            content.put("visibility_hint", VISIBILITY_DEFAULTED_HINT)
        }
        return sensitive(
            content = content.toString(),
            images = listOf(image),
            // 与 read_images 同一语义：负载恒生成，外露与否交给 UI 投影按 visibility 判定。
            command = imageDisplayPayload(image, request.visibilityCode),
        )
    }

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
     * 落盘失败时**不阻断模型读图**（image 仍作为视觉附件交给模型），
     * 只是界面里少一处可看的图（结果卡片 / 工作过程缩略图）。
     */
    private fun imageDisplayPayload(image: AgentModelClient.ModelImage, visibility: String): String? =
        imageDisplayPayload(source = "read_image", images = listOf(image), visibility = visibility)

    /** 多图重载（read_images）：payload.images 顺序与读取顺序（paths）一致。 */
    private fun imageDisplayPayload(images: List<AgentModelClient.ModelImage>, visibility: String): String? =
        imageDisplayPayload(source = "read_images", images = images, visibility = visibility)

    private fun imageDisplayPayload(
        source: String,
        images: List<AgentModelClient.ModelImage>,
        visibility: String,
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
        return ImageDisplayPayload(source = source, images = items, visibility = visibility).encode()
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
     * 模型声明的展示位置。**只认参数，不猜意图**：
     * 显式 result → 结果卡片；显式 debug → 工作过程；缺失、空串、大小写不同、未知值
     * → 一律 debug（[VisibilityRequest.defaulted] 标记，由回执提示模型补一次调用）。
     *
     * 之前那种「用户措辞命中关键词就强行发图」的兜底已删除：它在真实对话里会把
     * 一句恰好含「给我看」的普通叙述变成一次刷屏，且模型永远不知道自己被覆盖了。
     */
    private fun requestedVisibility(args: JSONObject): VisibilityRequest =
        when (args.optString("visibility").trim().lowercase()) {
            ImageDisplayPayload.VISIBILITY_RESULT -> VisibilityRequest(
                visibilityCode = ImageDisplayPayload.VISIBILITY_RESULT,
                defaulted = false,
            )
            ImageDisplayPayload.VISIBILITY_DEBUG -> VisibilityRequest(
                visibilityCode = ImageDisplayPayload.VISIBILITY_DEBUG,
                defaulted = false,
            )
            else -> VisibilityRequest(
                visibilityCode = ImageDisplayPayload.VISIBILITY_DEBUG,
                defaulted = true,
            )
        }

    /** 一次调用的展示位置声明；[defaulted] 表示模型没给合法值、走了保守默认。 */
    private data class VisibilityRequest(
        val visibilityCode: String,
        val defaulted: Boolean,
    )

    private companion object {
        const val READ_TIMEOUT_MS = 15_000L
        const val MAX_BATCH_IMAGES = 6

        /** 漏传 visibility 时回执里给模型的话：说清后果与纠正方式，而不是含糊报错。 */
        const val VISIBILITY_DEFAULTED_HINT =
            "未收到合法的 visibility 参数，本次按 debug 处理（图会折叠进工作过程，用户需展开才能看到）。" +
                "若这是要给用户看的结果图，请用 visibility=\"result\" 重新调用一次。"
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
