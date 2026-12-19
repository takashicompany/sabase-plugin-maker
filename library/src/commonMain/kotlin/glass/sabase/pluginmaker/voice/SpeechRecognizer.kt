package glass.sabase.pluginmaker.voice

import kotlinx.coroutines.CoroutineScope

/** 声を文字にする口（本物は [Speechmatics]。テストでは差し替える） */
interface SpeechRecognizer {
    /** 文字起こしを始める。つながらなければ例外 */
    suspend fun open(scope: CoroutineScope, language: String, listener: Listener): SpeechSession

    interface Listener {
        /** 途中の文字（確定した文 + 今話している途中） */
        fun onText(final: String, partial: String)

        /** 始まったあとのエラー・接続が切れた（利用者に見せる文） */
        fun onError(message: String) {}
    }
}

interface SpeechSession {
    /** マイクの音（PCM16 / 16 kHz / モノラル） */
    fun send(pcm: ByteArray)

    /** 話し終えた: 残りの文字が届くまで待って、文を返す */
    suspend fun finish(timeoutMs: Long = 10_000): String

    /** すぐやめる */
    fun close()
}
