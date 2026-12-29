package com.m57.hermescontrol.voice.live

import com.m57.hermescontrol.data.local.DataScope
import com.m57.hermescontrol.data.model.LiveAuthFallback
import com.m57.hermescontrol.data.model.VoiceLiveReleaseOutcome
import com.m57.hermescontrol.data.model.VoiceLiveReleaseResponse
import com.m57.hermescontrol.data.model.VoiceLiveSessionRequest
import com.m57.hermescontrol.data.model.VoiceLiveSessionResponse
import com.m57.hermescontrol.data.model.VoiceLiveTransportDescription
import com.m57.hermescontrol.data.model.VoiceLiveWebRtcSession
import com.m57.hermescontrol.data.remote.NetworkResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GptLiveWebRtcTransportTest {
    private lateinit var scope: CoroutineScope
    private val json = Json { ignoreUnknownKeys = true }
    private val openingScope =
        DataScope(
            connectionProfileId = "conn-1",
            baseUrl = "https://gateway-a.example.test",
            activeProfileId = "work",
        )

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `preserves CRLF SDP, honors ICE gather timeout, handles frameless_bidi, and releases once`() =
        runBlocking {
            val rawOfferSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"
            val rawAnswerSdp = "v=0\r\no=- 456 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"
            val sentRequests = CopyOnWriteArrayList<Pair<DataScope, VoiceLiveSessionRequest>>()
            val releases = CopyOnWriteArrayList<Triple<DataScope, String, String>>()
            val peer = FakeWebRtcPeerBridge(offerSdp = rawOfferSdp, completeIceImmediately = false)
            val handlers = RecordingHandlers()
            val transport =
                GptLiveWebRtcTransport(
                    scope = openingScope,
                    createSession = { reqScope, req ->
                        sentRequests += reqScope to req
                        NetworkResult.Success(
                            VoiceLiveSessionResponse(
                                ok = true,
                                engine = "gpt-live",
                                greeting = "Ready when you are.",
                                session = VoiceLiveWebRtcSession(id = "sess-99"),
                                transport = VoiceLiveTransportDescription(type = "answer", sdp = rawAnswerSdp),
                                protocol = "frameless_bidi",
                                releaseId = "rel-abc-123",
                                authFallback =
                                    LiveAuthFallback(
                                        reason = "quota",
                                        from = "subscription",
                                        to = "api_key",
                                    ),
                            ),
                        )
                    },
                    releaseSession = { relScope, engine, releaseId ->
                        releases += Triple(relScope, engine, releaseId)
                        NetworkResult.Success(
                            VoiceLiveReleaseResponse(ok = true, outcome = VoiceLiveReleaseOutcome.CONFIRMED),
                        )
                    },
                    peerFactory = { peer },
                    handlers = handlers,
                    coroutineScope = scope,
                    iceGatherTimeoutMs = 50L,
                    closeTimeoutMs = 80L,
                )

            transport.start(emptyList())

            assertEquals(1, sentRequests.size)
            // Byte-exact CRLF preservation including trailing \r\n!
            assertEquals(rawOfferSdp, sentRequests[0].second.sdp)
            assertEquals(rawAnswerSdp, peer.remoteAnswerSdp)
            assertEquals("sess-99", transport.sessionId)
            assertEquals(1, handlers.authFallbacks.size)
            assertEquals("api_key", handlers.authFallbacks.first().to)

            // Simulate data channel open + session.started -> greeting goes out in frameless_bidi dialect.
            peer.openDataChannel()
            peer.emitServerEvent("""{"type":"session.started","session":{"id":"sess-99"}}""")
            assertTrue(transport.connected)
            assertTrue(
                peer.sentMessages.any {
                    it.contains("session.context.append") &&
                        it.contains("Ready when you are.")
                },
            )

            // Frameless transcript + delegation.created -> decoded and passed to handlers.
            peer.emitServerEvent(
                """{"type":"input_transcript.added","start_ms":10,"end_ms":90,"item":{"text":"Check Berlin weather"}}""",
            )
            peer.emitServerEvent(
                """{"type":"delegation.created","item":{"id":"del-1","type":"delegation","target":"client"}}""",
            )
            waitUntil { handlers.delegations.size == 1 }
            assertEquals("del-1", handlers.delegations.first().id)
            assertTrue(handlers.transcripts.any { it.speaker == LiveSpeaker.USER && it.text.contains("Berlin") })

            // speak() translates to delegation.context.append on speakable channel.
            transport.speak("del-1", "It is 18 degrees in Berlin.")
            val speakPayload = peer.sentMessages.last { it.contains("18 degrees") }
            val speakJson = json.parseToJsonElement(speakPayload).jsonObject
            assertEquals("delegation.context.append", speakJson["type"]!!.jsonPrimitive.content)
            assertEquals("speakable", speakJson["channel"]!!.jsonPrimitive.content)
            assertEquals("del-1", speakJson["delegation_item_id"]!!.jsonPrimitive.content)

            // Explicit close sends session.close and releases exactly once against openingScope.
            transport.close()
            transport.close()
            waitUntil { releases.size == 1 && handlers.closed.isNotEmpty() }
            assertEquals(listOf("close_requested" to null), handlers.closed.toList())
            assertEquals(1, peer.closeThreads.size)
            assertEquals(1, releases.size)
            assertEquals(openingScope, releases.first().first)
            assertEquals("gpt-live", releases.first().second)
            assertEquals("rel-abc-123", releases.first().third)
            assertTrue(peer.sentMessages.any { it.contains("session.close") })
        }

    @Test
    fun `hangup acknowledgement disposes the peer off the WebRTC callback thread`() =
        runBlocking {
            val call = TestCall()
            call.connect()
            call.transport.close()
            call.peer.emitServerEvent("""{"type":"session.closed","reason":"normal","usage":{"seconds":7}}""")
            call.peer.emitChannelClosed()
            call.peer.emitDisconnected()

            call.assertClosedOnce("normal", 7L)
        }

    @Test
    fun `channel close during hangup disposes off the callback thread even with a late acknowledgement`() =
        runBlocking {
            val call = TestCall()
            call.connect()
            call.transport.close()
            call.peer.emitChannelClosed()
            call.peer.emitServerEvent("""{"type":"session.closed","reason":"normal"}""")

            call.assertClosedOnce("connection_lost")
        }

    @Test
    fun `unexpected peer disconnect triggers once-only release and onClosed off the callback thread`() =
        runBlocking {
            val call = TestCall()
            call.connect()
            call.peer.emitDisconnected()
            call.peer.emitDisconnected()
            call.transport.close()

            call.assertClosedOnce("connection_lost")
        }

    @Test
    fun `immediate timeout racing the close acknowledgement releases and closes once`() =
        runBlocking {
            val call = TestCall(closeTimeoutMs = 0L)
            call.connect()
            call.transport.close()
            call.peer.emitServerEvent("""{"type":"session.closed","reason":"close_requested"}""")
            call.peer.emitDisconnected()

            call.assertClosedOnce("close_requested")
        }

    @Test
    fun `hangup while creating a session closes once and releases the late session id`() =
        runBlocking {
            lateinit var call: TestCall
            call = TestCall { call.transport.close() }
            call.transport.start(emptyList())

            call.assertClosedOnce("close_requested")
        }

    @Test
    fun `cancelling the call scope while waiting for acknowledgement still disposes the peer`() =
        runBlocking {
            val call = TestCall()
            call.connect()
            call.transport.close()
            scope.cancel()
            waitUntil { call.peer.closeThreads.isNotEmpty() }
            call.peer.emitDisconnected()

            assertEquals(1, call.peer.closeThreads.size)
        }

    @Test
    fun failedStartAndCloseShareNativeDisposalBeforeReportingClosed() =
        runBlocking {
            val started = CountDownLatch(1)
            val unblock = CountDownLatch(1)
            val disposals = AtomicInteger()
            val bridge =
                object : WebRtcPeerBridge by FakeWebRtcPeerBridge("v=0", true) {
                    override fun close() {
                        disposals.incrementAndGet()
                        started.countDown()
                        unblock.await(5, TimeUnit.SECONDS)
                    }
                }
            val events = RecordingHandlers()
            val call =
                GptLiveWebRtcTransport(
                    scope = openingScope,
                    createSession = { _, _ -> throw IOException("session unavailable") },
                    releaseSession = { _, _, _ -> error("no release id") },
                    peerFactory = { bridge },
                    handlers = events,
                    coroutineScope = this,
                )
            try {
                assertTrue(runCatching { call.start(emptyList()) }.exceptionOrNull() is IOException)
                assertTrue(started.await(3, TimeUnit.SECONDS))
                call.close()
                kotlinx.coroutines.yield()
                assertTrue(events.closed.isEmpty())
            } finally {
                unblock.countDown()
            }
            kotlinx.coroutines.withTimeout(3_000) {
                while (events.closed.isEmpty()) kotlinx.coroutines.delay(10)
            }
            assertEquals(1, disposals.get())
            assertEquals("close_requested", events.closed.single().first)
        }

    private inner class TestCall(
        closeTimeoutMs: Long = GptLiveWebRtcTransport.CLOSE_TIMEOUT_MS,
        beforeAnswer: () -> Unit = {},
    ) {
        val peer = FakeWebRtcPeerBridge(offerSdp = "v=0\r\n", completeIceImmediately = true)
        private val handlers = RecordingHandlers()
        private val releaseCount = AtomicInteger()
        val transport =
            GptLiveWebRtcTransport(
                scope = openingScope,
                createSession = { _, _ ->
                    beforeAnswer()
                    NetworkResult.Success(
                        VoiceLiveSessionResponse(
                            ok = true,
                            engine = "gpt-live",
                            session = VoiceLiveWebRtcSession(id = "sess-drop"),
                            transport = VoiceLiveTransportDescription(type = "answer", sdp = "v=0\r\n"),
                            protocol = "live",
                            releaseId = "rel-drop-1",
                        ),
                    )
                },
                releaseSession = { _, _, _ ->
                    releaseCount.incrementAndGet()
                    NetworkResult.Success(
                        VoiceLiveReleaseResponse(ok = true, outcome = VoiceLiveReleaseOutcome.CONFIRMED),
                    )
                },
                peerFactory = { peer },
                handlers = handlers,
                coroutineScope = scope,
                closeTimeoutMs = closeTimeoutMs,
            )

        suspend fun connect() {
            transport.start(emptyList())
            peer.openDataChannel()
        }

        fun assertClosedOnce(
            reason: String,
            usage: Long? = null,
        ) {
            waitUntil { releaseCount.get() > 0 && handlers.closed.isNotEmpty() }
            assertEquals(1, releaseCount.get())
            assertEquals(listOf(reason to usage), handlers.closed.toList())
            assertEquals(1, peer.closeThreads.size)
            assertTrue("Disposed on the WebRTC callback thread", peer.closeThreads.single() !== Thread.currentThread())
        }
    }

    private fun waitUntil(
        timeoutMs: Long = 3_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(15)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", predicate())
    }

    private class FakeWebRtcPeerBridge(
        private val offerSdp: String,
        private val completeIceImmediately: Boolean,
    ) : WebRtcPeerBridge {
        private var listener: WebRtcPeerListener? = null
        val closeThreads = CopyOnWriteArrayList<Thread>()
        val sentMessages = CopyOnWriteArrayList<String>()

        @Volatile
        var remoteAnswerSdp: String? = null

        @Volatile
        override var isDataChannelOpen: Boolean = false

        @Volatile
        var mutedState: Boolean = false

        override fun attach(listener: WebRtcPeerListener) {
            this.listener = listener
        }

        override suspend fun createOfferAndSetLocal(iceGatherTimeoutMs: Long): String {
            if (!completeIceImmediately) {
                Thread.sleep(minOf(iceGatherTimeoutMs, 60L))
            }
            return offerSdp
        }

        override suspend fun setRemoteAnswer(sdp: String) {
            remoteAnswerSdp = sdp
        }

        override fun sendDataChannel(message: String): Boolean {
            if (!isDataChannelOpen) return false
            sentMessages += message
            return true
        }

        override fun setMicMuted(muted: Boolean) {
            mutedState = muted
        }

        override fun stopLocalMedia() {
            mutedState = true
        }

        override fun close() {
            isDataChannelOpen = false
            closeThreads += Thread.currentThread()
        }

        fun openDataChannel() {
            isDataChannelOpen = true
            listener?.onDataChannelOpen()
        }

        fun emitServerEvent(raw: String) {
            listener?.onDataChannelMessage(raw)
        }

        fun emitChannelClosed() {
            isDataChannelOpen = false
            listener?.onDataChannelClosed()
        }

        fun emitDisconnected() {
            isDataChannelOpen = false
            listener?.onPeerDisconnected()
        }
    }

    private data class RecordedDelegation(
        val id: String,
        val context: List<LiveTranscriptFragment>,
        val options: VoiceLiveDelegationOptions?,
    )

    private class RecordingHandlers : VoiceLiveHandlers {
        val delegations = CopyOnWriteArrayList<RecordedDelegation>()
        val errors = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val closed = CopyOnWriteArrayList<Pair<String, Long?>>()
        val transcripts = CopyOnWriteArrayList<LiveTranscriptFragment>()
        val authFallbacks = CopyOnWriteArrayList<LiveAuthFallback>()

        override suspend fun onDelegation(
            delegationId: String,
            context: List<LiveTranscriptFragment>,
            options: VoiceLiveDelegationOptions?,
        ) {
            delegations += RecordedDelegation(delegationId, context, options)
        }

        override fun onError(
            message: String,
            fatal: Boolean,
        ) {
            errors += message to fatal
        }

        override fun onClosed(
            reason: String,
            usageSeconds: Long?,
        ) {
            closed += reason to usageSeconds
        }

        override fun onTranscript(fragment: LiveTranscriptFragment) {
            transcripts += fragment
        }

        override fun onAuthFallback(fallback: LiveAuthFallback) {
            authFallbacks += fallback
        }
    }
}
