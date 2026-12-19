package glass.sabase.pluginmaker.voice

import glass.sabase.bridge.GlassCommands
import glass.sabase.runtime.GlassAccess
import glass.sabase.runtime.GlassOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64

/**
 * グラスのマイクで声を聞いて文字にする（声で頼むとき）。
 *
 * - グラスのマイクは SDK の startMicStreaming で開いて PCM を受け取り、stopMicStreaming で閉じる
 *   （https://sdk.sabera.glass/ の CommandManager: startMicStreaming はマイクを開いて micAudio に PCM を渡し、
 *   stopMicStreaming はマイクを閉じて配信を止める。openGlassMic は Opus をアプリで処理するときのもので、ここでは使わない）
 * - マイクの音は sabase のグラスの口（[GlassAccess.events]）から、[ownerId] がグラスを使っているあいだだけ受け取る
 * - [cancel]・つないでいる途中でやめた・プラグインが起動した（グラスの持ち主が変わった）・グラスが切れたときは、
 *   マイクも音声認識も止める
 * - 音声認識のエラーや接続が切れたことは [State.Failed] で知らせる（利用者に見せる文）
 */
class VoiceInput(
    private val glasses: GlassAccess,
    private val ownerId: String,
    private val scope: CoroutineScope,
    /** 使う音声認識（キーが無ければ null） */
    private val recognizer: () -> SpeechRecognizer?,
    private val language: String = "ja",
) {
    sealed interface State {
        data object Idle : State
        data object Connecting : State
        data class Listening(val text: String, val partial: String) : State
        data class Paused(val text: String, val partial: String) : State
        data class Finishing(val text: String) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 今の聞き取り（始めるたびに増やす。古い聞き取りの知らせは捨てる） */
    private var generation = 0
    private var session: SpeechSession? = null
    private var mic: GlassCommands? = null
    private var micOn = false
    private var watchers: List<Job> = emptyList()
    private var finalText = ""
    private var partialText = ""

    val active: Boolean get() = _state.value.let { it is State.Connecting || it is State.Listening || it is State.Paused || it is State.Finishing }

    /** 聞き始める（つなぐ → 聞く） */
    fun start() {
        if (active) return
        val r = recognizer()
        if (r == null) {
            _state.value = State.Failed("声で頼むには Speechmatics のキーが要ります。スマホの設定で入れてください")
            return
        }
        val commands = glasses.commands(ownerId)
        if (commands == null) {
            _state.value = State.Failed("グラスにつながっていません")
            return
        }
        val gen = ++generation
        finalText = ""
        partialText = ""
        mic = commands
        _state.value = State.Connecting
        watch(gen)
        scope.launch {
            val s = try {
                r.open(scope, language, object : SpeechRecognizer.Listener {
                    override fun onText(final: String, partial: String) {
                        if (gen != generation) return
                        finalText = final
                        partialText = partial
                        when (_state.value) {
                            is State.Listening -> _state.value = State.Listening(final, partial)
                            is State.Paused -> _state.value = State.Paused(final, partial)
                            else -> Unit
                        }
                    }

                    override fun onError(message: String) {
                        if (gen == generation) fail(message)
                    }
                })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == generation) fail("音声認識（Speechmatics）につながりませんでした")
                return@launch
            }
            if (gen != generation || _state.value != State.Connecting) {
                // つないでいる途中でやめた
                s.close()
                return@launch
            }
            session = s
            micStart()
            _state.value = State.Listening(finalText, partialText)
        }
    }

    /** 一時停止（マイクを止める。つながりは残す） */
    fun pause() {
        val s = _state.value as? State.Listening ?: return
        micStop()
        _state.value = State.Paused(s.text, s.partial)
    }

    /** 続けて話す */
    fun resume() {
        val s = _state.value as? State.Paused ?: return
        micStart()
        _state.value = State.Listening(s.text, s.partial)
    }

    /** 話し終えた: マイクを止め、残りの文字を待って文を返す（文が無ければ null） */
    suspend fun finish(): String? {
        val cur = _state.value
        if (cur !is State.Listening && cur !is State.Paused) return null
        val gen = generation
        val said = (finalText + partialText).trim()
        micStop()
        _state.value = State.Finishing(said)
        val s = session
        session = null
        val text = (s?.finish()?.ifBlank { null } ?: said).trim()
        if (gen == generation) {
            stopWatching()
            _state.value = State.Idle
        }
        return text.ifEmpty { null }
    }

    /** やめる（どの段階でも。マイクと音声認識を止める） */
    fun cancel() {
        generation++
        stopAll()
        _state.value = State.Idle
    }

    private fun fail(message: String) {
        generation++
        stopAll()
        _state.value = State.Failed(message)
    }

    private fun stopAll() {
        micStop()
        session?.close()
        session = null
        mic = null
        stopWatching()
    }

    private fun micStart() {
        mic?.startMicStreaming()
        micOn = true
    }

    private fun micStop() {
        if (micOn) mic?.stopMicStreaming()
        micOn = false
    }

    private fun watch(gen: Int) {
        stopWatching()
        watchers = listOf(
            scope.launch {
                combine(glasses.owner, glasses.connected) { o, c -> o to c }.collect { (o, c) ->
                    if (gen != generation || !active) return@collect
                    when {
                        // プラグインが起動した・ほかがグラスを使い始めた: 黙ってやめる
                        o != GlassOwner.Extension(ownerId) -> cancel()
                        !c -> fail("グラスとの接続が切れました")
                    }
                }
            },
            scope.launch {
                glasses.events(ownerId).collect { e ->
                    if (e.name != "mic" || gen != generation || !micOn) return@collect
                    val pcm = e.data["pcm"]?.jsonPrimitive?.contentOrNull ?: return@collect
                    session?.send(Base64.decode(pcm))
                }
            },
        )
    }

    private fun stopWatching() {
        val w = watchers
        watchers = emptyList()
        w.forEach { it.cancel() }
    }
}
