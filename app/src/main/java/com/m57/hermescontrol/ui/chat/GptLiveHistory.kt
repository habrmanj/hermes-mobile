package com.m57.hermescontrol.ui.chat

import com.m57.hermescontrol.voice.live.LiveSpeaker
import com.m57.hermescontrol.voice.live.LiveTranscriptFragment

/**
 * Collect direct speech from one GPT-Live call independently of the rolling caption window.
 * WebRTC delivers raw deltas on its signaling thread. A handoff or hangup drains them on the
 * call owner's thread, without submitting another prompt to Hermes.
 */
internal class GptLiveHistory(
    private val append: (ChatMessage) -> Unit,
) {
    private class Line(
        var last: LiveTranscriptFragment,
        val text: StringBuilder = StringBuilder(),
    )

    private val lines = mutableListOf<Line>()
    private var finished = false

    @Synchronized
    fun record(fragment: LiveTranscriptFragment) {
        if (finished || fragment.relayed || fragment.text.isEmpty()) return
        val previous = lines.lastOrNull()?.last
        if (previous == null || previous.speaker != fragment.speaker ||
            previous.utterance != fragment.utterance || previous.item != fragment.item
        ) {
            lines += Line(fragment)
        }
        // A delta can be part of a word or just the space between words.
        lines.last().text.append(fragment.text)
        lines.last().last = fragment
    }

    /** Place earlier direct exchanges before the gateway's new prompt in the same chat. */
    fun flushBefore(through: LiveTranscriptFragment?) {
        val ready =
            synchronized(this) {
                val index = lines.indexOfLast { it.last === through }
                if (index <= 0) return
                val earlier = lines.subList(0, index)
                earlier.toList().also { earlier.clear() }
            }
        publish(ready)
    }

    @Synchronized
    fun delegated(through: LiveTranscriptFragment?) {
        // The accepted prompt already has a chat row. Keep identical words from other turns.
        lines.removeAll { it.last === through }
    }

    fun finish() {
        val remaining =
            synchronized(this) {
                if (finished) return
                finished = true
                lines.toList().also { lines.clear() }
            }
        publish(remaining)
    }

    private fun publish(ready: List<Line>) {
        for (line in ready) {
            val text = line.text.toString().trim()
            if (text.isEmpty()) continue
            append(
                ChatMessage(
                    role = if (line.last.speaker == LiveSpeaker.USER) MessageRole.USER else MessageRole.ASSISTANT,
                    content = text,
                    messageProvenance = MessageProvenance.LOCAL_VOICE,
                ),
            )
        }
    }
}
