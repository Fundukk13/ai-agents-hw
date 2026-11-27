package edu.hse.agent.tools

import edu.hse.agent.models.ToolCall
import edu.hse.agent.models.ToolDefinition
import edu.hse.agent.serialization.json
import edu.hse.agent.texts.Prompts
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

object Schemas {
    private val executionToolNames = ToolRegistry.definitions.map { it.name }

    val tools =
        ToolRegistry.definitions +
            listOf(
                ToolDefinition(
                    "complete_task",
                    Prompts.toolDescription("complete_task"),
                    objectSchema("task_id" to textSchema(), "call_id" to textSchema()),
                ),
                plan(false),
            )

    val taskPlan = plan(true)

    fun plan(
        tasks: Boolean,
        additionalTools: Set<String> = emptySet(),
    ): ToolDefinition {
        val tools = executionToolNames + additionalTools
        val common = listOf("description" to textSchema(), "tools" to arraySchema(textSchema(tools)))
        val fields =
            if (tasks) {
                common +
                    listOf(
                        "id" to textSchema(),
                        "depends_on" to arraySchema(textSchema(), 0),
                        "verification_tool" to textSchema(tools),
                    )
            } else {
                common
            }
        return ToolDefinition(
            "submit_plan",
            Prompts.toolDescription(if (tasks) "submit_tasks" else "submit_plan"),
            objectSchema(
                "goal" to textSchema(),
                "steps" to arraySchema(objectSchema(*fields.toTypedArray())),
                "risks" to arraySchema(textSchema(), 0),
                "assumptions" to arraySchema(textSchema(), 0),
                "done_when" to textSchema(),
            ),
        )
    }

    fun definition(name: String) = tools.find { it.name == name } ?: error("Unknown tool: $name")

    fun arguments(
        call: ToolCall,
        tasksEnabled: Boolean = false,
        definition: ToolDefinition? = null,
        strict: Boolean = true,
    ): JsonObject {
        val value = json.parseToJsonElement(call.arguments)
        val schema = definition ?: if (tasksEnabled && call.name == "submit_plan") taskPlan else definition(call.name)
        validate(value, schema.schema, "arguments", strict)
        return value.jsonObject
    }

    private fun validate(
        value: JsonElement,
        schema: JsonObject,
        location: String,
        strict: Boolean,
    ) {
        when ((schema["type"] as? JsonPrimitive)?.content) {
            "object" -> {
                require(value is JsonObject) { "$location must be an object" }
                val properties = (schema["properties"] as? JsonObject).orEmpty()
                val required = (schema["required"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                val missing = required.filter { it !in value }
                require(missing.isEmpty()) { "$location missing required fields: ${missing.joinToString()}" }
                val unexpected = value.keys.filter { it !in properties }
                if (strict || (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull == false) {
                    require(unexpected.isEmpty()) { "$location has unexpected fields: ${unexpected.joinToString()}" }
                }
                value.forEach { (key, child) ->
                    val childSchema = properties[key] as? JsonObject ?: (schema["additionalProperties"] as? JsonObject)
                    childSchema?.let { validate(child, it, "$location.$key", strict) }
                }
            }

            "array" -> {
                require(
                    value is JsonArray && value.size >= (schema["minItems"]?.jsonPrimitive?.int ?: if (strict) 1 else 0),
                ) { "$location has too few array items" }
                (schema["items"] as? JsonObject)?.let { item ->
                    value.forEachIndexed { i, child -> validate(child, item, "$location[$i]", strict) }
                }
            }

            "string" -> {
                val allowed = schema["enum"]?.jsonArray?.map { it.jsonPrimitive.content }
                require(value is JsonPrimitive && value.isString) {
                    "$location must be a string" + (allowed?.let { "; allowed values: ${it.joinToString()}" } ?: "")
                }
                require(allowed == null || value.content in allowed) {
                    "$location must be one of: ${allowed?.joinToString()}"
                }
            }

            "boolean" -> {
                require(value is JsonPrimitive && !value.isString && value.booleanOrNull != null) { "$location must be boolean" }
            }

            "integer" -> {
                require(value is JsonPrimitive && !value.isString && value.longOrNull != null) { "$location must be integer" }
            }

            "number" -> {
                require(value is JsonPrimitive && !value.isString && value.doubleOrNull != null) { "$location must be numeric" }
            }

            "null" -> {
                require(value == JsonNull) { "$location must be null" }
            }

            else -> {
                require(!strict) { "Unsupported schema type" }
            }
        }
    }
}
