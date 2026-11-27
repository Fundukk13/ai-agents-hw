package edu.hse.agent.models

import edu.hse.agent.extensions.SkillSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID

@Serializable
data class RunState(
    val version: Int = 1,
    val runId: String = UUID.randomUUID().toString(),
    val workspace: String,
    val policyPath: String,
    var mode: Mode,
    var phase: Phase = Phase.EXECUTE,
    var planningEnabled: Boolean = false,
    var conversationTurn: Int = 1,
    var status: RunStatus = RunStatus.RUNNING,
    val messages: MutableList<Message> = mutableListOf(),
    val calls: MutableMap<String, CallRecord> = linkedMapOf(),
    var batch: List<ToolCall> = emptyList(),
    var batchIndex: Int = 0,
    var plan: JsonObject? = null,
    var planRepairAttempts: Int = 0,
    val decisions: MutableList<Decision> = mutableListOf(),
    val budget: BudgetState = BudgetState(),
    var modelRequestPending: Boolean = false,
    var tasksEnabled: Boolean = false,
    val tasks: MutableList<AgentTask> = mutableListOf(),
    val taskHistory: MutableList<TaskGraphSnapshot> = mutableListOf(),
    val planningCallIds: MutableList<String> = mutableListOf(),
    var currentTaskId: String? = null,
    var batchTaskId: String? = null,
    var taskFinalRequested: Boolean = false,
    var error: String? = null,
    val sessionId: String = runId,
    var skillSupport: Boolean = false,
    val skills: MutableList<SkillSnapshot> = mutableListOf(),
)
