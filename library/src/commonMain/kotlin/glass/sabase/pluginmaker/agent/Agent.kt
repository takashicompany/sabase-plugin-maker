package glass.sabase.pluginmaker.agent

import glass.sabase.pluginmaker.project.FileContent
import glass.sabase.pluginmaker.project.Job
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.Usage
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** プラグインを試運転する口（sabase の試運転。テストでは台本） */
fun interface PluginTester {
    /** 結果の文（Claude に渡す報告） */
    suspend fun run(files: Map<String, String>, steps: List<String>, firmware: String): String
}

/**
 * Claude の API へ送る直前と、応答を受け取った直後に呼ばれる記録の口（画面は持たない）。
 * 受け取るのはリクエストの本文だけ（API キー・認証のヘッダーは渡さない）。
 * 記録に失敗しても、プラグイン作りは止めない
 */
interface PromptRecorder {
    /** 送る直前。記録の id を返す（[afterReply] に渡す） */
    suspend fun beforeSend(job: Job, request: JsonObject): String

    /** 応答を受け取った直後（うまくいかなかったときは response が null で error に理由） */
    suspend fun afterReply(job: Job, recordId: String, response: JsonObject?, error: String?)
}

/** 今何をしているか（画面とグラスに出す） */
enum class Phase(val label: String) {
    SENDING("Claude に送っています"),
    THINKING("考えています"),
    WRITING("返事を書いています"),
    EDITING("ファイルを書いています"),
    TESTING("試運転しています"),
    RETRYING("待ってからやり直します"),
}

data class Progress(val phase: Phase, val detail: String = "")

/**
 * 依頼 1 つを最後まで進める（Claude に送る → ツールを動かす → 送り返す の繰り返し）。
 * 往復のたびに [save] で保存する。保存された依頼を渡せば、途中から続ける。
 */
class Agent(
    private val api: ClaudeApi,
    private val tester: PluginTester,
    private val save: suspend (Job) -> Unit,
    private val clock: () -> Long,
    private val maxTurns: Int = MAX_TURNS,
    private val retryDelaysMs: List<Long> = listOf(3_000, 8_000, 20_000),
    private val onProgress: (Job, Progress) -> Unit = { _, _ -> },
    private val recorder: PromptRecorder? = null,
) {
    /** 記録する（失敗しても続ける。止める操作だけは通す） */
    private suspend fun <T> record(block: suspend (PromptRecorder) -> T): T? {
        val r = recorder ?: return null
        return try {
            block(r)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    suspend fun run(start: Job): Job {
        var job = start
        while (job.status == JobStatus.RUNNING) {
            val last = job.messages.lastOrNull()?.jsonObject
            job = if (last != null && last["role"]?.jsonPrimitive?.contentOrNull == "assistant") {
                afterAssistant(job, last)
            } else {
                callClaude(job)
            }
            job = job.copy(updatedAt = clock())
            save(job)
        }
        return job
    }

    /** 会話が user で終わっている: Claude に送る */
    private suspend fun callClaude(job0: Job): Job {
        var job = job0
        if (job.turns >= maxTurns) {
            return job.copy(
                status = JobStatus.STOPPED,
                error = "やりとりが $maxTurns 回に達したので止めました。続けるときは、もう一度頼んでください。",
            )
        }
        val request = buildRequest(job)
        var attempt = 0
        while (true) {
            onProgress(job, Progress(Phase.SENDING))
            val recordId = record { it.beforeSend(job, request) }
            try {
                val msg = api.createMessage(request) { ev ->
                    when (ev) {
                        is StreamEvent.BlockStart -> when (ev.type) {
                            "thinking", "redacted_thinking" -> onProgress(job, Progress(Phase.THINKING))
                            "text" -> onProgress(job, Progress(Phase.WRITING))
                            "tool_use" -> onProgress(
                                job,
                                Progress(if (ev.toolName == Tools.RUN) Phase.TESTING else Phase.EDITING),
                            )
                            else -> Unit
                        }
                        else -> Unit
                    }
                }
                recordId?.let { id -> record { it.afterReply(job, id, msg, null) } }
                return withResponse(job, msg)
            } catch (e: ClaudeApiException) {
                recordId?.let { id -> record { it.afterReply(job, id, null, describe(e)) } }
                if (!e.retryable || attempt >= retryDelaysMs.size) {
                    return job.copy(status = JobStatus.FAILED, error = describe(e), log = job.log + "エラー: ${describe(e)}")
                }
                // API が待つ時間（retry-after）を返したらそれに従う（長すぎるときは上限まで）
                val wait = e.retryAfterMs?.coerceIn(0, MAX_RETRY_AFTER_MS) ?: retryDelaysMs[attempt]
                attempt++
                job = job.copy(log = job.log + "${describe(e)}（${wait / 1000} 秒後にやり直し）")
                onProgress(job, Progress(Phase.RETRYING, "${wait / 1000} 秒"))
                delay(wait)
            }
        }
    }

    /** 応答を会話に足す（そのまま。断られたときは足さない） */
    private fun withResponse(job: Job, msg: JsonObject): Job {
        val model = msg["model"]?.jsonPrimitive?.contentOrNull ?: job.model
        val usageJson = msg["usage"] as? JsonObject
        val cost = Models.cost(model, usageJson)
        val usage = addUsage(job.usage, usageJson)
        val stop = msg["stop_reason"]?.jsonPrimitive?.contentOrNull
        val base = job.copy(turns = job.turns + 1, usage = usage, costUsd = job.costUsd + cost)
        if (stop == "refusal") {
            val cat = (msg["stop_details"] as? JsonObject)?.get("category")?.jsonPrimitive?.contentOrNull
            return base.copy(
                status = JobStatus.FAILED,
                error = "Claude がこの依頼を断りました" + (cat?.let { "（$it）" } ?: "") + "。頼み方を変えてみてください。",
            )
        }
        val content = forEcho(msg["content"]?.jsonArray ?: JsonArray(emptyList()))
        val assistant = buildJsonObject {
            put("role", "assistant")
            put("content", content)
        }
        val fellBack = content.any { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "fallback" }
        val note = if (fellBack) listOf("（Claude ${Models.label(job.model)} が断ったため ${Models.label(model)} が続けました）") else emptyList()
        return base.copy(messages = base.messages + assistant, lastStopReason = stop, log = base.log + note)
    }

    /** 会話が assistant で終わっている: ツールを動かすか、終わるか */
    private suspend fun afterAssistant(job: Job, assistant: JsonObject): Job {
        val content = assistant["content"]?.jsonArray ?: JsonArray(emptyList())
        val toolUses = content.map { it.jsonObject }.filter { it["type"]?.jsonPrimitive?.contentOrNull == "tool_use" }
        if (toolUses.isNotEmpty()) return runTools(job, toolUses)
        return when (job.lastStopReason) {
            // サーバー側の処理の途中: そのまま送り直すと続きが返る
            "pause_turn" -> callClaude(job)
            "max_tokens" -> callClaude(
                job.copy(messages = job.messages + userText("(Your reply was cut off by the length limit. Continue from where you stopped.)")),
            )
            else -> {
                val summary = content.mapNotNull { b ->
                    val o = b.jsonObject
                    if (o["type"]?.jsonPrimitive?.contentOrNull == "text") o["text"]?.jsonPrimitive?.contentOrNull else null
                }.joinToString("\n").trim()
                job.copy(status = JobStatus.DONE, summary = summary.ifEmpty { "できました。" })
            }
        }
    }

    private suspend fun runTools(job: Job, toolUses: List<JsonObject>): Job {
        val editor = FileEditor(job.files)
        val results = mutableListOf<JsonElement>()
        val log = job.log.toMutableList()
        for (tu in toolUses) {
            val id = tu["id"]!!.jsonPrimitive.content
            val name = tu["name"]?.jsonPrimitive?.contentOrNull
            val input = tu["input"] as? JsonObject ?: JsonObject(emptyMap())
            when (name) {
                Tools.EDITOR -> {
                    val o = editor.apply(input)
                    onProgress(job, Progress(Phase.EDITING, o.path ?: ""))
                    if (o.command != null && o.command != "view") {
                        log += if (o.isError) "編集できなかった: ${o.path}" else "編集: ${o.path}"
                    }
                    results += toolResult(id, o.text, o.isError)
                }
                Tools.RUN -> {
                    val parsed = Tools.parseRunInput(input)
                    if (parsed.isFailure) {
                        results += toolResult(id, parsed.exceptionOrNull()!!.message!!, true)
                        continue
                    }
                    val (steps, fw) = parsed.getOrThrow()
                    onProgress(job, Progress(Phase.TESTING))
                    val text = try {
                        tester.run(editor.files.toMap(), steps, fw)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "[harness error] ${e.message}"
                    }
                    log += "試運転: " + firstLine(text)
                    results += toolResult(id, clip(text), false)
                }
                else -> results += toolResult(id, "Error: unknown tool $name", true)
            }
        }
        val user = buildJsonObject {
            put("role", "user")
            put("content", JsonArray(results))
        }
        return job.copy(messages = job.messages + user, files = editor.files.toMap(), log = log, lastStopReason = null)
    }

    private fun buildRequest(job: Job): JsonObject = buildJsonObject {
        put("model", job.model)
        put("max_tokens", MAX_TOKENS)
        put("stream", true)
        putJsonArray("system") {
            add(buildJsonObject {
                put("type", "text")
                put("text", job.system)
            })
        }
        put("tools", Tools.definitions)
        put("messages", JsonArray(job.messages))
        putJsonObject("thinking") { put("type", "adaptive") }
        // プログラムを書く仕事なので考える深さを上げる（Opus 5.5 は何もしないと medium）
        putJsonObject("output_config") { put("effort", "high") }
        // 会話の前の部分をキャッシュして、往復ごとの料金を下げる
        putJsonObject("cache_control") { put("type", "ephemeral") }
        // 安全のための判定で断られたら、サーバー側で別のモデルが続ける（Haiku には無い）
        if (Models.info(job.model)?.serverFallback == true) put("fallbacks", "default")
    }

    companion object {
        const val MAX_TURNS = 40

        /** retry-after に従って待つ上限 */
        const val MAX_RETRY_AFTER_MS = 120_000L
        const val MAX_TOKENS = 32_000
        private const val MAX_RESULT_CHARS = 16_000

        /** 送り返すときの形にする: 別のモデルに切り替わった点より前の、考えた跡とツールの呼び出しは落とす */
        fun forEcho(content: JsonArray): JsonArray {
            val lastFallback = content.indexOfLast { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "fallback" }
            if (lastFallback < 0) return content
            val drop = setOf("thinking", "redacted_thinking", "connector_text", "tool_use")
            return JsonArray(
                content.filterIndexed { i, b ->
                    i >= lastFallback || b.jsonObject["type"]?.jsonPrimitive?.contentOrNull !in drop
                },
            )
        }

        fun userText(text: String): JsonObject = buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            }
        }

        /** 新しい依頼の最初のメッセージ（前の依頼の一覧と今のファイル） */
        fun firstMessage(instruction: String, earlier: List<String>, files: Map<String, String>): JsonObject {
            val text = buildString {
                if (earlier.isNotEmpty()) {
                    append("<earlier_requests>\nWhat the user asked before for this plugin (oldest first):\n")
                    earlier.takeLast(20).forEachIndexed { i, s -> append("${i + 1}. ${s.take(500)}\n") }
                    append("</earlier_requests>\n\n")
                }
                if (files.isEmpty()) {
                    append("<current_files>\n(none yet — this is a new plugin. Create index.html.)\n</current_files>\n\n")
                } else {
                    // 文字でないファイル（画像など）は中身を見せず、名前と大きさだけ伝える
                    val total = files.values.filterNot { FileContent.isBinary(it) }.sumOf { it.length }
                    append("<current_files>\n")
                    if (total <= 60_000) {
                        for ((p, c) in files.entries.sortedBy { it.key }.map { it.key to it.value }) {
                            append("=== $p ===\n" + (if (FileContent.isBinary(c)) FileContent.describe(p, c) else c) + "\n")
                        }
                    } else {
                        append("(large; view the files you need)\n")
                        for ((p, c) in files.entries.sortedBy { it.key }.map { it.key to it.value }) {
                            append(if (FileContent.isBinary(c)) "$p (binary, ${FileContent.size(c)} bytes)\n" else "$p (${c.length} chars)\n")
                        }
                    }
                    append("</current_files>\n\n")
                }
                append("<request>\n$instruction\n</request>")
            }
            return userText(text)
        }

        private fun addUsage(u: Usage, j: JsonObject?): Usage {
            if (j == null) return u
            fun n(k: String) = j[k]?.jsonPrimitive?.longOrNull ?: 0L
            return Usage(
                input = u.input + n("input_tokens"),
                output = u.output + n("output_tokens"),
                cacheRead = u.cacheRead + n("cache_read_input_tokens"),
                cacheWrite = u.cacheWrite + n("cache_creation_input_tokens"),
            )
        }

        private fun firstLine(text: String): String {
            val errs = Regex("""^\[(error|limit)]""", RegexOption.MULTILINE).findAll(text).count()
            return if (text.contains("result: no errors")) "問題なし" else if (errs > 0) "問題 $errs 件" else "完了"
        }

        private fun clip(text: String): String =
            if (text.length <= MAX_RESULT_CHARS) text else text.take(MAX_RESULT_CHARS) + "\n...(cut; ${text.length} chars total)"
    }
}

