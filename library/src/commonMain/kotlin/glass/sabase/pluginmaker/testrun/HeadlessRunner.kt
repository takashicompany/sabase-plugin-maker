package glass.sabase.pluginmaker.testrun

import glass.sabase.bridge.GlassEvent
import glass.sabase.plugin.OffscreenPlugin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 試運転でプラグインに与える操作 */
sealed interface HeadlessStep {
    /** グラスのジェスチャー。type は SINGLE_TAP / DOUBLE_TAP / HOLD */
    data class Gesture(val type: String) : HeadlessStep

    /** 時間を進める（仮の時計なので実際には待たない） */
    data class Wait(val ms: Long) : HeadlessStep

    /** スマホ側のページの要素を押す（CSS セレクター） */
    data class PhoneClick(val selector: String) : HeadlessStep

    /** スマホ側のページの入力欄に値を入れる（input と change を送る） */
    data class PhoneFill(val selector: String, val value: String) : HeadlessStep

    /** グラスからのイベントをそのまま送る（imu / mic など）。data はイベントの中身 */
    data class Event(val name: String, val data: JsonObject) : HeadlessStep

    companion object {
        /**
         * 文字で書いた操作を読む:
         * "tap" | "double_tap" | "hold" | "wait 1000" | "phone_click <selector>" | "phone_fill <selector> = <value>"
         * 読めなければ null
         */
        fun parse(s: String): HeadlessStep? {
            val t = s.trim()
            return when {
                t.equals("tap", true) || t.equals("single_tap", true) -> Gesture("SINGLE_TAP")
                t.equals("double_tap", true) -> Gesture("DOUBLE_TAP")
                t.equals("hold", true) -> Gesture("HOLD")
                t.startsWith("wait", true) -> t.substring(4).trim().removeSuffix("ms").trim().toLongOrNull()?.let { Wait(it) }
                t.startsWith("phone_click ", true) -> PhoneClick(t.substring(12).trim())
                t.startsWith("phone_fill ", true) -> {
                    val rest = t.substring(11)
                    val i = rest.indexOf(" = ")
                    if (i < 0) null else PhoneFill(rest.substring(0, i).trim(), rest.substring(i + 3))
                }
                else -> null
            }
        }
    }
}

/**
 * 試運転の依頼。
 * @param files プラグインのファイル（パス → 中身）。entry を含むこと
 * @param entry 最初に開く HTML（ファイルのパス）
 * @param steps 起動後に順に行う操作
 * @param firmware グラスのファームの版（対応していない命令を違反として報告する）
 * @param stepMs 各操作のあとに進める時間（ミリ秒、仮の時計）
 */
data class HeadlessRequest(
    val files: Map<String, ByteArray>,
    val entry: String = "index.html",
    val steps: List<HeadlessStep> = emptyList(),
    val firmware: String = "1.5.0",
    val stepMs: Long = 300,
    val startMs: Long = 500,
    val loadTimeoutMs: Long = 10_000,
)

/** 1つの操作のあとの様子 */
data class HeadlessSnapshot(
    val label: String,
    /** その操作のあいだにグラスへ送られた命令 */
    val calls: List<String>,
    /** グラスに出ているもの */
    val glass: String,
    /** スマホ側のページの文字（変わったときだけ。変わらなければ null） */
    val phone: String?,
    val note: String? = null,
)

data class HeadlessResult(
    val loaded: Boolean,
    val snapshots: List<HeadlessSnapshot>,
    val console: List<String>,
    val errors: List<String>,
    val violations: List<String>,
    val permissions: List<String>,
) {
    val ok: Boolean get() = loaded && errors.isEmpty() && violations.isEmpty()

    /** Claude などに渡す文字の報告 */
    fun toText(): String = buildString {
        if (!loaded) append("[load failed] the page did not finish loading\n")
        for (s in snapshots) {
            append("--- after ${s.label} ---\n")
            if (s.note != null) append("[note] ${s.note}\n")
            if (s.calls.isEmpty()) append("glasses commands: (none)\n") else append("glasses commands:\n").append(s.calls.joinToString("\n") { "  $it" }).append('\n')
            append("glasses now: ").append(s.glass).append('\n')
            if (s.phone != null) append("phone page:\n").append(s.phone.prependIndent("  ")).append('\n')
        }
        if (console.isNotEmpty()) append("--- console ---\n").append(console.takeLast(60).joinToString("\n")).append('\n')
        if (errors.isNotEmpty()) append("--- errors ---\n").append(errors.joinToString("\n") { "[error] $it" }).append('\n')
        if (violations.isNotEmpty()) append("--- SABERA limit problems ---\n").append(violations.distinct().joinToString("\n") { "[limit] $it" }).append('\n')
        if (permissions.isNotEmpty()) append("--- OS permission requests (denied in test run) ---\n").append(permissions.distinct().joinToString(", ")).append('\n')
        if (ok) append("result: no errors, no limit problems\n")
    }
}

/**
 * 試運転: プラグインを sabase の [OffscreenPlugin]（画面に出さない WebView、使い捨ての出どころと保存場所）で動かし、
 * グラスは [RecordingGlassCommands]（命令を記録し、グラスの上限を確かめるだけ）につなぐ。Android / iOS で同じ動き。
 * 時計は仮のもので、[HeadlessStep.Wait] で一瞬で進める。メインスレッド（Dispatchers.Main）で動かす。
 */
class HeadlessRunner(private val debuggable: Boolean = false) {
    suspend fun run(request: HeadlessRequest): HeadlessResult = withContext(Dispatchers.Main) {
        val entry = request.entry.trimStart('/')
        val files = request.files.mapValues { (path, data) ->
            if (path == entry) injectShim(data.decodeToString()).encodeToByteArray() else data
        }
        val model = GlassModel(request.firmware)
        val glass = RecordingGlassCommands(model)
        val console = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val permissions = mutableListOf<String>()
        val waiting = mutableMapOf<String, CompletableDeferred<JsonObject>>()
        val loaded = CompletableDeferred<Unit>()
        var webView: OffscreenPlugin? = null

        fun onMessage(raw: String) {
            val msg = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
            // sabera.js の命令は OffscreenPlugin の中で sabase が処理する。ここでは試運転の知らせだけ見る
            if (msg["kind"]?.jsonPrimitive?.contentOrNull != "headless") return
            when (msg["type"]?.jsonPrimitive?.contentOrNull) {
                "console" -> {
                    val lv = msg["level"]?.jsonPrimitive?.contentOrNull ?: "log"
                    if (console.size < 300) console += "[$lv] ${msg["text"]?.jsonPrimitive?.contentOrNull ?: ""}"
                    if (lv == "error" && errors.size < 50) errors += "console.error: ${msg["text"]?.jsonPrimitive?.contentOrNull ?: ""}"
                }
                "error" -> if (errors.size < 50) errors += (msg["text"]?.jsonPrimitive?.contentOrNull ?: "error")
                "permission" -> permissions += (msg["kind"]?.jsonPrimitive?.contentOrNull ?: "?")
                "loaded" -> loaded.complete(Unit)
                "advanced", "phone", "ack" -> {
                    val token = msg["token"]?.jsonPrimitive?.contentOrNull ?: return
                    waiting.remove(token)?.complete(msg)
                }
            }
        }

        var seq = 0
        suspend fun call(js: (String) -> String): JsonObject? {
            val token = "t${seq++}"
            val d = CompletableDeferred<JsonObject>()
            waiting[token] = d
            webView?.evaluate(js(token))
            return withTimeoutOrNull(5_000) { d.await() }.also { waiting.remove(token) }
        }

        suspend fun advance(ms: Long): Boolean {
            // 命令の結果（sabase → プラグイン）が届く時間を実時間で少し与えながら進める
            val r = call { "window.__sabaseHeadless && window.__sabaseHeadless.advance($ms, '$it');" }
            delay(40)
            return r != null
        }

        var lastPhone: String? = null
        suspend fun snapshot(label: String, note: String? = null): HeadlessSnapshot {
            val p = call { "window.__sabaseHeadless && window.__sabaseHeadless.phone('$it');" }
            val phone = p?.let {
                val text = it["text"]?.jsonPrimitive?.contentOrNull ?: ""
                val controls = runCatching { it["controls"]!!.jsonArray.map { c -> c.jsonPrimitive.content } }.getOrDefault(emptyList())
                buildString {
                    append(if (text.isBlank()) "(no text)" else text)
                    if (controls.isNotEmpty()) append("\ncontrols: ").append(controls.joinToString("; "))
                }
            }
            val changed = phone != lastPhone
            lastPhone = phone
            return HeadlessSnapshot(label, glass.drainCalls(), model.describe(), if (changed) phone else null, note)
        }

        val snapshots = mutableListOf<HeadlessSnapshot>()
        var ok = false
        try {
            val wv = OffscreenPlugin(files, glass, onMessage = { onMessage(it) }, debuggable = debuggable)
            webView = wv
            wv.load(entry)
            ok = withTimeoutOrNull(request.loadTimeoutMs) { loaded.await() } != null
            if (ok) {
                delay(150)
                advance(request.startMs)
                snapshots += snapshot("start")
                for (step in request.steps) {
                    var note: String? = null
                    val label = when (step) {
                        is HeadlessStep.Gesture -> {
                            glass.inject(GlassEvent("gesture", buildJsonObject { put("type", step.type) }))
                            delay(20)
                            advance(request.stepMs)
                            step.type
                        }
                        is HeadlessStep.Wait -> {
                            advance(step.ms)
                            "wait ${step.ms}ms"
                        }
                        is HeadlessStep.PhoneClick -> {
                            val r = call { "window.__sabaseHeadless.phoneClick(${JsonPrimitive(step.selector)}, '$it');" }
                            note = r?.get("error")?.jsonPrimitive?.contentOrNull?.let { "phone action failed: $it" }
                            advance(request.stepMs)
                            "phone_click ${step.selector}"
                        }
                        is HeadlessStep.PhoneFill -> {
                            val r = call {
                                "window.__sabaseHeadless.phoneFill(${JsonPrimitive(step.selector)}, ${JsonPrimitive(step.value)}, '$it');"
                            }
                            note = r?.get("error")?.jsonPrimitive?.contentOrNull?.let { "phone action failed: $it" }
                            advance(request.stepMs)
                            "phone_fill ${step.selector}"
                        }
                        is HeadlessStep.Event -> {
                            glass.inject(GlassEvent(step.name, step.data))
                            delay(20)
                            advance(request.stepMs)
                            "event ${step.name}"
                        }
                    }
                    snapshots += snapshot(label, note)
                }
            }
        } finally {
            webView?.close()
        }
        HeadlessResult(ok, snapshots, console.toList(), errors.toList(), model.violations.toList(), permissions.toList())
    }
}
