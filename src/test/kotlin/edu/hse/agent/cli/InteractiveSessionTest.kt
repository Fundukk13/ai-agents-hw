package edu.hse.agent.cli

import edu.hse.agent.cli.commands.ActionDecisionCommand
import edu.hse.agent.cli.commands.Command
import edu.hse.agent.cli.commands.ContinueCommand
import edu.hse.agent.cli.commands.PlanDecisionCommand
import edu.hse.agent.cli.commands.RecoverCommand
import edu.hse.agent.cli.commands.ResumeCommand
import edu.hse.agent.cli.commands.StartCommand
import edu.hse.agent.models.Message
import edu.hse.agent.models.Mode
import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus
import edu.hse.agent.models.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

class InteractiveSessionTest {
    private val start = StartCommand(Path.of("workspace"), Path.of("policy.json"), Path.of("runs"), Mode.SAFE, "", false, null)
    private val context = CommandContext(environment = { error("No real model should be created") })

    private fun state(status: RunStatus): RunState =
        RunState(workspace = "workspace", policyPath = "policy.json", mode = Mode.SAFE, status = status).apply {
            batch = listOf(ToolCall("write-1", "write_file", "{}"))
            if (status == RunStatus.COMPLETED) messages += Message("assistant", "Готово")
        }

    private fun run(
        lines: List<String>,
        states: List<RunState>,
        commands: MutableList<Command> = mutableListOf(),
        output: MutableList<String> = mutableListOf(),
        options: StartCommand = start,
    ): Int {
        val input = lines.iterator()
        val replies = states.iterator()
        return InteractiveSession(
            input = { if (input.hasNext()) input.next() else null },
            output = output::add,
            renderer = ConsoleRenderer(output::add, { output.add(it.orEmpty()) }),
            execute = { command, _ ->
                commands += command
                CommandResult.State(replies.next())
            },
        ).run(options, context)
    }

    @Test
    fun `EOF and exit at the task prompt do not create a model or a run`() {
        for (lines in listOf(emptyList(), listOf("", "  ", "/exit"))) {
            val commands = mutableListOf<Command>()
            assertEquals(0, run(lines, emptyList(), commands))
            assertTrue(commands.isEmpty())
        }
    }

    @Test
    fun `multiple messages continue the selected run and preserve options`() {
        val commands = mutableListOf<Command>()
        val output = mutableListOf<String>()
        val options = start.copy(plan = true, tasksEnabled = true, budgetFile = Path.of("budget.json"))
        assertEquals(0, run(listOf("Первая", "Вторая", "/exit"), List(2) { state(RunStatus.COMPLETED) }, commands, output, options))
        assertEquals(options.copy(task = "Первая"), commands[0])
        val continuation = assertInstanceOf(ContinueCommand::class.java, commands[1])
        assertEquals("Вторая", continuation.task)
        assertTrue(continuation.plan)
        assertTrue(continuation.tasksEnabled)
        assertEquals(2, output.count { it == "Готово" })
    }

    @Test
    fun `invalid approval is asked again and explicit yes approves the current run`() {
        val pending = state(RunStatus.WAITING_ACTION)
        val commands = mutableListOf<Command>()
        val output = mutableListOf<String>()
        run(listOf("Fix it", "maybe", "да", "/exit"), listOf(pending, state(RunStatus.COMPLETED)), commands, output)
        val decision = assertInstanceOf(ActionDecisionCommand::class.java, commands[1])
        assertEquals(pending.runId, decision.runId)
        assertTrue(decision.approved)
        assertEquals(start.stateDirectory, decision.stateDirectory)
        assertTrue(output.any { it.contains("Введите y или n") })
        assertFalse(output.any { it.contains("Use approve") })
    }

    @Test
    fun `no rejects an action instead of executing approval`() {
        val commands = mutableListOf<Command>()
        run(listOf("Fix it", "n", "/exit"), listOf(state(RunStatus.WAITING_ACTION), state(RunStatus.COMPLETED)), commands)
        assertFalse((commands[1] as ActionDecisionCommand).approved)
    }

    @ParameterizedTest
    @ValueSource(strings = ["y", "n"])
    fun `plan decision is routed to the plan command`(answer: String) {
        val commands = mutableListOf<Command>()
        run(listOf("Fix it", answer, "/exit"), listOf(state(RunStatus.WAITING_PLAN), state(RunStatus.COMPLETED)), commands)
        assertEquals(answer == "y", (commands[1] as PlanDecisionCommand).approved)
    }

    @ParameterizedTest
    @ValueSource(strings = ["WAITING_ACTION", "WAITING_PLAN", "NEEDS_RECOVERY", "RUNNING"])
    fun `EOF and exit leave paused runs untouched`(status: String) {
        for (suffix in listOf(emptyList(), listOf("/exit"))) {
            val commands = mutableListOf<Command>()
            val output = mutableListOf<String>()
            val pending = state(RunStatus.valueOf(status))
            assertEquals(0, run(listOf("Fix it") + suffix, listOf(pending), commands, output))
            assertEquals(1, commands.size)
            assertTrue(output.contains("/resume ${pending.runId}"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["retry", "fail", "abort"])
    fun `uncertain actions require an explicit recovery choice`(choice: String) {
        val commands = mutableListOf<Command>()
        val pending = state(RunStatus.NEEDS_RECOVERY)
        run(listOf("Fix it", "y", choice, "/exit"), listOf(pending, state(RunStatus.COMPLETED)), commands)
        val recovery = commands[1] as RecoverCommand
        assertEquals(choice, recovery.choice)
        assertEquals(pending.runId, recovery.runId)
    }

    @Test
    fun `transport failure is resumed only after explicit consent`() {
        val commands = mutableListOf<Command>()
        val pending = state(RunStatus.RUNNING).apply { error = "Connection failed" }
        run(listOf("Fix it", "y", "/exit"), listOf(pending, state(RunStatus.COMPLETED)), commands)
        assertEquals(pending.runId, (commands[1] as ResumeCommand).runId)
        commands.clear()
        run(listOf("Fix it", "n"), listOf(pending), commands)
        assertEquals(1, commands.size)
    }

    @Test
    fun `saved run can be resumed from the prompt`() {
        val commands = mutableListOf<Command>()
        run(listOf("/resume saved-id", "/exit"), listOf(state(RunStatus.COMPLETED)), commands)
        assertEquals(ResumeCommand("saved-id", start.stateDirectory, null, requireSafeMode = true), commands.single())
    }

    @Test
    fun `failed runs retain a nonzero exit code`() {
        assertEquals(1, run(listOf("Fix it", "/exit"), listOf(state(RunStatus.FAILED))))
    }

    @Test
    fun `plan toggle changes future tasks without creating extra runs`() {
        val commands = mutableListOf<Command>()
        val output = mutableListOf<String>()
        run(
            listOf("/plan", "First task", "/plan", "Second task", "/exit"),
            List(2) { state(RunStatus.COMPLETED) },
            commands,
            output,
        )
        assertEquals(2, commands.size)
        assertTrue((commands[0] as StartCommand).plan)
        assertFalse((commands[1] as ContinueCommand).plan)
        assertTrue(output.any { it.startsWith("Plan Mode включён") })
    }

    @Test
    fun `explicit plan settings are idempotent and survive completed tasks`() {
        val commands = mutableListOf<Command>()
        run(
            listOf("/plan on", "/plan on", "First", "Second", "/plan off", "/plan off", "Third", "/exit"),
            List(3) { state(RunStatus.COMPLETED) },
            commands,
        )
        assertEquals(
            listOf(true, true, false),
            commands.map {
                when (it) {
                    is StartCommand -> it.plan
                    is ContinueCommand -> it.plan
                    else -> error("Unexpected command")
                }
            },
        )
    }

    @Test
    fun `plan commands help and typos alone never create a runtime`() {
        val commands = mutableListOf<Command>()
        run(listOf("/plan", "/plan off", "/help", "/plna", "/plan maybe", "/plan on extra", "/exit"), emptyList(), commands)
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `disabling planning also disables tasks while preserving other options`() {
        val commands = mutableListOf<Command>()
        val options = start.copy(tasksEnabled = true, mode = Mode.AUTO, budgetFile = Path.of("budget.json"))
        run(listOf("/plan off", "Fix it", "/exit"), listOf(state(RunStatus.COMPLETED)), commands, options = options)
        assertEquals(options.copy(task = "Fix it", plan = false, tasksEnabled = false), commands.single())
    }

    @Test
    fun `initial plan option can be toggled off inside the session`() {
        val commands = mutableListOf<Command>()
        run(listOf("/plan", "Fix it", "/exit"), listOf(state(RunStatus.COMPLETED)), commands, options = start.copy(plan = true))
        assertFalse((commands.single() as StartCommand).plan)
    }

    @Test
    fun `plan toggle does not change a resumed run`() {
        val commands = mutableListOf<Command>()
        run(listOf("/plan on", "/resume saved-id", "/exit"), listOf(state(RunStatus.COMPLETED)), commands)
        assertEquals(ResumeCommand("saved-id", start.stateDirectory, null, requireSafeMode = true), commands.single())
    }

    @Test
    fun `plan command at action approval is not accepted as consent`() {
        val commands = mutableListOf<Command>()
        run(listOf("Fix it", "/plan", "n", "/exit"), listOf(state(RunStatus.WAITING_ACTION), state(RunStatus.COMPLETED)), commands)
        assertFalse((commands[1] as ActionDecisionCommand).approved)
    }

    @Test
    fun `interactive mode switches apply to subsequent tasks`() {
        val commands = mutableListOf<Command>()
        run(listOf("/mode auto", "First", "/mode safe", "Second", "/exit"), List(2) { state(RunStatus.COMPLETED) }, commands)
        assertEquals(
            listOf(Mode.AUTO, Mode.SAFE),
            commands.map {
                when (it) {
                    is StartCommand -> it.mode
                    is ContinueCommand -> it.mode
                    else -> error("Unexpected command")
                }
            },
        )
    }

    @Test
    fun `slash approvals and rejection work while displaying settings`() {
        val commands = mutableListOf<Command>()
        run(
            listOf("Fix it", "/status", "/mode auto", "/approve", "/reject Do not write", "/exit"),
            listOf(state(RunStatus.WAITING_PLAN), state(RunStatus.WAITING_ACTION), state(RunStatus.COMPLETED)),
            commands,
        )
        assertEquals(3, commands.size)
        assertTrue((commands[1] as PlanDecisionCommand).approved)
        assertFalse((commands[2] as ActionDecisionCommand).approved)
        assertEquals("Do not write", (commands[2] as ActionDecisionCommand).reason)
    }

    @Test
    fun `invalid slash command does not close the session`() {
        val commands = mutableListOf<Command>()
        run(listOf("/mode wrong", "/mode auto", "Fix it", "/exit"), listOf(state(RunStatus.COMPLETED)), commands)
        assertEquals(Mode.AUTO, (commands.single() as StartCommand).mode)
    }

    @Test
    fun `new explicitly creates an independent run`() {
        val commands = mutableListOf<Command>()
        run(listOf("First", "/new", "Second", "/exit"), List(2) { state(RunStatus.COMPLETED) }, commands)
        assertTrue(commands.all { it is StartCommand })
    }
}
