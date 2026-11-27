package edu.hse.agent.texts

import edu.hse.agent.serialization.json
import edu.hse.agent.serialization.string
import kotlinx.serialization.json.jsonObject

object Prompts {
    val planning: String = TextResources.read("prompts/planning.txt")
    val followUp: String = TextResources.read("prompts/follow-up.txt")
    val execution: String = TextResources.read("prompts/execution.txt")
    val taskMode: String = TextResources.read("prompts/task-mode.txt")
    val planApproved: String = TextResources.read("prompts/plan-approved.txt")
    val tasksCompleted: String = TextResources.read("prompts/tasks-completed.txt")
    private val systemTemplate = PromptTemplate(TextResources.read("prompts/system.txt"))
    private val planRequiredTemplate = PromptTemplate(TextResources.read("prompts/plan-required.txt"))
    private val rejectionTemplate = PromptTemplate(TextResources.read("prompts/plan-rejected.txt"))
    private val taskToolResultTemplate = PromptTemplate(TextResources.read("prompts/task-tool-result.txt"))
    private val currentTaskTemplate = PromptTemplate(TextResources.read("prompts/current-task.txt"))
    private val descriptions = json.parseToJsonElement(TextResources.read("prompts/tool-descriptions.json")).jsonObject

    fun system(
        phaseInstruction: String,
        allowedCommands: List<String>,
        deniedDirectories: List<String>,
    ): String =
        systemTemplate.render(
            mapOf(
                "phase_instruction" to phaseInstruction,
                "allowed_commands" to allowedCommands.toString(),
                "denied_directories" to deniedDirectories.toString(),
            ),
        )

    fun planRequired(schemaJson: String): String = planRequiredTemplate.render(mapOf("schema_json" to schemaJson))

    fun planRejected(reason: String): String = rejectionTemplate.render(mapOf("reason" to reason))

    fun currentTask(taskJson: String): String = currentTaskTemplate.render(mapOf("task_json" to taskJson))

    fun taskToolResult(referenceJson: String): String = taskToolResultTemplate.render(mapOf("reference_json" to referenceJson))

    fun toolDescription(name: String): String = descriptions.string(name)
}
