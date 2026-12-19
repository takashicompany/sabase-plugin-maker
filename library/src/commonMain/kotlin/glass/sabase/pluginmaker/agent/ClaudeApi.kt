package glass.sabase.pluginmaker.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 応答が流れてくる途中の知らせ（画面の「今何をしているか」に使う） */
sealed interface StreamEvent {
    /** 新しいかたまりが始まった（text / thinking / tool_use / fallback など） */
    data class BlockStart(val type: String, val toolName: String?) : StreamEvent

    /** 文が届いた */
    data class Text(val text: String) : StreamEvent

    /** ツールの入力が届いている（届いた文字数） */
    data class ToolInput(val chars: Int) : StreamEvent
}

/** Claude の API が返したエラー（HTTP の状態で分ける。文面では分けない） */
class ClaudeApiException(
    val status: Int,
    val type: String?,
    override val message: String,
    /** API が返した待つ時間（retry-after。無ければ null） */
    val retryAfterMs: Long? = null,
) : Exception(message) {
    /** 待ってやり直せば通るかもしれない */
    val retryable: Boolean get() = status == 0 || status == 408 || status == 429 || status >= 500
}

/** キーを確かめた結果 */
sealed interface KeyCheck {
    data object Ok : KeyCheck
    data object Invalid : KeyCheck
    data class Failed(val message: String) : KeyCheck
}

/**
 * Claude の Messages API。本物は [HttpClaudeApi]。テストやデバッグ用の台本どおりに答えるものに差し替えられる。
 */
interface ClaudeApi {
    /** 1回の応答を流して受け取り、組み上がった応答（message の JSON）を返す */
    suspend fun createMessage(request: JsonObject, onEvent: (StreamEvent) -> Unit): JsonObject

    /** キーが使えるか（料金のかからない一覧の取得で確かめる） */
    suspend fun checkKey(): KeyCheck
}

/**
 * 流れてくるイベント（SSE の data）から応答を組み立てる。
 * かたまり（content block）は受け取ったまま返す（あとで同じものを送り返すため）。
 */
class MessageAssembler(private val onEvent: (StreamEvent) -> Unit = {}) {
    private var message: JsonObject? = null
    private val blocks = mutableListOf<MutableMap<String, JsonElement>>()
    private val partialJson = mutableMapOf<Int, StringBuilder>()
    private var stopReason: JsonElement? = null
    private var stopDetails: JsonElement? = null
    private var usage = mutableMapOf<String, JsonElement>()
    var error: JsonObject? = null
        private set
    var done = false
        private set

    fun accept(event: JsonObject) {
        when (event["type"]?.jsonPrimitive?.contentOrNull) {
            "message_start" -> {
                val m = event["message"]!!.jsonObject
                message = m
                (m["usage"] as? JsonObject)?.let { usage.putAll(it) }
            }
            "content_block_start" -> {
                val i = event["index"]!!.jsonPrimitive.content.toInt()
                val b = event["content_block"]!!.jsonObject.toMutableMap()
                while (blocks.size <= i) blocks += mutableMapOf()
                blocks[i] = b
                val type = b["type"]?.jsonPrimitive?.contentOrNull ?: ""
                onEvent(StreamEvent.BlockStart(type, b["name"]?.jsonPrimitive?.contentOrNull))
            }
            "content_block_delta" -> {
                val i = event["index"]!!.jsonPrimitive.content.toInt()
                val d = event["delta"]!!.jsonObject
                val b = blocks[i]
                when (d["type"]?.jsonPrimitive?.contentOrNull) {
                    "input_json_delta" -> {
                        val sb = partialJson.getOrPut(i) { StringBuilder() }
                        sb.append(d["partial_json"]?.jsonPrimitive?.contentOrNull ?: "")
                        onEvent(StreamEvent.ToolInput(sb.length))
                    }
                    else -> {
                        // text_delta / thinking_delta / signature_delta など: 文字の項目は後ろに足す
                        for ((k, v) in d) {
                            if (k == "type") continue
                            if (v is JsonPrimitive && v.isString) {
                                val prev = (b[k] as? JsonPrimitive)?.contentOrNull ?: ""
                                b[k] = JsonPrimitive(prev + v.content)
                                if (k == "text") onEvent(StreamEvent.Text(v.content))
                            } else {
                                val list = (b[k + "s"] as? JsonArray)?.toMutableList() ?: mutableListOf()
                                list += v
                                b[k + "s"] = JsonArray(list)
                            }
                        }
                    }
                }
            }
            "content_block_stop" -> {
                val i = event["index"]!!.jsonPrimitive.content.toInt()
                val raw = partialJson.remove(i)
                if (raw != null) {
                    val b = blocks[i]
                    b["input"] = try {
                        if (raw.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(raw.toString())
                    } catch (_: Exception) {
                        // 途中で切れた入力。ツールを動かす側が INVALID_JSON として返す
                        buildJsonObject { put("__invalid_json", JsonPrimitive(raw.toString())) }
                    }
                }
            }
            "message_delta" -> {
                val d = event["delta"]?.jsonObject
                d?.get("stop_reason")?.let { stopReason = it }
                d?.get("stop_details")?.let { stopDetails = it }
                (event["usage"] as? JsonObject)?.let { usage.putAll(it) }
            }
            "message_stop" -> done = true
            "error" -> error = event["error"]?.jsonObject
            else -> Unit // ping など
        }
    }

    fun result(): JsonObject {
        val m = message ?: error("応答の始まり（message_start）が届いていない")
        return JsonObject(
            m.toMutableMap().apply {
                put("content", JsonArray(blocks.map { JsonObject(it) }))
                stopReason?.let { put("stop_reason", it) }
                stopDetails?.let { put("stop_details", it) }
                put("usage", JsonObject(usage))
            },
        )
    }

    companion object {
        val Json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    }
}
