package com.agentshell.feature.chat

import org.junit.Assert.*
import org.junit.Test

class AgentQuestionsTest {
    private val question = AgentQuestion("layout", "Which panes?", "", listOf(
        AgentChoice("Chat", ""), AgentChoice("Terminal", "")
    ), multiple = true, other = true, secret = false)

    @Test fun multipleSelectionsAndCustomTextProduceOneOrderedAnswer() {
        val draft = QuestionDraft(setOf(1, 0), custom = true, text = "Browser")
        assertTrue(draft.complete(question))
        assertEquals(mapOf("selected" to listOf(0, 1), "text" to "Browser"), draft.payload(question))
        assertFalse(draft.complete(question.copy(multiple = false)))
        assertFalse(draft.copy(text = " ").complete(question))
        assertFalse(QuestionDraft().complete(question))
    }

    @Test fun freeTextUsesTheTypedAnswerWithoutSelectingOther() {
        val free = question.copy(options = emptyList(), multiple = false, secret = true)
        val draft = QuestionDraft(text = "My answer")
        assertTrue(draft.complete(free))
        assertEquals("My answer", draft.payload(free)["text"])
        assertFalse(QuestionDraft(text = " ").complete(free))
    }

    @Test fun closedRequestDropsItsDraftAndOpensTheNewFollowUp() {
        val state = AgentQuestionState()
        val first = AgentRequest("first", listOf(question), true, false, false)
        val second = first.copy(id = "second", followUp = true)
        state.snapshot(listOf(first))
        state.showUnseenBlockingQuestion()
        assertEquals(first.id, state.open)
        state.open = null
        state.snapshot(listOf(first))
        state.showUnseenBlockingQuestion()
        assertNull(state.open)
        state.show(first.id)
        state.drafts[first.id to question.id] = QuestionDraft(text = "Original")
        state.pages[first.id] = 1
        state.snapshot(emptyList())
        state.snapshot(listOf(second))
        state.showUnseenBlockingQuestion()
        assertEquals(second.id, state.open)
        assertTrue(state.pages.isEmpty())
        assertTrue(state.drafts.isEmpty())
    }
}
