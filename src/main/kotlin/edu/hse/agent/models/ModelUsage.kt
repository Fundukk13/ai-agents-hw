package edu.hse.agent.models

import kotlinx.serialization.Serializable

@Serializable
data class ModelUsage(
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedInputTokens: Long?,
)
