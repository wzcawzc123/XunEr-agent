package io.github.mangi.eta.agent.media

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 图片清理决策的纯函数测试。不碰 Context / 真实目录，只验证「选哪些删」的决策正确。
 */
class ImageDisplayStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dayMs = 24L * 60 * 60 * 1000

    private fun file(name: String, size: Long, ageMs: Long, now: Long): File {
        val f = tmp.newFile(name)
        f.writeBytes(ByteArray(size.toInt()))
        f.setLastModified(now - ageMs)
        return f
    }

    @Test
    fun expiredFilesAreSelectedRegardlessOfSize() {
        val now = 1_000_000_000L * 1000
        val old = file("old.png", size = 10, ageMs = 40 * dayMs, now = now)
        val fresh = file("fresh.png", size = 10, ageMs = 1 * dayMs, now = now)

        val doomed = ImageDisplayStore.selectForCleanup(
            files = listOf(old, fresh),
            now = now,
            maxAgeDays = 30,
            maxTotalBytes = 1_000_000,
            targetRatio = 0.8,
        )

        assertTrue(old in doomed)
        assertTrue(fresh !in doomed)
    }

    @Test
    fun nothingSelectedWhenUnderAgeAndUnderBudget() {
        val now = 1_000_000_000L * 1000
        val a = file("a.png", size = 100, ageMs = 1 * dayMs, now = now)
        val b = file("b.png", size = 100, ageMs = 2 * dayMs, now = now)

        val doomed = ImageDisplayStore.selectForCleanup(
            files = listOf(a, b),
            now = now,
            maxAgeDays = 30,
            maxTotalBytes = 1_000_000,
            targetRatio = 0.8,
        )

        assertTrue(doomed.isEmpty())
    }

    @Test
    fun overBudgetDeletesOldestFirstUntilTargetRatio() {
        val now = 1_000_000_000L * 1000
        // 3 个 60KB，总 180KB > 预算 100KB；目标 0.8*100KB=80KB → 需删到 ≤80KB
        val oldest = file("oldest.png", size = 60_000, ageMs = 5 * dayMs, now = now)
        val middle = file("middle.png", size = 60_000, ageMs = 3 * dayMs, now = now)
        val newest = file("newest.png", size = 60_000, ageMs = 1 * dayMs, now = now)

        val doomed = ImageDisplayStore.selectForCleanup(
            files = listOf(newest, oldest, middle),  // 故意乱序
            now = now,
            maxAgeDays = 30,
            maxTotalBytes = 100_000,
            targetRatio = 0.8,
        )

        // 从最旧开始删：oldest 60KB → total 120KB 仍 >80KB → 再删 middle 60KB → 60KB ≤80KB 停止
        assertEquals(listOf(oldest, middle), doomed)
        assertTrue(newest !in doomed)
    }

    @Test
    fun exactBudgetBoundaryDoesNotDelete() {
        val now = 1_000_000_000L * 1000
        val a = file("a.png", size = 50, ageMs = 1 * dayMs, now = now)
        val b = file("b.png", size = 50, ageMs = 1 * dayMs, now = now)

        val doomed = ImageDisplayStore.selectForCleanup(
            files = listOf(a, b),
            now = now,
            maxAgeDays = 30,
            maxTotalBytes = 100,   // 恰好等于总量
            targetRatio = 0.8,
        )

        // total=100 不 >100，不触发超量删除
        assertTrue(doomed.isEmpty())
    }

    @Test
    fun selectionIsPureItDoesNotDeleteFiles() {
        val now = 1_000_000_000L * 1000
        val old = file("old.png", size = 10, ageMs = 40 * dayMs, now = now)

        ImageDisplayStore.selectForCleanup(
            files = listOf(old),
            now = now,
            maxAgeDays = 30,
            maxTotalBytes = 1_000_000,
            targetRatio = 0.8,
        )

        // 纯决策：文件仍在磁盘上
        assertTrue(old.exists())
    }

    @Test
    fun pathInsideAcceptsManagedFilesAndRejectsSiblings() {
        val dir = "/data/user/0/io.github.mangi.eta/files/image_display"

        assertTrue(ImageDisplayStore.isPathInside("$dir/a.jpg", dir))
        assertTrue(ImageDisplayStore.isPathInside("$dir/nested/a.jpg", dir))
        // 目录自身也算在内（规范化后不会走到这里，防御性覆盖）
        assertTrue(ImageDisplayStore.isPathInside(dir, dir))

        // 同前缀的兄弟目录不能被误判成"在管理目录内"
        assertFalse(ImageDisplayStore.isPathInside("/data/user/0/io.github.mangi.eta/files/image_display_evil/a.jpg", dir))
        // 父目录与无关目录
        assertFalse(ImageDisplayStore.isPathInside("/data/user/0/io.github.mangi.eta/files", dir))
        assertFalse(ImageDisplayStore.isPathInside("/data/data/other.app/databases/secret.jpg", dir))
    }

    @Test
    fun pathInsideToleratesTrailingSeparatorOnDir() {
        val dir = "/a/b/image_display"
        assertTrue(ImageDisplayStore.isPathInside("$dir/x.png", "$dir/"))
        assertFalse(ImageDisplayStore.isPathInside("/a/b/image_display_evil/x.png", "$dir/"))
    }

    @Test
    fun pathInsideRejectsEmptyDir() {
        assertFalse(ImageDisplayStore.isPathInside("/anything", ""))
        assertFalse(ImageDisplayStore.isPathInside("/anything", "/"))
    }
}
