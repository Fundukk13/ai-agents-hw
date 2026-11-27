package edu.hse.agent.extensions

import edu.hse.agent.serialization.json
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class McpServerConfig(
    val name: String,
    val command: List<String>,
    val timeoutMillis: Long = 5000,
)

@Serializable
data class ExtensionSettings(
    val skillRoots: List<String> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val marketConfig: String? = null,
    val marketScript: String = "scripts/market.py",
    val disabledSkills: Set<String> = emptySet(),
    val mcpDirectory: String? = null,
)

class ExtensionConfig(
    file: Path,
    environment: (String) -> String?,
) {
    private val root = file.toAbsolutePath().normalize().parent
    private val settings = json.decodeFromString<ExtensionSettings>(Files.readString(file))
    private val skillsEnabled = environment("AGENT_SKILLS_MODE") != "off"
    val skillRoots =
        if (skillsEnabled) {
            environment("AGENT_SKILLS_ROOT")?.let { listOf(Path.of(it).toAbsolutePath().normalize()) }
                ?: settings.skillRoots.map(root::resolve)
        } else {
            emptyList()
        }
    val market =
        settings.marketConfig
            ?.takeIf {
                skillsEnabled && environment("AGENT_MARKET_DISABLED") != "1"
            }?.let { MarketClient(root.resolve(settings.marketScript), root.resolve(it)) }
    val disabledSkills = settings.disabledSkills
    val servers = settings.mcpServers
    val directory: Path = settings.mcpDirectory?.let(root::resolve) ?: root

    init {
        require(servers.map { it.name }.distinct().size == servers.size) { "Duplicate MCP server name" }
        servers.forEach {
            require(it.name.matches(Regex("[a-z][a-z0-9]{0,15}"))) { "Invalid MCP server name: ${it.name}" }
            require(it.command.isNotEmpty() && it.command.none(String::isBlank)) { "Missing MCP command for ${it.name}" }
            require(it.timeoutMillis in 1..120_000) { "Invalid MCP timeout for ${it.name}" }
        }
    }
}
