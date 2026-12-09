package play.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * PF-264: before each run of the test task, the class times the last run recorded go into the
 * queue's history, where the run's JVMs read which classes take longest, and that run's files go.
 * PF-267: the queue is in Gradle's project cache directory, the one an earlier plugin kept in
 * build/ is carried over, and each run ends with a line saying how many of its classes had a time.
 */
class PrepareTestQueueTest {

    @Test
    fun `the last run's times replace a class's older time and join the history`(@TempDir tmp: File) {
        val dir = File(tmp, ".gradle/play/test-queue")
        File(dir, "run/done").mkdirs()
        File(dir, "durations").writeText("a.Kept\t100\nb.Again\t200\n")
        File(dir, "run/done/b.Again-1").writeText("b.Again\t250\n")
        File(dir, "run/done/c.New-2").writeText("c.New\t50\n")
        File(dir, "run/claimed").mkdirs()

        prepareTestQueue(dir, File(tmp, "build/play/test-queue"))

        assertEquals("a.Kept\t100\nb.Again\t250\nc.New\t50\n", File(dir, "durations").readText())
        assertFalse(File(dir, "run").exists(), "the last run's files")
    }

    @Test
    fun `a first run starts with no history`(@TempDir tmp: File) {
        val dir = File(tmp, ".gradle/play/test-queue")

        prepareTestQueue(dir, File(tmp, "build/play/test-queue"))

        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `the queue an earlier plugin kept in build is carried over beneath the newer times`(@TempDir tmp: File) {
        val dir = File(tmp, ".gradle/play/test-queue")
        val old = File(tmp, "build/play/test-queue")
        File(old, "run/done").mkdirs()
        File(old, "durations").writeText("a.Old\t100\nb.Both\t200\n")
        // the last run under the earlier plugin, which its next run would have merged
        File(old, "run/done/c.LastRun-3").writeText("c.LastRun\t300\n")
        File(dir, "durations").apply { parentFile.mkdirs() }.writeText("b.Both\t250\n")

        prepareTestQueue(dir, old)

        assertEquals("a.Old\t100\nb.Both\t250\nc.LastRun\t300\n", File(dir, "durations").readText())
        assertFalse(old.exists(), "the earlier plugin's queue")
    }

    @Test
    fun `the run ends saying how many of its classes had a recorded time`(@TempDir tmp: File) {
        val dir = File(tmp, "queue")
        File(dir, "run/classes").mkdirs()
        File(dir, "durations").writeText("a.Timed\t100\nb.Timed\t200\nz.NotInThisRun\t5\n")
        for (name in listOf("a.Timed", "b.Timed", "c.New")) {
            File(dir, "run/classes/$name-1").writeText("$name\n[engine:junit-jupiter]/[class:$name]\n")
        }
        // a class a JVM is still writing, under its dot name, is none of the run's yet
        File(dir, "run/classes/.d.Partial-1").writeText("d.Partial\n")

        assertEquals("Test queue: 2 of 3 classes had a recorded time (.gradle/play/test-queue/durations)",
            testQueueSummary(dir, ".gradle/play/test-queue/durations"))

        File(dir, "durations").delete()
        assertEquals("Test queue: 0 of 3 classes had a recorded time (h)", testQueueSummary(dir, "h"), "a cold run")
    }

    @Test
    fun `a run in which no JVM published a class prints nothing`(@TempDir tmp: File) {
        assertNull(testQueueSummary(File(tmp, "queue"), "h"), "a framework from before PF-264")
    }

    @Test
    fun `the queue is in the project cache directory under the project's path`() {
        val cache = File("/work/app/.gradle")
        assertEquals(File(cache, "play/test-queue"), testQueueDir(cache, ":"))
        assertEquals(File(cache, "play/apps/web/test-queue"), testQueueDir(cache, ":apps:web"))
    }
}
