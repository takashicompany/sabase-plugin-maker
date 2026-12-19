package glass.sabase.pluginmaker.voice

import glass.sabase.pluginmaker.agent.KeyCheck
import glass.sabase.pluginmaker.agent.createHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Speechmatics のリアルタイム文字起こし（https://www.speechmatics.com/）。利用者のキーから短い時間だけ使える鍵をもらって使う。
 * 音声は PCM16・16 kHz・モノラル（グラスのマイクと同じ）。
 */
class Speechmatics(
    private val apiKey: String,
    private val client: HttpClient = createHttpClient(),
    private val realtimeUrl: String = "wss://eu.rt.speechmatics.com/v2",
) : SpeechRecognizer {
    /** 短い時間（ttl 秒）だけ使える鍵をもらう */
    suspend fun temporaryKey(ttlSeconds: Int = 60): String {
        val resp = client.post("https://mp.speechmatics.com/v1/api_keys?type=rt") {
            header("Authorization", "Bearer $apiKey")
            contentType(ContentType.Application.Json)
            setBody("""{"ttl":$ttlSeconds}""")
            timeout { requestTimeoutMillis = 20_000 }
        }
        val body = resp.bodyAsText()
        if (resp.status.value == 401 || resp.status.value == 403) throw SpeechmaticsException(resp.status.value, "Speechmatics の API キーが正しくない")
        if (resp.status.value !in 200..299) throw SpeechmaticsException(resp.status.value, "Speechmatics の鍵をもらえなかった（${resp.status.value}）")
        return Json.parseToJsonElement(body).jsonObject["key_value"]?.jsonPrimitive?.contentOrNull
            ?: throw SpeechmaticsException(0, "Speechmatics の返事が読めなかった")
    }

    suspend fun checkKey(): KeyCheck = try {
        temporaryKey(60)
        KeyCheck.Ok
    } catch (e: SpeechmaticsException) {
        if (e.status == 401 || e.status == 403) KeyCheck.Invalid else KeyCheck.Failed(e.message)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        KeyCheck.Failed("通信できなかった（${e.message}）")
    }

    /** 文字起こしを始める */
    override suspend fun open(scope: CoroutineScope, language: String, listener: SpeechRecognizer.Listener): Session {
        val jwt = temporaryKey()
        val ws = client.webSocketSession("$realtimeUrl?jwt=$jwt")
        val s = Session(ws, scope, listener)
        s.start(language)
        return s
    }

    class Session internal constructor(
        private val ws: DefaultClientWebSocketSession,
        private val scope: CoroutineScope,
        private val listener: SpeechRecognizer.Listener,
    ) : SpeechSession {
        private val finals = StringBuilder()
        private var partial = ""
        private var seq = 0
        private val audio = Channel<ByteArray>(Channel.UNLIMITED)
        private val started = CompletableDeferred<Unit>()
        private val ended = CompletableDeferred<Unit>()
        private var reader: Job? = null
        private var writer: Job? = null
        /** こちらから終えた（finish / close）。それ以外で切れたら知らせる */
        private var closing = false

        /** 確定した文 */
        val text: String get() = finals.toString().trim()

        internal suspend fun start(language: String) {
            reader = scope.launch {
                try {
                    for (frame in ws.incoming) {
                        if (frame !is Frame.Text) continue
                        handle(Json.parseToJsonElement(frame.readText()).jsonObject)
                    }
                } catch (_: Exception) {
                } finally {
                    if (!started.isCompleted) started.completeExceptionally(SpeechmaticsException(0, "Speechmatics につながらなかった"))
                    else if (!closing && !ended.isCompleted) listener.onError("音声認識（Speechmatics）との接続が切れました")
                    ended.complete(Unit)
                }
            }
            val startMsg = buildJsonObject {
                put("message", "StartRecognition")
                putJsonObject("audio_format") {
                    put("type", "raw")
                    put("encoding", "pcm_s16le")
                    put("sample_rate", 16000)
                }
                putJsonObject("transcription_config") {
                    put("language", language)
                    put("enable_partials", true)
                    put("max_delay", 2)
                }
            }
            ws.outgoing.send(Frame.Text(startMsg.toString()))
            withTimeout(15_000) { started.await() }
            writer = scope.launch {
                try {
                    for (chunk in audio) {
                        ws.outgoing.send(Frame.Binary(true, chunk))
                        seq++
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (!closing) listener.onError("音声認識（Speechmatics）に音を送れませんでした")
                }
            }
        }

        private fun handle(m: JsonObject) {
            when (m["message"]?.jsonPrimitive?.contentOrNull) {
                "RecognitionStarted" -> started.complete(Unit)
                "AddPartialTranscript" -> {
                    partial = transcript(m)
                    listener.onText(text, partial)
                }
                "AddTranscript" -> {
                    finals.append(transcript(m))
                    partial = ""
                    listener.onText(text, partial)
                }
                "EndOfTranscript" -> ended.complete(Unit)
                "Error" -> {
                    val reason = m["reason"]?.jsonPrimitive?.contentOrNull ?: m["type"]?.jsonPrimitive?.contentOrNull ?: "error"
                    if (started.isCompleted) listener.onError("音声認識（Speechmatics）でエラーが起きました: $reason")
                    if (!started.isCompleted) started.completeExceptionally(SpeechmaticsException(0, "Speechmatics: $reason"))
                }
            }
        }

        private fun transcript(m: JsonObject): String =
            m["metadata"]?.jsonObject?.get("transcript")?.jsonPrimitive?.contentOrNull ?: ""

        /** グラスのマイクの音（PCM16 / 16 kHz / モノラル） */
        override fun send(pcm: ByteArray) {
            audio.trySend(pcm)
        }

        /** 話し終えた: 残りの文字が届くまで待って、確定した文を返す */
        override suspend fun finish(timeoutMs: Long): String {
            closing = true
            audio.close()
            writer?.join()
            runCatching {
                ws.outgoing.send(Frame.Text("""{"message":"EndOfStream","last_seq_no":$seq}"""))
                withTimeout(timeoutMs) { ended.await() }
            }
            close()
            return (text + if (partial.isNotEmpty() && !text.endsWith(partial)) partial else "").trim()
        }

        override fun close() {
            closing = true
            audio.close()
            scope.launch { runCatching { ws.close() } }
            reader?.cancel()
        }
    }
}

class SpeechmaticsException(val status: Int, override val message: String) : Exception(message)
