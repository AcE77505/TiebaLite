package com.huanchengfly.tieba.post.utils.forumbackup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「水经验」标题过滤的回归测试。
 *
 * 用户要求：跳过标题含「水经验」三个字的帖子，**严格匹配**。
 * 这里的「严格」指只认这三个连续汉字，不做同义扩展——
 * 备份是长期资产，宁可多抓也不该误伤正常讨论贴。
 */
class ThreadTitleFilterTest {

    @Test
    fun matchesExactKeyword() {
        assertTrue(isWaterExpThreadTitle("水经验"))
        assertTrue(isWaterExpThreadTitle("【水经验】今天也要努力"))
        assertTrue(isWaterExpThreadTitle("来水经验了"))
        assertTrue(isWaterExpThreadTitle("日常水经验第 100 天"))
    }

    @Test
    fun matchesKeywordAnywhereInTitle() {
        // 关键词不要求出现在开头
        assertTrue(isWaterExpThreadTitle("我也来水经验一下"))
        assertTrue(isWaterExpThreadTitle("标题很长很长很长然后水经验结束"))
    }

    @Test
    fun doesNotMatchSynonyms() {
        // 这些都不是「水经验」三个连续汉字，不应命中
        assertFalse(isWaterExpThreadTitle("水一贴"))
        assertFalse(isWaterExpThreadTitle("刷经验"))
        assertFalse(isWaterExpThreadTitle("涨经验"))
        assertFalse(isWaterExpThreadTitle("水 经验"))       // 中间有空格
        assertFalse(isWaterExpThreadTitle("经验水了"))      // 顺序不同
    }

    @Test
    fun keywordWithExtraCharsStillMatches() {
        // 「水经验值」里确实含「水经验」三个连续字，按「包含」语义应当命中。
        // 这是严格子串匹配的必然结果，属于可接受的误伤范围。
        assertTrue(isWaterExpThreadTitle("水经验值"))
        assertTrue(isWaterExpThreadTitle("水经验+3"))
    }

    @Test
    fun handlesNullOrEmpty() {
        assertFalse(isWaterExpThreadTitle(null))
        assertFalse(isWaterExpThreadTitle(""))
        assertFalse(isWaterExpThreadTitle("   "))
    }

    @Test
    fun respectsEnableSwitch() {
        // 开关关闭时，即使标题命中也不跳过
        assertFalse(shouldSkipThread("水经验", skipEnabled = false))
        // 开关打开且命中才跳过
        assertTrue(shouldSkipThread("水经验", skipEnabled = true))
        // 开关打开但未命中，不跳过
        assertFalse(shouldSkipThread("正常讨论贴", skipEnabled = true))
    }

    @Test
    fun onlyChineseCharactersAreMatched() {
        // 关键词全是汉字，不受大小写/全半角影响
        assertFalse(isWaterExpThreadTitle("shui jing yan"))
        // 繁体「水經驗」是不同的字，不命中——关键词按简体定义
        assertFalse(isWaterExpThreadTitle("水經驗"))
    }
}
