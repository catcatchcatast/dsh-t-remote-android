package com.dsh.t.remote.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeQuestionFlowTest {
    private val questions = listOf(
        NativeQuestionUi("one", "First?", listOf(NativeQuestionOption("A"), NativeQuestionOption("B")), false),
        NativeQuestionUi("two", "Second?", listOf(NativeQuestionOption("C")), false),
        NativeQuestionUi("three", "Third?", listOf(NativeQuestionOption("D")), true),
    )

    @Test
    fun singleSelectAdvancesOneQuestionAtATimeAndBatchesAtTheEnd() {
        var state = NativeQuestionFlowState.create(questions)
        assertEquals("1 / 3", state.progressLabel(questions))

        state = state.choose(questions, "A")
        assertEquals(1, state.index)
        assertEquals("2 / 3", state.progressLabel(questions))
        assertNull(state.answersOrNull(questions))

        state = state.choose(questions, "C")
        state = state.choose(questions, "D")
        assertEquals("3 / 3", state.progressLabel(questions))
        assertEquals(listOf("one", "two", "three"), state.answersOrNull(questions)?.map { it.id })
    }

    @Test
    fun focusingCustomTextClearsASingleChoiceImmediately() {
        val selected = NativeQuestionFlowState.create(questions).copy(
            drafts = mapOf("one" to NativeQuestionDraft(selected = setOf("A"))),
        )

        val focused = selected.focusCustom(questions, questionIndex = 0)

        assertTrue(focused.drafts.getValue("one").selected.isEmpty())
    }

    @Test
    fun customTextReplacesSingleChoiceButCoexistsWithMultiSelect() {
        val single = NativeQuestionDraft(selected = setOf("A")).editCustom(questions[0], "typed")
        assertTrue(single.selected.isEmpty())
        assertEquals("typed", single.custom)

        val multi = NativeQuestionDraft(selected = setOf("D")).editCustom(questions[2], "extra")
        assertEquals(setOf("D"), multi.selected)
        assertEquals("extra", multi.custom)
    }

    @Test
    fun skippedQuestionIsCompleteWithoutInventingAnAnswer() {
        var state = NativeQuestionFlowState.create(questions)
        state = state.skip(questions)
        assertEquals(1, state.index)
        assertTrue(state.drafts.getValue("one").skipped)
        assertFalse(state.drafts.getValue("one").answered)
    }
}
