package edu.hse.agent.extensions

import edu.hse.agent.llm.ModelClient
import edu.hse.agent.models.Message
import edu.hse.agent.models.Mode
import edu.hse.agent.models.RunStatus
import edu.hse.agent.models.ToolCall
import edu.hse.agent.runtime.AgentLoop
import edu.hse.agent.serialization.json
import edu.hse.agent.serialization.string
import edu.hse.agent.storage.SqliteRunRepository
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class ExtensionsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `MCP tools are negotiated and the policy restriction is audited`() {
        val events = mcpTrial(false)
        val calls = events.filter { it.type == "tool_started" }
        assertEquals(listOf("tracker/list_tasks"), calls.map { "${it.data.string("server")}/${it.data.string("mcp_tool")}" })
        assertTrue(events.any { it.type == "tool_refused" && it.data.string("reason").contains("forbidden by policy") })
    }

    @Test
    fun `MCP tool failure is returned to the model and logged`() {
        val events = mcpTrial(true)
        assertTrue(events.any { it.type == "tool_result" && it.data.toString().contains("Tracker temporarily unavailable") })
    }

    @Test
    fun `skill discovery keeps other skills and a saved run pins its instructions`() {
        val skills = root.resolve("skills").createDirectories()
        val original = "---\nname: report\ndescription: Build a report\n---\n\nUse the original instructions.\n"
        val file = skills.resolve("report").createDirectories().resolve("SKILL.md")
        file.writeText(original)
        skills
            .resolve("invalid")
            .createDirectories()
            .resolve("SKILL.md")
            .writeText("no metadata")
        val config = config(buildJsonObject { put("skillRoots", JsonArray(listOf(JsonPrimitive("skills")))) })
        var turn = 0
        val loop =
            runtime(config) { messages, tools ->
                assertTrue(tools.any { it.name == "load_skill" })
                val step = turn++
                if (step < 2) assertFalse(messages.filter { it.role == "system" }.any { "original instructions" in it.content.orEmpty() })
                if (step % 2 == 0) {
                    Message("assistant", toolCalls = listOf(ToolCall("load-$step", "load_skill", """{"name":"report"}""")))
                } else {
                    assertTrue(
                        messages
                            .last()
                            .content
                            .orEmpty()
                            .contains("original instructions"),
                    )
                    Message("assistant", "Done")
                }
            }
        val initial = start(loop)
        file.writeText(original.replace("original", "changed"))
        assertEquals(RunStatus.COMPLETED, loop.continueRun(initial.runId, "Read it again").status)
        val events = journal()
        assertEquals(1, events.count { it.type == "skill_error" })
        assertEquals(1, events.count { it.type == "skill_discovered" })
        assertEquals(
            1,
            events
                .filter { it.type == "skill_loaded" }
                .map { it.data.string("revision") }
                .distinct()
                .size,
        )
        assertEquals(1, events.map { it.session_id }.distinct().size)
    }

    @Test
    fun `doctor finds repeat failures and identical reads only when evidence matches`() {
        fun event(
            id: String,
            type: String,
            payload: String,
        ) = AgentEvent(id, "2026-11-26T00:00:00Z", "session", "run", type, json.parseToJsonElement(payload).jsonObject)

        fun readCall(
            id: String,
            path: String,
        ) = event("call-$id", "tool_call", """{"call_id":"$id","tool":"read_file","arguments":{"path":"$path"}}""")

        fun result(
            id: String,
            result: String,
        ) = event("result-$id", "tool_result", """{"call_id":"$id","tool":"read_file","result":$result}""")
        val read = """{"ok":true,"content":"unchanged"}"""
        val failure = """{"ok":false,"error":"missing"}"""
        val normal = listOf(readCall("one", "one"), result("one", read), readCall("two", "two"), result("two", failure))
        val problems = normal + listOf(readCall("three", "one"), result("three", read), readCall("four", "two"), result("four", failure))
        assertTrue(EventReport(normal).doctor().contains("правила не нашли"))
        val report = EventReport(problems).doctor()
        assertTrue(report.contains("result-two, result-four, ошибок 2"))
        assertTrue(report.contains("result-one, result-three, чтений 2"))
    }

    private fun mcpTrial(unavailable: Boolean): List<AgentEvent> {
        val project = Path.of("").toAbsolutePath()
        val args =
            listOf(
                "python3",
                "-I",
                "-B",
                project.resolve("examples/tracker/mcp/server.py").toString(),
                project.resolve("examples/tracker/mcp/tasks.json").toString(),
            ) + if (unavailable) listOf("--unavailable") else emptyList()
        val settings =
            buildJsonObject {
                put(
                    "mcpServers",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("name", "tracker")
                                put("command", JsonArray(args.map(::JsonPrimitive)))
                            },
                        ),
                    ),
                )
            }
        var first = true
        val loop =
            runtime(config(settings)) { messages, tools ->
                assertTrue(tools.any { it.name == "mcp_tracker__list_tasks" })
                assertFalse(tools.any { it.name == "mcp_tracker__get_task" })
                if (first) {
                    first = false
                    Message(
                        "assistant",
                        toolCalls =
                            listOf(
                                ToolCall("mcp-1", "mcp_tracker__list_tasks", "{}"),
                                ToolCall("mcp-2", "mcp_tracker__get_task", """{"id":"T1"}"""),
                            ),
                    )
                } else {
                    val content = messages.first { it.toolCallId == "mcp-1" }.content.orEmpty()
                    assertTrue(content.contains(if (unavailable) "Tracker temporarily unavailable" else "T1"))
                    Message("assistant", "Done")
                }
            }
        assertEquals(RunStatus.COMPLETED, start(loop).status)
        return journal()
    }

    private fun config(settings: JsonObject): ExtensionConfig {
        val file = root.resolve("extensions.json")
        file.writeText(settings.toString())
        return ExtensionConfig(file) { null }
    }

    private fun runtime(
        config: ExtensionConfig,
        client: ModelClient,
    ): AgentLoop {
        val state = root.resolve("state")
        return AgentLoop(SqliteRunRepository(state), client, journal = EventJournal(state), extensions = config)
    }

    private fun start(loop: AgentLoop) =
        loop.start(
            root.resolve("workspace").createDirectories(),
            root.resolve("policy.json").apply {
                writeText(
                    """{"commands":{"allow":[],"deny":[]},"directories":{"allow":["."],"deny":[]},"mcpAllow":{"tracker":["list_tasks"]}}""",
                )
            },
            Mode.AUTO,
            "Read the report data",
        )

    private fun journal(): List<AgentEvent> =
        Files.readAllLines(root.resolve("state/events.jsonl")).map { json.decodeFromString<AgentEvent>(it) }
}
