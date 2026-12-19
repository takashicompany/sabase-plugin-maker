package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.agent.HttpClaudeApi
import glass.sabase.pluginmaker.agent.KeyCheck
import glass.sabase.pluginmaker.agent.Phase
import glass.sabase.pluginmaker.agent.PluginTester
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.ProjectRepository
import glass.sabase.pluginmaker.voice.Speechmatics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 本物の API で確かめる（料金がかかるので、ふだんは動かない）。
 *   PM_REAL_API=1 PM_SECRETS_DIR=<キーのファイルのフォルダ> ./gradlew :sabase-plugin-maker:testDebugUnitTest --tests '*RealApiTest*'
 * キーはファイルから実行時に読むだけで、どこにも書き出さない。
 */
class RealApiTest {
    private val dir = System.getenv("PM_SECRETS_DIR")?.let { File(it) }

    private fun key(name: String): String {
        assumeTrue("PM_REAL_API=1 のときだけ", System.getenv("PM_REAL_API") == "1")
        val f = dir?.resolve(name)
        assumeTrue("キーのファイルが無い", f != null && f.exists())
        return f!!.readText().trim()
    }

    private fun log(s: String) = println("[real] $s")

    @Test
    fun claudeKeyCheck() = runBlocking {
        assertEquals(KeyCheck.Ok, HttpClaudeApi(key("claude-api-key")).checkKey())
        assertEquals(KeyCheck.Invalid, HttpClaudeApi("sk-ant-invalid").checkKey())
        log("key check: valid=Ok, invalid=Invalid")
    }

    private fun service(key: String, tester: PluginTester, scope: CoroutineScope, model: String): PluginMakerService {
        var t = System.currentTimeMillis()
        val svc = PluginMakerService(
            repo = ProjectRepository(FakeFileSystem(), "/pm".toPath()) { t++ },
            publisher = FakePublisher(),
            secrets = MemorySecrets(),
            tester = tester,
            claudeFactory = { HttpClaudeApi(it) },
            speechKeyCheck = { KeyCheck.Ok },
            builtIn = BuiltInKeys(claude = key),
            scope = scope,
            clock = { t++ },
        )
        svc.setModel(model)
        return svc
    }

    /** 小さなプラグインを作る（試運転の 1 回目はわざとエラーを返し、直してもらう） */
    @Test
    fun realAgentRunWithFixLoop() = runBlocking {
        val key = key("claude-api-key")
        var runs = 0
        val tester = PluginTester { files, steps, _ ->
            runs++
            val html = files["index.html"] ?: return@PluginTester "[load failed] index.html is missing"
            if (runs == 1) {
                "--- after start ---\nglasses commands: (none)\n--- errors ---\n[error] ReferenceError: counter is not defined (index.html:12)\n"
            } else {
                "--- after start ---\nglasses now: page: 汎用テキスト\n  \"0\"\n--- after SINGLE_TAP ---\n  \"1\"\nsteps run: $steps\n" +
                    (if (html.contains("sabera.js")) "result: no errors, no limit problems\n" else "[error] sabera.js is not loaded\n")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val svc = service(key, tester, scope, "claude-haiku-5-5")
        val p = svc.createProject()
        val phases = mutableSetOf<Phase>()
        val watcher = CoroutineScope(Dispatchers.Default).let { s ->
            s to s.launchCollect(svc) { st -> st?.phase?.let { phases += it } }
        }
        assertEquals(null, svc.send(p.id, "グラスにタップの回数を数えて表示するカウンターを作って。とても小さく。"))
        withTimeout(240_000) {
            while (svc.isRunning(p.id) || svc.repo.project(p.id)!!.runningJobId != null) delay(200)
        }
        watcher.first.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        val job = svc.repo.jobsOf(p.id).single()
        val cur = svc.repo.project(p.id)!!
        log("status=${job.status} turns=${job.turns} runs=$runs cost=$${"%.4f".format(job.costUsd)} usage=${job.usage} phases=$phases")
        log("log=${job.log}")
        log("summary=${job.summary?.take(200)}")
        assertEquals(JobStatus.DONE, job.status, job.error)
        assertTrue(runs >= 2, "試運転を 2 回以上（エラーを直してもう一度）")
        assertTrue(cur.files["index.html"]!!.contains("../../sdk/sabera.js"))
        assertEquals(1, cur.versions.size)
        assertTrue(job.costUsd > 0)
        assertTrue(Phase.SENDING in phases)
    }

    /** 止めるボタン: 応答の途中で止めると、そこまでの内容を残して止まる */
    @Test
    fun realStop() = runBlocking {
        val key = key("claude-api-key")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val svc = service(key, { _, _, _ -> "result: no errors, no limit problems" }, scope, "claude-haiku-5-5")
        val p = svc.createProject()
        svc.send(p.id, "グラスに時計を表示するプラグインを作って")
        withTimeout(60_000) {
            svc.live.first { it[p.id]?.phase != null && it[p.id]?.phase != Phase.SENDING }
        }
        svc.stop(p.id)
        withTimeout(10_000) { while (svc.repo.project(p.id)!!.runningJobId != null) delay(100) }
        val job = svc.repo.jobsOf(p.id).single()
        log("stop: status=${job.status} turns=${job.turns} cost=$${"%.4f".format(job.costUsd)}")
        assertEquals(JobStatus.STOPPED, job.status)
    }

    /** 標準のモデル（Opus 5.5）で、送る形（考える深さ・キャッシュ・断られたときの切り替え）が受け付けられるか */
    @Test
    fun realDefaultModelShortRun() = runBlocking {
        val key = key("claude-api-key")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val svc = service(key, { _, _, _ -> "result: no errors, no limit problems" }, scope, "claude-opus-5-5")
        val p = svc.createProject()
        svc.send(p.id, "これはテストです。ファイルは作らず、ツールも使わず、『了解』とだけ答えてください。")
        withTimeout(180_000) { while (svc.repo.project(p.id)!!.runningJobId != null) delay(200) }
        val job = svc.repo.jobsOf(p.id).single()
        log("opus: status=${job.status} turns=${job.turns} usage=${job.usage} cost=$${"%.4f".format(job.costUsd)} summary=${job.summary}")
        assertEquals(JobStatus.DONE, job.status, job.error)
    }

    /** Speechmatics: キーの確認・短い鍵・リアルタイムの文字起こし（640 バイト / 20 ms ずつ送る） */
    @Test
    fun realSpeechmatics() = runBlocking {
        val key = key("speechmatics-api-key")
        val pcmPath = System.getenv("PM_TEST_PCM")
        assumeTrue("PM_TEST_PCM（PCM16 16kHz モノラルのファイル）が要る", pcmPath != null && File(pcmPath).exists())
        val sm = Speechmatics(key)
        assertEquals(KeyCheck.Ok, sm.checkKey())
        assertTrue(Speechmatics("invalid-key").checkKey() is KeyCheck.Invalid)
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = sm.open(scope, "ja", object : glass.sabase.pluginmaker.voice.SpeechRecognizer.Listener {
            override fun onText(final: String, partial: String) {
                if (partial.isNotEmpty()) partials += partial
                finals += final
            }
        })
        val pcm = File(pcmPath).readBytes()
        var chunks = 0
        for (i in pcm.indices step 640) {
            session.send(pcm.copyOfRange(i, minOf(i + 640, pcm.size)))
            chunks++
            delay(20)
        }
        val text = session.finish()
        log("speechmatics: chunks=$chunks partials=${partials.size} finals=${finals.filter { it.isNotEmpty() }.distinct().size} text=$text")
        assertTrue(partials.isNotEmpty(), "途中の文字が届く")
        assertTrue(text.isNotBlank(), "確定した文が届く")

        // 文字起こしが依頼の文になる（台本の Claude で、送った内容を確かめる）
        val claude = ScriptedClaude(listOf({ message("end_turn", textBlock("ok")) }))
        var t = 0L
        val svc = PluginMakerService(
            ProjectRepository(FakeFileSystem(), "/pm".toPath()) { t++ }, FakePublisher(), MemorySecrets(),
            { _, _, _ -> "" }, { claude }, { KeyCheck.Ok }, BuiltInKeys("x"), scope, { t++ },
        )
        val p = svc.createProject()
        svc.send(p.id, text)
        withTimeout(10_000) { while (svc.repo.project(p.id)!!.runningJobId != null) delay(50) }
        assertTrue(claude.requests.single()["messages"].toString().contains(text))
        log("transcript reached the request text")
    }
}

private fun CoroutineScope.launchCollect(svc: PluginMakerService, f: (LiveStatus?) -> Unit) =
    launch { svc.live.collect { m -> m.values.forEach { f(it) } } }
