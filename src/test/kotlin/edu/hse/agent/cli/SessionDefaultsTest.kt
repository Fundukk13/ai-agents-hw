package edu.hse.agent.cli

import edu.hse.agent.cli.session.SessionDefaults
import edu.hse.agent.models.Mode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SessionDefaultsTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `launcher home supplies paths without any command line parser`() {
        val options = SessionDefaults { if (it == "MY_AGENT_HOME") directory.toString() else error("Unexpected setting: $it") }.create()
        assertEquals(directory.resolve("workspace"), options.workspace)
        assertEquals(directory.resolve("policy.json"), options.policy)
        assertEquals(directory.resolve(".runs"), options.stateDirectory)
        assertEquals(Mode.SAFE, options.mode)
        assertEquals("", options.task)
        assertFalse(options.plan)
        assertFalse(options.tasksEnabled)
        assertNull(options.crashAfter)
    }

    @Test
    fun `direct launch uses current directory`() {
        val options = SessionDefaults { null }.create()
        assertEquals(
            Path
                .of("")
                .toAbsolutePath()
                .normalize()
                .resolve("workspace"),
            options.workspace,
        )
    }
}
