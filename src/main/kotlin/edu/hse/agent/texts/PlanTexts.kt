package edu.hse.agent.texts

import edu.hse.agent.serialization.json

internal object PlanTexts {
    private val labels = json.decodeFromString<Map<String, String>>(TextResources.read("cli/plan.json"))

    operator fun get(key: String): String = requireNotNull(labels[key]) { "Missing plan label: $key" }
}
