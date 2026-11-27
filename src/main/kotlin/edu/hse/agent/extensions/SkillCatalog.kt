package edu.hse.agent.extensions

import edu.hse.agent.serialization.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

@Serializable
data class SkillSnapshot(
    val name: String,
    val description: String,
    val revision: String,
    val content: String,
)

object SkillCatalog {
    private val namePattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val fieldPattern = Regex("^([a-zA-Z][a-zA-Z0-9-]*):\\s*(.*)$")

    fun scan(
        roots: List<Path>,
        onError: (String, String) -> Unit,
    ): List<SkillSnapshot> {
        val skills = linkedMapOf<String, SkillSnapshot>()
        for (root in roots) {
            try {
                Files.list(root).use { dirs ->
                    dirs.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.sorted().forEach { directory ->
                        try {
                            val skill = read(directory.resolve("SKILL.md"), directory.fileName.toString())
                            skills[skill.name] = skill
                        } catch (e: Exception) {
                            onError(directory.fileName.toString(), e.message.orEmpty())
                        }
                    }
                }
            } catch (e: Exception) {
                onError(root.toString(), e.message.orEmpty())
            }
        }
        return skills.values.toList()
    }

    fun read(
        file: Path,
        expectedName: String,
        expectedRevision: String? = null,
    ): SkillSnapshot {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= 262_144) { "Missing or oversized SKILL.md" }
        val bytes = Files.readAllBytes(file)
        val revision = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(expectedRevision == null || revision == expectedRevision) { "Skill checksum mismatch" }
        val content =
            Charsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        val lines = content.lines()
        require(lines.firstOrNull() == "---") { "SKILL.md must begin with YAML frontmatter" }
        val end = lines.indices.drop(1).firstOrNull { lines[it] == "---" } ?: error("Unclosed SKILL.md frontmatter")
        val metadata = mutableMapOf<String, String>()
        for (i in 1 until end) {
            val match = fieldPattern.matchEntire(lines[i]) ?: continue
            val (key, raw) = match.destructured
            if (key !in setOf("name", "description")) continue
            val value =
                when (raw) {
                    ">", ">-", "|", "|-" -> {
                        val block = lines.subList(i + 1, end).takeWhile { it.startsWith(' ') || it.isBlank() }
                        block.joinToString(if (raw.startsWith('>')) " " else "\n") { it.trim() }.trim()
                    }

                    else -> {
                        raw.trim().removeSurrounding("\"").removeSurrounding("'")
                    }
                }
            require(metadata.put(key, value) == null) { "Duplicate $key in SKILL.md" }
        }
        val name = metadata["name"].orEmpty()
        val description = metadata["description"].orEmpty()
        require(name == expectedName && name.length <= 64 && namePattern.matches(name)) { "Invalid skill name or directory mismatch" }
        require(description.isNotBlank() && description.length <= 1024) { "Invalid skill description" }
        require(lines.drop(end + 1).any(String::isNotBlank)) { "Missing skill instructions" }
        return SkillSnapshot(name, description, revision, content)
    }
}

class MarketClient(
    private val script: Path,
    val config: Path,
) {
    fun invoke(vararg args: String): JsonObject {
        val builder = ProcessBuilder(listOf("python3", "-B", script.toString(), "--config", config.toString()) + args)
        builder.redirectError(ProcessBuilder.Redirect.INHERIT)
        if (args.firstOrNull() != "refresh") builder.environment().keys.removeIf { it.startsWith("OPENAI_") }
        val child = builder.start()
        return try {
            val output = child.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val result = json.parseToJsonElement(output).jsonObject
            check(child.waitFor() == 0) { result["error"]?.jsonPrimitive?.content ?: "Market command failed" }
            result
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }
}
