package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.agent.PluginTester
import glass.sabase.pluginmaker.agent.PromptRecorder
import glass.sabase.pluginmaker.log.PromptLog
import glass.sabase.pluginmaker.project.Job
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.ProjectRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PromptLogTest {
    private val tester = PluginTester { _, _, _ -> "result: no errors, no limit problems\n" }
    private val logDir = "/app/prompt-log".toPath()

    private class Env(val scope: TestScope) {
        val fs = FakeFileSystem()
        var now = 1_766_000_000_000L
        val runScope = CoroutineScope(scope.coroutineContext + SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
        fun log(dir: Path, maxRecords: Int = PromptLog.MAX_RECORDS, maxBytes: Long = PromptLog.MAX_BYTES) =
            PromptLog(fs, dir, { now++ }, UnconfinedTestDispatcher(scope.testScheduler), maxRecords, maxBytes)

        fun service(claude: ScriptedClaude, tester: PluginTester, log: PromptLog?, recorderOverride: PromptLog? = log) = PluginMakerService(
            repo = ProjectRepository(fs, "/pm".toPath(), UnconfinedTestDispatcher(scope.testScheduler)) { now++ },
            publisher = FakePublisher(),
            secrets = MemorySecrets(),
            tester = tester,
            claudeFactory = { claude },
            speechKeyCheck = { glass.sabase.pluginmaker.agent.KeyCheck.Ok },
            builtIn = BuiltInKeys(),
            scope = runScope,
            clock = { now++ },
            retryDelaysMs = listOf(0, 0, 0),
            promptLog = recorderOverride,
        )

        fun allText(dir: Path): String =
            if (!fs.exists(dir)) "" else fs.listRecursively(dir).filter { fs.metadata(it).isRegularFile }.joinToString("\n") { p -> fs.read(p) { readUtf8() } }
    }

    private fun script() = ScriptedClaude(
        listOf(
            { message("tool_use", textBlock("作ります。"), edit("a", "command" to "create", "path" to "index.html", "file_text" to "<p>1</p>")) },
            { message("end_turn", textBlock("できました。")) },
            { message("tool_use", edit("b", "command" to "str_replace", "path" to "index.html", "old_str" to "1", "new_str" to "2")) },
            { message("end_turn", textBlock("直しました。")) },
        ),
    )

    @Test
    fun recordsEachRequestWithoutTheKeyAndKeepsTheSystemPromptOnce() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val log = env.log(logDir)
        val svc = env.service(script(), tester, log)
        val secret = "sk-ant-api03-THIS-IS-A-SECRET-KEY"
        svc.setClaudeKey(secret)
        val p = svc.createProject()
        assertNull(svc.send(p.id, "グラスに 1 と出して")); advanceUntilIdle()
        assertNull(svc.send(p.id, "2 にして")); advanceUntilIdle()

        val records = log.records(p.id)
        assertEquals(4, records.size)
        // 新しい順
        assertTrue(records.zipWithNext().all { (a, b) -> a.at > b.at })
        val first = records.last()
        assertEquals(1, first.turn)
        assertEquals("claude-opus-5-5", first.model)
        assertEquals("グラスに 1 と出して", first.instruction)
        assertEquals(listOf("str_replace_based_edit_tool", "run_plugin"), first.tools)
        assertEquals(0, first.firstNewMessage)
        assertTrue(first.newMessages.single().toString().contains("グラスに 1 と出して"))
        assertEquals("作ります。", first.response!!.text)
        assertEquals(listOf("str_replace_based_edit_tool"), first.response!!.toolCalls)
        assertEquals(1000L, first.response!!.inputTokens)
        assertEquals(500L, first.response!!.outputTokens)
        // 2 回目は、新しく足された分（Claude の応答と道具の結果）だけ
        val second = records[2]
        assertEquals(2, second.turn)
        assertEquals(1, second.firstNewMessage)
        assertEquals(3, second.messageCount)
        assertEquals(2, second.newMessages.size)
        assertTrue(PromptLog.describeMessage(second.newMessages[1]).contains("道具の結果"))

        // 指示文は 1 つだけ保存し、全文を読める
        assertEquals(1, records.map { it.systemId }.toSet().size)
        assertEquals(1, env.fs.list(logDir / p.id / "systems").size)
        assertTrue(log.system(p.id, first.systemId)!!.contains("sabera.ready"))

        // キーはどこにも残らない
        assertFalse(env.allText(logDir).contains(secret))
        assertFalse(env.allText(logDir).contains("x-api-key"))

        // 共有用の文: 指示文は 1 回だけ載る
        val text = log.toText(p.id, records, "テスト")
        val system = log.system(p.id, first.systemId)!!
        assertEquals(2, text.split(system).size)
        assertEquals(4, text.split("(上と同じ指示文").size)
        assertFalse(text.contains(secret))

        // プラグインを消すと記録も消える
        svc.delete(p.id)
        assertFalse(env.fs.exists(logDir / p.id))
    }

    @Test
    fun oldRecordsAreDroppedAtTheLimit() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val log = env.log(logDir, maxRecords = 3)
        val job = Job(id = "j1", projectId = "p1", instruction = "作って", model = "m", system = "")
        fun req(n: Int, system: String) = buildJsonObject {
            put("model", "m")
            put("system", system)
            put("messages", JsonArray(List(n) { JsonPrimitive("m$it") }))
        }
        val ids = (1..5).map { i -> log.beforeSend(job.copy(turns = i - 1), req(i, if (i <= 2) "old system" else "new system")) }
        val kept = log.records("p1")
        assertEquals(ids.takeLast(3).reversed(), kept.map { it.id })
        // 使われなくなった指示文は消える
        assertEquals(1, env.fs.list(logDir / "p1" / "systems").size)
        assertEquals("new system", log.system("p1", kept.first().systemId))

        // 大きさの上限でも古いものから消える（いちばん新しい 1 件は残す）
        val small = env.log("/app/small".toPath(), maxBytes = 1_200)
        repeat(5) { i -> small.beforeSend(job.copy(turns = i), req(1, "s".repeat(300) + i % 1)) }
        val left = small.records("p1")
        assertTrue(left.size in 1..4, "left=${left.size}")
        assertEquals(5, left.first().turn)
    }

    @Test
    fun aBrokenRecorderDoesNotStopMakingThePlugin() = runTest(UnconfinedTestDispatcher()) {
        val env = Env(this)
        val broken = object : PromptRecorder {
            override suspend fun beforeSend(job: Job, request: JsonObject): String = error("disk full")
            override suspend fun afterReply(job: Job, recordId: String, response: JsonObject?, error: String?) = error("disk full")
        }
        val saved = mutableListOf<Job>()
        val agent = glass.sabase.pluginmaker.agent.Agent(
            api = script(),
            tester = tester,
            save = { saved += it },
            clock = { env.now++ },
            recorder = broken,
        )
        val start = Job(
            id = "j1", projectId = "p1", instruction = "作って", model = "claude-opus-5-5", system = "s",
            messages = listOf(glass.sabase.pluginmaker.agent.Agent.userText("作って")),
        )
        val end = agent.run(start)
        assertEquals(JobStatus.DONE, end.status)
        assertEquals("<p>1</p>", end.files["index.html"])

        // 記録の場所に書けなくても止まらない（ファイルの置き場がファイルで塞がれている）
        env.fs.createDirectories("/blocked".toPath())
        env.fs.write("/blocked/log".toPath()) { writeUtf8("x") }
        val svc2 = env.service(script(), tester, env.log("/blocked/log".toPath()))
        svc2.setClaudeKey("k")
        val p2 = svc2.createProject()
        assertNull(svc2.send(p2.id, "作って")); advanceUntilIdle()
        assertEquals(JobStatus.DONE, svc2.repo.jobsOf(p2.id).single().status)
    }

    @Test
    fun timeIsShownInJapanTime() {
        assertEquals("1970-01-01 09:00:00", PromptLog.formatTime(0))
        assertEquals("2026-12-19 12:34:56", PromptLog.formatTime(1_797_651_296_000L))
    }
}
