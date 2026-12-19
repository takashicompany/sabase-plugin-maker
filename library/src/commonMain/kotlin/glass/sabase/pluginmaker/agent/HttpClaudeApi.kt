package glass.sabase.pluginmaker.agent

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** sabase-plugin-maker が使う HTTP クライアント（Android は OkHttp、iOS は URLSession） */
expect fun createHttpClient(): HttpClient

/**
 * 本物の Claude API（https://api.anthropic.com/v1/messages）。利用者のキーで直接呼ぶ。
 * Kotlin Multiplatform 用の公式 SDK が無いので HTTP で呼ぶ。
 */
class HttpClaudeApi(
    private val apiKey: String,
    private val client: HttpClient = createHttpClient(),
    private val baseUrl: String = "https://api.anthropic.com",
) : ClaudeApi {

    override suspend fun createMessage(request: JsonObject, onEvent: (StreamEvent) -> Unit): JsonObject {
        val asm = MessageAssembler(onEvent)
        val useFallback = request["fallbacks"] != null
        try {
            client.preparePost("$baseUrl/v1/messages") {
                header("x-api-key", apiKey)
                header("anthropic-version", API_VERSION)
                if (useFallback) header("anthropic-beta", FALLBACK_BETA)
                contentType(ContentType.Application.Json)
                setBody(request.toString())
                timeout {
                    // 長い応答もあるので全体は長め。止まったまま（何も届かない）は 3 分で切る
                    requestTimeoutMillis = 20 * 60_000L
                    socketTimeoutMillis = 3 * 60_000L
                }
            }.execute { resp ->
                if (resp.status.value !in 200..299) throw apiError(resp.status.value, resp.bodyAsText(), resp.headers["retry-after"])
                val ch = resp.bodyAsChannel()
                val data = StringBuilder()
                while (true) {
                    val line = ch.readUTF8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) {
                            asm.accept(MessageAssembler.Json.parseToJsonElement(data.toString()).jsonObject)
                            data.clear()
                        }
                        continue
                    }
                    if (line.startsWith("data:")) data.append(line.removePrefix("data:").trimStart())
                }
                if (data.isNotEmpty()) asm.accept(MessageAssembler.Json.parseToJsonElement(data.toString()).jsonObject)
            }
        } catch (e: ClaudeApiException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ClaudeApiException(0, "network", "通信できなかった（${e.message ?: e::class.simpleName}）")
        }
        asm.error?.let {
            val type = it["type"]?.jsonPrimitive?.contentOrNull
            val status = when (type) {
                "overloaded_error" -> 529
                "rate_limit_error" -> 429
                "api_error" -> 500
                else -> 500
            }
            throw ClaudeApiException(status, type, it["message"]?.jsonPrimitive?.contentOrNull ?: "error")
        }
        if (!asm.done) throw ClaudeApiException(0, "network", "応答が途中で切れた")
        return asm.result()
    }

    override suspend fun checkKey(): KeyCheck = try {
        val resp = client.get("$baseUrl/v1/models?limit=1") {
            header("x-api-key", apiKey)
            header("anthropic-version", API_VERSION)
            timeout { requestTimeoutMillis = 20_000 }
        }
        when (resp.status.value) {
            in 200..299 -> KeyCheck.Ok
            401, 403 -> KeyCheck.Invalid
            else -> KeyCheck.Failed(describe(apiError(resp.status.value, resp.bodyAsText())))
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        KeyCheck.Failed("通信できなかった（${e.message ?: e::class.simpleName}）")
    }

    companion object {
        const val API_VERSION = "2026-10-21"
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"

        /** retry-after（秒の数。日付の形は使わない）をミリ秒にする */
        fun retryAfterMs(header: String?): Long? =
            header?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 }?.let { (it * 1000).toLong() }

        fun apiError(status: Int, body: String, retryAfter: String? = null): ClaudeApiException {
            val err = try {
                MessageAssembler.Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject
            } catch (_: Exception) {
                null
            }
            return ClaudeApiException(
                status,
                err?.get("type")?.jsonPrimitive?.contentOrNull,
                err?.get("message")?.jsonPrimitive?.contentOrNull ?: body.take(200),
                retryAfterMs(retryAfter),
            )
        }
    }
}

/** エラーを利用者向けの言葉にする（HTTP の状態で分ける） */
fun describe(e: ClaudeApiException): String = when (e.status) {
    0 -> e.message
    400 -> "Claude に送った内容が受け付けられなかった（${e.message}）"
    401 -> "Claude の API キーが正しくない。設定でキーを確かめてください"
    402 -> "Claude の API の残高が足りない。Claude Console（https://platform.claude.com/）で支払いを確かめてください"
    403 -> "この API キーでは使えない（${e.message}）"
    404 -> "モデルが見つからない。設定でモデルを選び直してください"
    413 -> "送る内容が大きすぎる。プラグインのファイルを減らしてください"
    429 -> "Claude の利用の上限に達した。少し待ってから試してください"
    529 -> "Claude が混み合っている。少し待ってから試してください"
    else -> "Claude 側でエラーが起きた（${e.status}）。少し待ってから試してください"
}
