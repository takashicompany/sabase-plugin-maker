package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.agent.ClaudeApi
import glass.sabase.pluginmaker.agent.KeyCheck
import glass.sabase.pluginmaker.agent.MessageAssembler
import glass.sabase.pluginmaker.agent.StreamEvent
import glass.sabase.pluginmaker.keys.KeyStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class MemorySecrets : KeyStore {
    val map = mutableMapOf<String, String>()
    /** true にすると保存に失敗する（前の値が残る） */
    var failWrites = false
    override var insecure = false
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?): Boolean {
        if (failWrites) return false
        if (value == null) map.remove(key) else map[key] = value
        return true
    }
    override fun clear() = map.clear()
}

class FakePublisher : PluginPublisher {
    val published = mutableMapOf<String, Map<String, String>>()
    val titles = mutableMapOf<String, String>()
    var publishCount = 0
    override fun publish(id: String, title: String, files: Map<String, String>, description: String) {
        published[id] = files
        titles[id] = title
        publishCount++
    }
    override fun unpublish(id: String) {
        published.remove(id)
    }
}

/** 台本どおりに答える Claude（応答はいったん SSE のイベントに分けてから組み立て直す） */
class ScriptedClaude(private val script: List<suspend (JsonObject) -> JsonObject>) : ClaudeApi {
    val requests = mutableListOf<JsonObject>()
    var keyOk = true

    override suspend fun createMessage(request: JsonObject, onEvent: (StreamEvent) -> Unit): JsonObject {
        requests += request
        val i = requests.size - 1
        check(i < script.size) { "台本が足りない（${i + 1} 回目）" }
        val msg = script[i](request)
        val asm = MessageAssembler(onEvent)
        toEvents(msg).forEach { asm.accept(it) }
        return asm.result()
    }

    override suspend fun checkKey(): KeyCheck = if (keyOk) KeyCheck.Ok else KeyCheck.Invalid
}

fun textBlock(t: String) = buildJsonObject {
    put("type", "text")
    put("text", t)
}

fun toolUse(id: String, name: String, input: JsonObject) = buildJsonObject {
    put("type", "tool_use")
    put("id", id)
    put("name", name)
    put("input", input)
}

fun edit(id: String, vararg kv: Pair<String, Any>) = toolUse(
    id,
    "str_replace_based_edit_tool",
    buildJsonObject { kv.forEach { (k, v) -> if (v is Int) put(k, v) else put(k, v.toString()) } },
)

fun runPlugin(id: String, vararg steps: String) = toolUse(
    id,
    "run_plugin",
    buildJsonObject { put("steps", JsonArray(steps.map { JsonPrimitive(it) })) },
)

fun message(stop: String, vararg blocks: JsonObject, model: String = "claude-opus-5-5") = buildJsonObject {
    put("id", "msg_test")
    put("type", "message")
    put("role", "assistant")
    put("model", model)
    put("content", JsonArray(blocks.toList()))
    put("stop_reason", stop)
    putJsonObject("usage") {
        put("input_tokens", 1000)
        put("output_tokens", 500)
        put("cache_read_input_tokens", 2000)
    }
}

/** 応答を、API が流すのと同じ形のイベントに分ける */
fun toEvents(msg: JsonObject): List<JsonObject> {
    val out = mutableListOf<JsonObject>()
    val content = msg["content"] as JsonArray
    val start = JsonObject(msg.toMutableMap().apply {
        put("content", JsonArray(emptyList()))
        remove("stop_reason")
    })
    out += buildJsonObject {
        put("type", "message_start")
        put("message", start)
    }
    content.forEachIndexed { i, el ->
        val b = el.jsonObject
        val type = (b["type"] as JsonPrimitive).content
        val head: JsonObject = when (type) {
            "text" -> buildJsonObject { put("type", "text"); put("text", "") }
            "tool_use" -> JsonObject(b.toMutableMap().apply { put("input", JsonObject(emptyMap())) })
            else -> b
        }
        out += buildJsonObject {
            put("type", "content_block_start")
            put("index", i)
            put("content_block", head)
        }
        when (type) {
            "text" -> (b["text"] as JsonPrimitive).content.chunked(7).forEach { part ->
                out += delta(i, buildJsonObject { put("type", "text_delta"); put("text", part) })
            }
            "tool_use" -> b["input"].toString().chunked(11).forEach { part ->
                out += delta(i, buildJsonObject { put("type", "input_json_delta"); put("partial_json", part) })
            }
        }
        out += buildJsonObject {
            put("type", "content_block_stop")
            put("index", i)
        }
    }
    out += buildJsonObject {
        put("type", "message_delta")
        putJsonObject("delta") { put("stop_reason", msg["stop_reason"]!!) }
        put("usage", msg["usage"]!!)
    }
    out += buildJsonObject { put("type", "message_stop") }
    return out
}

private fun delta(i: Int, d: JsonElement) = buildJsonObject {
    put("type", "content_block_delta")
    put("index", i)
    put("delta", d)
}
