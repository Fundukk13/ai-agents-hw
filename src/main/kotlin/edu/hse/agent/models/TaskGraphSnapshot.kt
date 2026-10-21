package edu.hse.agent.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class TaskGraphSnapshot(
    val turn: Int,
    val plan: JsonObject?,
    val tasks: List<AgentTask>,
)
