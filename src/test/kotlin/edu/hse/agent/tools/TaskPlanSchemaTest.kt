package edu.hse.agent.tools

import edu.hse.agent.models.ToolCall
import edu.hse.agent.serialization.json
import edu.hse.agent.tasks.TaskManager
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class TaskPlanSchemaTest {
    private val valid =
        """{"goal":"Test","steps":[{"id":"test","description":"Run tests","depends_on":[],"tools":["Bash"],"verification_tool":"Bash"}],"risks":[],"assumptions":[],"done_when":"Tests pass"}"""

    private fun arguments(value: String) = Schemas.arguments(ToolCall("plan", "submit_plan", value), true)

    @Test
    fun `empty risks and assumptions are valid without weakening task graph validation`() {
        val plan = arguments(valid)
        assertTrue(plan.getValue("risks").jsonArray.isEmpty())
        assertTrue(plan.getValue("assumptions").jsonArray.isEmpty())
        assertEquals("Bash", TaskManager().fromPlan(plan).single().verificationTool)
    }

    @ParameterizedTest
    @ValueSource(strings = ["run_bash", "bash_output", "bash", "complete_task", "submit_plan"])
    fun `unregistered execution names are rejected with the available names`(name: String) {
        val error = assertThrows(IllegalArgumentException::class.java) { arguments(valid.replace("Bash", name)) }
        assertTrue(error.message!!.contains("must be one of:"))
        assertTrue(error.message!!.contains("Bash"))
        assertTrue(error.message!!.contains("write_file"))
    }

    @Test
    fun `call objects in the tools array explain that names are required`() {
        val invalid = valid.replace("\"tools\":[\"Bash\"]", "\"tools\":[{\"name\":\"Bash\",\"args\":{}}]")
        val error = assertThrows(IllegalArgumentException::class.java) { arguments(invalid) }
        assertTrue(error.message!!.contains("tools[0] must be a string"))
        assertTrue(error.message!!.contains("allowed values:"))
    }

    @Test
    fun `verification tool must belong to its task even when its name is registered`() {
        val invalid = valid.replace("\"verification_tool\":\"Bash\"", "\"verification_tool\":\"list_files\"")
        val plan = arguments(invalid)
        assertThrows(IllegalArgumentException::class.java) { TaskManager().fromPlan(plan) }
    }

    @Test
    fun `exposed task schema lists all execution tool names`() {
        val properties =
            Schemas.taskPlan.schema
                .getValue("properties")
                .jsonObject
        val step =
            properties
                .getValue("steps")
                .jsonObject
                .getValue("items")
                .jsonObject
                .getValue("properties")
                .jsonObject
        val names =
            step
                .getValue("tools")
                .jsonObject
                .getValue("items")
                .jsonObject
                .getValue("enum")
                .jsonArray
        assertEquals(ToolRegistry.definitions.size, names.size)
        assertEquals(names, step.getValue("verification_tool").jsonObject.getValue("enum"))
    }

    @Test
    fun `ordinary plans also permit empty risks and assumptions`() {
        val plan =
            valid.replace("\"id\":\"test\",", "").replace("\"depends_on\":[],", "").replace(
                ",\"verification_tool\":\"Bash\"",
                "",
            )
        assertTrue(
            Schemas
                .arguments(ToolCall("plan", "submit_plan", plan))
                .getValue("risks")
                .jsonArray
                .isEmpty(),
        )
    }
}
