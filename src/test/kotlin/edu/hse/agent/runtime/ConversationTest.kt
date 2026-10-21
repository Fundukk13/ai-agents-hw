package edu.hse.agent.runtime

import edu.hse.agent.llm.ModelClient
import edu.hse.agent.models.AgentTask
import edu.hse.agent.models.BudgetLimits
import edu.hse.agent.models.CallRecord
import edu.hse.agent.models.CallStatus
import edu.hse.agent.models.Message
import edu.hse.agent.models.Mode
import edu.hse.agent.models.Phase
import edu.hse.agent.models.PolicyConfig
import edu.hse.agent.models.Rules
import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus
import edu.hse.agent.models.TaskEvidence
import edu.hse.agent.models.TaskStatus
import edu.hse.agent.models.ToolCall
import edu.hse.agent.serialization.json
import edu.hse.agent.storage.SqliteRunRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ConversationTest {
    @TempDir lateinit var directory: Path

    private fun setup(): Triple<Path, Path, SqliteRunRepository> {
        val workspace = Files.createDirectory(directory.resolve("workspace")).toRealPath()
        val policy = directory.resolve("policy.json")
        Files.writeString(
            policy,
            json.encodeToString(PolicyConfig(Rules(listOf("python3 -B -m unittest -v"), emptyList()), Rules(listOf("."), emptyList()))),
        )
        return Triple(workspace, policy, SqliteRunRepository(directory.resolve("runs")))
    }

    private fun model(vararg replies: Message): ModelClient {
        val queue = ArrayDeque(replies.toList())
        return ModelClient { _, _ ->
            check(queue.isNotEmpty()) { "Offline" }
            queue.removeFirst()
        }
    }

    private fun reply(call: ToolCall): Message = Message("assistant", toolCalls = listOf(call))

    @Test
    fun `follow up sends previous user and assistant messages with the same run and budget`() {
        val (workspace, policy, store) = setup()
        val first = AgentLoop(store, model(Message("assistant", "Запомнил КЕДР"))).start(workspace, policy, Mode.SAFE, "Запомни слово КЕДР")
        var observed = false
        val nextModel =
            ModelClient { messages, _ ->
                observed = true
                assertTrue(messages.any { it.role == "user" && it.content == "Запомни слово КЕДР" })
                assertTrue(messages.any { it.role == "assistant" && it.content == "Запомнил КЕДР" })
                assertEquals("Какое слово?", messages.last().content)
                Message("assistant", "КЕДР")
            }
        val continued = AgentLoop(SqliteRunRepository(store.directory), nextModel).continueRun(first.runId, "Какое слово?")
        assertTrue(observed)
        assertEquals(first.runId, continued.runId)
        assertEquals(2, continued.conversationTurn)
        assertEquals(2L, continued.budget.used.modelRequests)
        assertEquals(
            "КЕДР",
            store
                .load(first.runId)
                .messages
                .last()
                .content,
        )
        assertEquals(1, store.listIds().size)
    }

    @Test
    fun `a follow up cannot acquire a fresh budget`() {
        val (workspace, policy, store) = setup()
        val first =
            AgentLoop(
                store,
                model(Message("assistant", "First")),
            ).start(workspace, policy, Mode.AUTO, "First", budgetLimits = BudgetLimits(modelRequests = 1))
        val continued = AgentLoop(store, ModelClient { _, _ -> error("Model must not be called") }).continueRun(first.runId, "Second")
        assertEquals(RunStatus.BUDGET_EXHAUSTED, continued.status)
        assertEquals(1L, continued.budget.used.modelRequests)
        assertEquals(1L, continued.budget.limits.modelRequests)
        val again = AgentLoop(store, model()).continueRun(first.runId, "Third")
        assertEquals(2, again.conversationTurn)
        assertEquals(continued.messages, again.messages)
    }

    @Test
    fun `completed effects and their evidence are retained without repeating them`() {
        val (workspace, policy, store) = setup()
        val write = ToolCall("write", "write_file", """{"path":"result.txt","content":"first"}""")
        val first = AgentLoop(store, model(reply(write), Message("assistant", "Written"))).start(workspace, policy, Mode.AUTO, "Write")
        Files.writeString(workspace.resolve("result.txt"), "external")
        val continued = AgentLoop(store, model(reply(write), Message("assistant", "Remembered"))).continueRun(first.runId, "What happened?")
        assertEquals("external", Files.readString(workspace.resolve("result.txt")))
        assertEquals(1, continued.calls.getValue("write").attempts)
        assertEquals(1L, continued.budget.used.sideEffects)
        assertEquals(first.calls.getValue("write").result, continued.calls.getValue("write").result)
    }

    @Test
    fun `follow ups cannot skip unresolved confirmations`() {
        val (workspace, policy, store) = setup()
        val write = ToolCall("write", "write_file", """{"path":"result.txt","content":"first"}""")
        val first = AgentLoop(store, model(reply(write))).start(workspace, policy, Mode.SAFE, "Write")
        assertThrows(IllegalArgumentException::class.java) { AgentLoop(store, model()).continueRun(first.runId, "Skip confirmation") }
        assertEquals(RunStatus.WAITING_ACTION, store.load(first.runId).status)
        assertEquals(
            0L,
            store
                .load(first.runId)
                .budget.used.sideEffects,
        )
        assertTrue(Files.notExists(workspace.resolve("result.txt")))
    }

    @Test
    fun `transport resume preserves the follow up once and charges every attempt`() {
        val (workspace, policy, store) = setup()
        val first = AgentLoop(store, model(Message("assistant", "First"))).start(workspace, policy, Mode.AUTO, "First")
        val paused = AgentLoop(store, model()).continueRun(first.runId, "Second")
        assertEquals(RunStatus.RUNNING, paused.status)
        val completed = AgentLoop(SqliteRunRepository(store.directory), model(Message("assistant", "Second answer"))).drive(first.runId)
        assertEquals(1, completed.messages.count { it.role == "user" && it.content == "Second" })
        assertEquals(3L, completed.budget.used.modelRequests)
        assertEquals(2, completed.conversationTurn)
    }

    @Test
    fun `next turn can enter planning without losing history or resetting budget`() {
        val (workspace, policy, store) = setup()
        val first = AgentLoop(store, model(Message("assistant", "Remember this"))).start(workspace, policy, Mode.AUTO, "First")
        val plan =
            ToolCall(
                "new-plan",
                "submit_plan",
                """{"goal":"Inspect","steps":[{"description":"Read","tools":["read_file"]}],"risks":["none"],"assumptions":["file exists"],"done_when":"read"}""",
            )
        val next = AgentLoop(store, model(reply(plan))).continueRun(first.runId, "Make a plan", mode = Mode.SAFE, plan = true)
        assertEquals(RunStatus.WAITING_PLAN, next.status)
        assertEquals(Mode.SAFE, next.mode)
        assertTrue(next.messages.any { it.content == "Remember this" })
        assertEquals(2L, next.budget.used.modelRequests)
    }

    @Test
    fun `old task evidence cannot complete a task in the next turn`() {
        val (workspace, policy, store) = setup()
        val result = """{"ok":true,"content":"old"}"""
        val state =
            RunState(
                workspace = workspace.toString(),
                policyPath = policy.toString(),
                mode = Mode.AUTO,
                status = RunStatus.COMPLETED,
                tasksEnabled = true,
            )
        state.tasks +=
            AgentTask(
                "inspect",
                "Inspect",
                emptyList(),
                listOf("read_file"),
                "read_file",
                TaskStatus.COMPLETED,
                TaskEvidence("old-read", "read_file", result),
            )
        state.calls["old-read"] =
            CallRecord(
                ToolCall("old-read", "read_file", """{"path":"result.txt"}"""),
                CallStatus.DONE,
                result,
                attempts = 1,
                taskId = "inspect",
                phase = Phase.EXECUTE,
            )
        store.save(state)
        val plan =
            ToolCall(
                "new-plan",
                "submit_plan",
                """{"goal":"Inspect","steps":[{"id":"inspect","description":"Read again","depends_on":[],"tools":["read_file"],"verification_tool":"read_file"}],"risks":["none"],"assumptions":["file exists"],"done_when":"read"}""",
            )
        val planned = AgentLoop(store, model(reply(plan))).continueRun(state.runId, "Inspect again")
        assertEquals(
            TaskStatus.COMPLETED,
            planned.taskHistory
                .single()
                .tasks
                .single()
                .status,
        )
        assertEquals(TaskStatus.PENDING, planned.tasks.single().status)
        val complete = ToolCall("new-complete", "complete_task", """{"task_id":"inspect","call_id":"old-read"}""")
        val failed = AgentLoop(store, model(reply(complete), Message("assistant", "Done"))).planDecision(state.runId, true, "Approve")
        assertEquals(RunStatus.FAILED, failed.status)
        assertTrue(
            failed.calls
                .getValue("new-complete")
                .result!!
                .contains("Evidence must be an executed call of this task"),
        )
        assertEquals(
            TaskStatus.COMPLETED,
            failed.taskHistory
                .single()
                .tasks
                .single()
                .status,
        )
        assertEquals(0L, failed.budget.used.sideEffects)
    }
}
