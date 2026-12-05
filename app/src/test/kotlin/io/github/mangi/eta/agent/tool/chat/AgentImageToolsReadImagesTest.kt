package io.github.mangi.eta.agent.tool.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.FileOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 锁死 read_images 批量读图工具的三条核心契约：
 *  1. 多图 payload 顺序与 paths 一致；visibility=result 发一张含全部图的牌堆，debug 也生成负载（供工作过程展开看真图）；
 *  2. 预算闸门：累计字节超单请求图片预算时截断，content 明示「已省略 N 张」，不静默丢；
 *  3. 部分失败：成功的照常返回，失败逐张注明原因。
 *
 * 参考 AgentParallelToolImageTest 的批次断言写法；真实走 AgentImageCodec 解码链
 * （Robolectric NATIVE 图形模式，同 AgentImageCodecTest）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AgentImageToolsReadImagesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val files = mutableListOf<File>()
    private lateinit var rootExecutor: BoundedRootCommandExecutor

    private fun tools(
        budget: ModelImageBudget = ModelImageBudget.DEFAULT,
        rootAvailable: Boolean = false,
    ): AgentImageTools {
        rootExecutor = BoundedRootCommandExecutor(AndroidAgentLogger) { rootAvailable }
        return AgentImageTools(
            context = context,
            root = rootExecutor,
            rootAvailable = { rootAvailable },
            imageBudgetProvider = { budget },
        )
    }

    @Before
    fun setUp() {
        files.clear()
    }

    @After
    fun tearDown() {
        if (::rootExecutor.isInitialized) rootExecutor.close()
        files.forEach { it.delete() }
    }

    private fun writeJpeg(width: Int, height: Int, name: String): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(32, 92, 180)
                strokeWidth = 7f
            }
            val step = (minOf(width, height) / 12).coerceAtLeast(8)
            for (offset in 0 until maxOf(width, height) step step) {
                canvas.drawLine(0f, offset.toFloat(), width.toFloat(), (offset / 2).toFloat(), paint)
                canvas.drawLine(offset.toFloat(), 0f, (offset / 2).toFloat(), height.toFloat(), paint)
            }
        }
        val file = File(context.cacheDir, "$name-${System.nanoTime()}.jpg")
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output)
        }
        bitmap.recycle()
        files += file
        return file
    }

    private fun pathsArray(vararg paths: String): JSONObject =
        JSONObject().put("paths", JSONArray().also { array -> paths.forEach { array.put(it) } })

    @Test
    fun multiImagePayloadKeepsPathsWithOrderAndOneDeckCommand() {
        val first = writeJpeg(640, 480, "first")
        val second = writeJpeg(320, 240, "second")
        val third = writeJpeg(800, 600, "third")
        val args = pathsArray(first.absolutePath, second.absolutePath, third.absolutePath)
            .put("visibility", "result")

        val result = tools().readImages(args)

        val content = JSONObject(result.content)
        assertTrue(content.getBoolean("ok"))
        assertEquals("read_images", content.getString("tool"))
        assertEquals(3, content.getInt("count"))
        assertEquals(3, result.images.size)
        // payload 顺序与 paths 一致：单条 command 携带全部图（一个可翻页牌堆）。
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals(3, payload?.images?.size)
        assertEquals(listOf(640, 320, 800), payload?.images?.map { it.width })
        assertEquals("read_images", payload?.source)
    }

    @Test
    fun missingVisibilityFallsBackToDebugButStillBuildsPayload() {
        val first = writeJpeg(640, 480, "plain1")
        val second = writeJpeg(320, 240, "plain2")
        val args = pathsArray(first.absolutePath, second.absolutePath)

        val result = tools().readImages(args)

        // 5.13.0：漏传 visibility 一律按 debug 保守处理——不再用关键词兜底猜用户意图
        // （5.12.1 的关键词兜底在真实对话里会误触发）。图不丢：负载照常生成，
        // 折叠进工作过程后展开即可看到真图。
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals("debug", payload?.visibility)
        assertEquals(2, payload?.images?.size)
        assertEquals(2, result.images.size)
        val content = JSONObject(result.content)
        assertEquals("debug", content.getString("visibility"))
        assertTrue("必须告知模型走了默认值", content.getBoolean("visibility_defaulted"))
        assertTrue(content.getString("visibility_hint").contains("result"))
    }

    @Test
    fun debugVisibilityKeepsFullPayloadForWorkProcessThumbnails() {
        val first = writeJpeg(640, 480, "debug1")
        val second = writeJpeg(320, 240, "debug2")
        val args = pathsArray(first.absolutePath, second.absolutePath)
            .put("visibility", "debug")

        val result = tools().readImages(args)

        // debug 与 result 走同一条缓存落盘链路（files/image_display），
        // 所以展开工作过程时是真图，不是占位。
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals("debug", payload?.visibility)
        assertEquals(listOf(640, 320), payload?.images?.map { it.width })
        assertEquals(2, result.images.size)
        val content = JSONObject(result.content)
        assertEquals("debug", content.getString("visibility"))
        assertFalse("显式传值时不得标记为默认", content.has("visibility_defaulted"))
    }

    @Test
    fun resultVisibilityMarksPayloadForDeckCard() {
        val first = writeJpeg(640, 480, "show1")
        val second = writeJpeg(320, 240, "show2")
        val args = pathsArray(first.absolutePath, second.absolutePath)
            .put("visibility", "result")

        val result = tools().readImages(args)

        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals("result", payload?.visibility)
        assertEquals(2, payload?.images?.size)
        assertEquals(2, result.images.size)
        assertEquals("result", JSONObject(result.content).getString("visibility"))
    }

    @Test
    fun invalidVisibilityValueIsTreatedAsUnspecified() {
        val first = writeJpeg(640, 480, "bad1")
        val args = pathsArray(first.absolutePath)
            .put("visibility", "RESULT")  // 大小写不同：按规范化后匹配，仍接受

        val accepted = tools().readImages(args)
        assertEquals("result", ImageDisplayPayload.decode(accepted.command)?.visibility)

        val bogus = pathsArray(first.absolutePath).put("visibility", "preview")
        val fallback = tools().readImages(bogus)
        assertEquals("debug", ImageDisplayPayload.decode(fallback.command)?.visibility)
        assertTrue(JSONObject(fallback.content).getBoolean("visibility_defaulted"))
    }

    @Test
    fun budgetGateTruncatesWithExplicitOmittedNote() {
        // 先用默认预算测出三张图各自的编码字节，再把预算定为前两张之和：
        // 第 3 张触发累计超预算被截断，content 必须明示省略张数与路径，不得静默丢。
        val first = writeJpeg(1_600, 1_200, "budget1")
        val second = writeJpeg(1_600, 1_200, "budget2")
        val third = writeJpeg(1_600, 1_200, "budget3")
        val probe = tools().readImages(pathsArray(first.absolutePath, second.absolutePath, third.absolutePath))
        val bytes = probe.images.map { it.bytes }
        assertTrue("测试图片必须实际编码出字节", bytes.all { it > 0 })
        val tightBudget = ModelImageBudget(maxEncodedBytes = bytes[0] + bytes[1])

        val args = pathsArray(first.absolutePath, second.absolutePath, third.absolutePath)
            .put("visibility", "result")
        val result = tools(budget = tightBudget).readImages(args)

        val content = JSONObject(result.content)
        assertTrue(content.getBoolean("ok"))
        assertEquals(2, content.getInt("count"))
        assertEquals(2, result.images.size)
        assertTrue("截断必须明示省略", content.getString("note").contains("已省略 1 张"))
        val omitted = content.getJSONArray("omitted")
        assertEquals(1, omitted.length())
        assertEquals(third.absolutePath, omitted.getString(0))
        // 前两张不受影响，payload 仍按 paths 顺序。
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals(2, payload?.images?.size)
        assertEquals(listOf(1_600, 1_600), payload?.images?.map { it.width })
    }

    @Test
    fun partialFailureKeepsGoodImagesAndReportsFailureReasons() {
        val good = writeJpeg(640, 480, "good")
        val missing = File(context.cacheDir, "definitely-missing-${System.nanoTime()}.jpg")
        val notAnImage = File(context.cacheDir, "not-image-${System.nanoTime()}.txt").also {
            it.writeText("plain text, not an image")
            files += it
        }
        val args = pathsArray(good.absolutePath, missing.absolutePath, notAnImage.absolutePath)
            .put("visibility", "result")

        val result = tools().readImages(args)

        val content = JSONObject(result.content)
        assertTrue("部分失败仍按成功返回", content.getBoolean("ok"))
        assertEquals(1, content.getInt("count"))
        assertEquals(1, result.images.size)
        val failures = content.getJSONArray("failures")
        assertEquals(2, failures.length())
        val failedPaths = (0 until failures.length()).map { failures.getJSONObject(it).getString("path") }
        assertTrue(failedPaths.contains(missing.absolutePath))
        assertTrue(failedPaths.contains(notAnImage.absolutePath))
        for (index in 0 until failures.length()) {
            val item = failures.getJSONObject(index)
            assertTrue("失败 $index 必须注明原因", item.getString("message").isNotBlank())
            assertTrue("失败 $index 必须注明错误码", item.getString("code").isNotBlank())
        }
        // 失败的图不进牌堆：payload 只含成功的那张。
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals(1, payload?.images?.size)
    }

    @Test
    fun allFailedReturnsErrorWithPerPathReasons() {
        val missingA = File(context.cacheDir, "missing-a-${System.nanoTime()}.jpg")
        val missingB = File(context.cacheDir, "missing-b-${System.nanoTime()}.jpg")
        val result = tools().readImages(pathsArray(missingA.absolutePath, missingB.absolutePath))

        val content = JSONObject(result.content)
        assertFalse(content.getBoolean("ok"))
        assertEquals(2, content.getJSONArray("failures").length())
        assertNull(result.command)
    }

    @Test
    fun overSixPathsIsRejected() {
        val args = JSONObject().put(
            "paths",
            JSONArray().also { array ->
                repeat(7) { array.put("/img/p$it.png") }
            },
        )
        val result = tools().readImages(args)

        val content = JSONObject(result.content)
        assertFalse(content.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", content.getString("code"))
        assertTrue(result.images.isEmpty())
        assertNull(result.command)
    }

    @Test
    fun singleReadImageDefaultsToDebugWithoutVisibility() {
        // readOne 抽取后 read_image 的对外契约不动：单图、content 同构；
        // 5.13.0 起负载恒生成，漏传 visibility 按 debug 保守处理（不再靠关键词猜意图）。
        val file = writeJpeg(640, 480, "single")
        val result = tools().readImage(JSONObject().put("path", file.absolutePath))

        val content = JSONObject(result.content)
        assertTrue(content.getBoolean("ok"))
        assertEquals("read_image", content.getString("tool"))
        assertEquals("debug", content.getString("visibility"))
        assertTrue(content.getBoolean("visibility_defaulted"))
        assertEquals(1, result.images.size)
        assertEquals("debug", ImageDisplayPayload.decode(result.command)?.visibility)
    }

    @Test
    fun singleReadImageExposesCardWhenDeclaredResult() {
        val file = writeJpeg(640, 480, "single-result")
        val result = tools().readImage(
            JSONObject().put("path", file.absolutePath).put("visibility", "result"),
        )

        val content = JSONObject(result.content)
        assertEquals("result", content.getString("visibility"))
        assertFalse(content.has("visibility_defaulted"))
        val payload = ImageDisplayPayload.decode(result.command)
        assertEquals("result", payload?.visibility)
        assertEquals(listOf(640), payload?.images?.map { it.width })
    }
}
