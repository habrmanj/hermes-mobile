package com.m57.hermescontrol.ui.chat

import com.m57.hermescontrol.voice.live.LiveSpeaker
import com.m57.hermescontrol.voice.live.LiveTranscriptFragment
import com.m57.hermescontrol.voice.live.LiveVoicePromptBuilder
import org.junit.Assert.assertEquals
import org.junit.Test

class GptLiveHistoryTest {
    private val saved = mutableListOf<String>()
    private val history = GptLiveHistory { saved += it.content }

    private fun user(
        text: String,
        start: Long,
    ) = LiveTranscriptFragment(LiveSpeaker.USER, text, start, start + 1)

    @Test
    fun onlyAcceptedDeltasAreRemovedAcrossAcknowledgementsAndLateSpeech() {
        val request =
            listOf(
                user("Book for two.", 0),
                LiveTranscriptFragment(LiveSpeaker.ASSISTANT, "One moment.", 2, 3),
                user("Make it four.", 4),
                user("", 5),
            )
        request.forEach(history::record)
        history.record(user(" Thanks.", 6))
        val heard = LiveVoicePromptBuilder.delegationPrompt(request)
        assertEquals("Book for two. Make it four.", heard.prompt)
        history.flushBefore(heard.requestFragments.first())
        history.delegated(heard.requestFragments)
        history.finish()
        assertEquals(listOf("One moment.", "Thanks."), saved)
    }

    @Test
    fun lateQuestionPrecedesAnswerAndRefusedHandoffKeepsUserSpeech() {
        val question = user("What is two plus two?", 0)
        val answer = LiveTranscriptFragment(LiveSpeaker.ASSISTANT, "The answer is exactly four.", 10, 11)
        val request = user("Check the clock", 20)
        val heard = LiveVoicePromptBuilder.delegationPrompt(listOf(question, answer, request))
        listOf(answer, question, request).forEach(history::record)
        history.flushBefore(heard.requestFragments.first())
        assertEquals(listOf(question.text, answer.text), saved)
        history.finish()
        history.finish()
        assertEquals(listOf(question.text, answer.text, request.text), saved)
    }
}
