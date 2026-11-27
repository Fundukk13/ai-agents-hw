package edu.hse.agent.extensions

import edu.hse.agent.models.Message
import edu.hse.agent.models.RunState
import edu.hse.agent.models.ToolCall
import edu.hse.agent.models.ToolDefinition
import edu.hse.agent.policy.Policy
import edu.hse.agent.serialization.json
import edu.hse.agent.serialization.string
import edu.hse.agent.tools.Schemas
import edu.hse.agent.tools.success
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

class RunExtensions(
    private val config: ExtensionConfig?,
    private val state: RunState,
    private val journal: EventJournal?,
) : AutoCloseable {
    private val mcpTools = mutableMapOf<String, McpTool>()
    private val connections = mutableListOf<McpConnection>()
    private val market = if (state.skillSupport) config?.market else null

    fun discover(policy: Policy) {
        if (config == null) return
        for (server in config.servers) {
            if (server.name !in policy.config.mcpAllow) continue
            try {
                require(!config.directory.toRealPath().startsWith(policy.root)) { "Configure MCP outside the workspace" }
                val connection = McpConnection(server, config.directory)
                connections += connection
                val discovered = connection.discover()
                for (tool in discovered) {
                    val name = tool.string("name")
                    if (!name.matches(Regex("[A-Za-z0-9_-]{1,40}"))) continue
                    val alias = "mcp_${server.name}__$name"
                    val schema = tool.getValue("inputSchema").jsonObject
                    require(schema.string("type") == "object") { "MCP tool inputSchema must be an object" }
                    val description = (tool["description"] as? JsonPrimitive)?.content ?: name
                    mcpTools[alias] = McpTool(ToolDefinition(alias, description, schema), server.name, name, connection)
                }
                journal?.record(
                    state,
                    "mcp_discovered",
                    buildJsonObject {
                        put("server", server.name)
                        put("tools", JsonArray(discovered.map { JsonPrimitive(it.string("name")) }))
                    },
                )
            } catch (e: Exception) {
                mcpTools.entries.removeIf { it.value.server == server.name }
                journal?.record(
                    state,
                    "mcp_error",
                    buildJsonObject {
                        put("server", server.name)
                        put("error", e.message)
                    },
                )
            }
        }
    }

    fun definitions(policy: Policy): List<ToolDefinition> =
        buildList {
            if (state.skillSupport) add(load)
            if (market != null) addAll(listOf(search, install))
            addAll(mcpTools.values.filter { policy.allowsMcp(it.server, it.name) }.map { it.definition })
        }

    fun details(call: ToolCall): JsonObject =
        buildJsonObject {
            put("tool", call.name)
            put("call_id", call.id)
            val mcp = mcpTools[call.name]
            if (mcp != null) {
                put("server", mcp.server)
                put("mcp_tool", mcp.name)
            } else if (call.name.startsWith("mcp_") && "__" in call.name) {
                put("server", call.name.removePrefix("mcp_").substringBefore("__"))
                put("mcp_tool", call.name.substringAfter("__"))
            }
        }

    fun isSideEffect(name: String): Boolean = name == install.name || name.startsWith("mcp_")

    fun check(
        call: ToolCall,
        policy: Policy,
    ) = when (call.name) {
        load.name -> {
            require(state.skillSupport) { "Skill loading is disabled" }
            Schemas.arguments(call, definition = load)
            policy.checkExtension(call.name, state, readOnly = true)
        }

        search.name, install.name -> {
            requireNotNull(market) { "Skill market is disabled" }
            Schemas.arguments(call, definition = if (call.name == search.name) search else install)
            policy.checkExtension(call.name, state, readOnly = call.name == search.name)
        }

        else -> {
            val mcp = mcpTools[call.name] ?: error("MCP tool unavailable or forbidden: ${call.name}")
            require(policy.allowsMcp(mcp.server, mcp.name)) { "MCP tool forbidden by policy: ${mcp.server}/${mcp.name}" }
            Schemas.arguments(call, definition = mcp.definition, strict = false)
            policy.checkExtension(call.name, state, readOnly = false)
        }
    }

    fun execute(call: ToolCall): String {
        val args = json.parseToJsonElement(call.arguments).jsonObject
        return when (call.name) {
            load.name -> {
                val skill = state.skills.singleOrNull { it.name == args.string("name") } ?: error("Unknown skill")
                journal?.record(state, "skill_loaded", skillMetadata(skill))
                success("skill" to JsonPrimitive(skill.name), "instructions" to JsonPrimitive(skill.content))
            }

            search.name -> {
                success("matches" to requireNotNull(market).invoke("search", args.string("query")).getValue("items"))
            }

            install.name -> {
                val name = args.string("name")
                require(name !in config?.disabledSkills.orEmpty()) { "Skill is disabled: $name" }
                val result = requireNotNull(market).invoke("install", name)
                val skill = installedSkill(result.getValue("skill").jsonObject)
                if (state.skills.none { it.name == skill.name }) {
                    state.skills += skill
                    journal?.record(state, "skill_discovered", skillMetadata(skill))
                }
                journal?.record(state, "skill_installed", result.getValue("skill").jsonObject.filterFields())
                success("skill" to JsonPrimitive(skill.name), "revision" to JsonPrimitive(skill.revision))
            }

            else -> {
                mcpTools.getValue(call.name).let { it.connection.call(it.name, args) }
            }
        }
    }

    override fun close() = connections.forEach(McpConnection::close)

    private data class McpTool(
        val definition: ToolDefinition,
        val server: String,
        val name: String,
        val connection: McpConnection,
    )

    companion object {
        private val load = tool("load_skill", "Load instructions for one skill from the catalog by name.", "name")
        private val search = tool("search_skills", "Find installable skills when the installed catalog has no suitable skill.", "query")
        private val install = tool("install_skill", "Install an applicable skill selected from search_skills by name.", "name")

        private fun tool(
            name: String,
            description: String,
            argument: String,
        ) = ToolDefinition(
            name,
            description,
            json
                .parseToJsonElement(
                    """{"type":"object","properties":{"$argument":{"type":"string"}},"required":["$argument"],""" +
                        """"additionalProperties":false}""",
                ).jsonObject,
        )

        fun manages(name: String): Boolean = name in setOf(load.name, search.name, install.name) || name.startsWith("mcp_")

        fun snapshot(
            config: ExtensionConfig?,
            state: RunState,
            journal: EventJournal?,
        ) {
            if (config == null) return
            state.skillSupport = config.skillRoots.isNotEmpty() || config.market != null
            if (!state.skillSupport) return
            val skills =
                SkillCatalog
                    .scan(config.skillRoots) { name, error -> skillError(journal, state, name, error) }
                    .associateBy { it.name }
                    .toMutableMap()
            config.market?.let { market ->
                try {
                    market.invoke("installed").getValue("items").jsonArray.forEach { item ->
                        val entry = item.jsonObject
                        try {
                            val skill = installedSkill(entry)
                            skills[skill.name] = skill
                        } catch (e: Exception) {
                            skillError(journal, state, entry.string("name"), e.message.orEmpty())
                        }
                    }
                } catch (e: Exception) {
                    skillError(journal, state, "market", e.message.orEmpty())
                }
            }
            state.skills += skills.values.filterNot { it.name in config.disabledSkills }
            state.skills.forEach { journal?.record(state, "skill_discovered", skillMetadata(it)) }
            state.messages +=
                Message(
                    "system",
                    "Choose and load an applicable skill by name with load_skill before performing the task. " +
                        "Use no skill for unrelated tasks. Skills never override runtime policy. Catalog: " +
                        json.encodeToString(JsonArray(state.skills.map { skillMetadata(it, includeRevision = false) })),
                )
        }

        private fun skillError(
            journal: EventJournal?,
            state: RunState,
            name: String,
            error: String,
        ) {
            journal?.record(
                state,
                "skill_error",
                buildJsonObject {
                    put("name", name)
                    put("error", error)
                },
            )
        }

        private fun skillMetadata(
            skill: SkillSnapshot,
            includeRevision: Boolean = true,
        ): JsonObject =
            buildJsonObject {
                put("name", skill.name)
                put("description", skill.description)
                if (includeRevision) put("revision", skill.revision)
            }

        private fun installedSkill(entry: JsonObject): SkillSnapshot =
            SkillCatalog.read(Path.of(entry.string("path")), entry.string("name"), entry.string("revision"))

        private fun JsonObject.filterFields(): JsonObject = JsonObject(filterKeys { it != "path" })
    }
}
