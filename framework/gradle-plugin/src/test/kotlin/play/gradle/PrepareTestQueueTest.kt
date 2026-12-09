package play.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * PF-264: before each run of the test task, the class times the last run recorded go into the
 * queue's history, where the run's JVMs read which classes take longest, and that run's files go.
 */
class PrepareTestQueueTest {

    @Test
    fun `the last run's times replace a class's older time and join the history`(@TempDir dir: File) {
        File(dir, "durations").writeText("a.Kept\t100\nb.Again\t200\n")
        File(dir, "run/done").mkdirs()
        File(dir, "run/done/b.Again-1").writeText("b.Again\t250\n")
        File(dir, "run/done/c.New-2").writeText("c.New\t50\n")
        File(dir, "run/claimed").mkdirs()

        prepareTestQueue(dir)

        assertEquals("a.Kept\t100\nb.Again\t250\nc.New\t50\n", File(dir, "durations").readText())
        assertFalse(File(dir, "run").exists(), "the last run's files")
    }

    @Test
    fun `a first run starts with no history`(@TempDir tmp: File) {
        val dir = File(tmp, "build/play/test-queue")

        prepareTestQueue(dir)

        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }
}
