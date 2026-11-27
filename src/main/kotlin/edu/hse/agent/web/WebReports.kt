package edu.hse.agent.web

import edu.hse.agent.serialization.json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.name

internal fun journal(path: Path): List<JsonObject> =
    if (Files.isRegularFile(path)) {
        Files.newBufferedReader(path).useLines { entries ->
            entries.mapNotNull(::parseEvent).toList()
        }
    } else {
        emptyList()
    }

private fun parseEvent(line: String): JsonObject? = runCatching { json.decodeFromString<JsonObject>(line) }.getOrNull()

internal class WebReports(
    private val config: WebConfig,
) {
    private val archive = config.root.resolve("evidence/hw2.zip")

    fun list(): JsonArray =
        JsonArray(
            entries().map { report ->
                buildJsonObject {
                    put("id", report.id)
                    put("label", report.label)
                    put("archived", report.archived)
                }
            },
        )

    fun open(
        id: String,
        trial: String?,
    ): JsonElement {
        val entry = entries().singleOrNull { it.id == id } ?: error("Отчёт не найден")
        val summary = json.decodeFromString<JsonObject>(read(entry, "summary.json"))
        if (trial != null) {
            val rows = summary["trials"] as? JsonArray ?: error("В отчёте нет запусков")
            val row = rows.filterIsInstance<JsonObject>().singleOrNull { it.string("run_id") == trial } ?: error("Запуск не найден")
            return JsonArray(read(entry, row.string("events")).lineSequence().mapNotNull(::parseEvent).toList())
        }
        val decision = runCatching { json.decodeFromString<JsonObject>(read(entry, "decision.json")) }.getOrNull()
        return buildJsonObject {
            put("summary", summary)
            put("manifest", json.decodeFromString<JsonObject>(read(entry, "manifest.json")))
            if (decision != null) put("decision", decision)
        }
    }

    private fun entries(): List<Report> =
        localEntries(config.reports, "ab", "A/B") + localEntries(config.marketReports, "update", "Версии") + archivedEntries()

    private fun localEntries(
        directory: Path,
        kind: String,
        title: String,
    ): List<Report> {
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { paths ->
            paths
                .filter { Files.isRegularFile(it.resolve("summary.json")) }
                .sorted(Comparator.reverseOrder())
                .map { Report("$kind/${it.name}", "$title · ${it.name}", it, false) }
                .toList()
        }
    }

    private fun archivedEntries(): List<Report> {
        if (!Files.isRegularFile(archive)) return emptyList()
        return ZipFile(archive.toFile()).use { file ->
            file
                .entries()
                .asSequence()
                .filter { it.name.endsWith("/summary.json") }
                .map {
                    val path = Path.of(it.name).parent
                    val title = if (path.name == "ab") "A/B" else "Сравнение версий"
                    Report("archive/$path", "$title · материалы сдачи", path, true)
                }.toList()
        }
    }

    private fun read(
        entry: Report,
        name: String,
    ): String {
        val relative = Path.of(name)
        require(!relative.isAbsolute && relative.none { it.toString() == ".." }) { "Недопустимый путь отчёта" }
        val path = entry.path.resolve(relative)
        if (!entry.archived) {
            require(path.toRealPath().startsWith(entry.path.toRealPath())) { "Отчёт вне настроенного каталога" }
            return Files.newBufferedReader(path).use(BufferedReader::readText)
        }
        return ZipFile(archive.toFile()).use { file ->
            val item = file.getEntry(path.joinToString("/")) ?: error("Файл отсутствует в архиве")
            file.getInputStream(item).bufferedReader().use(BufferedReader::readText)
        }
    }

    private data class Report(
        val id: String,
        val label: String,
        val path: Path,
        val archived: Boolean,
    )
}
