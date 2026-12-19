package glass.sabase.pluginmaker.agent

import glass.sabase.pluginmaker.project.FileContent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Claude に渡すツール */
object Tools {
    const val EDITOR = "str_replace_based_edit_tool"
    const val RUN = "run_plugin"

    const val MAX_FILES = 40
    const val MAX_FILE_CHARS = 200_000
    const val MAX_STEPS = 60

    val definitions: JsonArray = JsonArray(
        listOf(
            // ファイルの表示・作成・置き換え（Anthropic が定めたツール。形は API が知っている）
            buildJsonObject {
                put("type", "text_editor_20250728")
                put("name", EDITOR)
            },
            buildJsonObject {
                put("name", RUN)
                put(
                    "description",
                    "Run the plugin in a test harness on the phone: an offscreen WebView with a fake SABERA glasses " +
                        "that records every command and checks the SABERA limits. Returns, after each step, the commands sent, " +
                        "what the glasses show, the phone page text and controls, then console output, JavaScript errors, " +
                        "limit problems and OS permission requests. Time is virtual: 'wait N' runs timers instantly. " +
                        "Call it after every change and fix everything it reports before finishing.",
                )
                put("eager_input_streaming", true)
                putJsonObject("input_schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("steps") {
                            put("type", "array")
                            put(
                                "description",
                                "Actions in order, each one of: 'tap', 'double_tap', 'hold', 'wait <ms>', " +
                                    "'phone_click <css selector>', 'phone_fill <css selector> = <text>'. " +
                                    "A snapshot is taken after each step.",
                            )
                            putJsonObject("items") { put("type", "string") }
                        }
                        putJsonObject("firmware") {
                            put("type", "string")
                            put("description", "Glasses firmware version to emulate (default 1.5.0).")
                        }
                    }
                    put("additionalProperties", false)
                }
            },
        ),
    )

    /** run_plugin の入力を確かめる。だめなら理由（INVALID_JSON などで返す） */
    fun parseRunInput(input: JsonObject): Result<Pair<List<String>, String>> {
        if (input.containsKey("__invalid_json")) return Result.failure(IllegalArgumentException("INVALID_JSON: the tool input was not valid JSON (it may have been cut off). Send it again."))
        val unknown = input.keys - setOf("steps", "firmware")
        if (unknown.isNotEmpty()) return Result.failure(IllegalArgumentException("INVALID_INPUT: unknown fields $unknown"))
        val stepsEl = input["steps"]
        val steps = when (stepsEl) {
            null -> emptyList()
            is JsonArray -> stepsEl.map {
                val p = it as? JsonPrimitive
                if (p == null || !p.isString) return Result.failure(IllegalArgumentException("INVALID_INPUT: steps must be strings"))
                p.content
            }
            else -> return Result.failure(IllegalArgumentException("INVALID_INPUT: steps must be an array of strings"))
        }
        if (steps.size > MAX_STEPS) return Result.failure(IllegalArgumentException("INVALID_INPUT: at most $MAX_STEPS steps"))
        val fwEl = input["firmware"]
        val fw = when {
            fwEl == null -> "1.5.0"
            fwEl is JsonPrimitive && fwEl.isString && Regex("""\d+\.\d+\.\d+""").matches(fwEl.content) -> fwEl.content
            else -> return Result.failure(IllegalArgumentException("INVALID_INPUT: firmware must look like 1.5.0"))
        }
        return Result.success(steps to fw)
    }
}

/**
 * ファイル編集ツール（text_editor_20250728）を、プラグインのファイル（パス → 中身）に当てる。
 * パスはプラグインのフォルダの中だけ（`/index.html` も `index.html` も同じ）。
 */
class FileEditor(initial: Map<String, String>) {
    val files: MutableMap<String, String> = initial.toMutableMap()
    var changed = false
        private set

    /** 結果の文（エラーなら is_error で返す） */
    data class Outcome(val text: String, val isError: Boolean, val path: String?, val command: String?)

    fun apply(input: JsonObject): Outcome {
        if (input.containsKey("__invalid_json")) return err("INVALID_JSON: the tool input was not valid JSON (it may have been cut off). Send it again, in smaller pieces if it was long.")
        val command = input["command"]?.jsonPrimitive?.contentOrNull ?: return err("missing command")
        val rawPath = input["path"]?.jsonPrimitive?.contentOrNull ?: return err("missing path")
        val path = normalize(rawPath)
        val outcome = when (command) {
            "view" -> view(path, input)
            "create" -> create(path, input)
            "str_replace" -> replace(path, input)
            "insert" -> insert(path, input)
            else -> err("unknown command: $command (use view, create, str_replace or insert)")
        }
        return outcome.copy(path = path, command = command)
    }

    private fun err(msg: String) = Outcome("Error: $msg", true, null, null)
    private fun ok(msg: String) = Outcome(msg, false, null, null)

    private fun view(path: String, input: JsonObject): Outcome {
        if (path.isEmpty()) {
            if (files.isEmpty()) return ok("(no files yet)")
            return ok(
                files.keys.sorted().joinToString("\n") {
                    val c = files[it]!!
                    if (FileContent.isBinary(c)) "$it (binary, ${FileContent.size(c)} bytes)" else "$it (${c.length} chars)"
                },
            )
        }
        val dirFiles = files.keys.filter { it.startsWith("$path/") }
        val text = files[path] ?: return if (dirFiles.isNotEmpty()) ok(dirFiles.sorted().joinToString("\n")) else err("$path does not exist")
        if (FileContent.isBinary(text)) return ok(FileContent.describe(path, text))
        val lines = text.split("\n")
        val range = input["view_range"] as? JsonArray
        var from = 1
        var to = lines.size
        if (range != null && range.size == 2) {
            from = range[0].jsonPrimitive.intOrNull ?: 1
            to = (range[1].jsonPrimitive.intOrNull ?: -1).let { if (it == -1) lines.size else it }
            if (from < 1 || from > lines.size || to < from) return err("invalid view_range $range for ${lines.size} lines")
            to = minOf(to, lines.size)
        }
        return ok((from..to).joinToString("\n") { "$it\t${lines[it - 1]}" })
    }

    private fun create(path: String, input: JsonObject): Outcome {
        if (!validPath(path)) return err("invalid path: $path (use a relative path inside the plugin, like index.html or js/app.js)")
        val text = input["file_text"]?.jsonPrimitive?.contentOrNull ?: return err("missing file_text")
        if (text.length > MAX_CHARS) return err("file too large (${text.length} chars, max $MAX_CHARS)")
        if (!files.containsKey(path) && files.size >= Tools.MAX_FILES) return err("too many files (max ${Tools.MAX_FILES})")
        val existed = files.containsKey(path)
        files[path] = text
        changed = true
        return ok(if (existed) "Overwrote $path" else "Created $path")
    }

    private fun replace(path: String, input: JsonObject): Outcome {
        val text = files[path] ?: return err("$path does not exist")
        if (FileContent.isBinary(text)) return err(binaryError(path))
        val old = input["old_str"]?.jsonPrimitive?.contentOrNull ?: return err("missing old_str")
        val new = input["new_str"]?.jsonPrimitive?.contentOrNull ?: ""
        if (old.isEmpty()) return err("old_str is empty")
        var count = 0
        var at = text.indexOf(old)
        while (at >= 0 && count < 2) {
            count++
            at = text.indexOf(old, at + 1)
        }
        if (count == 0) return err("No match for old_str in $path. View the file and copy the text exactly.")
        if (count > 1) return err("old_str matches more than one place in $path. Include more surrounding text so it is unique.")
        val updated = text.replaceFirst(old, new)
        if (updated.length > MAX_CHARS) return err("file would be too large")
        files[path] = updated
        changed = true
        return ok("Edited $path")
    }

    private fun insert(path: String, input: JsonObject): Outcome {
        val text = files[path] ?: return err("$path does not exist")
        if (FileContent.isBinary(text)) return err(binaryError(path))
        val line = input["insert_line"]?.jsonPrimitive?.intOrNull ?: return err("missing insert_line")
        val add = (input["insert_text"] ?: input["new_str"])?.jsonPrimitive?.contentOrNull ?: return err("missing insert_text")
        val lines = text.split("\n").toMutableList()
        if (line < 0 || line > lines.size) return err("insert_line must be between 0 and ${lines.size}")
        lines.addAll(line, add.split("\n"))
        files[path] = lines.joinToString("\n")
        changed = true
        return ok("Inserted into $path after line $line")
    }

    private fun binaryError(path: String) =
        "$path is a binary file (image, sound, font ...). It cannot be edited; use it by its path. " +
            "Only overwrite it with create if you really mean to replace it with a text file."

    companion object {
        const val MAX_CHARS = Tools.MAX_FILE_CHARS

        fun normalize(p: String): String {
            var s = p.trim().replace('\\', '/')
            while (s.startsWith("./")) s = s.removePrefix("./")
            s = s.trimStart('/')
            if (s == ".") s = ""
            return s.trimEnd('/')
        }

        fun validPath(p: String): Boolean =
            p.isNotEmpty() && p.length <= 120 && p.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
                Regex("""[A-Za-z0-9._\-/]+""").matches(p)
    }
}

/** tool_result のかたまり */
fun toolResult(id: String, text: String, isError: Boolean): JsonObject = buildJsonObject {
    put("type", "tool_result")
    put("tool_use_id", id)
    putJsonArray("content") {
        add(buildJsonObject {
            put("type", "text")
            put("text", text)
        })
    }
    if (isError) put("is_error", true)
}
