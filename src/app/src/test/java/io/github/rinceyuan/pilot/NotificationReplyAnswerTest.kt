package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatInputAnswerPayload
import io.github.rinceyuan.pilot.data.ChatInputOption
import io.github.rinceyuan.pilot.data.ChatInputQuestion
import io.github.rinceyuan.pilot.data.ChatInputRequest
import io.github.rinceyuan.pilot.data.answerInputRequestFromText
import io.github.rinceyuan.pilot.data.inputRequestReplyHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationReplyAnswerTest {
    private fun req(vararg qs: ChatInputQuestion) = ChatInputRequest(id = "r", questions = qs.toList())
    private val options = listOf(ChatInputOption("a", "Rebuild"), ChatInputOption("b", "Skip"))

    @Test
    fun singleSelectMatchesLabelOrNumberAndRejectsOtherText() {
        val r = req(ChatInputQuestion(id = "q", kind = "single-select", options = options))
        assertEquals(mapOf("q" to ChatInputAnswerPayload.Selected("b")), answerInputRequestFromText(r, " skip "))
        assertEquals(mapOf("q" to ChatInputAnswerPayload.Selected("a")), answerInputRequestFromText(r, "1"))
        assertNull(answerInputRequestFromText(r, "whatever"))
    }

    @Test
    fun freeformSingleSelectFallsBackToFreeform() {
        val r = req(ChatInputQuestion(id = "q", kind = "single-select", options = options, allowFreeformInput = true))
        assertEquals(
            mapOf("q" to ChatInputAnswerPayload.Selected(null, "other")),
            answerInputRequestFromText(r, "other")
        )
    }

    @Test
    fun booleanNumberAndMultiSelect() {
        assertEquals(
            mapOf("q" to ChatInputAnswerPayload.BooleanVal(true)),
            answerInputRequestFromText(req(ChatInputQuestion(id = "q", kind = "boolean")), "是")
        )
        assertNull(answerInputRequestFromText(req(ChatInputQuestion(id = "q", kind = "boolean")), "maybe"))
        assertNull(answerInputRequestFromText(req(ChatInputQuestion(id = "q", kind = "integer", max = 5)), "7"))
        assertEquals(
            mapOf("q" to ChatInputAnswerPayload.SelectedMany(listOf("a", "b"))),
            answerInputRequestFromText(req(ChatInputQuestion(id = "q", kind = "multi-select", options = options)), "1、Skip")
        )
    }

    @Test
    fun multipleQuestionsCannotBeAnsweredFromNotification() {
        val r = req(ChatInputQuestion(id = "q1"), ChatInputQuestion(id = "q2"))
        assertNull(answerInputRequestFromText(r, "x"))
        assertNull(inputRequestReplyHint(r))
    }
}
