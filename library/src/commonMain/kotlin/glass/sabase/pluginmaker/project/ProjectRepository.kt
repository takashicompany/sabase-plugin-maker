package glass.sabase.pluginmaker.project

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path

/**
 * プラグイン（プロジェクト）と依頼の保存場所。1 つずつ JSON のファイルにし、別の名前に書き終えてから入れ替える
 * （書いている途中で落ちても、前の中身か新しい中身のどちらかが残る）。
 *   <root>/projects/<id>.json
 *   <root>/jobs/<id>.json
 *
 * - 読めないファイル（壊れたもの）は消さずに残し、[unreadable] で知らせる
 * - 書き込みはメインスレッドの外（[io]）で行う
 * - 終わった依頼の記録は、プロジェクトごとに新しい [KEEP_FINISHED_JOBS] 件だけ残す（起動のたびに全部読まないように）
 */
class ProjectRepository(
    private val fs: FileSystem,
    private val root: Path,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val projectsDir = root / "projects"
    private val jobsDir = root / "jobs"
    private val lock = Mutex()
    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    private val _unreadable = MutableStateFlow<List<String>>(emptyList())

    /** 新しく触ったものが先 */
    val projects: StateFlow<List<Project>> = _projects.asStateFlow()

    /** 読めなかったプロジェクトのファイルの名前（壊れている。消さずに残してある） */
    val unreadable: StateFlow<List<String>> = _unreadable.asStateFlow()

    init {
        fs.createDirectories(projectsDir)
        fs.createDirectories(jobsDir)
        cleanTemporary(projectsDir)
        cleanTemporary(jobsDir)
        val bad = mutableListOf<String>()
        _projects.value = fs.list(projectsDir)
            .filter { it.name.endsWith(".json") }
            .mapNotNull { p ->
                val project = runCatching { json.decodeFromString<Project>(fs.read(p) { readUtf8() }) }.getOrNull()
                if (project == null) bad += p.name
                project
            }
            .sortedByDescending { it.updatedAt }
        _unreadable.value = bad
        pruneFinishedJobs()
    }

    /** 書きかけ（.tmp-）のファイルを消す（書き終える前に落ちたもの。元のファイルはそのまま） */
    private fun cleanTemporary(dir: Path) {
        fs.list(dir).filter { it.name.startsWith(".tmp-") }.forEach { fs.delete(it, mustExist = false) }
    }

    private fun pruneFinishedJobs() {
        val jobs = fs.list(jobsDir).filter { it.name.endsWith(".json") }.mapNotNull { p -> readJob(p)?.let { p to it } }
        jobs.filter { it.second.status != JobStatus.RUNNING }
            .groupBy { it.second.projectId }
            .values
            .forEach { list ->
                list.sortedByDescending { it.second.updatedAt }.drop(KEEP_FINISHED_JOBS).forEach { fs.delete(it.first, mustExist = false) }
            }
    }

    fun project(id: String): Project? = _projects.value.firstOrNull { it.id == id }

    private var seq = 0

    fun newId(prefix: String): String {
        seq++
        val t = clock().toString(36)
        val r = kotlin.random.Random.nextInt(36 * 36 * 36).toString(36)
        return "$prefix$t$r$seq"
    }

    suspend fun create(name: String): Project = lock.withLock {
        val now = clock()
        val p = Project(id = newId("p"), name = name, createdAt = now, updatedAt = now)
        writeProject(p)
        p
    }

    /** 読んで、変えて、書く（同時に変えてもぶつからない） */
    suspend fun update(id: String, change: suspend (Project) -> Project): Project? = lock.withLock {
        val cur = project(id) ?: return@withLock null
        val next = change(cur).copy(updatedAt = clock())
        writeProject(next)
        next
    }

    suspend fun delete(id: String) = lock.withLock {
        withContext(io) {
            fs.delete(projectsDir / "$id.json", mustExist = false)
            fs.list(jobsDir).forEach { p ->
                val job = readJob(p)
                if (job?.projectId == id) fs.delete(p, mustExist = false)
            }
        }
        _projects.value = _projects.value.filterNot { it.id == id }
    }

    suspend fun deleteAll() = lock.withLock {
        withContext(io) {
            fs.deleteRecursively(root)
            fs.createDirectories(projectsDir)
            fs.createDirectories(jobsDir)
        }
        _projects.value = emptyList()
        _unreadable.value = emptyList()
    }

    private suspend fun writeProject(p: Project) {
        val text = json.encodeToString(Project.serializer(), p)
        withContext(io) { atomicWrite(projectsDir / "${p.id}.json", text) }
        _projects.value = (listOf(p) + _projects.value.filterNot { it.id == p.id }).sortedByDescending { it.updatedAt }
    }

    suspend fun saveJob(job: Job) {
        val text = json.encodeToString(Job.serializer(), job)
        withContext(io) { atomicWrite(jobsDir / "${job.id}.json", text) }
    }

    fun job(id: String): Job? = readJob(jobsDir / "$id.json")

    private fun readJob(p: Path): Job? =
        if (!fs.exists(p) || p.name.startsWith(".tmp-")) null else runCatching { json.decodeFromString<Job>(fs.read(p) { readUtf8() }) }.getOrNull()

    /** 途中のまま（アプリが落ちた・止められた）の依頼 */
    fun runningJobs(): List<Job> = fs.list(jobsDir).mapNotNull { readJob(it) }.filter { it.status == JobStatus.RUNNING }

    /** そのプラグインの残っている依頼の記録（古い順） */
    fun jobsOf(projectId: String): List<Job> =
        fs.list(jobsDir).mapNotNull { readJob(it) }.filter { it.projectId == projectId }.sortedBy { it.startedAt }

    /** 文字でないファイルの中身の置き場のうち、プロジェクト（今のファイル・版）と依頼の記録が使っているもの */
    fun referencedBlobs(): Set<String> {
        val out = mutableSetOf<String>()
        fun add(files: Map<String, String>) = files.values.forEach { c -> FileContent.blobHashOrNull(c)?.let(out::add) }
        _projects.value.forEach { p ->
            add(p.files)
            p.versions.forEach { add(it.files) }
        }
        fs.list(jobsDir).mapNotNull { readJob(it) }.forEach { j ->
            add(j.files)
            add(j.baseFiles)
        }
        return out
    }

    private fun atomicWrite(target: Path, text: String) {
        val tmp = target.parent!! / (".tmp-" + target.name)
        fs.write(tmp) { writeUtf8(text) }
        fs.atomicMove(tmp, target)
    }

    companion object {
        /** プロジェクトごとに残す終わった依頼の記録の数 */
        const val KEEP_FINISHED_JOBS = 3
    }
}
