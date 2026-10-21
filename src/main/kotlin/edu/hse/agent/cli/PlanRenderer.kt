package edu.hse.agent.cli

import edu.hse.agent.texts.PlanTexts
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PlanRenderer {
    fun render(plan: JsonObject?): String {
        if (plan == null) return PlanTexts["missing"]
        return buildString {
            appendLine(PlanTexts["title"])
            appendLine("${PlanTexts["goal"]}: ${plan.text("goal")}")
            appendLine()
            appendLine("${PlanTexts["steps"]}:")
            plan.array("steps").forEachIndexed { index, value ->
                val step = value.jsonObject
                val id =
                    step
                        .text("id")
                        .takeIf { it.isNotBlank() }
                        ?.let { " [$it]" }
                        .orEmpty()
                appendLine("${index + 1}.$id ${step.text("description")}")
                appendLine("   ${PlanTexts["tools"]}: ${step.array("tools").joinToString { it.jsonPrimitive.content }}")
                val dependencies = step.array("depends_on")
                if (dependencies.isNotEmpty()) {
                    appendLine("   ${PlanTexts["dependencies"]}: ${dependencies.joinToString { it.jsonPrimitive.content }}")
                }
                step.text("verification_tool").takeIf { it.isNotBlank() }?.let {
                    appendLine("   ${PlanTexts["verification"]}: $it")
                }
            }
            section(PlanTexts["risks"], plan.array("risks"))
            section(PlanTexts["assumptions"], plan.array("assumptions"))
            appendLine()
            append("${PlanTexts["done"]}: ${plan.text("done_when")}")
        }
    }

    private fun StringBuilder.section(
        title: String,
        values: JsonArray,
    ) {
        appendLine()
        appendLine("$title:")
        if (values.isEmpty()) {
            appendLine("- ${PlanTexts["empty"]}")
        } else {
            values.forEach { appendLine("- ${it.jsonPrimitive.content}") }
        }
    }

    private fun JsonObject.text(key: String): String = get(key)?.jsonPrimitive?.content.orEmpty()

    private fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())
}
