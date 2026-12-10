package io.github.mangi.eta.ui.components.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * RemoteImageStore 的文件名 / 缓存命中 / 落盘纯函数（不碰网络层，网络链路由
 * ChatRemoteImageLoader.fetchPreviewBytes 自身覆盖）。
 */
class RemoteImageStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val url = "https://example.com/img/a.jpg"

    @Test
    fun fileNameIsUrlHashCodeHexPlusImg() {
        assertEquals("${Integer.toHexString(url.hashCode())}.img", RemoteImageStore.fileNameFor(url))
        // 同一 URL 稳定同名。
        assertEquals(RemoteImageStore.fileNameFor(url), RemoteImageStore.fileNameFor(url))
    }

    @Test
    fun cachedPathHitRequiresExistingNonEmptyFile() {
        val dir = tmp.newFolder("remote-images")
        assertNull(RemoteImageStore.cachedPathOrNull(dir, url))
        // 半截（空）写入不算命中，允许重下。
        File(dir, RemoteImageStore.fileNameFor(url)).writeBytes(ByteArray(0))
        assertNull(RemoteImageStore.cachedPathOrNull(dir, url))
        val target = File(dir, RemoteImageStore.fileNameFor(url)).apply { writeBytes(byteArrayOf(1)) }
        assertEquals(target.absolutePath, RemoteImageStore.cachedPathOrNull(dir, url))
    }

    @Test
    fun writeIfAbsentStoresBytesAndReturnsPath() {
        val dir = File(tmp.root, "remote-images")
        val path = RemoteImageStore.writeIfAbsent(dir, url, byteArrayOf(9, 8, 7))
        assertEquals(File(dir, RemoteImageStore.fileNameFor(url)).absolutePath, path)
        assertTrue(File(path!!).readBytes().contentEquals(byteArrayOf(9, 8, 7)))
        // 落盘后命中同一路径。
        assertEquals(path, RemoteImageStore.cachedPathOrNull(dir, url))
    }

    @Test
    fun writeIfAbsentDoesNotOverwriteExistingCache() {
        val dir = File(tmp.root, "remote-images")
        RemoteImageStore.writeIfAbsent(dir, url, byteArrayOf(1))
        val second = RemoteImageStore.writeIfAbsent(dir, url, byteArrayOf(2, 2))
        assertEquals(listOf<Byte>(1), File(second!!).readBytes().toList())
    }

    @Test
    fun writeIfAbsentRejectsEmptyAndOversizedBytes() {
        val dir = File(tmp.root, "remote-images")
        assertNull(RemoteImageStore.writeIfAbsent(dir, url, ByteArray(0)))
        assertNull(
            RemoteImageStore.writeIfAbsent(dir, url, ByteArray(RemoteImageStore.MAX_BYTES + 1)),
        )
        // 拒绝的载荷不落盘、不留临时残留。
        assertFalse(dir.listFiles().orEmpty().any { it.length() > 0L })
    }

    @Test
    fun writeIfAbsentReplacesEmptyLeftoverWithoutContentMixing() {
        val dir = File(tmp.root, "remote-images")
        val target = File(dir, RemoteImageStore.fileNameFor(url)).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(0))
        }
        val path = RemoteImageStore.writeIfAbsent(dir, url, byteArrayOf(4, 5))
        assertEquals(target.absolutePath, path)
        assertEquals(listOf<Byte>(4, 5), File(path!!).readBytes().toList())
    }
}
