package edu.hse.agent.cli

import edu.hse.agent.cli.commands.ActionDecisionCommand
import edu.hse.agent.cli.commands.BudgetCommand
import edu.hse.agent.cli.commands.PlanDecisionCommand
import edu.hse.agent.cli.commands.RecoverCommand
import edu.hse.agent.cli.commands.ResumeCommand
import edu.hse.agent.cli.commands.StartCommand
import edu.hse.agent.cli.session.SessionAction
import edu.hse.agent.cli.session.SessionCommandParser
import edu.hse.agent.cli.session.SessionRun
import edu.hse.agent.models.Mode
import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SessionCommandParserTest {
    @TempDir lateinit var directory: Path
    private val parser = SessionCommandParser()
    private val start = StartCommand(Path.of("workspace"), Path.of("policy.json"), Path.of("runs"), Mode.SAFE, "", false, null)

    private fun run(status: RunStatus): SessionRun =
        SessionRun(
            RunState(workspace = "workspace", policyPath = "policy.json", mode = Mode.SAFE, status = status),
            Path.of("original-runs"),
        )

    @Test
    fun `mode commands change future runs while preserving other options`() {
        val original = start.copy(plan = true, tasksEnabled = true, budgetFile = Path.of("budget.json"))
        val changed = parser.parse("/mode auto", original, null) as SessionAction.Configure
        assertEquals(original.copy(mode = Mode.AUTO), changed.options)
        val restored = parser.parse("/mode safe", changed.options, null) as SessionAction.Configure
        assertEquals(original, restored.options)
        assertThrows(Exception::class.java) { parser.parse("/mode unrestricted", original, null) }
    }

    @Test
    fun `slash settings and help need no runtime`() {
        for (line in listOf("/mode", "/help", "/status", "/budget", "/workspace", "/policy", "/state-dir")) {
            assertInstanceOf(SessionAction.Display::class.java, parser.parse(line, start, null))
        }
        assertInstanceOf(SessionAction.NewTask::class.java, parser.parse("/new", start, null))
    }

    @Test
    fun `task toggle enables planning and plan off disables task mode`() {
        val tasks = parser.parse("/tasks on", start, null) as SessionAction.Configure
        assertTrue(tasks.options.tasksEnabled)
        assertTrue(tasks.options.plan)
        val ordinary = parser.parse("/plan off", tasks.options, null) as SessionAction.Configure
        assertFalse(ordinary.options.tasksEnabled)
        assertFalse(ordinary.options.plan)
    }

    @Test
    fun `budget load validates config before replacing session options`() {
        val file = directory.resolve("my budget.json")
        Files.writeString(file, "{\"modelRequests\":7}")
        val configured = parser.parse("/budget load \"$file\"", start, null) as SessionAction.Configure
        assertEquals(file, configured.options.budgetFile)
        val defaults = parser.parse("/budget default", configured.options, null) as SessionAction.Configure
        assertEquals(null, defaults.options.budgetFile)
        Files.writeString(file, "{\"modelRequests\":-1}")
        assertThrows(Exception::class.java) { parser.parse("/budget load $file", start, null) }
    }

    @Test
    fun `workspace path with spaces is preserved and requires a directory`() {
        val folder = Files.createDirectory(directory.resolve("my workspace"))
        val configured = parser.parse("/workspace $folder", start, null) as SessionAction.Configure
        assertEquals(folder, configured.options.workspace)
        assertThrows(Exception::class.java) { parser.parse("/workspace ${directory.resolve("missing")}", start, null) }
    }

    @Test
    fun `changing future settings never resets active run or its budget`() {
        val current = run(RunStatus.WAITING_ACTION)
        current.state.budget.used.modelRequests = 5
        val configured = parser.parse("/mode auto", start, current) as SessionAction.Configure
        assertEquals(Mode.AUTO, configured.options.mode)
        assertEquals(Mode.SAFE, current.state.mode)
        assertEquals(5L, current.state.budget.used.modelRequests)
    }

    @Test
    fun `active decisions and budget use the saved run directory after settings change`() {
        val current = run(RunStatus.WAITING_ACTION)
        val options = start.copy(stateDirectory = directory)
        val action = parser.parse("/approve", options, current) as SessionAction.Execute
        val command = action.command as ActionDecisionCommand
        assertEquals(current.directory, command.stateDirectory)
        assertEquals(current.state.runId, command.runId)
        val budget = parser.parse("/budget", options, current) as SessionAction.Inspect
        assertEquals(current.directory, (budget.command as BudgetCommand).stateDirectory)
        val resume = parser.parse("/resume", options, current) as SessionAction.Execute
        assertEquals(current.directory, (resume.command as ResumeCommand).stateDirectory)
    }

    @Test
    fun `approval selects the pending decision type and rejection preserves reason`() {
        val current = run(RunStatus.WAITING_PLAN)
        val action = parser.parse("/reject Добавь проверку", start, current) as SessionAction.Execute
        val command = action.command as PlanDecisionCommand
        assertFalse(command.approved)
        assertEquals("Добавь проверку", command.reason)
        assertThrows(Exception::class.java) { parser.parse("/approve-plan", start, run(RunStatus.WAITING_ACTION)) }
        assertThrows(Exception::class.java) { parser.parse("/approve", start, run(RunStatus.COMPLETED)) }
    }

    @Test
    fun `recovery remains explicit and targets the chosen run`() {
        val current = run(RunStatus.NEEDS_RECOVERY)
        val action = parser.parse("/recover abort", start, current) as SessionAction.Execute
        val command = action.command as RecoverCommand
        assertEquals("abort", command.choice)
        assertEquals(current.state.runId, command.runId)
        assertThrows(Exception::class.java) { parser.parse("/recover yes", start, current) }
    }

    @Test
    fun `unknown commands never become model tasks`() {
        assertThrows(Exception::class.java) { parser.parse("/mod auto", start, null) }
        assertThrows(Exception::class.java) { parser.parse("/show", start, null) }
        val action = parser.parse("Исправь код", start, null) as SessionAction.Execute
        assertEquals("Исправь код", (action.command as StartCommand).task)
    }

    @Test
    fun `debug crash injection is configured through the session`() {
        val configured = parser.parse("/debug crash-after write_file", start, null) as SessionAction.Configure
        assertEquals("write_file", configured.options.crashAfter)
        val disabled = parser.parse("/debug off", configured.options, null) as SessionAction.Configure
        assertEquals(null, disabled.options.crashAfter)
        assertThrows(Exception::class.java) { parser.parse("/debug crash-after unknown", start, null) }
    }
}
