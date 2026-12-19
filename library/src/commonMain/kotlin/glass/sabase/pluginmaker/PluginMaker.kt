package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.project.BlobStore
import glass.sabase.pluginmaker.project.FileContent

import glass.sabase.pluginmaker.agent.ClaudeApi
import glass.sabase.pluginmaker.agent.HttpClaudeApi
import glass.sabase.pluginmaker.agent.PluginTester
import glass.sabase.pluginmaker.agent.createHttpClient
import glass.sabase.pluginmaker.keys.KeyStore
import glass.sabase.pluginmaker.keys.platformKeyStore
import glass.sabase.pluginmaker.log.PromptLog
import glass.sabase.pluginmaker.project.ProjectRepository
import glass.sabase.pluginmaker.testrun.HeadlessRequest
import glass.sabase.pluginmaker.testrun.HeadlessRunner
import glass.sabase.pluginmaker.testrun.HeadlessStep
import glass.sabase.pluginmaker.voice.Speechmatics
import glass.sabase.pluginmaker.voice.VoiceInput
import glass.sabase.runtime.SabaseExtension
import glass.sabase.runtime.SabaseHost
import kotlin.time.Clock
import okio.Path
import kotlin.time.ExperimentalTime

/**
 * アプリが sabase-plugin-maker に渡すもの（どれも省略できる）。
 *
 * @param builtInKeys アプリに内蔵したキー。渡すとはじめの設定を飛ばす（利用者は設定で自分のキーに変えられる）
 * @param claudeOverride キーから Claude の口を作る処理を差し替える（デバッグ用の台本など）。null を返すと本物を使う
 * @param doubleTapClosesPlugin アプリが「プラグインの中で 2 回タップしたらプラグインを閉じる」を選んでいるか。
 *   true のときだけ、Claude に「DOUBLE_TAP はプラグインに届かない」と伝える（閉じる動き自体はアプリが作る）
 * @param keyStore キーと設定の保存場所（省略するとこの端末の保存場所。テストで差し替える）
 */
class PluginMakerConfig(
    val builtInKeys: BuiltInKeys = BuiltInKeys(),
    val claudeOverride: ((apiKey: String) -> ClaudeApi?)? = null,
    val doubleTapClosesPlugin: Boolean = false,
    val keyStore: (() -> KeyStore)? = null,
    /**
     * Claude の API へ送ったプロンプトを記録する場所（アプリの中の領域）。null なら拡張のデータの置き場の prompt-log。
     * プラグインを消すと、そのプラグインの記録も消える
     */
    val promptLogDir: ((SabaseHost) -> Path)? = null,
)

/**
 * sabase-plugin-maker: Claude でプラグインを作る sabase の拡張。画面は持たない（スマホの画面もグラスの表示もアプリが作る）。
 * アプリは sabase に拡張の一覧として渡す（Android: SabaseAndroid.start(extensions = ...)、iOS: Sabase.setUp(extensions:)）。
 *
 * 機能は [service]（プロジェクト・依頼・版・キー・設定）と [voiceInput]（グラスのマイクで声を文字にする）から使う。
 */
class PluginMaker(private val config: PluginMakerConfig = PluginMakerConfig()) : SabaseExtension() {
    override val id: String = ID
    override val title: String = "Plugin Maker"

    lateinit var host: SabaseHost
        private set
    lateinit var service: PluginMakerService
        private set

    private val http by lazy { createHttpClient() }

    @OptIn(ExperimentalTime::class)
    override fun onStart(host: SabaseHost) {
        this.host = host
        val clock = { Clock.System.now().toEpochMilliseconds() }
        // 文字でないファイル（画像など）の中身は、版の間で使い回す置き場に 1 回だけ保存する
        val blobs = BlobStore(host.fileSystem, host.extensionDataDir(id) / "blobs")
        FileContent.blobStore = blobs
        service = PluginMakerService(
            repo = ProjectRepository(host.fileSystem, host.extensionDataDir(id), clock = clock),
            publisher = HostPublisher(host),
            secrets = config.keyStore?.invoke() ?: platformKeyStore("keys"),
            tester = OffscreenTester(host.options.webDebugging),
            claudeFactory = { key -> config.claudeOverride?.invoke(key) ?: HttpClaudeApi(key, http) },
            speechKeyCheck = { key -> Speechmatics(key, http).checkKey() },
            builtIn = config.builtInKeys,
            scope = host.scope,
            clock = clock,
            doubleTapClosesPlugin = config.doubleTapClosesPlugin,
            promptLog = PromptLog(host.fileSystem, config.promptLogDir?.invoke(host) ?: (host.extensionDataDir(id) / "prompt-log"), clock),
        )
        // 消したプラグイン・消えた版だけが使っていた中身を片づける（始めるときに 1 回）
        runCatching { blobs.collectGarbage(service.repo.referencedBlobs()) }
        service.resumeInterrupted()
    }

    /**
     * 声で頼むための聞き取りを作る。ownerId はアプリがグラスを使うときの名前（host.glasses.claim に渡したもの）。
     * マイクの音は、ownerId がグラスを使っているあいだだけ届く
     */
    fun voiceInput(ownerId: String): VoiceInput = VoiceInput(
        glasses = host.glasses,
        ownerId = ownerId,
        scope = host.scope,
        recognizer = { service.speechmaticsKey()?.let { Speechmatics(it, http) } },
    )

    companion object {
        const val ID = "plugin-maker"
    }
}

/** 作ったプラグインを sabase のプラグインの保存場所に入れる */
private class HostPublisher(private val host: SabaseHost) : PluginPublisher {
    override fun publish(id: String, title: String, files: Map<String, String>, description: String) {
        host.store.save(id, title, files.mapValues { FileContent.bytes(it.value) }, "index.html", description)
    }

    override fun unpublish(id: String) {
        host.store.delete(id)
    }
}

/** 試運転（sabase の画面に出さないプラグイン + 記録するだけのグラス）を Claude のツールとして使う */
private class OffscreenTester(private val debuggable: Boolean) : PluginTester {
    private val runner = HeadlessRunner(debuggable)

    override suspend fun run(files: Map<String, String>, steps: List<String>, firmware: String): String {
        val parsed = steps.map { s ->
            HeadlessStep.parse(s) ?: return "[invalid step] \"$s\" — use tap, hold, double_tap, wait <ms>, phone_click <selector>, phone_fill <selector> = <text>"
        }
        if ("index.html" !in files) return "[load failed] index.html does not exist yet"
        val result = runner.run(
            HeadlessRequest(files = files.mapValues { FileContent.bytes(it.value) }, steps = parsed, firmware = firmware),
        )
        return result.toText()
    }
}
