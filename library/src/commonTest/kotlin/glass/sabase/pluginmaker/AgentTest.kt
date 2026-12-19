package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.project.BlobStore
import glass.sabase.pluginmaker.project.FileContent
import glass.sabase.pluginmaker.agent.Agent
import glass.sabase.pluginmaker.agent.ClaudeApiException
import glass.sabase.pluginmaker.agent.FileEditor
import glass.sabase.pluginmaker.agent.MessageAssembler
import glass.sabase.pluginmaker.agent.Models
import glass.sabase.pluginmaker.agent.PluginTester
import glass.sabase.pluginmaker.agent.SystemPrompt
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.ProjectRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentTest {
    private val buggy = "<!doctype html><html><head><script src=\"../../sdk/sabera.js\"></script></head><body>" +
        "<script>sabera.ready().then(() => { sabera.enterEmptyScreenPage(); sabera.sendEmptyScreenContent(helo); });</script></body></html>"

    /** 試運転の代わり: helo が残っていれば JS のエラーを返す */
    private val tester = PluginTester { files, steps, _ ->
        val html = files["index.html"] ?: return@PluginTester "[load failed] no index.html"
        if (html.contains("(helo)")) "--- after start ---\n--- errors ---\n[error] ReferenceError: helo is not defined\n"
        else "--- after start ---\nglasses now: \"hello\"\nsteps: $steps\nresult: no errors, no limit problems\n"
    }

    private fun lastToolResultText(req: JsonObject): String {
        val last = req["messages"]!!.jsonArray.last().jsonObject
        assertEquals("user", last["role"]!!.jsonPrimitive.content)
        return last["content"]!!.jsonArray.joinToString("\n") { b ->
            b.jsonObject["content"]?.jsonArray?.joinToString { it.jsonObject["text"]!!.jsonPrimitive.content } ?: ""
        }
    }

    private class Env(val scope: TestScope, val fs: FakeFileSystem = FakeFileSystem(), val secrets: MemorySecrets = MemorySecrets()) {
        val publisher = FakePublisher()
        var now = 1_000L
        val errors = mutableListOf<Throwable>()
        // 依頼を動かす場所（落ちたときを真似るために、テストの外で例外を受け止める）
        val runScope = CoroutineScope(scope.coroutineContext + SupervisorJob() + CoroutineExceptionHandler { _, e -> errors += e })

        fun service(
            claude: ScriptedClaude,
            tester: PluginTester,
            builtIn: BuiltInKeys = BuiltInKeys(),
            maxTurns: Int = 40,
            doubleTapClosesPlugin: Boolean = false,
        ) =
            PluginMakerService(
                repo = ProjectRepository(fs, "/pm".toPath(), UnconfinedTestDispatcher(scope.testScheduler)) { now++ },
                publisher = publisher,
                secrets = secrets,
                tester = tester,
                claudeFactory = { claude },
                speechKeyCheck = { glass.sabase.pluginmaker.agent.KeyCheck.Ok },
                builtIn = builtIn,
                scope = runScope,
                clock = { now++ },
                maxTurns = maxTurns,
                retryDelaysMs = listOf(0, 0, 0),
                doubleTapClosesPlugin = doubleTapClosesPlugin,
            )
    }

    @Test
    fun editsThenTestFindsErrorThenFixThenDone() = runTest(UnconfinedTestDispatcher()) {
        val claude = ScriptedClaude(
            listOf(
                { message("tool_use", textBlock("作ります。"), edit("t1", "command" to "create", "path" to "/index.html", "file_text" to buggy)) },
                { message("tool_use", runPlugin("t2", "tap", "wait 1000")) },
                { req ->
                    assertTrue(lastToolResultText(req).contains("ReferenceError: helo is not defined"))
                    message("tool_use", edit("t3", "command" to "str_replace", "path" to "index.html", "old_str" to "(helo)", "new_str" to "('hello')"))
                },
                { message("tool_use", runPlugin("t4", "tap")) },
                { req ->
                    assertTrue(lastToolResultText(req).contains("result: no errors"))
                    message("end_turn", textBlock("グラスに hello と出すプラグインです。"))
                },
            ),
        )
        val env = Env(this)
        val svc = env.service(claude, tester)
        svc.setClaudeKey("sk-test")
        val p = svc.createProject()
        assertNull(svc.send(p.id, "グラスに hello と出して"))
        advanceUntilIdle()

        val done = svc.repo.project(p.id)!!
        assertNull(done.runningJobId)
        assertTrue(done.files["index.html"]!!.contains("('hello')"))
        assertEquals(1, done.versions.size)
        assertTrue(done.versions[0].published)
        assertEquals(done.files, env.publisher.published[svc.storeId(p.id)])
        assertEquals("assistant", done.chat.last().role)
        assertEquals("グラスに hello と出すプラグインです。", done.chat.last().text)
        assertTrue(done.costUsd > 0)
        val job = svc.repo.jobsOf(p.id).single()
        assertEquals(JobStatus.DONE, job.status)
        assertEquals(5, job.turns)
        assertEquals(5, claude.requests.size)

        // 送った内容: 決まり・ツール・設定
        val req = claude.requests.first()
        assertEquals("claude-opus-5-5", req["model"]!!.jsonPrimitive.content)
        assertEquals("high", req["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals("adaptive", req["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("default", req["fallbacks"]!!.jsonPrimitive.content)
        assertTrue(req["system"].toString().contains("sabera.ready"))
        // 送り返す会話は、受け取ったまま後ろに足していく（前を書き換えない）
        val r5 = claude.requests[4]["messages"]!!.jsonArray
        val r4 = claude.requests[3]["messages"]!!.jsonArray
        assertEquals(r4, JsonArray(r5.take(r4.size)))
    }

    @Test
    fun versionsAndRestore() = runTest(UnconfinedTestDispatcher()) {
        val claude = ScriptedClaude(
            listOf(
                { message("tool_use", edit("a", "command" to "create", "path" to "index.html", "file_text" to "v1")) },
                { message("end_turn", textBlock("1")) },
                { req ->
                    // 2 回目の依頼には前の依頼と今のファイルが入る
                    val first = req["messages"]!!.jsonArray.first().toString()
                    assertTrue(first.contains("earlier_requests") && first.contains("はじめ") && first.contains("=== index.html ===\\nv1"))
                    message("tool_use", edit("b", "command" to "str_replace", "path" to "index.html", "old_str" to "v1", "new_str" to "v2"))
                },
                { message("end_turn", textBlock("2")) },
                { message("end_turn", textBlock("ファイルは変えずに答えだけ")) },
            ),
        )
        val env = Env(this)
        val svc = env.service(claude, tester)
        svc.setClaudeKey("k")
        val p = svc.createProject("テスト")
        svc.send(p.id, "はじめ"); advanceUntilIdle()
        svc.send(p.id, "つぎ"); advanceUntilIdle()
        svc.send(p.id, "質問だけ"); advanceUntilIdle()
        var cur = svc.repo.project(p.id)!!
        assertEquals(listOf(1, 2), cur.versions.map { it.number }) // ファイルが変わらない依頼は版を作らない
        assertEquals("v2", cur.files["index.html"])

        assertNull(svc.restore(p.id, 1))
        cur = svc.repo.project(p.id)!!
        assertEquals(3, cur.versions.last().number)
        assertEquals("restore", cur.versions.last().source)
        assertEquals("v1", cur.files["index.html"])
        assertEquals("v1", env.publisher.published[svc.storeId(p.id)]!!["index.html"])

        assertNull(svc.editFile(p.id, "index.html", "hand"))
        cur = svc.repo.project(p.id)!!
        assertEquals(4, cur.versions.last().number)
        assertEquals("hand", env.publisher.published[svc.storeId(p.id)]!!["index.html"])

        // 名前を変える・消す
        assertNull(svc.rename(p.id, "新しい名前"))
        assertEquals("新しい名前", env.publisher.titles[svc.storeId(p.id)])
        svc.delete(p.id)
        assertNull(svc.repo.project(p.id))
        assertFalse(svc.storeId(p.id) in env.publisher.published)
    }

    @Test
    fun userNameIsKeptAndChecked() = runTest(UnconfinedTestDispatcher()) {
        val claude = ScriptedClaude(
            listOf(
                { message("tool_use", edit("a", "command" to "create", "path" to "index.html", "file_text" to "v1")) },
                { message("end_turn", textBlock("1")) },
                { message("end_turn", textBlock("2")) },
            ),
        )
        val env = Env(this)
        val svc = env.service(claude, tester)
        svc.setClaudeKey("k")
        // 名前を付けてから最初の依頼を送っても、依頼から名前を作らない（「新しいプラグイン」で始まる名前でも）
        val p = svc.createProject()
        assertNull(svc.rename(p.id, "  新しいプラグインだけど自分で付けた  "))
        svc.send(p.id, "タップで数が増えるカウンター"); advanceUntilIdle()
        assertEquals("新しいプラグインだけど自分で付けた", svc.repo.project(p.id)!!.name)
        assertEquals("新しいプラグインだけど自分で付けた", env.publisher.titles[svc.storeId(p.id)])
        // 直しを頼んでも変わらない
        svc.send(p.id, "色を変えて"); advanceUntilIdle()
        assertEquals("新しいプラグインだけど自分で付けた", svc.repo.project(p.id)!!.name)

        // 空・長すぎる・改行は断る（前の名前のまま）
        assertNotNull(svc.rename(p.id, "   "))
        assertNotNull(svc.rename(p.id, "あ".repeat(PluginMakerService.MAX_NAME_LENGTH + 1)))
        assertNotNull(svc.rename(p.id, "1行目\n2行目"))
        assertNull(svc.rename(p.id, "あ".repeat(PluginMakerService.MAX_NAME_LENGTH)))
        assertEquals(PluginMakerService.MAX_NAME_LENGTH, svc.repo.project(p.id)!!.name.length)

        // 受け取ったプラグインも変えられ、アプリを終了しても残る
        val imported = svc.importProject("受け取った", mapOf("index.html" to "x"))
        assertNull(svc.rename(imported.id, "自分の名前"))
        assertEquals("自分の名前", env.publisher.titles[svc.storeId(imported.id)])
        val again = env.service(claude, tester)
        assertEquals("自分の名前", again.repo.project(imported.id)!!.name)
        assertTrue(again.repo.project(imported.id)!!.nameByUser)
        assertNotNull(svc.rename("nope", "x"))
    }

    @Test
    fun importedPluginBecomesVersionOneAndCanBeEdited() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val svc = env.service(ScriptedClaude(emptyList()), tester)
        val p = svc.importProject("受け取った", mapOf("index.html" to "<p>x</p>", "app.js" to "1"), "説明")
        val cur = svc.repo.project(p.id)!!
        assertEquals("受け取った", cur.name)
        assertEquals(listOf(1), cur.versions.map { it.number })
        assertEquals("import", cur.versions.single().source)
        assertEquals(1, cur.publishedVersion)
        assertEquals("<p>x</p>", env.publisher.published[svc.storeId(p.id)]!!["index.html"])
        // あとから手で直すと版 2
        assertNull(svc.editFile(p.id, "app.js", "2"))
        assertEquals(2, svc.repo.project(p.id)!!.versions.last().number)
    }

    @Test
    fun binaryFilesSurviveClaudeEditsAndAreNotShownToClaude() = runTest(UnconfinedTestDispatcher()) {
        val png = ByteArray(300) { (it * 7).toByte() }
        var firstRequest = ""
        val claude = ScriptedClaude(
            listOf(
                { req ->
                    firstRequest = req["messages"]!!.jsonArray.first().toString()
                    message("tool_use", edit("v", "command" to "view", "path" to "img/logo.png"))
                },
                { message("tool_use", edit("r", "command" to "str_replace", "path" to "img/logo.png", "old_str" to "a", "new_str" to "b")) },
                { message("tool_use", edit("e", "command" to "str_replace", "path" to "index.html", "old_str" to "v1", "new_str" to "v2")) },
                { message("end_turn", textBlock("直しました")) },
            ),
        )
        val env = Env(this)
        val svc = env.service(claude, tester)
        svc.setClaudeKey("k")
        val p = svc.importProject("画像つき", mapOf("index.html" to "<img src=\"img/logo.png\">v1", "img/logo.png" to FileContent.binary(png)))
        svc.send(p.id, "直して"); advanceUntilIdle()
        // Claude には中身を見せない（名前と大きさだけ）
        assertTrue(firstRequest.contains("binary file: img/logo.png, 300 bytes"), firstRequest)
        assertFalse(firstRequest.contains(FileContent.BINARY_PREFIX.drop(1)))
        val cur = svc.repo.project(p.id)!!
        assertEquals(2, cur.versions.last().number)
        assertTrue(cur.files["index.html"]!!.endsWith("v2"))
        // 画像はそのまま次の版へ。公開したものも元のバイト列に戻る
        assertTrue(png.contentEquals(FileContent.bytes(cur.files["img/logo.png"]!!)))
        assertTrue(png.contentEquals(FileContent.bytes(env.publisher.published[svc.storeId(p.id)]!!["img/logo.png"]!!)))
    }

    @Test
    fun blobsAreStoredOnceAndCollected() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val blobs = BlobStore(env.fs, "/pm-blobs".toPath())
        FileContent.blobStore = blobs
        try {
            val big = ByteArray(200_000) { (it % 251).toByte() }
            val svc = env.service(ScriptedClaude(emptyList()), tester)
            val p = svc.importProject("大きい", mapOf("index.html" to "v1", "a.png" to FileContent.binary(big)))
            // 手で直して版を重ねても、中身の置き場は 1 つだけ。プロジェクトの JSON は小さい
            repeat(5) { assertNull(svc.editFile(p.id, "index.html", "v${it + 2}")) }
            assertEquals(6, svc.repo.project(p.id)!!.versions.size)
            assertEquals(1, env.fs.list("/pm-blobs".toPath()).size)
            assertTrue(env.fs.list("/pm/projects".toPath()).all { env.fs.metadata(it).size!! < 20_000 })
            val c = svc.repo.project(p.id)!!.files["a.png"]!!
            assertEquals(200_000L, FileContent.size(c))
            assertTrue(big.contentEquals(FileContent.bytes(c)))
            assertEquals(0, blobs.collectGarbage(svc.repo.referencedBlobs()))
            // プラグインを消すと片づけられる
            svc.delete(p.id)
            assertEquals(1, blobs.collectGarbage(svc.repo.referencedBlobs()))
            assertEquals(0, env.fs.list("/pm-blobs".toPath()).size)
        } finally {
            FileContent.blobStore = null
        }
    }

    @Test
    fun fileContentRoundTrip() {
        for (n in listOf(0, 1, 2, 3, 100, 1001)) {
            val b = ByteArray(n) { (it * 31 + 5).toByte() }
            val c = FileContent.binary(b)
            assertTrue(FileContent.isBinary(c))
            assertEquals(n.toLong(), FileContent.size(c))
            assertTrue(b.contentEquals(FileContent.bytes(c)))
        }
        assertFalse(FileContent.isBinary("<p>x</p>"))
        assertEquals(4L, FileContent.size("あa"))
        val ed = FileEditor(mapOf("a.png" to FileContent.binary(byteArrayOf(1, 2, 3))))
        val viewed = ed.apply(buildJsonObject { put("command", "view"); put("path", "a.png") })
        assertFalse(viewed.isError)
        assertTrue(viewed.text.contains("binary file"))
        val list = ed.apply(buildJsonObject { put("command", "view"); put("path", "") })
        assertTrue(list.text.contains("a.png (binary, 3 bytes)"), list.text)
        assertTrue(ed.apply(buildJsonObject { put("command", "insert"); put("path", "a.png"); put("insert_line", 0); put("insert_text", "x") }).isError)
        assertFalse(ed.changed)
    }

    private class Kill : Throwable("アプリが落ちた")

    @Test
    fun resumesAfterTheAppIsKilled() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val first = ScriptedClaude(
            listOf(
                { message("tool_use", edit("a", "command" to "create", "path" to "index.html", "file_text" to buggy)) },
                { message("tool_use", runPlugin("b")) },
                { throw Kill() }, // 3 回目の往復の途中でアプリが落ちる
            ),
        )
        val svc1 = env.service(first, tester)
        svc1.setClaudeKey("k")
        val p = svc1.createProject()
        svc1.send(p.id, "作って")
        advanceUntilIdle()
        assertTrue(env.errors.single() is Kill)
        val saved = svc1.repo.jobsOf(p.id).single()
        assertEquals(JobStatus.RUNNING, saved.status)
        assertEquals(2, saved.turns)
        assertTrue(saved.files["index.html"]!!.contains("helo"))

        // アプリをもう一度起動: 保存したところから続ける（最初からやり直さない）
        val second = ScriptedClaude(
            listOf(
                { req ->
                    assertEquals(5, req["messages"]!!.jsonArray.size) // user, assistant, user(結果), assistant, user(結果)
                    assertTrue(lastToolResultText(req).contains("ReferenceError"))
                    message("tool_use", edit("c", "command" to "str_replace", "path" to "index.html", "old_str" to "(helo)", "new_str" to "('hi')"))
                },
                { message("end_turn", textBlock("直しました")) },
            ),
        )
        val svc2 = env.service(second, tester)
        svc2.resumeInterrupted()
        advanceUntilIdle()
        val done = svc2.repo.project(p.id)!!
        assertEquals(JobStatus.DONE, svc2.repo.jobsOf(p.id).single().status)
        assertEquals(4, svc2.repo.jobsOf(p.id).single().turns)
        assertTrue(done.files["index.html"]!!.contains("('hi')"))
        assertEquals(1, done.versions.size)
    }

    @Test
    fun stopKeepsWhatWasDone() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val reached = CompletableDeferred<Unit>()
        val claude = ScriptedClaude(
            listOf(
                { message("tool_use", edit("a", "command" to "create", "path" to "index.html", "file_text" to "x")) },
                { reached.complete(Unit); awaitCancellation() },
            ),
        )
        val svc = env.service(claude, tester)
        svc.setClaudeKey("k")
        val p = svc.createProject()
        svc.send(p.id, "作って")
        reached.await()
        assertTrue(svc.isRunning(p.id))
        assertNotNull(svc.live.value[p.id])
        svc.stop(p.id)
        advanceUntilIdle()
        val cur = svc.repo.project(p.id)!!
        assertEquals(JobStatus.STOPPED, svc.repo.jobsOf(p.id).single().status)
        assertEquals("system", cur.chat.last().role)
        assertFalse(cur.versions.single().published) // 途中までの版は残すが、プラグインとしては出さない
        assertTrue(svc.live.value.isEmpty())
    }

    @Test
    fun turnCapRetriesAndRefusal() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        var overloaded = true
        val loop: suspend (JsonObject) -> JsonObject = { message("tool_use", runPlugin("r${kotlin.random.Random.nextInt()}")) }
        val claude = ScriptedClaude(
            listOf(
                {
                    if (overloaded) {
                        overloaded = false
                        throw ClaudeApiException(529, "overloaded_error", "Overloaded")
                    }
                    error("unreachable")
                },
                loop, loop, loop,
            ),
        )
        val svc = env.service(claude, tester, maxTurns = 3)
        svc.setClaudeKey("k")
        val p = svc.createProject()
        svc.send(p.id, "x")
        advanceUntilIdle()
        val job = svc.repo.jobsOf(p.id).single()
        assertEquals(JobStatus.STOPPED, job.status)
        assertEquals(3, job.turns)
        assertTrue(job.error!!.contains("3 回"))
        assertTrue(job.log.any { it.contains("やり直し") })

        val refuse = ScriptedClaude(listOf({ buildJsonObject {
            put("id", "m"); put("type", "message"); put("role", "assistant"); put("model", "claude-opus-5-5")
            put("content", JsonArray(emptyList())); put("stop_reason", "refusal")
            putJsonObject("usage") { put("input_tokens", 10); put("output_tokens", 0) }
        } }))
        val svc2 = env.service(refuse, tester)
        svc2.send(p.id, "y")
        advanceUntilIdle()
        assertEquals(JobStatus.FAILED, svc2.repo.jobsOf(p.id).last().status)
        assertTrue(svc2.repo.project(p.id)!!.chat.last().text.contains("断りました"))
    }

    @Test
    fun builtInKeysSkipSetupAndCanBeOverridden() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val none = env.service(ScriptedClaude(emptyList()), tester)
        assertTrue(none.keys.value.needsSetup)
        assertEquals(KeySource.NONE, none.keys.value.claude)

        val env2 = Env(this)
        val svc = env2.service(ScriptedClaude(emptyList()), tester, builtIn = BuiltInKeys("built-c", "built-s"))
        assertFalse(svc.keys.value.needsSetup)
        assertEquals(KeySource.BUILT_IN, svc.keys.value.claude)
        assertEquals("built-c", svc.claudeKey())
        assertEquals("built-s", svc.speechmaticsKey())
        assertFalse(BuiltInKeys("built-c", "built-s").toString().contains("built-c"))
        svc.setClaudeKey("mine")
        assertEquals(KeySource.USER, svc.keys.value.claude)
        // 内蔵のキーで始めて設定で自分のキーに変えても、はじめの設定に戻らない
        assertFalse(svc.keys.value.needsSetup)
        assertEquals("mine", svc.claudeKey())
        svc.setClaudeKey(null) // 内蔵に戻す
        assertEquals(KeySource.BUILT_IN, svc.keys.value.claude)
        assertEquals("built-c", svc.claudeKey())
    }

    @Test
    fun fileEditorStaysInsideThePlugin() {
        val e = FileEditor(mapOf("index.html" to "a\nb\nc"))
        fun cmd(vararg kv: Pair<String, Any>) = edit("x", *kv)["input"]!!.jsonObject
        assertTrue(e.apply(cmd("command" to "create", "path" to "../x.html", "file_text" to "")).isError)
        assertTrue(e.apply(cmd("command" to "create", "path" to "/etc/../../p", "file_text" to "")).isError)
        assertEquals("1\ta\n2\tb\n3\tc", e.apply(cmd("command" to "view", "path" to "/index.html")).text)
        assertTrue(e.apply(cmd("command" to "str_replace", "path" to "index.html", "old_str" to "zz", "new_str" to "")).isError)
        assertFalse(e.apply(cmd("command" to "insert", "path" to "index.html", "insert_line" to 1, "insert_text" to "X")).isError)
        assertEquals("a\nX\nb\nc", e.files["index.html"])
        assertFalse(e.apply(cmd("command" to "create", "path" to "js/app.js", "file_text" to "1")).isError)
        assertTrue(e.apply(cmd("command" to "view", "path" to "/")).text.contains("js/app.js"))
        val bad = buildJsonObject { put("__invalid_json", "{\"comm") }
        assertTrue(e.apply(bad).text.contains("INVALID_JSON"))
    }

    @Test
    fun streamAssemblyAndFallbackEcho() {
        val msg = message(
            "end_turn",
            buildJsonObject { put("type", "thinking"); put("thinking", ""); put("signature", "s1") },
            toolUse("old", "run_plugin", JsonObject(emptyMap())),
            buildJsonObject {
                put("type", "fallback")
                putJsonObject("from") { put("model", "claude-opus-5-5") }
                putJsonObject("to") { put("model", "claude-opus-4-8") }
            },
            textBlock("こんにちは、続きです"),
        )
        val asm = MessageAssembler()
        toEvents(msg).forEach { asm.accept(it) }
        val out = asm.result()
        assertEquals(msg["content"], out["content"])
        val echo = Agent.forEcho(out["content"]!!.jsonArray)
        assertEquals(listOf("fallback", "text"), echo.map { it.jsonObject["type"]!!.jsonPrimitive.contentOrNull })
        // 切り替わったときの料金は回ごとのモデルで数える
        val usage = buildJsonObject {
            put("input_tokens", 100)
            put("iterations", JsonArray(listOf(
                buildJsonObject { put("model", "claude-opus-5-5"); put("input_tokens", 1_000_000); put("output_tokens", 0) },
                buildJsonObject { put("model", "claude-opus-4-8"); put("input_tokens", 0); put("output_tokens", 1_000_000) },
            )))
        }
        assertEquals(4.0 + 25.0, Models.cost("claude-opus-5-5", usage), 0.0001)
    }

    @Test
    fun systemPromptComesFromSaberaJsAndUserInstructions() {
        val s = SystemPrompt.build("いつも大きな文字で")
        assertTrue(s.contains("sendCanvasElements"))
        assertTrue(s.contains("enterEmptyScreenPage"))
        assertTrue(s.contains("<user_preferences>") && s.contains("いつも大きな文字で"))
        assertFalse(SystemPrompt.build("  ").contains("<user_preferences>"))
    }

    @Test
    fun retryAfterFromTheApiIsFollowed() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        var calls = 0
        val waits = mutableListOf<Long>()
        val claude = ScriptedClaude(
            listOf(
                { calls++; throw ClaudeApiException(429, "rate_limit_error", "Rate limited", retryAfterMs = 7_000) },
                { waits += testScheduler.currentTime; throw ClaudeApiException(529, "overloaded_error", "Overloaded", retryAfterMs = 900_000) },
                { waits += testScheduler.currentTime; message("end_turn", textBlock("ok")) },
            ),
        )
        val svc = env.service(claude, tester)
        svc.setClaudeKey("k")
        val p = svc.createProject()
        val start = testScheduler.currentTime
        svc.send(p.id, "x")
        advanceUntilIdle()
        assertEquals(JobStatus.DONE, svc.repo.jobsOf(p.id).single().status)
        // 1 回目の 429 は retry-after の 7 秒を待つ。2 回目の 529 は長すぎるので上限（2 分）まで
        assertEquals(start + 7_000, waits[0])
        assertEquals(start + 7_000 + Agent.MAX_RETRY_AFTER_MS, waits[1])
    }

    @Test
    fun retryAfterHeaderIsRead() {
        val e = glass.sabase.pluginmaker.agent.HttpClaudeApi.apiError(429, """{"type":"error","error":{"type":"rate_limit_error","message":"slow down"}}""", "12")
        assertEquals(12_000L, e.retryAfterMs)
        assertTrue(e.retryable)
        assertNull(glass.sabase.pluginmaker.agent.HttpClaudeApi.apiError(529, "{}", null).retryAfterMs)
        assertNull(glass.sabase.pluginmaker.agent.HttpClaudeApi.retryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT"))
    }

    @Test
    fun doubleTapRuleIsSentOnlyWhenTheAppChoseIt() = runTest(UnconfinedTestDispatcher()) {
        assertTrue(SystemPrompt.build("", doubleTapClosesPlugin = true).contains("RESERVED"))
        // 頼まれても作らず、連打で代用せず、代わりを提案する
        assertTrue(SystemPrompt.build("", doubleTapClosesPlugin = true).contains("do NOT imitate it by counting quick"))
        assertFalse(SystemPrompt.build("", doubleTapClosesPlugin = false).contains("Double tap rule"))
        assertFalse(SystemPrompt.build("", doubleTapClosesPlugin = false).contains("RESERVED"))
        assertFalse(SystemPrompt.build("", doubleTapClosesPlugin = false).contains("will not receive"))
        assertTrue(SystemPrompt.build("", doubleTapClosesPlugin = false).contains("`DOUBLE_TAP`"))

        for (closes in listOf(true, false)) {
            val env = Env(this)
            val claude = ScriptedClaude(listOf({ message("end_turn", textBlock("ok")) }))
            val svc = env.service(claude, tester, doubleTapClosesPlugin = closes)
            svc.setClaudeKey("k")
            val p = svc.createProject()
            svc.send(p.id, "x")
            advanceUntilIdle()
            assertEquals(closes, claude.requests.single()["system"].toString().contains("RESERVED"))
        }
    }

    @Test
    fun failedKeySaveKeepsTheOldKeyAndInsecureStorageIsReported() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val svc = env.service(ScriptedClaude(emptyList()), tester)
        assertTrue(svc.setClaudeKey("old"))
        env.secrets.failWrites = true
        assertFalse(svc.setClaudeKey("new"))
        assertEquals("old", svc.claudeKey())
        assertFalse(svc.keys.value.insecureStorage)

        val env2 = Env(this)
        env2.secrets.insecure = true
        assertTrue(env2.service(ScriptedClaude(emptyList()), tester).keys.value.insecureStorage)
    }
}
