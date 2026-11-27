package edu.hse.agent.cli

import edu.hse.agent.extensions.EventJournal
import edu.hse.agent.extensions.EventReport
import edu.hse.agent.extensions.ExtensionConfig
import edu.hse.agent.llm.CompatibleModelClient
import edu.hse.agent.models.RunState
import edu.hse.agent.runtime.AgentLoop
import edu.hse.agent.runtime.SimulatedCrash
import edu.hse.agent.storage.RunRepository
import edu.hse.agent.storage.SqliteRunRepository
import java.nio.file.Path
import java.util.UUID

class CommandContext(
    private val environment: (String) -> String? = System::getenv,
    private val output: (String) -> Unit = ::println,
    extensionConfig: Path? = null,
) {
    private val sessionId = UUID.randomUUID().toString()
    private val extensions = extensionConfig?.let { ExtensionConfig(it, environment) }

    fun refreshMarket() {
        val market = extensions?.market ?: return
        val result = runCatching { market.invoke("refresh") }
        result.onSuccess { output("[market] $it") }.onFailure { output("[market] ${it.message}") }
    }

    fun extensionCommand(
        line: String,
        directory: Path,
        activeSessionId: String?,
    ): Boolean {
        val parts = line.split(Regex("\\s+"), limit = 3)
        when (parts.first()) {
            "/stats", "/doctor" -> {
                require(parts.size <= 2) { "Use ${parts.first()} [SESSION_ID]" }
                val report = EventReport.read(directory, parts.getOrNull(1) ?: activeSessionId ?: sessionId)
                output(if (parts.first() == "/stats") report.stats() else report.doctor())
            }

            "/market" -> {
                val market = extensions?.market ?: error("Market is disabled")
                when (parts.getOrNull(1)) {
                    "refresh" -> refreshMarket()
                    "search", "install", "rollback" -> output("[market] ${market.invoke(parts[1], requireNotNull(parts.getOrNull(2)))}")
                    "installed" -> output("[market] ${market.invoke("installed")}")
                    else -> output("/market refresh | search QUERY | install NAME | installed | rollback NAME")
                }
            }

            else -> {
                return false
            }
        }
        return true
    }

    fun store(directory: Path): RunRepository = SqliteRunRepository(directory)

    fun createRuntime(
        directory: Path,
        crashAfter: String?,
        requireSafeMode: Boolean = false,
        onCreated: (RunState) -> Unit = {},
    ): AgentLoop {
        val model =
            CompatibleModelClient(
                environment("OPENAI_BASE_URL") ?: error("Set OPENAI_BASE_URL"),
                environment("OPENAI_API_KEY") ?: error("Set OPENAI_API_KEY"),
                environment("OPENAI_MODEL") ?: error("Set OPENAI_MODEL"),
                reasoningEffort = environment("OPENAI_REASONING_EFFORT"),
            )
        return AgentLoop(
            store(directory),
            model,
            afterExecute = { if (it.name == crashAfter) throw SimulatedCrash() },
            onCreated = { state ->
                output("run_id=${state.runId}")
                onCreated(state)
            },
            journal = EventJournal(directory, listOfNotNull(environment("OPENAI_API_KEY")), output),
            extensions = extensions,
            sessionId = sessionId,
            requireSafeMode = requireSafeMode,
            onProgress = { state, event ->
                output("$event\n${BudgetRenderer().render(state.budget)}")
                if (state.tasks.isNotEmpty()) output(TaskRenderer().render(state.tasks))
            },
        )
    }
}
