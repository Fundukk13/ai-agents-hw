package edu.hse.agent.runtime

import edu.hse.agent.budget.BudgetExceeded
import edu.hse.agent.budget.BudgetManager
import edu.hse.agent.budget.ResultLimiter
import edu.hse.agent.extensions.EventJournal
import edu.hse.agent.extensions.ExtensionConfig
import edu.hse.agent.extensions.RunExtensions
import edu.hse.agent.llm.ModelClient
import edu.hse.agent.models.BudgetLimits
import edu.hse.agent.models.BudgetState
import edu.hse.agent.models.CallRecord
import edu.hse.agent.models.CallStatus
import edu.hse.agent.models.CheckedAction
import edu.hse.agent.models.Decision
import edu.hse.agent.models.Message
import edu.hse.agent.models.Mode
import edu.hse.agent.models.Phase
import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus
import edu.hse.agent.models.TaskGraphSnapshot
import edu.hse.agent.models.TaskStatus
import edu.hse.agent.models.ToolCall
import edu.hse.agent.policy.Policy
import edu.hse.agent.serialization.json
import edu.hse.agent.storage.RunRepository
import edu.hse.agent.tasks.TaskManager
import edu.hse.agent.texts.Prompts
import edu.hse.agent.tools.Schemas
import edu.hse.agent.tools.ToolExecutor
import edu.hse.agent.tools.failure
import edu.hse.agent.tools.success
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

class AgentLoop(
    private val store: RunRepository,
    private val model: ModelClient,
    private val toolExecutor: ToolExecutor = ToolExecutor(),
    private val afterExecute: (ToolCall) -> Unit = {},
    private val onCreated: (RunState) -> Unit = {},
    private val onProgress: (RunState, String) -> Unit = { _, _ -> },
    private val afterBudgetDebit: (String) -> Unit = {},
    private val journal: EventJournal? = null,
    private val extensions: ExtensionConfig? = null,
    private val sessionId: String? = null,
    private val requireSafeMode: Boolean = false,
) {
    private val taskManager = TaskManager()
    private val budgets = BudgetManager()
    private val resultLimiter = ResultLimiter()

    fun start(
        workspace: Path,
        policyPath: Path,
        mode: Mode,
        task: String,
        plan: Boolean = false,
        budgetLimits: BudgetLimits = BudgetLimits(),
        tasksEnabled: Boolean = false,
    ): RunState {
        val policy = Policy(workspace, policyPath)
        require(!store.directory.startsWith(policy.root)) { "State directory must be outside workspace" }
        val state =
            RunState(
                runId =
                    java.util.UUID
                        .randomUUID()
                        .toString(),
                sessionId =
                    sessionId ?: java.util.UUID
                        .randomUUID()
                        .toString(),
                workspace = policy.root.toString(),
                policyPath = policy.file.toString(),
                mode = mode,
                budget = BudgetState(budgetLimits),
                tasksEnabled = tasksEnabled,
                planningEnabled = plan || tasksEnabled,
                phase = if (plan || tasksEnabled) Phase.PLAN else Phase.EXECUTE,
            )
        val phaseInstruction = if (plan || tasksEnabled) Prompts.planning else Prompts.execution
        state.messages += Message("system", Prompts.system(phaseInstruction, policy.config.commands.allow, policy.config.directories.deny))
        if (tasksEnabled) state.messages += Message("system", Prompts.taskMode)
        event(state, "user_request") { put("text", task) }
        RunExtensions.snapshot(extensions, state, journal)
        state.messages += Message("user", task)
        store.locked(state.runId) { store.save(state) }
        onCreated(state)
        return drive(state.runId)
    }

    fun drive(id: String): RunState = store.locked(id) { advance(store.load(id)) }

    fun continueRun(
        id: String,
        task: String,
        mode: Mode? = null,
        plan: Boolean? = null,
        tasksEnabled: Boolean? = null,
    ): RunState =
        store.locked(id) {
            val state = store.load(id)
            if (state.status == RunStatus.BUDGET_EXHAUSTED) return@locked state
            require(
                state.status in setOf(RunStatus.COMPLETED, RunStatus.FAILED),
            ) { "Resolve the pending action before sending a follow-up" }
            require(
                state.calls.values.none { it.status == CallStatus.STARTED },
            ) { "Resolve the uncertain call with /recover before continuing" }
            require(
                state.batch.drop(state.batchIndex).all { state.calls[it.id]?.status == CallStatus.DONE },
            ) { "Run still has unfinished calls" }
            val policy = Policy(Path.of(state.workspace), Path.of(state.policyPath))
            val planning = plan ?: (state.planningEnabled || state.phase == Phase.PLAN || state.plan != null)
            val taskMode = tasksEnabled ?: state.tasksEnabled
            if (state.plan != null || state.tasks.isNotEmpty()) {
                state.taskHistory += TaskGraphSnapshot(state.conversationTurn, state.plan, state.tasks.map { it.copy() })
            }
            state.conversationTurn++
            state.mode = mode ?: state.mode
            state.tasksEnabled = taskMode
            state.planningEnabled = planning || taskMode
            state.phase = if (state.planningEnabled) Phase.PLAN else Phase.EXECUTE
            state.status = RunStatus.RUNNING
            state.error = null
            state.plan = null
            state.tasks.clear()
            state.currentTaskId = null
            state.batchTaskId = null
            state.batch = emptyList()
            state.batchIndex = 0
            state.taskFinalRequested = false
            val phaseInstruction = if (state.planningEnabled) Prompts.planning else Prompts.execution
            state.messages +=
                Message(
                    "system",
                    Prompts.system(
                        phaseInstruction,
                        policy.config.commands.allow,
                        policy.config.directories.deny,
                    ) + "\n" + Prompts.followUp,
                )
            if (taskMode) state.messages += Message("system", Prompts.taskMode)
            state.messages += Message("user", task)
            store.save(state)
            event(state, "user_request") { put("text", task) }
            advance(state)
        }

    fun actionDecision(
        id: String,
        approve: Boolean,
        reason: String,
        expectedCallId: String? = null,
    ): RunState =
        store.locked(id) {
            val state = store.load(id)
            require(state.status == RunStatus.WAITING_ACTION) { "Run is not waiting for action approval" }
            val record = state.calls.getValue(state.batch[state.batchIndex].id)
            require(record.status == CallStatus.WAITING_CONFIRMATION)
            require(expectedCallId == null || record.call.id == expectedCallId) { "Tool call changed before approval" }
            state.decisions += Decision("action", record.call.id, if (approve) "approve" else "reject", reason)
            event(state, if (approve) "tool_approved" else "tool_refused") {
                put("tool", record.call.name)
                put("call_id", record.call.id)
                put("reason", reason)
            }
            if (approve) {
                record.approved = true
                record.status = CallStatus.PENDING
            } else {
                try {
                    saveResult(state, record, failure("User rejected action: $reason"))
                    recordToolResult(state, record)
                } catch (e: BudgetExceeded) {
                    return@locked exhausted(state, e)
                }
            }
            state.status = RunStatus.RUNNING
            store.save(state)
            advance(state)
        }

    fun planDecision(
        id: String,
        approve: Boolean,
        reason: String,
    ): RunState =
        store.locked(id) {
            val state = store.load(id)
            require(state.status == RunStatus.WAITING_PLAN) { "Run is not waiting for plan approval" }
            state.decisions += Decision("plan", id, if (approve) "approve" else "reject", reason)
            event(state, "plan_decision") {
                put("approved", approve)
                put("reason", reason)
            }
            if (approve) {
                state.phase = Phase.EXECUTE
                state.messages += Message("user", Prompts.planApproved)
            } else {
                state.plan = null
                state.tasks.clear()
                state.currentTaskId = null
                state.taskFinalRequested = false
                state.messages += Message("user", Prompts.planRejected(reason))
            }
            state.status = RunStatus.RUNNING
            store.save(state)
            advance(state)
        }

    fun recover(
        id: String,
        choice: String,
        reason: String,
    ): RunState =
        store.locked(id) {
            val state = store.load(id)
            require(
                state.status == RunStatus.NEEDS_RECOVERY || state.calls.values.any { it.status == CallStatus.STARTED },
            ) { "No uncertain call" }
            val record = state.calls.getValue(state.batch[state.batchIndex].id)
            require(record.status == CallStatus.STARTED) { "Current call is not uncertain" }
            when (choice) {
                "retry" -> {
                    require(Schemas.definition(record.call.name).repeatable) { "Tool is not safely repeatable; choose fail or abort" }
                    record.status = CallStatus.PENDING
                    record.retryPending = true
                    record.approved = false
                    state.status = RunStatus.RUNNING
                }

                "fail" -> {
                    try {
                        saveResult(state, record, failure("Uncertain call considered unsuccessful: $reason"))
                    } catch (e: BudgetExceeded) {
                        return@locked exhausted(state, e)
                    }
                    state.status =
                        RunStatus.RUNNING
                }

                "abort" -> {
                    state.status = RunStatus.FAILED
                    state.error = "User aborted uncertain call: $reason"
                }

                else -> {
                    error("Recovery choice must be retry, fail or abort")
                }
            }
            state.decisions += Decision("recovery", record.call.id, choice, reason)
            event(state, "recovery_decision") {
                put("tool", record.call.name)
                put("call_id", record.call.id)
                put("choice", choice)
                put("reason", reason)
            }
            store.save(state)
            advance(state)
        }

    private fun sameCall(
        first: ToolCall,
        second: ToolCall,
    ): Boolean =
        first.name == second.name &&
            runCatching { json.parseToJsonElement(first.arguments) == json.parseToJsonElement(second.arguments) }.getOrElse {
                first.arguments ==
                    second.arguments
            }

    private fun advance(state: RunState): RunState {
        if (requireSafeMode && state.mode != Mode.SAFE) {
            state.mode = Mode.SAFE
            store.save(state)
        }
        if (state.status != RunStatus.RUNNING) return state
        val result =
            RunExtensions(extensions, state, journal).use { extra ->
                try {
                    val policy = Policy(Path.of(state.workspace), Path.of(state.policyPath))
                    extra.discover(policy)
                    advanceLoop(state, extra, policy)
                } catch (e: BudgetExceeded) {
                    exhausted(state, e)
                }
            }
        event(state, "run_status") {
            put("status", result.status.name)
            put("error", result.error)
            if (result.status == RunStatus.COMPLETED) put("answer", result.messages.lastOrNull()?.content)
        }
        return result
    }

    private fun exhausted(
        state: RunState,
        error: BudgetExceeded,
    ): RunState {
        state.status = RunStatus.BUDGET_EXHAUSTED
        state.error = error.message
        store.save(state)
        onProgress(state, "Лимит исчерпан")
        return state
    }

    private fun advanceLoop(
        state: RunState,
        extra: RunExtensions,
        initialPolicy: Policy,
    ): RunState {
        val extraDefinitions = extra.definitions(initialPolicy)
        val extraNames = extraDefinitions.map { it.name }.toSet()
        while (state.status == RunStatus.RUNNING) {
            if (state.batchIndex < state.batch.size) {
                val call = state.batch[state.batchIndex]
                val record = state.calls[call.id]
                if (record != null &&
                    (
                        !sameCall(record.call, call) ||
                            (
                                state.tasksEnabled && state.phase == Phase.EXECUTE &&
                                    (record.taskId != state.batchTaskId || record.turn != state.conversationTurn)
                            )
                    )
                ) {
                    appendResult(
                        state,
                        call,
                        boundedResult(state, failure("Protocol error: tool_call_id reused with different tool or arguments")),
                    )
                    continue
                }
                val current =
                    record ?: CallRecord(call, taskId = state.batchTaskId, phase = state.phase, turn = state.conversationTurn).also {
                        state.calls[call.id] = it
                        if (state.phase == Phase.PLAN) state.planningCallIds += call.id
                        store.save(state)
                        event(state, "tool_call") {
                            extra.details(call).forEach { (key, value) -> put(key, value) }
                            put("arguments", parsed(call.arguments))
                        }
                    }
                if (current.status == CallStatus.STARTED) {
                    state.status = RunStatus.NEEDS_RECOVERY
                    store.save(state)
                    return state
                }
                if (current.status == CallStatus.DONE) {
                    appendResult(state, call, requireNotNull(current.result))
                    continue
                }
                if (current.status == CallStatus.WAITING_CONFIRMATION) {
                    state.status = RunStatus.WAITING_ACTION
                    store.save(state)
                    return state
                }
                budgets.resultAllowance(state)
                val policy: Policy
                val checked: CheckedAction
                try {
                    policy = Policy(Path.of(state.workspace), Path.of(state.policyPath))
                    require(!store.directory.startsWith(policy.root)) { "State directory must be outside workspace" }
                    if (state.tasksEnabled && state.phase == Phase.EXECUTE) taskManager.check(state, call)
                    checked = if (RunExtensions.manages(call.name)) extra.check(call, policy) else policy.check(call, state, extraNames)
                } catch (e: Exception) {
                    event(state, "tool_refused") {
                        extra.details(call).forEach { (key, value) -> put(key, value) }
                        put("reason", e.message)
                    }
                    complete(state, current, failure(e.message ?: "Invalid tool call"))
                    continue
                }
                if (call.name == "submit_plan") {
                    try {
                        val planValue = Schemas.arguments(call, definition = Schemas.plan(state.tasksEnabled, extraNames))
                        val tasks = if (state.tasksEnabled) taskManager.fromPlan(planValue, extraNames) else emptyList()
                        state.plan = planValue
                        state.tasks.clear()
                        state.tasks.addAll(tasks)
                        complete(state, current, success("status" to JsonPrimitive("plan_saved")))
                    } catch (e: BudgetExceeded) {
                        throw e
                    } catch (e: Exception) {
                        complete(state, current, failure(e.message ?: "Invalid task plan"))
                    }
                    continue
                }
                if (call.name == "complete_task") {
                    try {
                        taskManager.complete(state, Schemas.arguments(call))
                        complete(state, current, success("status" to JsonPrimitive("task_completed")))
                    } catch (e: BudgetExceeded) {
                        throw e
                    } catch (e: Exception) {
                        complete(state, current, failure(e.message ?: "Task verification failed"))
                    }
                    continue
                }
                if (checked.confirmation && !hasActionApproval(state, current)) {
                    current.approved = false
                    current.status = CallStatus.WAITING_CONFIRMATION
                    state.status = RunStatus.WAITING_ACTION
                    store.save(state)
                    event(state, "tool_waiting_confirmation") {
                        extra.details(call).forEach { (key, value) -> put(key, value) }
                    }
                    return state
                }
                budgets.attempt(state, current)
                current.status = CallStatus.STARTED
                current.attempts++
                store.save(state)
                event(state, "tool_started") {
                    extra.details(call).forEach { (key, value) -> put(key, value) }
                    put("attempt", current.attempts)
                }
                onProgress(state, "Инструмент ${call.name}")
                afterBudgetDebit(call.name)
                val result =
                    try {
                        if (RunExtensions.manages(call.name)) {
                            extra.execute(call)
                        } else {
                            toolExecutor.execute(call, checked, policy, budgets.resultAllowance(state))
                        }
                    } catch (e: Exception) {
                        failure(e.message ?: "Tool failed")
                    }
                afterExecute(call)
                complete(state, current, result)
                continue
            }
            appendTaskReferences(state)
            state.batch = emptyList()
            state.batchIndex = 0
            if (state.phase == Phase.PLAN && state.plan != null) {
                state.status = RunStatus.WAITING_PLAN
                store.save(state)
                return state
            }
            if (state.tasksEnabled && state.phase == Phase.EXECUTE) {
                taskManager.activate(state)
                store.save(state)
                onProgress(state, "Состояние задач")
            }
            budgets.modelRequest(state)
            store.save(state)
            onProgress(state, "Запрос к модели")
            afterBudgetDebit("model")
            val requestNumber = state.budget.used.modelRequests
            event(state, "model_request") { put("request", requestNumber) }
            val reply =
                try {
                    model.respond(
                        state.messages.toList(),
                        (Schemas.tools + extraDefinitions)
                            .filter {
                                if (state.phase == Phase.PLAN) {
                                    it.name in setOf("list_files", "read_file", "submit_plan", "load_skill", "search_skills")
                                } else {
                                    it.name != "submit_plan" && (it.name != "complete_task" || state.tasksEnabled) &&
                                        (!state.tasksEnabled || state.currentTaskId != null)
                                }
                            }.map { if (it.name == "submit_plan") Schemas.plan(state.tasksEnabled, extraNames) else it },
                    )
                } catch (e: Exception) {
                    state.modelRequestPending = false
                    state.error = e.message ?: "Model request failed"
                    event(state, "model_error") {
                        put("request", requestNumber)
                        put("error", state.error)
                    }
                    store.save(state)
                    return state
                }
            state.modelRequestPending = false
            event(state, "model_usage") {
                put("request", requestNumber)
                put("input_tokens", reply.usage?.inputTokens?.let(::JsonPrimitive) ?: JsonNull)
                put("output_tokens", reply.usage?.outputTokens?.let(::JsonPrimitive) ?: JsonNull)
                put("cached_input_tokens", reply.usage?.cachedInputTokens?.let(::JsonPrimitive) ?: JsonNull)
            }
            require(reply.role == "assistant") { "Model must return an assistant message" }
            state.error = null
            if (reply.toolCalls.isEmpty()) {
                state.messages += reply
                if (state.phase == Phase.PLAN) {
                    if (requestPlanRepair(state, extraNames)) continue
                    state.status = RunStatus.FAILED
                    state.error = "Plan Mode ended without a structured submit_plan result"
                } else if (state.tasksEnabled && state.tasks.any { it.status != TaskStatus.COMPLETED }) {
                    taskManager.failCurrent(state)
                    state.status = RunStatus.FAILED
                    state.error = "Task execution ended without verified completion of every task"
                } else {
                    state.status = RunStatus.COMPLETED
                }
                store.save(state)
                return state
            }
            if (state.tasksEnabled && state.phase == Phase.EXECUTE && state.currentTaskId == null) {
                state.status = RunStatus.FAILED
                state.error = "No active task: model must return final text without tools"
                store.save(state)
                return state
            }
            require(reply.toolCalls.all { it.id.isNotBlank() }) { "Empty tool_call_id" }
            state.messages += reply
            try {
                budgets.batch(state, reply.toolCalls)
            } catch (e: BudgetExceeded) {
                return exhausted(state, e)
            }
            state.batchTaskId = if (state.phase == Phase.EXECUTE && state.tasksEnabled) state.currentTaskId else null
            state.batch = reply.toolCalls
            state.batchIndex = 0
            store.save(state)
        }
        return state
    }

    private fun requestPlanRepair(
        state: RunState,
        extraNames: Set<String>,
    ): Boolean {
        if (state.planRepairAttempts >= 2) return false
        state.planRepairAttempts++
        val definition = Schemas.plan(state.tasksEnabled, extraNames)
        state.messages += Message("user", Prompts.planRequired(json.encodeToString(definition.schema)))
        store.save(state)
        return true
    }

    private fun complete(
        state: RunState,
        record: CallRecord,
        result: String,
    ) {
        saveResult(state, record, result)
        store.save(state)
        recordToolResult(state, record)
        onProgress(state, "Результат ${record.call.name}")
        appendResult(state, record.call, requireNotNull(record.result))
    }

    private fun boundedResult(
        state: RunState,
        result: String,
    ): String {
        val bounded = resultLimiter.limit(result, budgets.resultAllowance(state))
        state.budget.used.resultBytes += bounded.toByteArray(Charsets.UTF_8).size
        return bounded
    }

    private fun saveResult(
        state: RunState,
        record: CallRecord,
        result: String,
    ) {
        record.result = boundedResult(state, result)
        record.status = CallStatus.DONE
    }

    private fun hasActionApproval(
        state: RunState,
        record: CallRecord,
    ): Boolean {
        if (!record.approved) return false
        val decision =
            state.decisions.lastOrNull {
                it.target == record.call.id && (it.kind == "action" || it.kind == "recovery")
            }
        return decision?.kind == "action" && decision.choice == "approve"
    }

    private fun appendTaskReferences(state: RunState) {
        if (!state.tasksEnabled || state.phase != Phase.EXECUTE) return
        val references =
            state.batch.mapNotNull { call ->
                val record = state.calls[call.id]
                if (record == null || record.taskId != state.currentTaskId ||
                    record.turn != state.conversationTurn || record.attempts == 0
                ) {
                    null
                } else {
                    buildJsonObject {
                        put("task_id", record.taskId)
                        put("call_id", call.id)
                        put("tool", call.name)
                    }
                }
            }
        if (references.isNotEmpty()) {
            state.messages += Message("user", Prompts.taskToolResult(json.encodeToString(JsonArray(references))))
        }
    }

    private fun recordToolResult(
        state: RunState,
        record: CallRecord,
    ) {
        val call = record.call
        event(state, "tool_result") {
            put("tool", call.name)
            put("call_id", call.id)
            if (call.name.startsWith("mcp_") && "__" in call.name) {
                put("server", call.name.removePrefix("mcp_").substringBefore("__"))
                put("mcp_tool", call.name.substringAfter("__"))
            }
            put("result", parsed(requireNotNull(record.result)))
        }
    }

    private fun parsed(value: String): JsonElement = runCatching { json.parseToJsonElement(value) }.getOrElse { JsonPrimitive(value) }

    private inline fun event(
        state: RunState,
        type: String,
        data: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) {
        journal?.record(state, type, buildJsonObject(data))
    }

    private fun appendResult(
        state: RunState,
        call: ToolCall,
        result: String,
    ) {
        state.messages += Message("tool", result, toolCallId = call.id)
        state.batchIndex++
        store.save(state)
    }
}
