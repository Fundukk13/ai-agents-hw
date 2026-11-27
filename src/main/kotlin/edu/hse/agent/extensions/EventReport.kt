package edu.hse.agent.extensions

import edu.hse.agent.serialization.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class AgentEvent(
    val id: String,
    val time: String,
    val session_id: String,
    val run_id: String,
    val type: String,
    val data: JsonObject,
)

class EventReport(
    private val events: List<AgentEvent>,
    private val damagedLines: Int = 0,
) {
    fun stats(): String =
        buildString {
            if (events.isEmpty()) appendLine("В журнале нет событий этой сессии.")
            if (damagedLines > 0) appendLine("Неполный журнал: повреждённых строк $damagedLines.")
            if (events.isNotEmpty()) {
                appendLine("Сессия ${events.first().session_id}: ${summary(events)}")
                events.groupBy { it.run_id }.forEach { (id, run) -> appendLine("Run $id: ${summary(run)}") }
            }
        }.trimEnd()

    fun doctor(): String =
        buildString {
            appendLine(stats())
            appendLine("Доктор: детерминированный разбор, запросов к модели 0.")
            if (events.none { it.type == "tool_result" }) appendLine("Нет результатов инструментов для диагностики.")
            val findings = events.groupBy { it.run_id }.flatMap { (id, run) -> findings(id, run) }
            if (findings.isEmpty()) appendLine("Заданные правила не нашли повторных ошибок или повторных чтений без изменений.")
            findings.forEach(::appendLine)
        }.trimEnd()

    private fun summary(run: List<AgentEvent>): String {
        val modelRequests = run.count { it.type == "model_request" }
        val usage = run.filter { it.type == "model_usage" }
        val skills = run.filter { it.type == "skill_loaded" }.groupingBy { it.data.text("name").orEmpty() }.eachCount()
        val sources = run.filter { it.type == "tool_started" }
        val tools = sources.groupingBy { it.data.text("tool").orEmpty() }.eachCount()
        val mcp =
            sources
                .filter { it.data.text("server") != null }
                .groupingBy { "${it.data.text("server")}/${it.data.text("mcp_tool")}" }
                .eachCount()
        return "запросы к модели=$modelRequests, input=${tokenTotal(usage, "input_tokens", modelRequests)}, " +
            "output=${tokenTotal(usage, "output_tokens", modelRequests)}, " +
            "cached input=${tokenTotal(usage, "cached_input_tokens", modelRequests)}; " +
            "скиллы (${skills.size} уник.)=$skills; инструменты (${tools.size} уник.)=$tools; MCP=$mcp"
    }

    private fun tokenTotal(
        usage: List<AgentEvent>,
        key: String,
        requests: Int,
    ): String {
        val known = usage.mapNotNull { (it.data[key] as? JsonPrimitive)?.longOrNull }
        if (known.isEmpty()) return "unknown"
        return known.sum().toString() + if (known.size < requests) " (неполные данные ${known.size}/$requests)" else ""
    }

    private fun findings(
        runId: String,
        run: List<AgentEvent>,
    ): List<String> {
        val calls = run.filter { it.type == "tool_call" }.associateBy { it.data.text("call_id") }
        val results = run.filter { it.type == "tool_result" }
        val failures =
            results
                .filter { (it.result()?.get("ok") as? JsonPrimitive)?.booleanOrNull == false }
                .groupBy {
                    listOf(
                        it.data.text("tool"),
                        calls[it.data.text("call_id")]?.data?.get("arguments"),
                        it.result()?.text("error"),
                    )
                }.values
                .filter { it.size >= 2 }
        val reads = mutableMapOf<Pair<String?, JsonObject>, MutableList<AgentEvent>>()
        val duplicateReads = mutableListOf<List<AgentEvent>>()
        for (event in run) {
            if (event.type == "user_request" || (
                    event.type == "tool_started" &&
                        event.data.text("tool") in setOf("write_file", "delete_file", "Bash")
                )
            ) {
                duplicateReads += reads.values.filter { it.size >= 2 }
                reads.clear()
            }
            val result = event.result() ?: continue
            if (event.type == "tool_result" && event.data.text("tool") == "read_file" &&
                (result["ok"] as? JsonPrimitive)?.booleanOrNull == true
            ) {
                val path = (calls[event.data.text("call_id")]?.data?.get("arguments") as? JsonObject)?.text("path")
                if (path != null && (result["truncated"] as? JsonPrimitive)?.booleanOrNull != true) {
                    reads.getOrPut(path to result) { mutableListOf() } += event
                }
            }
        }
        duplicateReads += reads.values.filter { it.size >= 2 }
        return failures.map {
            "Run $runId, события ${it.joinToString { event -> event.id }}, ошибок ${it.size}: " +
                "одинаковый вызов повторил ошибку. Возможное изменение: после первой ошибки изменить запрос или сообщить ограничение."
        } +
            duplicateReads.map {
                "Run $runId, события ${it.joinToString { event -> event.id }}, чтений ${it.size}: " +
                    "одинаковый файл вернул одинаковый результат без записей со стороны агента. " +
                    "Возможное изменение: использовать предыдущий результат, если повторная проверка актуальности не нужна."
            }
    }

    private fun AgentEvent.result(): JsonObject? = data["result"] as? JsonObject

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        fun read(
            directory: Path,
            sessionId: String,
        ): EventReport {
            val file = directory.resolve("events.jsonl")
            if (!Files.exists(file)) return EventReport(emptyList())
            var damaged = 0
            val events =
                Files.newBufferedReader(file).useLines { lines ->
                    lines
                        .mapNotNull { line ->
                            runCatching { json.decodeFromString<AgentEvent>(line) }.getOrElse {
                                damaged++
                                null
                            }
                        }.filter { it.session_id == sessionId }
                        .toList()
                }
            return EventReport(events, damaged)
        }
    }
}
