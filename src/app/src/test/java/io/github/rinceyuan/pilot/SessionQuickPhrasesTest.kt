package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.network.QuickPhraseAiRefiner
import io.github.rinceyuan.pilot.ui.chat.QuickPhraseSource
import io.github.rinceyuan.pilot.ui.chat.SessionQuickPhrases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionQuickPhrasesTest {

    private fun turn(id: String, text: String) = ChatTurn(id = id, userText = text)

    @Test
    fun isCleanShortQuickPhrase_filtersLongUrlsPathsAndCode() {
        assertTrue(SessionQuickPhrases.isCleanShortQuickPhrase("什么情况"))
        assertTrue(SessionQuickPhrases.isCleanShortQuickPhrase("查下最新 Teams 消息"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("a"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("这是一段非常非常长超过二十四个字的需求描述不应该变成快捷按钮"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("line1\nline2"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("https://github.com/a/b"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("C:\\Users\\a\\foo.log"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("看下 MainViewModel.kt"))
        assertFalse(SessionQuickPhrases.isCleanShortQuickPhrase("```kotlin"))
    }

    @Test
    fun clustersNearDuplicateVariationsAndTyposIntoSingleChip() {
        val turns = listOf(
            turn("1", "有没有最新的维度消息"),
            turn("2", "还有新的未读消息吗"),
            turn("3", "有最新的未读消息吗"),
            turn("4", "有最新的未读消息吗"),
            turn("5", "什么情况")
        )

        assertTrue(SessionQuickPhrases.areNearDuplicatePhrases("还有新的未读消息吗", "有最新的未读消息吗"))
        assertTrue(SessionQuickPhrases.areNearDuplicatePhrases("有没有最新的维度消息", "有最新的未读消息吗"))
        assertFalse(SessionQuickPhrases.areNearDuplicatePhrases("跑下测试", "看下 diff"))
        assertFalse(SessionQuickPhrases.areNearDuplicatePhrases("查下最新 Teams 消息", "帮我汇总未读邮件"))

        val auto = SessionQuickPhrases.extractAutoLearnedPhrases(turns)
        assertEquals(listOf("有最新的未读消息吗", "什么情况"), auto)
    }

    @Test
    fun resolve_usesAiRefinedLearnedWhenAvailable_andRespectsHiddenLearned() {
        val turns = listOf(
            turn("1", "有没有最新的维度消息"),
            turn("2", "还有新的未读消息吗"),
            turn("3", "什么情况")
        )

        val resolved = SessionQuickPhrases.resolve(
            turns = turns,
            globalPhrases = listOf("确认", "继续"),
            sessionPinnedPhrases = listOf("看下发布状态"),
            hiddenLearned = setOf("什么情况"),
            aiRefinedLearned = listOf("查下最新未读消息", "什么情况")
        )

        // Session-pinned and AI-learned frequent phrases sit ahead of global defaults
        assertEquals("看下发布状态", resolved[0].text)
        assertEquals(QuickPhraseSource.SESSION_PINNED, resolved[0].source)
        assertEquals("查下最新未读消息", resolved[1].text)
        assertEquals(QuickPhraseSource.AUTO_LEARNED, resolved[1].source)
        assertEquals("确认", resolved[2].text)
        assertEquals(QuickPhraseSource.GLOBAL, resolved[2].source)
        val learned = resolved.filter { it.source == QuickPhraseSource.AUTO_LEARNED }.map { it.text }
        assertEquals(listOf("查下最新未读消息"), learned)
    }

    @Test
    fun resolve_pinnedPhrasesTakeTheSuggestionSlots() {
        val ai = listOf("查下最新未读消息", "跑下测试")
        fun learned(pinned: List<String>) = SessionQuickPhrases.resolve(
            turns = emptyList(),
            globalPhrases = listOf("确认"),
            sessionPinnedPhrases = pinned,
            aiRefinedLearned = ai
        ).filter { it.source == QuickPhraseSource.AUTO_LEARNED }.map { it.text }

        assertEquals(ai, learned(emptyList()))
        assertEquals(listOf("查下最新未读消息"), learned(listOf("看下发布状态")))
        assertEquals(emptyList<String>(), learned(listOf("看下发布状态", "打包安装")))
    }

    @Test
    fun shouldRefreshAiQuickPhrases_throttlesByTurnDeltaTimeAndIdleState() {
        val t0 = 1_000_000L
        // First time: runs when >= 2 turns and idle, skipped while streaming
        assertFalse(SessionQuickPhrases.shouldRefreshAiQuickPhrases(1, null, null, t0, isTurnActive = false))
        assertFalse(SessionQuickPhrases.shouldRefreshAiQuickPhrases(3, null, null, t0, isTurnActive = true))
        assertTrue(SessionQuickPhrases.shouldRefreshAiQuickPhrases(3, null, null, t0, isTurnActive = false))

        // Subsequent: needs BOTH >= 5 new turns AND >= 10 minutes
        assertFalse(SessionQuickPhrases.shouldRefreshAiQuickPhrases(7, 3, t0, t0 + 600_000L, isTurnActive = false)) // only +4 turns
        assertFalse(SessionQuickPhrases.shouldRefreshAiQuickPhrases(10, 3, t0, t0 + 300_000L, isTurnActive = false)) // only 5 min
        assertFalse(SessionQuickPhrases.shouldRefreshAiQuickPhrases(10, 3, t0, t0 + 600_000L, isTurnActive = true)) // turn active
        assertTrue(SessionQuickPhrases.shouldRefreshAiQuickPhrases(8, 3, t0, t0 + 600_000L, isTurnActive = false))
    }

    @Test
    fun parseAiQuickPhrasesResponse_handlesPlainAndFencedJson_andRejectsGarbage() {
        assertEquals(
            listOf("查下最新未读消息", "什么情况"),
            QuickPhraseAiRefiner.parseAiQuickPhrasesResponse("```json\n[\"查下最新未读消息\", \"有最新的未读消息吗\", \"什么情况\"]\n```")
        )
        assertNull(QuickPhraseAiRefiner.parseAiQuickPhrasesResponse("not json at all"))
    }
}
