package edu.hse.agent.web

import edu.hse.agent.cli.CommandContext
import edu.hse.agent.extensions.EventReport
import edu.hse.agent.extensions.McpConnection
import edu.hse.agent.models.Mode
import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus
import edu.hse.agent.serialization.json
import edu.hse.agent.storage.SqliteRunRepository
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors

internal class WebDesk(
    private val root: Path,
    private val env: (String) -> String?,
) {
    private val config = WebConfig(root, env)
    private val stateDirectory = root.resolve(".runs")
    private val repository = SqliteRunRepository(stateDirectory)
    private val reports = WebReports(config)
    private val worker = Executors.newSingleThreadExecutor()
    private val secret = env("OPENAI_API_KEY").orEmpty()

    @Volatile
    private var job = Job()

    init {
        val settings = config.load()
        config.save(settings)
        if (settings.check) submit(buildJsonObject { put("action", "marketStart") })
    }

    fun state(id: String?): JsonObject {
        val events = journal(stateDirectory.resolve("events.jsonl"))
        val latest = events.associate { it.string("run_id") to it.string("time") }
        val allRuns =
            repository
                .listIds()
                .mapNotNull { runCatching { repository.load(it) }.getOrNull() }
                .sortedByDescending { latest[it.runId].orEmpty() }
        val selected = allRuns.firstOrNull { it.runId == id }
        val activeJob = job
        return buildJsonObject {
            put("model", env("OPENAI_MODEL").orEmpty())
            put(
                "runs",
                JsonArray(
                    allRuns.map {
                        buildJsonObject {
                            put("id", it.runId)
                            put(
                                "title",
                                clean(
                                    it.messages
                                        .firstOrNull { message -> message.role == "user" }
                                        ?.content
                                        .orEmpty(),
                                ).take(98),
                            )
                            put("status", it.status.name)
                        }
                    },
                ),
            )
            if (selected != null) put("run", view(selected, events.filter { it.string("run_id") == selected.runId }))
            put(
                "job",
                buildJsonObject {
                    put("id", activeJob.id)
                    put("busy", activeJob.busy)
                    put("action", activeJob.action)
                    put("runId", activeJob.runId)
                    put("error", activeJob.error)
                    activeJob.result?.let { put("result", it) }
                    if (activeJob.busy && activeJob.action == "eval") put("progress", evalProgress())
                },
            )
        }
    }

    fun settings(): JsonObject {
        val settings = config.load()
        return buildJsonObject {
            put("settings", json.encodeToJsonElement(WebSettings.serializer(), settings))
            put("skills", config.skills(settings))
            put("installed", JsonArray(config.marketInstalled().map { JsonObject(it.filterKeys { key -> key != "path" }) }))
            put("marketEvents", JsonArray(journal(config.marketState.resolve("events.jsonl")).takeLast(50)))
            put("reports", reports.list())
        }
    }

    fun report(
        id: String,
        trial: String?,
    ): JsonElement = reports.open(id, trial)

    @Synchronized
    fun submit(data: JsonObject): JsonObject {
        check(!job.busy) { "Дождитесь завершения текущего действия" }
        val action = data.string("action")
        require(action in actions) { "Неизвестное действие" }
        val raw = data.toString()
        require(secret.length < 4 || !raw.contains(secret)) { "Модельный ключ нельзя передавать через интерфейс" }
        val id = job.id + 1
        job = Job(id, true, action, data.string("runId"))
        worker.execute {
            job =
                try {
                    val result = perform(action, data)
                    job.copy(busy = false, result = result)
                } catch (e: Exception) {
                    job.copy(busy = false, error = clean(e.message ?: "Операция завершилась ошибкой"))
                }
        }
        return buildJsonObject { put("id", id) }
    }

    private fun perform(
        action: String,
        data: JsonObject,
    ): JsonElement =
        when (action) {
            "send", "approve", "reject", "resume", "retry", "fail", "abort" -> {
                runAction(action, data)
            }

            "settings" -> {
                config.save(json.decodeFromJsonElement(WebSettings.serializer(), data.obj("settings")))
                buildJsonObject { put("status", "saved") }
            }

            "inspect" -> {
                discoverTools()
            }

            "marketStart" -> {
                market("refresh")
            }

            "marketRefresh" -> {
                market("refresh", "--force")
            }

            "marketCompare" -> {
                market("refresh", "--force", "--evaluate")
            }

            "marketSearch" -> {
                market("search", data.string("value"))
            }

            "marketInstall" -> {
                market("install", data.string("value"))
            }

            "marketRollback" -> {
                market("rollback", data.string("value"))
            }

            "eval" -> {
                runEval()
            }

            else -> {
                error("Неизвестное действие")
            }
        }

    private fun runAction(
        action: String,
        data: JsonObject,
    ): JsonObject {
        val id = data.string("runId")
        val context = CommandContext(environment = env, output = {}, extensionConfig = config.extensionFile)
        val runtime =
            context.createRuntime(stateDirectory, null, requireSafeMode = true) {
                job = job.copy(runId = it.runId)
            }
        val run =
            when (action) {
                "send" -> {
                    val task = data.string("text").trim()
                    require(task.isNotEmpty() && task.length <= 12000) { "Напишите сообщение до 12000 символов" }
                    if (id.isBlank()) {
                        runtime.start(root.resolve("workspace"), config.policyFile, Mode.SAFE, task)
                    } else {
                        runtime.continueRun(id, task, mode = Mode.SAFE)
                    }
                }

                "resume" -> {
                    runtime.drive(id)
                }

                "retry", "fail", "abort" -> {
                    runtime.recover(id, action, "Решение оператора в веб-интерфейсе")
                }

                else -> {
                    val approved = action == "approve"
                    val reason = data.string("reason").ifBlank { if (approved) "Подтверждено оператором" else "Отклонено оператором" }
                    val saved = repository.load(id)
                    require(
                        saved.batch
                            .getOrNull(saved.batchIndex)
                            ?.id
                            .orEmpty() == data.string("callId"),
                    ) {
                        "Ожидающее действие изменилось. Проверьте новый запрос в диалоге."
                    }
                    if (saved.status == RunStatus.WAITING_PLAN) {
                        runtime.planDecision(id, approved, reason)
                    } else {
                        runtime.actionDecision(id, approved, reason, data.string("callId"))
                    }
                }
            }
        return buildJsonObject { put("runId", run.runId) }
    }

    private fun discoverTools(): JsonArray {
        val settings = config.load()
        val target = config.extensions()
        return JsonArray(
            target.servers.map { server ->
                buildJsonObject {
                    put("server", server.name)
                    val allowed = settings.servers.single { it.name == server.name }.allow
                    runCatching { McpConnection(server, target.directory).use { it.discover() } }
                        .onSuccess { tools ->
                            put(
                                "tools",
                                JsonArray(
                                    tools.map {
                                        JsonObject(it + ("allowed" to JsonPrimitive(it.string("name") in allowed)))
                                    },
                                ),
                            )
                        }.onFailure { put("error", clean(it.message.orEmpty())) }
                }
            },
        )
    }

    private fun market(vararg args: String): JsonObject = requireNotNull(config.extensions().market) { "Маркет отключён" }.invoke(*args)

    private fun runEval(): JsonObject {
        val name = Instant.now().toString().replace(':', '-')
        val directory = config.reports.resolve(name)
        val log = config.directory.resolve("last-eval.log")
        val process =
            ProcessBuilder("python3", "-B", "scripts/eval.py", "--output", directory.toString())
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .apply {
                    listOf("OPENAI_BASE_URL", "OPENAI_API_KEY", "OPENAI_MODEL", "OPENAI_REASONING_EFFORT", "JAVA_HOME").forEach { key ->
                        env(key)?.let { environment()[key] = it }
                    }
                }.start()
        check(process.waitFor() == 0) { "Eval завершился ошибкой. ${evalProgress()}" }
        return buildJsonObject { put("reportId", "ab/$name") }
    }

    private fun evalProgress(): String =
        if (Files.isRegularFile(config.directory.resolve("last-eval.log"))) {
            clean(Files.readAllLines(config.directory.resolve("last-eval.log")).takeLast(3).joinToString("\n"))
        } else {
            ""
        }

    private fun view(
        run: RunState,
        events: List<JsonObject>,
    ): JsonObject =
        buildJsonObject {
            put("id", run.runId)
            put("session", run.sessionId)
            put("status", run.status.name)
            put("error", clean(run.error.orEmpty()))
            put("events", JsonArray(events.takeLast(140)))
            put(
                "messages",
                JsonArray(
                    run.messages.filter { it.role in setOf("user", "assistant") && !it.content.isNullOrBlank() }.map {
                        buildJsonObject {
                            put("role", it.role)
                            put("text", clean(it.content.orEmpty()))
                        }
                    },
                ),
            )
            val pending = run.batch.getOrNull(run.batchIndex)
            if (run.status == RunStatus.WAITING_PLAN) put("plan", requireNotNull(run.plan))
            if (pending != null) {
                put(
                    "pending",
                    buildJsonObject {
                        put("id", pending.id)
                        put("name", pending.name)
                        put("arguments", clean(pending.arguments))
                    },
                )
            }
            val report = EventReport.read(stateDirectory, run.sessionId)
            put("stats", report.stats())
            put("doctor", report.doctor())
        }

    fun clean(value: String): String = if (secret.length >= 4) value.replace(secret, "[REDACTED]") else value

    private data class Job(
        val id: Int = 0,
        val busy: Boolean = false,
        val action: String = "",
        val runId: String = "",
        val error: String = "",
        val result: JsonElement? = null,
    )

    companion object {
        private val actions =
            setOf(
                "send",
                "approve",
                "reject",
                "resume",
                "retry",
                "fail",
                "abort",
                "settings",
                "inspect",
                "marketStart",
                "marketRefresh",
                "marketCompare",
                "marketSearch",
                "marketInstall",
                "marketRollback",
                "eval",
            )
    }
}
