package com.m57.hermescontrol.ui.chat

import com.m57.hermescontrol.voice.live.LiveSpeaker
import com.m57.hermescontrol.voice.live.LiveTranscriptFragment
import java.util.IdentityHashMap

/**
 * Collect direct speech from one GPT-Live call independently of the rolling caption window.
 * WebRTC delivers raw deltas on its signaling thread. A handoff or hangup drains them on the
 * call owner's thread, without submitting another prompt to Hermes.
 */
internal class GptLiveHistory(
    private val append: (ChatMessage) -> Unit,
) {
    private val pending = mutableListOf<LiveTranscriptFragment>()
    private var finished = false

    @Synchronized
    fun record(fragment: LiveTranscriptFragment) {
        if (finished || fragment.relayed || fragment.text.isEmpty()) return
        pending += fragment
    }

    /** Publish only earlier speech. A refused handoff must keep the original request. */
    fun flushBefore(first: LiveTranscriptFragment?) {
        val ready =
            synchronized(this) {
                val index = pending.indexOfFirst { it === first }
                if (index <= 0) return
                val earlier = pending.subList(0, index)
                earlier.toList().also { earlier.clear() }
            }
        publish(ready)
    }

    @Synchronized
    fun delegated(request: List<LiveTranscriptFragment>) {
        // A later utterance may be identical, or arrive before this handoff runs.
        val submitted = IdentityHashMap<LiveTranscriptFragment, Unit>()
        request.forEach { submitted[it] = Unit }
        pending.removeAll { submitted.containsKey(it) }
    }

    fun finish() {
        val remaining =
            synchronized(this) {
                if (finished) return
                finished = true
                pending.toList().also { pending.clear() }
            }
        publish(remaining)
    }

    private fun LiveTranscriptFragment.continues(previous: LiveTranscriptFragment): Boolean =
        speaker == previous.speaker && utterance == previous.utterance && item == previous.item

    private fun publish(ready: List<LiveTranscriptFragment>) {
        // Stable ordering retains wire order for deltas with the same speech time.
        val ordered = ready.sortedBy { it.startMs }
        var index = 0
        while (index < ordered.size) {
            val first = ordered[index++]
            val text =
                buildString {
                    append(first.text)
                    while (index < ordered.size && ordered[index].continues(first)) {
                        append(ordered[index++].text)
                    }
                }.trim()
            if (text.isEmpty()) continue
            append(
                ChatMessage(
                    role = if (first.speaker == LiveSpeaker.USER) MessageRole.USER else MessageRole.ASSISTANT,
                    content = text,
                    messageProvenance = MessageProvenance.LOCAL_VOICE,
                ),
            )
        }
    }
}
