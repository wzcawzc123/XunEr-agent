package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Safebooru 的标签推导：它是唯一有本地逻辑的部分（其余是网络调用）。
 *
 * 现实约束：Safebooru 只认英文 romanized 下划线写法，不认日文、不认空格。
 * 所以「用户/模型给什么」必须先被规整成候选标签，且要有一条去括号的兜底候选
 * —— `kafka_(honkai:_star_rail)` 无结果时，`kafka` 往往有。
 */
class SafebooruTagTest {

    @Test
    fun asciiTagPassesThroughUnchanged() {
        assertEquals(listOf("raiden_shogun"), SafebooruSearch.candidateTags("raiden_shogun"))
    }

    @Test
    fun spacesBecomeUnderscores() {
        assertEquals(listOf("raiden_shogun"), SafebooruSearch.candidateTags("Raiden Shogun"))
    }

    @Test
    fun parenthesizedSeriesKeepsBareFallback() {
        val tags = SafebooruSearch.candidateTags("kafka_(honkai:_star_rail)")
        assertEquals("kafka_(honkai:_star_rail)", tags.first())
        assertTrue("必须保留去括号的裸词作为兜底：$tags", "kafka" in tags)
    }

    @Test
    fun japaneseInputDoesNotProduceGarbageTags() {
        // 日文不是 Safebooru 标签体系，规整后不应产生含空格或多余下划线的垃圾串。
        val tags = SafebooruSearch.candidateTags("カフカ")
        tags.forEach { tag ->
            assertTrue("标签不能含空格：$tag", !tag.contains(' '))
            assertTrue("标签不能以下划线开头或结尾：$tag", !tag.startsWith("_") && !tag.endsWith("_"))
        }
    }

    @Test
    fun blankInputYieldsNoCandidates() {
        assertEquals(emptyList<String>(), SafebooruSearch.candidateTags("   "))
    }
}
