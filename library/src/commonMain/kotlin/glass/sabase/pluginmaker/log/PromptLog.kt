package glass.sabase.pluginmaker.log

import glass.sabase.pluginmaker.agent.PromptRecorder
import glass.sabase.pluginmaker.project.Job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path

/** Claude の API へ送ったリクエスト 1 回分の記録 */
@Serializable
data class PromptRecord(
    val id: String,
    val projectId: String,
    val jobId: String,
    /** 送った時刻（ミリ秒） */
    val at: Long,
    /** その依頼の中で何回目の往復か（1 から） */
    val turn: Int,
    val model: String,
    /** 利用者の依頼の文（声で頼んだときは文字にしたあとの文） */
    val instruction: String,
    /** 指示文（システムプロンプト）の id。中身は 1 回だけ保存し、[PromptLog.system] で読む */
    val systemId: String,
    /** 渡した道具の名前 */
    val tools: List<String> = emptyList(),
    /** そのほかの送った設定（max_tokens・thinking など。指示文・会話・道具の定義は除く） */
    val options: JsonObject = JsonObject(emptyMap()),
    /** 送った会話の数 */
    val messageCount: Int = 0,
    /** [newMessages] の最初が、送った会話の何番目か（0 から）。前の回までに記録した分は入れない */
    val firstNewMessage: Int = 0,
    /** この回に新しく足された会話（送ったまま。考えた跡の署名だけは省く） */
    val newMessages: List<JsonElement> = emptyList(),
    val response: PromptResponse? = null,
)

/** 返ってきた応答の要約 */
@Serializable
data class PromptResponse(
    val at: Long,
    /** 応答の文 */
    val text: String = "",
    /** 呼んだ道具の名前 */
    val toolCalls: List<String> = emptyList(),
    val stopReason: String? = null,
    val model: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    /** うまくいかなかったときの理由 */
    val error: String? = null,
)

/**
 * プラグインを作るときに Claude の API へ送ったプロンプトの記録（プラグインごと）。
 *   <dir>/<projectId>/systems/<sha256>.txt   指示文（同じ中身は 1 つだけ）
 *   <dir>/<projectId>/requests/<時刻>-<番号>.json   リクエスト 1 回分
 *
 * - API キーなどの認証のヘッダーは記録しない（受け取るのはリクエストの本文だけ）
 * - プラグインごとに新しい [maxRecords] 件・[maxBytes] までを残し、古いものから消す
 * - 記録は付随のもの。失敗してもプラグイン作りは止めない（呼ぶ側 [glass.sabase.pluginmaker.agent.Agent] が受け止める）
 */
class PromptLog(
    private val fs: FileSystem,
    private val dir: Path,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val maxRecords: Int = MAX_RECORDS,
    private val maxBytes: Long = MAX_BYTES,
) : PromptRecorder {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val lock = Mutex()
    private var seq = 0

    /** 依頼ごとに、記録済みの会話の数（新しく足された分だけを記録するため） */
    private val recordedMessages = mutableMapOf<String, Int>()

    private fun projectDir(projectId: String): Path {
        require(projectId.isNotEmpty() && projectId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "bad id" }
        return dir / projectId
    }

    override suspend fun beforeSend(job: Job, request: JsonObject): String = lock.withLock {
        withContext(io) {
            val pdir = projectDir(job.projectId)
            val system = systemText(request)
            val systemId = system.encodeUtf8().sha256().hex()
            fs.createDirectories(pdir / "systems")
            fs.createDirectories(pdir / "requests")
            val sysFile = pdir / "systems" / "$systemId.txt"
            if (!fs.exists(sysFile)) atomicWrite(sysFile, system)

            val messages = request["messages"] as? JsonArray ?: JsonArray(emptyList())
            val known = recordedMessages[job.id]?.takeIf { it <= messages.size } ?: 0
            val now = clock()
            val id = now.toString().padStart(15, '0') + "-" + (++seq).toString().padStart(4, '0')
            val record = PromptRecord(
                id = id,
                projectId = job.projectId,
                jobId = job.id,
                at = now,
                turn = job.turns + 1,
                model = request["model"]?.jsonPrimitive?.contentOrNull ?: job.model,
                instruction = job.instruction,
                systemId = systemId,
                tools = (request["tools"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull } ?: emptyList(),
                options = JsonObject(request.filterKeys { it !in setOf("system", "messages", "tools") }),
                messageCount = messages.size,
                firstNewMessage = known,
                newMessages = messages.drop(known).map { withoutSignatures(it) },
            )
            atomicWrite(pdir / "requests" / "$id.json", json.encodeToString(PromptRecord.serializer(), record))
            recordedMessages[job.id] = messages.size
            prune(pdir)
            id
        }
    }

    override suspend fun afterReply(job: Job, recordId: String, response: JsonObject?, error: String?) = lock.withLock {
        withContext(io) {
            val file = projectDir(job.projectId) / "requests" / "$recordId.json"
            if (!fs.exists(file)) return@withContext
            val record = json.decodeFromString(PromptRecord.serializer(), fs.read(file) { readUtf8() })
            val summary = summarize(response, error).copy(at = clock())
            atomicWrite(file, json.encodeToString(PromptRecord.serializer(), record.copy(response = summary)))
        }
    }

    /** そのプラグインの記録（新しい順）。読めないものは飛ばす */
    suspend fun records(projectId: String): List<PromptRecord> = withContext(io) {
        val rdir = projectDir(projectId) / "requests"
        if (!fs.exists(rdir)) return@withContext emptyList()
        fs.list(rdir).filter { it.name.endsWith(".json") && !it.name.startsWith(".tmp-") }
            .sortedByDescending { it.name }
            .mapNotNull { p -> runCatching { json.decodeFromString(PromptRecord.serializer(), fs.read(p) { readUtf8() }) }.getOrNull() }
    }

    /** 指示文の全文（無ければ null） */
    suspend fun system(projectId: String, systemId: String): String? = withContext(io) {
        val f = projectDir(projectId) / "systems" / "$systemId.txt"
        if (fs.exists(f)) fs.read(f) { readUtf8() } else null
    }

    /** プラグインを消したとき */
    suspend fun delete(projectId: String) = lock.withLock {
        withContext(io) { fs.deleteRecursively(projectDir(projectId)) }
    }

    /** 全部消す */
    suspend fun deleteAll() = lock.withLock {
        withContext(io) { fs.deleteRecursively(dir) }
        recordedMessages.clear()
    }

    /** 記録を文字にする（共有のファイル用。指示文は同じものを 1 回だけ載せる） */
    suspend fun toText(projectId: String, records: List<PromptRecord>, title: String): String {
        val systems = records.map { it.systemId }.distinct().associateWith { system(projectId, it) ?: "(指示文の記録がありません)" }
        return format(records, systems, title)
    }

    private fun prune(pdir: Path) {
        val files = fs.list(pdir / "requests").filter { it.name.endsWith(".json") && !it.name.startsWith(".tmp-") }.sortedBy { it.name }
        val sizes = files.associateWith { fs.metadata(it).size ?: 0L }
        val systems = fs.list(pdir / "systems").filter { !it.name.startsWith(".tmp-") }
        var total = sizes.values.sum() + systems.sumOf { fs.metadata(it).size ?: 0L }
        var count = files.size
        var deleted = false
        // いちばん新しい 1 件は残す
        for (f in files.dropLast(1)) {
            if (count <= maxRecords && total <= maxBytes) break
            fs.delete(f, mustExist = false)
            count--
            total -= sizes[f] ?: 0L
            deleted = true
        }
        if (!deleted) return
        // どの記録も使わなくなった指示文を消す
        val used = fs.list(pdir / "requests").filter { it.name.endsWith(".json") && !it.name.startsWith(".tmp-") }.mapNotNull { p ->
            runCatching { json.decodeFromString(PromptRecord.serializer(), fs.read(p) { readUtf8() }).systemId }.getOrNull()
        }.toSet()
        systems.filter { it.name.removeSuffix(".txt") !in used }.forEach { fs.delete(it, mustExist = false) }
    }

    private fun atomicWrite(target: Path, text: String) {
        val tmp = target.parent!! / (".tmp-" + target.name)
        fs.write(tmp) { writeUtf8(text) }
        fs.atomicMove(tmp, target)
    }

    companion object {
        /** プラグインごとに残すリクエストの数 */
        const val MAX_RECORDS = 200

        /** プラグインごとの記録の大きさの上限 */
        const val MAX_BYTES = 5L * 1024 * 1024

        private fun systemText(request: JsonObject): String = when (val s = request["system"]) {
            is JsonPrimitive -> s.contentOrNull ?: ""
            is JsonArray -> s.joinToString("\n\n") { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull ?: it.toString() }
            else -> ""
        }

        /** 考えた跡の署名（読めない長い文字列）は省く */
        private fun withoutSignatures(message: JsonElement): JsonElement {
            val m = message as? JsonObject ?: return message
            val content = m["content"] as? JsonArray ?: return message
            return JsonObject(
                m + ("content" to JsonArray(
                    content.map { b ->
                        val o = b as? JsonObject ?: return@map b
                        when (o["type"]?.jsonPrimitive?.contentOrNull) {
                            "thinking" -> if (o.containsKey("signature")) JsonObject(o + ("signature" to JsonPrimitive("(省略)"))) else o
                            "redacted_thinking" -> JsonObject(o + ("data" to JsonPrimitive("(省略)")))
                            else -> o
                        }
                    },
                )),
            )
        }

        fun summarize(response: JsonObject?, error: String?): PromptResponse {
            val content = response?.get("content") as? JsonArray ?: JsonArray(emptyList())
            val blocks = content.mapNotNull { it as? JsonObject }
            val usage = response?.get("usage") as? JsonObject
            fun n(k: String) = (usage?.get(k) as? JsonPrimitive)?.longOrNull
            return PromptResponse(
                at = 0,
                text = blocks.filter { it["type"]?.jsonPrimitive?.contentOrNull == "text" }
                    .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }.joinToString("\n"),
                toolCalls = blocks.filter { it["type"]?.jsonPrimitive?.contentOrNull == "tool_use" }
                    .mapNotNull { it["name"]?.jsonPrimitive?.contentOrNull },
                stopReason = response?.get("stop_reason")?.jsonPrimitive?.contentOrNull,
                model = response?.get("model")?.jsonPrimitive?.contentOrNull,
                inputTokens = n("input_tokens"),
                outputTokens = n("output_tokens"),
                cacheReadTokens = n("cache_read_input_tokens"),
                cacheWriteTokens = n("cache_creation_input_tokens"),
                error = error,
            )
        }

        /** 会話 1 つを読める文にする（文・道具の呼び出し・道具の結果・考えた跡） */
        fun describeMessage(message: JsonElement): String {
            val m = message as? JsonObject ?: return message.toString()
            val role = when (m["role"]?.jsonPrimitive?.contentOrNull) {
                "user" -> "送った側（user）"
                "assistant" -> "Claude（assistant）"
                else -> m["role"]?.jsonPrimitive?.contentOrNull ?: "?"
            }
            val content = m["content"]
            val body = when (content) {
                is JsonPrimitive -> content.contentOrNull ?: ""
                is JsonArray -> content.joinToString("\n") { describeBlock(it) }
                else -> ""
            }
            return "[$role]\n$body"
        }

        private fun describeBlock(b: JsonElement): String {
            val o = b as? JsonObject ?: return b.toString()
            return when (o["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> o["text"]?.jsonPrimitive?.contentOrNull ?: ""
                "tool_use" -> "〈道具の呼び出し: ${o["name"]?.jsonPrimitive?.contentOrNull}〉\n${o["input"]}"
                "tool_result" -> {
                    val c = o["content"]
                    val text = when (c) {
                        is JsonPrimitive -> c.contentOrNull ?: ""
                        is JsonArray -> c.joinToString("\n") { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull ?: it.toString() }
                        else -> ""
                    }
                    val err = if (o["is_error"]?.jsonPrimitive?.contentOrNull == "true") "（エラー）" else ""
                    "〈道具の結果$err〉\n$text"
                }
                "thinking" -> "〈考えた跡〉\n${o["thinking"]?.jsonPrimitive?.contentOrNull ?: ""}"
                "redacted_thinking" -> "〈考えた跡（伏せられている）〉"
                else -> o.toString()
            }
        }

        /** 記録 1 件の要約の行（日時以外） */
        fun responseSummary(r: PromptResponse?): String = when {
            r == null -> "(応答の記録なし)"
            r.error != null -> "エラー: ${r.error}"
            else -> buildString {
                if (r.toolCalls.isNotEmpty()) append("呼んだ道具: ${r.toolCalls.joinToString(", ")}\n")
                r.stopReason?.let { append("止まった理由: $it\n") }
                if (r.inputTokens != null || r.outputTokens != null) {
                    append("トークン: 入力 ${r.inputTokens ?: 0} / 出力 ${r.outputTokens ?: 0}")
                    if (r.cacheReadTokens != null || r.cacheWriteTokens != null) append(" / キャッシュ読み ${r.cacheReadTokens ?: 0} / キャッシュ書き ${r.cacheWriteTokens ?: 0}")
                    append("\n")
                }
                if (r.text.isNotBlank()) append("文:\n${r.text}\n")
            }.trimEnd()
        }

        fun format(records: List<PromptRecord>, systems: Map<String, String>, title: String): String = buildString {
            append("# $title — Claude の API へ送ったプロンプト\n\n")
            append("（API キー・認証のヘッダーは記録していません。会話は、その回に新しく足された分だけを載せています）\n\n")
            val shownSystems = mutableSetOf<String>()
            for (r in records) {
                append("## ${formatTime(r.at)}　${r.model}　${r.turn} 回目\n\n")
                append("依頼: ${r.instruction}\n")
                append("渡した道具: ${r.tools.joinToString(", ").ifEmpty { "なし" }}\n")
                if (r.options.isNotEmpty()) append("設定: ${r.options}\n")
                append("\n### 指示文（システムプロンプト）\n\n")
                if (shownSystems.add(r.systemId)) {
                    append(systems[r.systemId] ?: "(指示文の記録がありません)")
                    append("\n\n")
                } else {
                    append("(上と同じ指示文。id ${r.systemId.take(12)})\n\n")
                }
                append("### 送った会話（全 ${r.messageCount} 件のうち ${r.firstNewMessage + 1} 件目から）\n\n")
                r.newMessages.forEach { append(describeMessage(it)).append("\n\n") }
                append("### 応答\n\n")
                append(responseSummary(r.response)).append("\n\n")
            }
        }

        /** 日時（日本時間。端末の時刻帯の部品を持たないため +9 時間で出す） */
        fun formatTime(ms: Long): String {
            val jst = ms.coerceAtLeast(0) + 9 * 3600_000L
            val days = jst / 86_400_000L
            val rem = jst - days * 86_400_000L
            // 1970-01-01 からの日数を年月日にする
            var z = days + 719468
            val era = z / 146097
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = doy - (153 * mp + 2) / 5 + 1
            val m = if (mp < 10) mp + 3 else mp - 9
            val y = yoe + era * 400 + if (m <= 2) 1 else 0
            z = rem / 1000
            val hh = z / 3600
            val mm = (z / 60) % 60
            val ss = z % 60
            fun p(v: Long) = v.toString().padStart(2, '0')
            return "$y-${p(m)}-${p(d)} ${p(hh)}:${p(mm)}:${p(ss)}"
        }
    }
}
