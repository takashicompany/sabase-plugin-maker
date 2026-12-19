package glass.sabase.pluginmaker.voice

import glass.sabase.bridge.GlassEvent
import glass.sabase.pluginmaker.testrun.RecordingGlassCommands
import glass.sabase.runtime.GlassAccess
import glass.sabase.runtime.GlassLink
import glass.sabase.runtime.GlassLinkStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceInputTest {
    private class Link : GlassLink {
        override val status = MutableStateFlow(GlassLinkStatus(null, connected = false, paused = false))
    }

    /** つなぐのを好きなときに終えられる音声認識 */
    private class FakeRecognizer : SpeechRecognizer {
        val opened = CompletableDeferred<Unit>()
        var gate = CompletableDeferred<Unit>()
        var fail = false
        val sessions = mutableListOf<FakeSession>()
        lateinit var listener: SpeechRecognizer.Listener

        override suspend fun open(scope: CoroutineScope, language: String, listener: SpeechRecognizer.Listener): SpeechSession {
            this.listener = listener
            opened.complete(Unit)
            gate.await()
            if (fail) throw RuntimeException("no network")
            return FakeSession().also { sessions += it }
        }
    }

    private class FakeSession : SpeechSession {
        val audio = mutableListOf<Int>()
        var closed = false
        var finished = false
        override fun send(pcm: ByteArray) {
            audio += pcm.size
        }
        override suspend fun finish(timeoutMs: Long): String {
            finished = true
            closed = true
            return "カウンターを作って"
        }
        override fun close() {
            closed = true
        }
    }

    private class Env(test: TestScope) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
        val link = Link()
        val glass = RecordingGlassCommands()
        val access = GlassAccess(link, scope)
        val recognizer = FakeRecognizer()
        var hasKey = true
        val voice = VoiceInput(access, "app", scope, { if (hasKey) recognizer else null })

        init {
            link.status.value = GlassLinkStatus(glass, connected = true, paused = false)
            access.claim("app")
        }

        fun mic() = glass.inject(GlassEvent("mic", buildJsonObject { put("pcm", Base64.encode(ByteArray(640))) }))
        fun calls() = glass.drainCalls().filter { it.contains("Mic") }
    }

    @Test
    fun goingBackWhileConnectingNeverOpensTheMic() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        env.voice.start()
        assertEquals(VoiceInput.State.Connecting, env.voice.state.value)
        env.voice.cancel() // 「つないでいます」で戻る
        env.recognizer.gate.complete(Unit) // そのあとでつながった
        assertEquals(VoiceInput.State.Idle, env.voice.state.value)
        assertTrue(env.recognizer.sessions.single().closed, "つながった音声認識はすぐ閉じる")
        assertEquals(emptyList(), env.calls(), "グラスのマイクは開かない")
        env.scope.cancel()
    }

    @Test
    fun launchingAPluginWhileListeningStopsMicAndRecognition() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        env.recognizer.gate.complete(Unit)
        env.voice.start()
        assertIs<VoiceInput.State.Listening>(env.voice.state.value)
        assertEquals(listOf("startMicStreaming"), env.calls())
        env.mic()
        assertEquals(1, env.recognizer.sessions.single().audio.size)

        // ほかの持ち主（プラグインが起動したとき・別の使い手）に変わる
        env.access.claim("someone-else")
        assertEquals(VoiceInput.State.Idle, env.voice.state.value)
        assertEquals(listOf("stopMicStreaming"), env.calls())
        assertTrue(env.recognizer.sessions.single().closed)
        env.mic()
        assertEquals(1, env.recognizer.sessions.single().audio.size, "止めたあとは音を送らない")
        env.scope.cancel()
    }

    @Test
    fun micAudioOnlyArrivesWhileTheOwnerHasTheGlasses() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        env.recognizer.gate.complete(Unit)
        env.voice.start()
        env.mic()
        env.voice.pause()
        env.mic() // 一時停止中は送らない
        env.voice.resume()
        env.mic()
        assertEquals(2, env.recognizer.sessions.single().audio.size)
        assertEquals(listOf("startMicStreaming", "stopMicStreaming", "startMicStreaming"), env.calls())
        val text = env.voice.finish()
        assertEquals("カウンターを作って", text)
        assertEquals(listOf("stopMicStreaming"), env.calls())
        assertEquals(VoiceInput.State.Idle, env.voice.state.value)
        env.scope.cancel()
    }

    @Test
    fun recognitionErrorsAndDisconnectsAreShown() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        env.recognizer.gate.complete(Unit)
        env.voice.start()
        env.calls()
        env.recognizer.listener.onError("音声認識（Speechmatics）との接続が切れました")
        val s = env.voice.state.value
        assertIs<VoiceInput.State.Failed>(s)
        assertTrue(s.message.contains("切れました"))
        assertEquals(listOf("stopMicStreaming"), env.calls())
        assertTrue(env.recognizer.sessions.single().closed)

        // つながらなかった
        val env2 = Env(this)
        env2.recognizer.fail = true
        env2.recognizer.gate.complete(Unit)
        env2.voice.start()
        assertIs<VoiceInput.State.Failed>(env2.voice.state.value)
        assertEquals(emptyList(), env2.calls())

        // グラスが切れた
        val env3 = Env(this)
        env3.recognizer.gate.complete(Unit)
        env3.voice.start()
        env3.calls()
        env3.link.status.value = GlassLinkStatus(null, connected = false, paused = false)
        val s3 = env3.voice.state.value
        assertIs<VoiceInput.State.Failed>(s3)
        assertTrue(s3.message.contains("グラス"))

        // キーが無い
        val env4 = Env(this)
        env4.hasKey = false
        env4.voice.start()
        assertIs<VoiceInput.State.Failed>(env4.voice.state.value)
        assertFalse(env4.recognizer.opened.isCompleted)
        listOf(env, env2, env3, env4).forEach { it.scope.cancel() }
    }
}
