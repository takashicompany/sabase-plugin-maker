package glass.sabase.pluginmaker.project

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** プラグイン 1 つ分（会話・版の履歴・今のファイル） */
@Serializable
data class Project(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 今のファイル（パス → 中身） */
    val files: Map<String, String> = emptyMap(),
    val versions: List<Version> = emptyList(),
    val chat: List<ChatItem> = emptyList(),
    /** 動いている依頼（無ければ null） */
    val runningJobId: String? = null,
    /** これまでの料金の概算（米ドル） */
    val costUsd: Double = 0.0,
    /** 利用者が名前を付けた（付けたあとは、最初の依頼から名前を作らない） */
    val nameByUser: Boolean = false,
) {
    val entry: String get() = "index.html"
    val latestVersion: Version? get() = versions.lastOrNull()
    /** プラグインとして保存されている版（最後に完成した版） */
    val publishedVersion: Int? get() = versions.lastOrNull { it.published }?.number
}

@Serializable
data class Version(
    val number: Int,
    val createdAt: Long,
    /** どうやってできたか（claude / restore / edit） */
    val source: String,
    val note: String,
    val files: Map<String, String>,
    /** 端末のプラグインとして保存した（ランチャーやグラスから起動できる）か */
    val published: Boolean = false,
)

@Serializable
data class ChatItem(
    /** user / assistant / system */
    val role: String,
    val text: String,
    val at: Long,
    val jobId: String? = null,
    val version: Int? = null,
    val costUsd: Double? = null,
)

@Serializable
enum class JobStatus { RUNNING, DONE, FAILED, STOPPED }

@Serializable
data class Usage(
    val input: Long = 0,
    val output: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
)

/** 1 回の依頼（Claude との往復のまとまり）。往復のたびに保存するので、アプリが落ちても続きから再開できる */
@Serializable
data class Job(
    val id: String,
    val projectId: String,
    val instruction: String,
    val model: String,
    val system: String,
    val status: JobStatus = JobStatus.RUNNING,
    /** Claude に送る会話（受け取ったまま。送り返すときに変えない） */
    val messages: List<JsonElement> = emptyList(),
    /** 最後の応答の stop_reason（会話が assistant で終わっているとき、続きをどうするか） */
    val lastStopReason: String? = null,
    val baseFiles: Map<String, String> = emptyMap(),
    val files: Map<String, String> = emptyMap(),
    val turns: Int = 0,
    val usage: Usage = Usage(),
    val costUsd: Double = 0.0,
    val summary: String? = null,
    val error: String? = null,
    /** 画面に出す経過（新しいものが後ろ） */
    val log: List<String> = emptyList(),
    val startedAt: Long = 0,
    val updatedAt: Long = 0,
) {
    val filesChanged: Boolean get() = files != baseFiles
}
