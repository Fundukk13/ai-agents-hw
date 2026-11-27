package edu.hse.agent.web

import edu.hse.agent.extensions.ExtensionConfig
import edu.hse.agent.extensions.ExtensionSettings
import edu.hse.agent.extensions.McpServerConfig
import edu.hse.agent.extensions.SkillCatalog
import edu.hse.agent.models.PolicyConfig
import edu.hse.agent.serialization.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

@Serializable
internal data class WebMcp(
    val name: String,
    val command: List<String>,
    val allow: Set<String> = emptySet(),
    val timeoutMillis: Long = 5000,
    val enabled: Boolean = true,
)

@Serializable
internal data class WebSettings(
    val skillRoots: List<String>,
    val disabledSkills: Set<String> = emptySet(),
    val servers: List<WebMcp> = emptyList(),
    val marketRoot: String,
    val catalog: String,
    val check: Boolean = true,
    val autoUpdate: Boolean = true,
)

internal class WebConfig(
    val root: Path,
    private val env: (String) -> String?,
) {
    val directory: Path = Files.createDirectories(root.resolve(".runs/web"))
    val marketState: Path = directory.resolve("market")
    val marketReports: Path = directory.resolve("comparisons")
    val reports: Path = directory.resolve("eval")
    val extensionFile: Path = directory.resolve("extensions.json")
    val marketFile: Path = directory.resolve("market.json")
    val policyFile: Path = directory.resolve("policy.json")
    private val settingsFile = directory.resolve("settings.json")
    private val basePolicy = json.decodeFromString<PolicyConfig>(Files.readString(root.resolve("policy.json")))

    fun load(): WebSettings {
        if (Files.isRegularFile(settingsFile)) return json.decodeFromString(Files.readString(settingsFile))
        val extensions = json.decodeFromString<ExtensionSettings>(Files.readString(root.resolve("agent-extensions.json")))
        return WebSettings(
            skillRoots = extensions.skillRoots,
            servers = extensions.mcpServers.map { WebMcp(it.name, it.command, basePolicy.mcpAllow[it.name].orEmpty(), it.timeoutMillis) },
            marketRoot = "examples/tracker/market",
            catalog = "v1/catalog.json",
        )
    }

    fun save(settings: WebSettings) {
        require(
            settings.servers
                .map { it.name }
                .distinct()
                .size == settings.servers.size,
        ) { "Имена MCP-серверов должны быть уникальными" }
        settings.servers.forEach {
            require(it.name.matches(Regex("[a-z][a-z0-9]{0,15}"))) { "Некорректное имя MCP-сервера" }
            require(it.command.isNotEmpty() && it.command.none(String::isBlank)) { "Укажите команду MCP-сервера" }
            require(it.timeoutMillis in 1..120_000) { "Таймаут MCP должен быть в диапазоне 1–120000 мс" }
            require(it.allow.all { name -> name.matches(Regex("[A-Za-z0-9_-]{1,40}")) }) { "Некорректное имя инструмента MCP" }
        }
        val catalog = Path.of(settings.catalog)
        require(
            !catalog.isAbsolute &&
                catalog.none {
                    it.toString() == ".."
                } && settings.catalog.isNotBlank(),
        ) { "Укажите относительный путь каталога" }
        require(settings.marketRoot.isNotBlank() && settings.skillRoots.none(String::isBlank)) { "Пути источников не могут быть пустыми" }
        require(settings.disabledSkills.all { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }) { "Некорректное имя скилла" }
        val workspace = root.resolve("workspace").toRealPath()
        val roots = settings.skillRoots.map { root.resolve(it).normalize() }
        val marketRoot = root.resolve(settings.marketRoot).normalize()
        require(
            (roots + listOf(marketRoot, directory)).all {
                !it.toRealPath().startsWith(workspace)
            },
        ) { "Настройки, маркет и скиллы должны быть вне workspace" }
        write(
            marketFile,
            buildJsonObject {
                put("state", marketState.toString())
                put("reports", marketReports.toString())
                put(
                    "source",
                    buildJsonObject {
                        put("name", "Учебный маркет")
                        put("root", marketRoot.toString())
                        put("catalog", settings.catalog)
                        put("check", settings.check)
                        put("auto_update", settings.autoUpdate)
                    },
                )
            }.toString(),
        )
        val servers = settings.servers.filter { it.enabled }
        write(
            extensionFile,
            json.encodeToString(
                ExtensionSettings(
                    skillRoots = roots.map(Path::toString),
                    mcpServers = servers.map { McpServerConfig(it.name, it.command, it.timeoutMillis) },
                    marketConfig = marketFile.toString(),
                    marketScript = root.resolve("scripts/market.py").toString(),
                    disabledSkills = settings.disabledSkills,
                    mcpDirectory = root.toString(),
                ),
            ),
        )
        write(policyFile, json.encodeToString(basePolicy.copy(mcpAllow = servers.associate { it.name to it.allow })))
        write(settingsFile, json.encodeToString(settings))
    }

    fun skills(settings: WebSettings): JsonArray {
        val local = SkillCatalog.scan(settings.skillRoots.map { root.resolve(it) }) { _, _ -> }
        val installed = marketInstalled()
        val entries = local.associate { skill -> skill.name to (skill.description to "Локальный") }.toMutableMap()
        installed.forEach { entries[it.string("name")] = it.string("description") to it.string("version") }
        return JsonArray(
            entries.toSortedMap().map { (name, info) ->
                buildJsonObject {
                    put("name", name)
                    put("description", info.first)
                    put("version", info.second)
                    put("enabled", name !in settings.disabledSkills)
                }
            },
        )
    }

    fun extensions(): ExtensionConfig = ExtensionConfig(extensionFile, env)

    fun marketInstalled(): List<JsonObject> {
        val file = marketState.resolve("state.json")
        val state = readObject(file).obj("installed")
        return state.values.mapNotNull { (it as? JsonObject)?.get("active") as? JsonObject }
    }

    private fun write(
        path: Path,
        data: String,
    ) {
        val temporary = Files.createTempFile(directory, ".settings-", ".tmp")
        try {
            Files.writeString(temporary, data)
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
