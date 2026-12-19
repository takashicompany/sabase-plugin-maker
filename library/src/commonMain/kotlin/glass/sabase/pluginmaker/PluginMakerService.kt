package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.agent.Agent
import glass.sabase.pluginmaker.agent.ClaudeApi
import glass.sabase.pluginmaker.agent.KeyCheck
import glass.sabase.pluginmaker.agent.Models
import glass.sabase.pluginmaker.agent.Phase
import glass.sabase.pluginmaker.agent.PluginTester
import glass.sabase.pluginmaker.agent.SystemPrompt
import glass.sabase.pluginmaker.project.ChatItem
import glass.sabase.pluginmaker.project.Job
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.Project
import glass.sabase.pluginmaker.project.ProjectRepository
import glass.sabase.pluginmaker.project.Version
import glass.sabase.pluginmaker.keys.KeyStore
import glass.sabase.pluginmaker.log.PromptLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * アプリが渡す「内蔵のキー」。渡すとはじめの設定を飛ばし、利用者のキーが無いときに使う。
 * ライブラリ自体はキーを持たない（アプリがビルドのときに入れる）。
 */
data class BuiltInKeys(val claude: String? = null, val speechmatics: String? = null) {
    override fun toString() = "BuiltInKeys(claude=${claude != null}, speechmatics=${speechmatics != null})"
}

/** キーをどこから使っているか */
enum class KeySource { NONE, USER, BUILT_IN }

/** 作ったプラグインを端末に保存する口（sabase のプラグインの保存場所） */
interface PluginPublisher {
    fun publish(id: String, title: String, files: Map<String, String>, description: String)
    fun unpublish(id: String)
}

/** 設定 */
data class Settings(val model: String = Models.DEFAULT, val instructions: String = "")

/** 動いている依頼の様子（アプリが画面とグラスに出す） */
data class LiveStatus(
    val jobId: String,
    val phase: Phase?,
    val detail: String,
    val turns: Int,
    val costUsd: Double,
    val log: List<String>,
    /** 依頼を始めた時刻（ミリ秒。かかった時間を出すため） */
    val startedAt: Long = 0,
    /** 止めるよう頼まれて、止まるのを待っている */
    val stopping: Boolean = false,
)

/**
 * sabase-plugin-maker の中心。プラグイン（プロジェクト）・依頼・版・キー・設定を持つ。画面は持たない。
 * アプリの画面（スマホ・グラス）はこれの状態を見て、これを呼ぶ。
 */
class PluginMakerService(
    val repo: ProjectRepository,
    private val publisher: PluginPublisher,
    private val secrets: KeyStore,
    private val tester: PluginTester,
    private val claudeFactory: (String) -> ClaudeApi,
    private val speechKeyCheck: suspend (String) -> KeyCheck,
    private val builtIn: BuiltInKeys,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val maxTurns: Int = Agent.MAX_TURNS,
    private val retryDelaysMs: List<Long> = listOf(3_000, 8_000, 20_000),
    /** アプリが「プラグインの中で 2 回タップしたら閉じる」を選んでいるか（Claude に伝える決まりが変わる） */
    private val doubleTapClosesPlugin: Boolean = false,
    /** Claude の API へ送ったプロンプトの記録（無ければ記録しない） */
    val promptLog: PromptLog? = null,
) {
    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _keys = MutableStateFlow(keyState())
    val keys: StateFlow<KeyState> = _keys.asStateFlow()

    private val _live = MutableStateFlow<Map<String, LiveStatus>>(emptyMap())
    /** プロジェクトの id → 動いている依頼の様子 */
    val live: StateFlow<Map<String, LiveStatus>> = _live.asStateFlow()

    private val running = mutableMapOf<String, CoJob>()

    /**
     * @param insecureStorage キーを安全な保存場所（iOS のキーチェーン）に入れられず、暗号化されない場所に控えている。
     *   アプリは利用者に知らせる
     */
    data class KeyState(val claude: KeySource, val speechmatics: KeySource, val setupDone: Boolean, val insecureStorage: Boolean = false) {
        /** はじめの設定を出すか（内蔵のキーがあれば出さない） */
        val needsSetup: Boolean get() = claude == KeySource.NONE || !setupDone && claude != KeySource.BUILT_IN
    }

    private fun keyState() = KeyState(
        claude = source(K_CLAUDE, builtIn.claude),
        speechmatics = source(K_SPEECH, builtIn.speechmatics),
        setupDone = secrets.get(K_SETUP) == "1",
        insecureStorage = secrets.insecure,
    )

    private fun source(key: String, built: String?): KeySource = when {
        !secrets.get(key).isNullOrBlank() -> KeySource.USER
        !built.isNullOrBlank() -> KeySource.BUILT_IN
        else -> KeySource.NONE
    }

    val hasBuiltInClaude: Boolean get() = !builtIn.claude.isNullOrBlank()
    val hasBuiltInSpeechmatics: Boolean get() = !builtIn.speechmatics.isNullOrBlank()

    /** 使うキー（利用者のキーが先、無ければ内蔵） */
    fun claudeKey(): String? = secrets.get(K_CLAUDE)?.takeIf { it.isNotBlank() } ?: builtIn.claude?.takeIf { it.isNotBlank() }
    fun speechmaticsKey(): String? = secrets.get(K_SPEECH)?.takeIf { it.isNotBlank() } ?: builtIn.speechmatics?.takeIf { it.isNotBlank() }

    suspend fun checkClaudeKey(key: String): KeyCheck = claudeFactory(key.trim()).checkKey()
    suspend fun checkSpeechmaticsKey(key: String): KeyCheck = speechKeyCheck(key.trim())

    /** null で利用者のキーを消す（内蔵のキーがあればそれに戻る）。保存できなければ false（前のキーが残る） */
    fun setClaudeKey(key: String?): Boolean {
        val k = key?.trim()?.takeIf { it.isNotEmpty() }
        val ok = secrets.put(K_CLAUDE, k)
        // 自分のキーを保存したら設定は済んだものとする（内蔵のキーで始めて、あとで設定から変えた場合も含む）
        if (ok && k != null) secrets.put(K_SETUP, "1")
        _keys.value = keyState()
        return ok
    }

    fun setSpeechmaticsKey(key: String?): Boolean {
        val ok = secrets.put(K_SPEECH, key?.trim()?.takeIf { it.isNotEmpty() })
        _keys.value = keyState()
        return ok
    }

    fun finishSetup() {
        secrets.put(K_SETUP, "1")
        _keys.value = keyState()
    }

    fun setModel(model: String) = saveSettings(_settings.value.copy(model = model))
    fun setInstructions(text: String) = saveSettings(_settings.value.copy(instructions = text))

    private fun saveSettings(s: Settings) {
        secrets.put(K_MODEL, s.model)
        secrets.put(K_INSTR, s.instructions)
        _settings.value = s
    }

    private fun loadSettings() = Settings(
        model = secrets.get(K_MODEL)?.takeIf { Models.info(it) != null } ?: Models.DEFAULT,
        instructions = secrets.get(K_INSTR) ?: "",
    )

    // ---- プロジェクト ----

    suspend fun createProject(name: String? = null): Project {
        val n = repo.projects.value.size + 1
        return repo.create(name?.trim()?.takeIf { it.isNotEmpty() } ?: "新しいプラグイン $n")
    }

    /**
     * 受け取ったファイルから新しいプラグインを作る（ほかの人から受け取ったプラグインの取り込みなど）。
     * ファイルは版 1 になり、入口（index.html）があれば端末のプラグインとして保存する（起動できる）。
     * 会話は「取り込みました」だけで始まり、あとから Claude に直しを頼める。
     * ファイルの中身の検査（パス・種類・大きさ）は呼ぶ側が済ませておく。
     */
    suspend fun importProject(name: String, files: Map<String, String>, description: String = ""): Project {
        val p = repo.create(name.trim().ifEmpty { "受け取ったプラグイン" })
        val now = clock()
        val publish = files.containsKey(p.entry)
        if (publish) publisher.publish(storeId(p.id), p.name, files, description)
        return repo.update(p.id) {
            it.copy(
                files = files,
                versions = listOf(Version(1, now, "import", "受け取ったプラグイン", files, published = publish)),
                chat = listOf(ChatItem("system", "受け取ったプラグインを取り込みました。版 1 です。", now, version = 1)),
            )
        } ?: p
    }

    /**
     * 利用者が名前を付ける。付けた名前は、そのあと Claude に頼んでも変わらない。
     * 変えられなければ理由を返す（空・長すぎる・プラグインが無い）
     */
    suspend fun rename(projectId: String, name: String): String? {
        nameProblem(name)?.let { return it }
        val p = repo.update(projectId) { it.copy(name = name.trim(), nameByUser = true) } ?: return "プラグインが見つかりません"
        // 端末に保存したプラグインの名前もそろえる
        if (p.publishedVersion != null) {
            p.versions.lastOrNull { it.published }?.let { publisher.publish(storeId(p.id), p.name, it.files, it.note) }
        }
        return null
    }

    suspend fun delete(projectId: String) {
        stop(projectId)
        running[projectId]?.join()
        publisher.unpublish(storeId(projectId))
        repo.delete(projectId)
        runCatching { promptLog?.delete(projectId) }
    }

    /** 全部消す（プラグイン・キー・設定） */
    suspend fun resetAll() {
        running.keys.toList().forEach { stop(it) }
        running.values.toList().forEach { it.join() }
        repo.projects.value.forEach { publisher.unpublish(storeId(it.id)) }
        repo.deleteAll()
        runCatching { promptLog?.deleteAll() }
        secrets.clear()
        _settings.value = loadSettings()
        _keys.value = keyState()
        _live.value = emptyMap()
    }

    /** 端末に保存したプラグインの id（sabase の host.store の id。起動はアプリが host.storedPlugin(id) で行う） */
    fun storeId(projectId: String) = "pm-$projectId"

    // ---- 依頼 ----

    fun isRunning(projectId: String): Boolean = running[projectId]?.isActive == true

    /** 依頼を始める。始められなければ理由を返す */
    suspend fun send(projectId: String, instruction: String): String? {
        val text = instruction.trim()
        if (text.isEmpty()) return "依頼が空です"
        if (isRunning(projectId)) return "このプラグインは作業中です"
        val key = claudeKey() ?: return "Claude の API キーが設定されていません"
        val project = repo.project(projectId) ?: return "プラグインが見つかりません"
        val now = clock()
        val earlier = project.chat.filter { it.role == "user" }.map { it.text }
        val job = Job(
            id = repo.newId("j"),
            projectId = projectId,
            instruction = text,
            model = _settings.value.model,
            system = SystemPrompt.build(_settings.value.instructions, doubleTapClosesPlugin),
            messages = listOf(Agent.firstMessage(text, earlier, project.files)),
            baseFiles = project.files,
            files = project.files,
            startedAt = now,
            updatedAt = now,
        )
        repo.saveJob(job)
        repo.update(projectId) {
            // 利用者が名前を付けていれば、そのまま使う
            val renamed = if (!it.nameByUser && it.versions.isEmpty() && it.chat.isEmpty() && it.name.startsWith("新しいプラグイン")) nameFromRequest(text) else it.name
            it.copy(name = renamed, runningJobId = job.id, chat = it.chat + ChatItem("user", text, now, job.id))
        }
        start(job, key)
        return null
    }

    /** 止める（今の往復を切って、そこまでの内容を残す） */
    fun stop(projectId: String) {
        val co = running[projectId] ?: return
        // 押した直後に分かるように、止まるまでの間は stopping にする
        _live.update { m -> m[projectId]?.let { m + (projectId to it.copy(stopping = true)) } ?: m }
        co.cancel()
    }

    /** アプリが落ちて途中になっていた依頼を続ける */
    fun resumeInterrupted() {
        val key = claudeKey() ?: return
        for (job in repo.runningJobs()) {
            if (isRunning(job.projectId)) continue
            if (repo.project(job.projectId) == null) continue
            start(job, key)
        }
    }

    private fun start(job: Job, key: String) {
        var latest = job
        setLive(job, null, "")
        val agent = Agent(
            api = claudeFactory(key),
            tester = tester,
            save = { j ->
                latest = j
                repo.saveJob(j)
                setLive(j, _live.value[j.projectId]?.phase, "")
            },
            clock = clock,
            maxTurns = maxTurns,
            retryDelaysMs = retryDelaysMs,
            onProgress = { j, p -> setLive(j, p.phase, p.detail) },
            recorder = promptLog,
        )
        val co = scope.launch {
            val end = try {
                agent.run(job)
            } catch (e: kotlinx.coroutines.CancellationException) {
                latest.copy(status = JobStatus.STOPPED, error = "止めました", updatedAt = clock())
            } catch (e: Exception) {
                latest.copy(status = JobStatus.FAILED, error = "うまくいきませんでした（${e.message}）", updatedAt = clock())
            }
            withContext(NonCancellable) { finish(end) }
        }
        running[job.projectId] = co
        co.invokeOnCompletion { if (running[job.projectId] === co) running.remove(job.projectId) }
    }

    private fun setLive(j: Job, phase: Phase?, detail: String) {
        _live.update {
            val stopping = it[j.projectId]?.stopping == true
            it + (j.projectId to LiveStatus(j.id, phase, detail, j.turns, j.costUsd, j.log.takeLast(30), j.startedAt, stopping))
        }
    }

    /** 依頼が終わった: 版を作り、完成なら端末のプラグインとして保存する */
    private suspend fun finish(job: Job) {
        repo.saveJob(job)
        val now = clock()
        repo.update(job.projectId) { p ->
            var versions = p.versions
            var files = p.files
            var version: Int? = null
            if (job.filesChanged) {
                val n = (versions.lastOrNull()?.number ?: 0) + 1
                val publish = job.status == JobStatus.DONE && job.files.containsKey(p.entry)
                val note = when (job.status) {
                    JobStatus.DONE -> job.instruction.take(80)
                    else -> "（途中まで）" + job.instruction.take(70)
                }
                versions = versions + Version(n, now, "claude", note, job.files, published = publish)
                files = job.files
                version = n
                if (publish) publisher.publish(storeId(p.id), p.name, job.files, job.summary?.lineSequence()?.firstOrNull()?.replace("**", "")?.replace("`", "") ?: "")
            }
            val text = when (job.status) {
                JobStatus.DONE -> job.summary ?: "できました。"
                JobStatus.STOPPED -> {
                    val working = p.versions.lastOrNull { it.published }?.number
                    val runs = if (working != null) "起動すると版 $working が動きます" else "まだ起動できる版はありません"
                    if (version != null) "止めました。途中までの内容は版 $version に残しました（プラグインとしては保存していません。$runs）。" else "止めました。"
                }
                JobStatus.FAILED -> job.error ?: "うまくいきませんでした"
                JobStatus.RUNNING -> ""
            }
            val role = if (job.status == JobStatus.DONE) "assistant" else "system"
            p.copy(
                files = files,
                versions = versions.takeLast(MAX_VERSIONS),
                runningJobId = null,
                costUsd = p.costUsd + job.costUsd,
                chat = p.chat + ChatItem(role, text, now, job.id, version, job.costUsd),
            )
        }
        _live.update { it - job.projectId }
    }

    /** 前の版に戻す（新しい版として作り、端末のプラグインも置き換える） */
    suspend fun restore(projectId: String, number: Int): String? {
        if (isRunning(projectId)) return "作業中は戻せません"
        val p = repo.project(projectId) ?: return "プラグインが見つかりません"
        val v = p.versions.firstOrNull { it.number == number } ?: return "版が見つかりません"
        newVersion(projectId, v.files, "restore", "版 $number に戻した", "版 $number の内容に戻しました。")
        return null
    }

    /** ファイルを手で直した（新しい版になる） */
    suspend fun editFile(projectId: String, path: String, text: String): String? {
        if (isRunning(projectId)) return "作業中は直せません"
        val p = repo.project(projectId) ?: return "プラグインが見つかりません"
        if (p.files[path] == text) return null
        newVersion(projectId, p.files + (path to text), "edit", "$path を手で直した", "$path を手で直しました。")
        return null
    }

    private suspend fun newVersion(projectId: String, files: Map<String, String>, source: String, note: String, said: String) {
        val now = clock()
        repo.update(projectId) { p ->
            val n = (p.versions.lastOrNull()?.number ?: 0) + 1
            val publish = files.containsKey(p.entry)
            if (publish) publisher.publish(storeId(p.id), p.name, files, note)
            p.copy(
                files = files,
                versions = (p.versions + Version(n, now, source, note, files, published = publish)).takeLast(MAX_VERSIONS),
                chat = p.chat + ChatItem("system", "$said 新しい版は 版 $n です。", now, version = n),
            )
        }
    }

    companion object {
        const val MAX_VERSIONS = 30

        /** 利用者が付ける名前の長さの上限（zip で受け取るときの名前の上限と同じ） */
        const val MAX_NAME_LENGTH = 60

        /** 名前として使えないときの理由（使えれば null） */
        fun nameProblem(name: String): String? {
            val n = name.trim()
            return when {
                n.isEmpty() -> "名前が空です"
                n.length > MAX_NAME_LENGTH -> "名前は $MAX_NAME_LENGTH 文字までです（今 ${n.length} 文字）"
                n.any { it == '\n' || it == '\r' } -> "名前に改行は使えません"
                else -> null
            }
        }

        /** 最初の依頼から付ける名前の長さの上限 */
        private const val NAME_LENGTH = 24

        /**
         * 最初の依頼から名前を作る。1 行目の最初の文（。！？で切る）を使い、長ければ読点や空白で切り、
         * それでも長ければ途中で切って「…」を付ける
         */
        fun nameFromRequest(text: String): String {
            val line = text.trim().lineSequence().first().trim()
            val sentenceEnd = line.indexOfFirst { it in "。！？!?" }
            val sentence = (if (sentenceEnd >= 0) line.substring(0, sentenceEnd) else line).trim().trimEnd('、', '，', ',', ' ')
            if (sentence.isEmpty()) return line.take(NAME_LENGTH)
            if (sentence.length <= NAME_LENGTH) return sentence
            val cut = sentence.substring(0, NAME_LENGTH).lastIndexOfAny(charArrayOf('、', '，', ',', ' ', '　'))
            return if (cut >= 8) sentence.substring(0, cut) + "…" else sentence.substring(0, NAME_LENGTH - 1) + "…"
        }
        private const val K_CLAUDE = "claude_api_key"
        private const val K_SPEECH = "speechmatics_api_key"
        private const val K_SETUP = "setup_done"
        private const val K_MODEL = "model"
        private const val K_INSTR = "instructions"
    }
}
