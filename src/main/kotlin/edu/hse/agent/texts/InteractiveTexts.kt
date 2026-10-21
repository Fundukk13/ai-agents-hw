package edu.hse.agent.texts

import edu.hse.agent.serialization.json

internal object InteractiveTexts {
    private val messages = json.decodeFromString<Map<String, String>>(TextResources.read("cli/interactive.json"))

    fun format(
        key: String,
        vararg values: Pair<String, String>,
    ): String = PromptTemplate(get(key)).render(values.toMap())

    operator fun get(key: String): String = requireNotNull(messages[key]) { "Missing interactive text: $key" }
}
