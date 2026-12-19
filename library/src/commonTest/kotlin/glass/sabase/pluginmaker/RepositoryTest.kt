package glass.sabase.pluginmaker

import glass.sabase.pluginmaker.project.Job
import glass.sabase.pluginmaker.project.JobStatus
import glass.sabase.pluginmaker.project.ProjectRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RepositoryTest {
    private val root = "/pm".toPath()

    /** n 回目の入れ替え（書き終えたファイルを置き換える）で落ちる */
    private class CrashingFileSystem(fs: FakeFileSystem, var crashAt: Int = Int.MAX_VALUE) : ForwardingFileSystem(fs) {
        var moves = 0
        override fun atomicMove(source: Path, target: Path) {
            if (++moves == crashAt) throw IOException("落ちた（テスト）")
            super.atomicMove(source, target)
        }
    }

    @Test
    fun aBrokenProjectFileIsReportedAndKept() = runTest(UnconfinedTestDispatcher()) {
        val fs = FakeFileSystem()
        var t = 0L
        val repo = ProjectRepository(fs, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        val good = repo.create("ちゃんとしたもの")
        fs.write(root / "projects" / "pbroken.json") { writeUtf8("{ 壊れている") }

        val again = ProjectRepository(fs, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        assertEquals(listOf(good.id), again.projects.value.map { it.id })
        assertEquals(listOf("pbroken.json"), again.unreadable.value)
        assertTrue(fs.exists(root / "projects" / "pbroken.json"), "壊れたファイルは消さない")
    }

    @Test
    fun aCrashWhileSavingKeepsTheOldVersion() = runTest(UnconfinedTestDispatcher()) {
        val fake = FakeFileSystem()
        val fs = CrashingFileSystem(fake)
        var t = 0L
        val repo = ProjectRepository(fs, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        val p = repo.create("前の名前")
        fs.crashAt = fs.moves + 1
        assertFailsWith<IOException> { repo.update(p.id) { it.copy(name = "新しい名前") } }

        // 起動し直すと前の版が読め、書きかけのファイルは片づく
        val again = ProjectRepository(fake, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        assertEquals("前の名前", again.project(p.id)!!.name)
        assertTrue(again.unreadable.value.isEmpty())
        assertTrue(fake.list(root / "projects").none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun finishedJobRecordsArePrunedButRunningOnesStay() = runTest(UnconfinedTestDispatcher()) {
        val fs = FakeFileSystem()
        var t = 0L
        val repo = ProjectRepository(fs, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        val p = repo.create("p")
        repeat(10) { i ->
            repo.saveJob(Job(id = "jdone$i", projectId = p.id, instruction = "x", model = "m", system = "s", status = JobStatus.DONE, updatedAt = i.toLong()))
        }
        repo.saveJob(Job(id = "jrun", projectId = p.id, instruction = "x", model = "m", system = "s", status = JobStatus.RUNNING, updatedAt = 0))

        val again = ProjectRepository(fs, root, UnconfinedTestDispatcher(testScheduler)) { t++ }
        val left = again.jobsOf(p.id).map { it.id }.toSet()
        assertEquals(setOf("jdone7", "jdone8", "jdone9", "jrun"), left)
        assertEquals(listOf("jrun"), again.runningJobs().map { it.id })
    }
}
